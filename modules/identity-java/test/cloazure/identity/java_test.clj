(ns cloazure.identity.java-test
  (:require [clojure.test :refer [deftest is testing]]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.identity.java :as java])
  (:import (clojure.lang ExceptionInfo)
           (com.azure.core.credential AccessToken TokenCredential TokenRequestContext)
           (com.azure.core.exception ClientAuthenticationException HttpResponseException)
           (com.azure.core.http HttpHeaders HttpRequest HttpResponse)
           (com.azure.identity CredentialUnavailableException)
           (java.io IOException)
           (java.nio.charset Charset)
           (java.time OffsetDateTime ZoneOffset)
           (java.util.concurrent CancellationException CompletableFuture CompletionException
                                 ExecutionException TimeUnit TimeoutException)
           (java.util.function Consumer)
           (reactor.core.publisher Flux Mono MonoSink)))

(set! *warn-on-reflection* true)

(def ^:private request {:scopes ["https://management.azure.com/.default"]})

(defn- stub [f]
  (java/java-credential (reify TokenCredential (getToken [_ context] (f context)))))

(defn- await-result [^CompletableFuture result]
  (future/deref-unwrapped (.orTimeout result 5 TimeUnit/SECONDS)))

(defn- error-of [result]
  (try (await-result result)
       (catch ExceptionInfo e e)))

(defn- response ^HttpResponse [status]
  (proxy [HttpResponse] [(HttpRequest. com.azure.core.http.HttpMethod/POST "https://example.test")]
    (getStatusCode [] status)
    (getHeaderValue [_] "secret-header")
    (getHeaders [] (HttpHeaders.))
    (getBody [] (Flux/empty))
    (getBodyAsByteArray [] (Mono/just (.getBytes "secret-body")))
    (getBodyAsString
      ([] (Mono/just "secret-body"))
      ([^Charset _] (Mono/just "secret-body")))))

(deftest forwards-context-and-converts-timestamps-without-caching
  (let [expires (.withOffsetSameInstant (.plusHours (OffsetDateTime/now) 1) (ZoneOffset/ofHours 5))
        refresh (.minusMinutes expires 10)
        contexts (atom [])
        cred (stub (fn [^TokenRequestContext context]
                     (swap! contexts conj context)
                     (Mono/just (AccessToken. "stub-token" expires refresh))))
        req (assoc request :scopes ["scope-b" "scope-a"]
                   :claims "{\"access_token\":{}}" :tenant-id "test-tenant")]
    (dotimes [_ 2]
      (is (= {:token "stub-token" :expires-on (.toInstant expires)
              :refresh-on (.toInstant refresh)}
             (await-result (credential/get-token cred req)))))
    (is (= 2 (count @contexts)))
    (is (not (identical? (first @contexts) (second @contexts))))
    (doseq [^TokenRequestContext context @contexts]
      (is (= ["scope-b" "scope-a"] (vec (.getScopes context))))
      (is (= (:claims req) (.getClaims context)))
      (is (= "test-tenant" (.getTenantId context))))
    (let [cred (stub (fn [^TokenRequestContext context]
                       (is (nil? (.getClaims context)))
                       (is (nil? (.getTenantId context)))
                       (is (false? (.isCaeEnabled context)))
                       (Mono/just (AccessToken. "stub-token" expires))))]
      (is (not (contains? (await-result (credential/get-token cred request)) :refresh-on))))))

(deftest claims-requests-enable-cae
  (let [contexts (atom [])
        expires (.plusHours (OffsetDateTime/now) 1)
        cred (stub (fn [^TokenRequestContext context]
                     (swap! contexts conj context)
                     (Mono/just (AccessToken. "stub-token" expires))))
        claims "{\"access_token\":{\"nbf\":{\"essential\":true,\"value\":\"1\"}}}"]
    (await-result (credential/get-token cred (assoc request :claims claims)))
    (await-result (credential/get-token cred (assoc request :claims "")))
    (await-result (credential/get-token cred request))
    (let [[with-claims blank without] @contexts]
      (is (= claims (.getClaims ^TokenRequestContext with-claims)))
      (is (true? (.isCaeEnabled ^TokenRequestContext with-claims)))
      (is (false? (.isCaeEnabled ^TokenRequestContext blank)))
      (is (false? (.isCaeEnabled ^TokenRequestContext without))))))

(deftest validates-before-calling-java
  (is (= anomaly/incorrect
         (:cognitect.anomalies/category
          (ex-data (try (java/java-credential nil) (catch ExceptionInfo e e))))))
  (let [calls (atom 0)
        cred (stub (fn [_] (swap! calls inc) (Mono/empty)))]
    (doseq [req [nil [] {} (assoc request :scopes '("scope"))
                 (assoc request :scopes []) (assoc request :scopes [" "])
                 (assoc request :scopes [nil]) (assoc request :claims 1)
                 (assoc request :tenant-id "")
                 (assoc request :cloazure/ctx [])
                 (assoc request :cloazure/ctx {:cancel :invalid})]]
      (is (= anomaly/incorrect (:cognitect.anomalies/category
                                (ex-data (error-of (credential/get-token cred req)))))))
    (is (zero? @calls))))

(deftest rejects-missing-malformed-expired-and-non-bearer-tokens
  (let [expires (.plusHours (OffsetDateTime/now) 1)]
    (doseq [[publisher category]
            [[nil anomaly/fault]
             [(Mono/empty) anomaly/fault]
             [(Mono/just (AccessToken. nil expires)) anomaly/fault]
             [(Mono/just (AccessToken. " " expires)) anomaly/fault]
             [(Mono/just (AccessToken. "stub-token" nil)) anomaly/fault]
             [(Mono/just (AccessToken. "stub-token" (.minusHours expires 2))) anomaly/fault]
             [(Mono/just (AccessToken. "stub-token" expires nil "Pop")) anomaly/unsupported]]]
      (is (= category (:cognitect.anomalies/category
                       (ex-data (error-of (credential/get-token (stub (constantly publisher)) request)))))))))

(deftest maps-sync-and-async-java-failures-without-secrets
  (doseq [[error category marker status]
          [[(CredentialUnavailableException. "secret-value") anomaly/unavailable true]
           [(ClientAuthenticationException. "secret-value" nil) anomaly/forbidden]
           [(HttpResponseException. "secret-value" (response 429)) anomaly/busy nil 429]
           [(HttpResponseException. "secret-value" (response 503)) anomaly/busy nil 503]
           [(HttpResponseException. "secret-value" (response 401)) anomaly/forbidden nil 401]
           [(HttpResponseException. "secret-value" (response 400)) anomaly/incorrect nil 400]
           [(IOException. "secret-value") anomaly/unavailable]
           [(TimeoutException. "secret-value") anomaly/unavailable]
           [(CancellationException. "secret-value") anomaly/interrupted]
           [(InterruptedException. "secret-value") anomaly/interrupted]
           [(IllegalArgumentException. "secret-value") anomaly/incorrect]
           [(UnsupportedOperationException. "secret-value") anomaly/unsupported]
           [(RuntimeException. "secret-value") anomaly/fault]
           [(ex-info "secret-value" {:secret "secret-value"
                                     :cognitect.anomalies/category anomaly/forbidden}) anomaly/fault]
           [(CompletionException. (ExecutionException. (IOException. "secret-value"))) anomaly/unavailable]]]
    (doseq [mode [:sync :async]]
      (testing (str (class error) " " mode)
        (let [cred (stub (fn [_] (if (= mode :sync) (throw error) (Mono/error ^Throwable error))))
              failure (error-of (credential/get-token cred request))
              data (ex-data failure)]
          (is (= category (:cognitect.anomalies/category data)))
          (is (= marker (:cloazure/credential-unavailable data)))
          (is (= status (:status data)))
          (is (nil? (ex-cause failure)))
          (is (empty? (.getSuppressed ^Throwable failure)))
          (is (not (.contains (pr-str failure) "secret-value")))
          (is (not (.contains (pr-str failure) "secret-body")))
          (is (not (.contains (pr-str failure) "secret-header"))))))))

(deftest cancelling-the-future-cancels-the-subscription
  (let [cancelled (promise)
        cred (stub (fn [_]
                     (Mono/create
                      (reify Consumer
                        (accept [_ sink]
                          (.onCancel ^MonoSink sink
                                     (reify reactor.core.Disposable
                                       (dispose [_] (deliver cancelled true)))))))))
        result (credential/get-token cred request)]
    (is (instance? CompletableFuture result))
    (is (not (.isDone ^CompletableFuture result)))
    (is (.cancel ^CompletableFuture result true))
    (is (= true (deref cancelled 1000 false)))))

(deftest follows-pending-java-token-acquisition
  (let [sink (promise)
        cred (stub (fn [_]
                     (Mono/create (reify Consumer (accept [_ s] (deliver sink s))))))
        result (credential/get-token cred request)]
    (is (not (.isDone ^CompletableFuture result)))
    (.success ^MonoSink @sink (AccessToken. "stub-token" (.plusHours (OffsetDateTime/now) 1)))
    (is (= "stub-token" (:token (await-result result))))))

(deftest cancellation-context-preserves-reason-and-unregisters
  (let [t (cancel/token)
        calls (atom 0)
        cred (stub (fn [_] (swap! calls inc) (Mono/never)))]
    (cancel/cancel! t)
    (is (= anomaly/interrupted
           (:cognitect.anomalies/category
            (ex-data (error-of (credential/get-token cred (assoc request :cloazure/ctx {:cancel t})))))))
    (is (zero? @calls)))
  (doseq [category [anomaly/interrupted anomaly/unavailable]]
    (let [t (cancel/token)
          cancelled (promise)
          cred (stub (fn [_]
                       (.doOnCancel (Mono/never)
                                    (reify Runnable (run [_] (deliver cancelled true))))))
          result (credential/get-token cred (assoc request :cloazure/ctx {:cancel t}))
          reason (ex-info "Caller reason" {:cognitect.anomalies/category category})]
      (cancel/cancel! t reason)
      (is (identical? reason (error-of result)))
      (is (= true (deref cancelled 1000 false)))))
  (let [t (cancel/token)
        cancelled (promise)
        cred (stub (fn [_]
                     (cancel/cancel! t)
                     (.doOnCancel (Mono/never)
                                  (reify Runnable (run [_] (deliver cancelled true))))))
        result (credential/get-token cred (assoc request :cloazure/ctx {:cancel t}))]
    (is (= anomaly/interrupted (:cognitect.anomalies/category (ex-data (error-of result)))))
    (is (= true (deref cancelled 1000 false))))
  (let [t (cancel/token)
        unregisters (atom 0)
        original cancel/on-cancel]
    (with-redefs [cancel/on-cancel (fn [t f]
                                     (let [unregister (original t f)]
                                       #(do (swap! unregisters inc) (unregister))))]
      (doseq [publisher [(Mono/just (AccessToken. "stub-token" (.plusHours (OffsetDateTime/now) 1)))
                         (Mono/error (IOException. "failed"))]]
        (let [result (credential/get-token (stub (constantly publisher))
                                           (assoc request :cloazure/ctx {:cancel t}))]
          (error-of result)))
      (is (= 2 @unregisters)))))
