(ns cloazure.core.policies.bearer-token
  "Bearer-token authorization for the :auth SDK slot (W2.1, ADR 0009)."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.credential.cache :as cache]
            [cloazure.core.errors :as errors]
            [cloazure.core.future :as future]
            [clojure.string :as str])
  (:import (java.io InputStream)
           (java.net URI URISyntaxException)
           (java.nio.charset CharacterCodingException CodingErrorAction StandardCharsets)
           (java.nio ByteBuffer)
           (java.util Base64 Base64$Decoder Collections Map WeakHashMap)
           (java.util.concurrent CompletableFuture CompletionException ExecutionException)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

(defn- unwrap [^Throwable error]
  (if (and (or (instance? CompletionException error) (instance? ExecutionException error))
           (.getCause error))
    (recur (.getCause error))
    error))

(defn- close-body [response]
  (when (instance? InputStream (:body response))
    (.close ^InputStream (:body response))))

(defn- origin
  "[scheme host port] of url, lower-cased, with the scheme's default port."
  [url]
  (try
    (let [uri (URI. ^String url)
          scheme (str/lower-case (or (.getScheme uri) ""))]
      [scheme
       (str/lower-case (or (.getHost uri) ""))
       (if (= -1 (.getPort uri)) (if (= "https" scheme) 443 80) (.getPort uri))])
    (catch URISyntaxException _
      (throw (failure anomaly/incorrect "Invalid request URL")))))

(defn- decode-claims
  "Decodes a base64 (standard or URL-safe, padding optional) claims value to
   a UTF-8 string, or nil if it isn't valid."
  [^String value]
  (let [trimmed (str/replace value #"=+$" "")
        padded (str trimmed (apply str (repeat (mod (- 4 (mod (count trimmed) 4)) 4) "=")))
        utf-8 (fn [^bytes data]
                (try
                  (str (.decode (doto (.newDecoder StandardCharsets/UTF_8)
                                  (.onMalformedInput CodingErrorAction/REPORT)
                                  (.onUnmappableCharacter CodingErrorAction/REPORT))
                                (ByteBuffer/wrap data)))
                  (catch CharacterCodingException _ nil)))]
    (some (fn [^Base64$Decoder decoder]
            (try (some-> (.decode decoder padded) utf-8 not-empty)
                 (catch IllegalArgumentException _ nil)))
          [(Base64/getDecoder) (Base64/getUrlDecoder)])))

(defn claims-challenge
  "Returns the decoded claims of a CAE claims challenge in response, or nil.
   A claims challenge is a 401 whose www-authenticate header has a Bearer
   challenge with error=\"insufficient_claims\" and a base64 claims param."
  [response]
  (when (= 401 (:status response))
    (some (fn [{:keys [scheme params]}]
            (when (and (= "bearer" (str/lower-case scheme))
                       (= "insufficient_claims" (get params "error"))
                       (string? (get params "claims")))
              (decode-claims (get params "claims"))))
          (errors/parse-www-authenticate (get-in response [:headers "www-authenticate"])))))

(defn- replayable? [body]
  (or (nil? body) (string? body) (bytes? body) (fn? body)))

(defn- await-token
  "Gets a token from cache for token-request, failing with the cancel token's
   reason as soon as it is cancelled. The shared request in the cache keeps
   running for other callers."
  [cache cancel-token token-request]
  (cancel/throw-if-cancelled! cancel-token)
  (let [result (CompletableFuture.)
        source (credential/get-token cache token-request)
        unregister (cancel/on-cancel cancel-token #(.completeExceptionally result %))]
    (.whenComplete ^CompletableFuture source
                   (reify BiConsumer
                     (accept [_ token error]
                       (unregister)
                       (if error
                         (.completeExceptionally result (unwrap error))
                         (.complete result token)))))
    result))

(defn- authorized-send [next cache request token-request]
  (future/then (await-token cache (get-in request [:cloazure/ctx :cancel]) token-request)
               (fn [{:keys [token]}]
                 (next (assoc-in request [:headers "authorization"] (str "Bearer " token))))))

(defn bearer-token-policy
  "Returns middleware for the :auth SDK slot of pipeline/assemble that adds
   `authorization: Bearer <token>` from credential. Options:
     :scopes        required non-empty vector of scope strings
     :tenant-id     optional tenant passed to get-token
     :cache-options options for cloazure.core.credential.cache/token-cache
     :insecure-allow-credential-with-http? optional boolean, defaults to false

   credential is wrapped in a token cache once, when this function is called,
   unless it already is one (so clients can share a cache).

   Only HTTPS requests are authorized by default. Setting
   :insecure-allow-credential-with-http? to true also allows HTTP and sends
   the bearer token in clear text. Use it only for trusted HTTP endpoints.
   Other schemes fail with incorrect when authorization would apply.
   The policy records the scheme, host and port it first authorized for each
   call (keyed by the call's [:cloazure/ctx :cancel] token). A request with a
   different origin, such as a followed cross-origin redirect, is sent with no
   authorization header and its challenges are ignored.

   A 401 CAE claims challenge (see `claims-challenge`) is answered once: the
   401 body is closed, the cached token for :scopes and :tenant-id is dropped,
   and the request is resent with a token requested with those claims. A
   request with a plain InputStream body can't be resent, so the 401 is
   returned instead. Other responses, including a second 401, are returned
   unchanged.

   Waiting for a token stops when the call's cancel token is cancelled
   (by the caller or the overall :timeout-ms) and fails with its reason.
   Tokens are never logged or put in exception messages or ex-data."
  [credential {:keys [scopes tenant-id cache-options insecure-allow-credential-with-http?] :as options}]
  (when-not (and (map? options)
                 (vector? scopes) (seq scopes) (every? #(and (string? %) (seq %)) scopes)
                 (or (nil? tenant-id) (string? tenant-id)))
    (throw (failure anomaly/incorrect
                    "bearer-token-policy needs :scopes, a non-empty vector of non-blank strings, and an optional :tenant-id string")))
  (when-not (or (nil? insecure-allow-credential-with-http?) (boolean? insecure-allow-credential-with-http?))
    (throw (failure anomaly/incorrect ":insecure-allow-credential-with-http? must be a boolean")))
  (let [cache (if (cache/token-cache? credential)
                credential
                (cache/token-cache credential (or cache-options {})))
        token-request (cond-> {:scopes scopes} tenant-id (assoc :tenant-id tenant-id))
        ^Map origins (Collections/synchronizedMap (WeakHashMap.))]
    (fn [next]
      (fn [request]
        (try
          (let [call (get-in request [:cloazure/ctx :cancel])
                [scheme :as current] (origin (:url request))
                authorized (if call (or (.putIfAbsent origins call current) current) current)]
            (cond
              (not= authorized current)
              (next (cond-> request
                      (contains? (:headers request) "authorization")
                      (update :headers dissoc "authorization")))

              (not (or (= "https" scheme)
                       (and insecure-allow-credential-with-http? (= "http" scheme))))
              (throw (failure anomaly/incorrect
                              (if insecure-allow-credential-with-http?
                                "Bearer token authentication requires an HTTP or HTTPS URL"
                                "Bearer token authentication requires an HTTPS URL")))

              :else
              (future/then (authorized-send next cache request token-request)
                           (fn [response]
                             (let [claims (claims-challenge response)]
                               (if (and claims (replayable? (:body request)))
                                 (do (close-body response)
                                     (cache/invalidate! cache token-request)
                                     (authorized-send next cache request
                                                      (assoc token-request :claims claims)))
                                 response))))))
          (catch Exception error
            (future/failed error)))))))
