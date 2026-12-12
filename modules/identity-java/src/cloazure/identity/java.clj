(ns cloazure.identity.java
  "Adapts Java TokenCredential implementations to the cloazure contract.
   Java dependencies stay in this optional module; see ADR 0012."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [clojure.string :as str])
  (:import (clojure.lang ExceptionInfo)
           (com.azure.core.credential AccessToken TokenCredential TokenRequestContext)
           (com.azure.core.exception ClientAuthenticationException HttpResponseException)
           (com.azure.identity CredentialUnavailableException)
           (java.io IOException)
           (java.time Instant)
           (java.util.concurrent CancellationException CompletableFuture CompletionException
                                 ExecutionException TimeoutException)
           (java.util.function BiConsumer)
           (reactor.core Exceptions)
           (reactor.core.publisher Mono)))

(set! *warn-on-reflection* true)

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

(defn- nonblank-string? [x]
  (and (string? x) (not (str/blank? x))))

(defn- request-context ^TokenRequestContext [request]
  (when-not (map? request)
    (throw (failure anomaly/incorrect "Token request must be a map")))
  (let [{:keys [scopes claims tenant-id]} request
        ctx (:cloazure/ctx request)
        t (:cancel ctx)]
    (when-not (and (vector? scopes) (seq scopes) (every? nonblank-string? scopes)
                   (or (nil? claims) (string? claims))
                   (or (nil? tenant-id) (nonblank-string? tenant-id))
                   (or (nil? ctx) (map? ctx))
                   (or (nil? t) (cancel/token? t)))
      (throw (failure anomaly/incorrect
                      "Expected nonempty :scopes vector, optional :claims/:tenant-id strings and valid cancellation context")))
    (cond-> (doto (TokenRequestContext.)
              (.setScopes scopes)
              (.setClaims claims)
              (.setTenantId tenant-id))
      ;; A claims challenge is a CAE flow, as in Java's BearerTokenAuthenticationPolicy.
      (nonblank-string? claims) (.setCaeEnabled true))))

(defn- unwrap [error]
  (loop [^Throwable error (Exceptions/unwrap error)]
    (if-let [cause (when (or (instance? CompletionException error)
                             (instance? ExecutionException error))
                     (.getCause error))]
      (recur (Exceptions/unwrap cause))
      error)))

(defn- java-error [error]
  (let [error (unwrap error)]
    (cond
      (instance? CredentialUnavailableException error)
      (ex-info "Java credential is unavailable; check its configuration or sign in"
               {:cognitect.anomalies/category anomaly/unavailable
                :cognitect.anomalies/message "Java credential is unavailable; check its configuration or sign in"
                :cloazure/credential-unavailable true})

      (and (instance? HttpResponseException error)
           (.getResponse ^HttpResponseException error))
      (let [status (.getStatusCode (.getResponse ^HttpResponseException error))]
        (ex-info "Java credential token request failed"
                 {:cognitect.anomalies/category (or (anomaly/status->category status) anomaly/fault)
                  :cognitect.anomalies/message "Java credential token request failed"
                  :status status}))

      (instance? ClientAuthenticationException error)
      (failure anomaly/forbidden "Java credential authentication failed; check its configuration and permissions")

      (or (instance? CancellationException error) (instance? InterruptedException error))
      (failure anomaly/interrupted "Java credential token request was cancelled")

      (or (instance? IOException error) (instance? TimeoutException error))
      (failure anomaly/unavailable "Java credential token request could not reach the service or timed out")

      (instance? IllegalArgumentException error)
      (failure anomaly/incorrect "Java credential rejected the token request")

      (instance? UnsupportedOperationException error)
      (failure anomaly/unsupported "Java credential does not support the token request")

      :else
      (failure anomaly/fault "Java credential token acquisition failed"))))

(defn- token-result [value]
  (if-not (instance? AccessToken value)
    (failure anomaly/fault "Java credential returned no access token")
    (let [^AccessToken value value
          token (.getToken value)
          expires (.getExpiresAt value)
          refresh (.getRefreshAt value)]
      (cond
        (not (and (nonblank-string? token) expires
                  (.isAfter (.toInstant expires) (Instant/now))))
        (failure anomaly/fault "Java credential returned an invalid or expired access token")

        (not (.equalsIgnoreCase "Bearer" (.getTokenType value)))
        (failure anomaly/unsupported "Java credential returned a non-Bearer token")

        :else
        (cond-> {:token token :expires-on (.toInstant expires)}
          refresh (assoc :refresh-on (.toInstant refresh)))))))

(defn- acquire ^CompletableFuture [^TokenCredential delegate context t]
  (let [result (CompletableFuture.)]
    (try
      (let [^Mono publisher (.getToken delegate context)]
        (if-not publisher
          (.completeExceptionally result (failure anomaly/fault "Java credential returned no token publisher"))
          (let [source (.toFuture publisher)
                unregister (cancel/on-cancel t
                                             (fn [reason]
                                               (when (.completeExceptionally result reason)
                                                 (.cancel source true))))]
            (.whenComplete result
                           (reify BiConsumer
                             (accept [_ _ _]
                               (unregister)
                               (when (.isCancelled result)
                                 (.cancel source true)))))
            (.whenComplete source
                           (reify BiConsumer
                             (accept [_ value error]
                               (when-not (.isDone result)
                                 (try
                                   (let [value (if error (java-error error) (token-result value))]
                                     (if (instance? ExceptionInfo value)
                                       (.completeExceptionally result value)
                                       (.complete result value)))
                                   (catch Exception e
                                     (.completeExceptionally result (java-error e)))))))))))
      (catch Exception e
        (.completeExceptionally result (java-error e))))
    result))

(defn java-credential
  "Wraps a com.azure.core.credential.TokenCredential as a cloazure credential.

   get-token returns a CompletableFuture of {:token :expires-on}, with optional
   :refresh-on (Instant values). Scopes, claims and tenant-id are forwarded
   unchanged; a request with nonblank claims also enables CAE on the Java
   TokenRequestContext. The caller configures and owns the Java credential;
   the adapter adds no cache, retries, timeout or resource ownership.

   Cancelling the returned future or an optional [:cloazure/ctx :cancel] token
   cancels its Reactor subscription (best effort for the Java implementation).
   Core's shared token cache intentionally does not forward per-call cancels.
   Java failures become secret-free anomaly ex-info, without raw causes.
   Java SDK logging is controlled separately by the application."
  [delegate]
  (when-not (instance? TokenCredential delegate)
    (throw (failure anomaly/incorrect "Expected a Java TokenCredential")))
  (reify credential/TokenCredential
    (get-token [_ request]
      (try
        (let [context (request-context request)
              t (get-in request [:cloazure/ctx :cancel])]
          (cancel/throw-if-cancelled! t)
          (acquire delegate context t))
        (catch ExceptionInfo e
          (future/failed e))))))
