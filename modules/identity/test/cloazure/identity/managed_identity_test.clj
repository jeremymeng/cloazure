(ns cloazure.identity.managed-identity-test
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.protocols :as protocols]
            [cloazure.core.serde.json :as json]
            [cloazure.core.test-transport :as transport]
            [cloazure.identity.managed-identity :as mi]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream)
           (java.nio.file Files Path)
           (java.time Instant)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private scopes {:scopes ["https://management.azure.com/.default"]})
(def ^:private app-env {"IDENTITY_ENDPOINT" "http://localhost:8080/token"
                        "IDENTITY_HEADER" "app-secret"})
(def ^:private token-response
  {:status 200 :body (json/encode {"access_token" "fake-token"
                                   "expires_on" "4102444800"
                                   "expires_in" "3600"})})

(defn- acquire [options script]
  (let [http (transport/test-transport script)
        c (mi/managed-identity-credential (merge {:environment {} :http-client http} options))]
    [(future/deref-unwrapped (credential/get-token c scopes)) @http]))

(defn- error-of [f]
  (try (f) nil (catch ExceptionInfo error error)))

(defn- completion-signal [^CompletableFuture pending]
  (let [completed (promise)]
    (.whenComplete pending
                   (fn [_ _] (deliver completed true)))
    completed))

(defn- request-error [options script request]
  (let [http (transport/test-transport script)
        c (mi/managed-identity-credential (merge {:environment {} :http-client http} options))]
    [(error-of #(future/deref-unwrapped (credential/get-token c request))) @http]))

(deftest input-validation
  (doseq [request [nil "invalid" {:scopes []} {:scopes ["a" "b"]} {:scopes [""]}
                   {:scopes [nil]} {:scopes ["/.default"]} (assoc scopes :cloazure/ctx "invalid")]]
    (let [[error requests] (request-error {} [] request)]
      (is (= anomaly/incorrect (:cognitect.anomalies/category (ex-data error))))
      (is (empty? requests))))
  (doseq [override [:claims :tenant-id]]
    (is (= anomaly/unsupported
           (:cognitect.anomalies/category
            (ex-data (first (request-error {} [] (assoc scopes override "override"))))))))
  (is (= anomaly/incorrect
         (:cognitect.anomalies/category
          (ex-data (error-of #(mi/managed-identity-credential {:client-id "a" :object-id "b"})))))))

(deftest response-decoding
  (doseq [[expiry expected] [["4102444800" (Instant/ofEpochSecond 4102444800)]
                             [4102444800 (Instant/ofEpochSecond 4102444800)]
                             ["2100-01-01T00:00:00Z" (Instant/parse "2100-01-01T00:00:00Z")]
                             ["1/1/2100 12:00:00 AM +00:00" (Instant/parse "2100-01-01T00:00:00Z")]]]
    (let [[token _] (acquire {:environment app-env}
                             [{:status 200 :body (json/encode {"access_token" "fake-token"
                                                               "expires_on" expiry})}])]
      (is (= {:token "fake-token" :expires-on expected} (select-keys token [:token :expires-on])))))
  (doseq [data [{"access_token" "sensitive" "expires_on" "invalid"}
                {"access_token" "sensitive" "expires_on" 1}
                {"expires_on" "4102444800"}]]
    (let [[error _] (request-error {:environment app-env}
                                   [{:status 200 :body (json/encode data)}] scopes)]
      (is (= anomaly/fault (:cognitect.anomalies/category (ex-data error))))
      (is (not (.contains (pr-str (Throwable->map error)) "sensitive")))))
  (let [[token _] (acquire {:environment app-env}
                           [{:status 200 :body (json/encode {"access_token" "fake-token"
                                                             "expires_in" "3600"})}])]
    (is (.isAfter ^Instant (:expires-on token) (Instant/now)))))

(deftest proactive-refresh
  (doseq [[lifetime refresh?] [[3600 false] [10800 true]]]
    (let [before (Instant/now)
          [token _] (acquire {:environment app-env}
                             [{:status 200 :body (json/encode {"access_token" "fake-token"
                                                               "expires_in" lifetime})}])]
      (is (= refresh? (contains? token :refresh-on)))
      (when refresh?
        (is (<= 5399 (.getSeconds (java.time.Duration/between before (:refresh-on token))) 5401))))))

(deftest app-service-request
  (doseq [[selector wire] [[:client-id "client_id"] [:object-id "object_id"]
                           [:resource-id "mi_res_id"]]]
    (let [[token [request]] (acquire {:environment (assoc app-env
                                                          "IMDS_ENDPOINT" "http://localhost:40342"
                                                          "AZURE_POD_IDENTITY_AUTHORITY_HOST" "http://mock-imds:8080")
                                      selector "identity"} [token-response])]
      (is (= "fake-token" (:token token)))
      (is (= :get (:method request)))
      (is (= "http://localhost:8080/token" (:url request)))
      (is (= {"api-version" "2019-08-01"
              "resource" "https://management.azure.com" wire "identity"} (:query request)))
      (is (= {"x-identity-header" "app-secret"} (:headers request))))))

(deftest imds-request-and-probe
  (doseq [[selector wire] [[:client-id "client_id"] [:object-id "object_id"]
                           [:resource-id "msi_res_id"]]]
    (let [[_ [request]] (acquire {selector "identity"} [token-response])]
      (is (= "http://169.254.169.254/metadata/identity/oauth2/token" (:url request)))
      (is (= {"metadata" "true"} (:headers request)))
      (is (= {"api-version" "2018-02-01"
              "resource" "https://management.azure.com" wire "identity"} (:query request)))))
  (let [[_ [probe request]] (acquire {:probe-imds? true} [{:status 400} token-response])]
    (is (= {} (:headers probe)))
    (is (= 1000 (get-in probe [:cloazure/ctx :try-timeout-ms])))
    (is (= {"metadata" "true"} (:headers request))))
  (let [[error requests] (request-error {:probe-imds? true}
                                        [(ex-info "not available" {:cognitect.anomalies/category anomaly/unavailable})]
                                        scopes)]
    (is (= anomaly/unavailable (:cognitect.anomalies/category (ex-data error))))
    (is (true? (:cloazure/credential-unavailable (ex-data error))))
    (is (= 1 (count requests))))
  (let [[error _] (request-error {:probe-imds? true} [{:status 400} {:status 400}] scopes)]
    (is (true? (:cloazure/credential-unavailable (ex-data error))))
    (is (re-find #"no assigned identity" (ex-message error))))
  (testing "probing repeats until IMDS answers, then stops"
    (let [http (transport/test-transport [(ex-info "down" {:cognitect.anomalies/category anomaly/unavailable})
                                          {:status 400} token-response token-response])
          c (mi/managed-identity-credential {:environment {} :http-client http :probe-imds? true})]
      (is (some? (error-of #(future/deref-unwrapped (credential/get-token c scopes)))))
      (dotimes [_ 2] (future/deref-unwrapped (credential/get-token c scopes)))
      (is (= [{} {} {"metadata" "true"} {"metadata" "true"}] (mapv :headers @http)))))
  (let [[error _] (with-redefs [future/after (fn [_] (future/completed nil))]
                    (request-error {} (repeat 4 (ex-info "fake-secret transport text"
                                                         {:cognitect.anomalies/category anomaly/unavailable
                                                          :cloazure/credential-unavailable true}))
                                   scopes))]
    (is (some? error))
    (is (not (re-find #"fake-secret" (ex-message error))))))

(deftest imds-authority-host-override
  (doseq [[base endpoint] [["http://mock-imds:8080" "http://mock-imds:8080/metadata/identity/oauth2/token"]
                           ["https://imds-proxy.test/" "https://imds-proxy.test/metadata/identity/oauth2/token"]
                           ["" "http://169.254.169.254/metadata/identity/oauth2/token"]]]
    (let [[_ requests] (acquire {:environment {"AZURE_POD_IDENTITY_AUTHORITY_HOST" base}
                                 :probe-imds? true
                                 :object-id "identity"} [{:status 400} token-response])
          [probe request] requests]
      (is (= [endpoint endpoint] (mapv :url requests)))
      (is (= {"api-version" "2018-02-01"
              "resource" "https://management.azure.com"
              "object_id" "identity"}
             (:query probe) (:query request)))
      (is (= {} (:headers probe)))
      (is (= {"metadata" "true"} (:headers request))))))

(deftest invalid-imds-authority-host
  (doseq [base ["mock-imds:8080" "ftp://mock-imds" "http://fake-secret@mock-imds"
                "http://mock-imds?x=fake-secret" "http://mock-imds#fake-secret"
                "http://mock-imds:99999" "http://mock-imds/unexpected"]]
    (let [http (transport/test-transport [])
          error (error-of #(mi/managed-identity-credential
                            {:environment {"AZURE_POD_IDENTITY_AUTHORITY_HOST" base}
                             :http-client http}))]
      (is (= anomaly/incorrect (:cognitect.anomalies/category (ex-data error))))
      (is (not (.contains (pr-str (Throwable->map error)) "fake-secret")))
      (is (empty? @http)))))

(defn- with-arc-file [contents f]
  (let [root (Files/createTempDirectory "cloazure-arc-" (make-array java.nio.file.attribute.FileAttribute 0))
        path (.resolve root "challenge.key")]
    (try
      (spit (str path) contents)
      (with-redefs-fn {#'mi/arc-directory (constantly root)}
        #(f root path))
      (finally
        (Files/deleteIfExists path)
        (Files/deleteIfExists root)))))

(def ^:private arc-env {"IDENTITY_ENDPOINT" "http://localhost:40342/metadata/identity/oauth2/token"
                        "IMDS_ENDPOINT" "http://localhost:40342"})

(deftest arc-challenge-and-selectors
  (with-arc-file
    "arc-secret"
    (fn [_ path]
      (doseq [[selector wire echo] [[nil nil nil] [:client-id "client_id" "client_id"]
                                    [:object-id "object_id" "object_id"]
                                    [:resource-id "msi_res_id" "mi_res_id"]]]
        (let [options (cond-> {:environment (assoc arc-env "AZURE_POD_IDENTITY_AUTHORITY_HOST" "http://mock-imds:8080")}
                        selector (assoc selector "IDENTITY"))
              response {:status 200 :body (json/encode (cond-> {"access_token" "fake-token"
                                                                "expires_on" 4102444800}
                                                         echo (assoc echo "identity")))}
              [token [challenge request]] (acquire options
                                                   [{:status 401 :headers {"www-authenticate" (str "Basic realm=\"" path "\"")}}
                                                    response])]
          (is (= "fake-token" (:token token)))
          (is (= (get arc-env "IDENTITY_ENDPOINT") (:url challenge) (:url request)))
          (is (nil? (get-in challenge [:headers "authorization"])))
          (is (= "2020-06-01" (get-in request [:query "api-version"])))
          (is (= "https://management.azure.com" (get-in request [:query "resource"])))
          (is (= "true" (get-in request [:headers "metadata"])))
          (is (= "Basic arc-secret" (get-in request [:headers "authorization"])))
          (when wire (is (= "IDENTITY" (get-in request [:query wire])))))))))

(deftest arc-must-not-return-the-wrong-identity
  (with-arc-file
    "arc-secret"
    (fn [_ path]
      (doseq [echo [nil "different"]]
        (let [[error requests] (request-error
                                {:environment arc-env :client-id "identity"}
                                [{:status 401 :headers {"www-authenticate" (str "Basic realm=" path)}}
                                 {:status 200 :body (json/encode {"access_token" "sensitive"
                                                                  "client_id" echo "expires_on" 4102444800})}]
                                scopes)]
          (is (= anomaly/unsupported (:cognitect.anomalies/category (ex-data error))))
          (is (= 2 (count requests)))
          (is (not (.contains (pr-str (Throwable->map error)) "sensitive"))))))))

(deftest arc-invalid-challenges
  (with-arc-file
    "arc-secret"
    (fn [^Path root ^Path path]
      (doseq [header [nil "Bearer realm=bad" "Basic realm=" (str "Basic realm=\"" path)
                      (str "Basic realm=" (.resolve root "missing.key"))
                      (str "Basic realm=" (.resolve root "..\\outside.key"))
                      (str "Basic realm=" (.resolve root "challenge.txt"))
                      "Basic realm=relative.key"]]
        (let [[error requests] (request-error {:environment arc-env}
                                              [{:status 401 :headers (if header {"www-authenticate" header} {})}] scopes)]
          (is (= anomaly/fault (:cognitect.anomalies/category (ex-data error))))
          (is (= 1 (count requests)))))
      (doseq [contents ["" "has\nnewline" (apply str (repeat 4097 "x"))]]
        (spit (str path) contents)
        (let [[error requests] (request-error {:environment arc-env}
                                              [{:status 401 :headers {"www-authenticate" (str "Basic realm=" path)}}] scopes)]
          (is (= anomaly/fault (:cognitect.anomalies/category (ex-data error))))
          (is (= 1 (count requests)))))
      (spit (str path) (apply str (repeat 4096 "x")))
      (is (= "fake-token"
             (:token (first (acquire {:environment arc-env}
                                     [{:status 401 :headers {"www-authenticate" (str "Basic realm=" path)}}
                                      token-response]))))))))

(deftest arc-rejects-existing-files-outside-the-allowlist
  (with-arc-file
    "arc-secret"
    (fn [^Path root _]
      (let [outside (Files/createTempFile "cloazure-outside-" ".key" (make-array java.nio.file.attribute.FileAttribute 0))
            wrong-extension (.resolve root "challenge.txt")
            directory (.resolve root "directory.key")]
        (try
          (spit (str outside) "outside-secret")
          (spit (str wrong-extension) "wrong-extension-secret")
          (Files/createDirectory directory (make-array java.nio.file.attribute.FileAttribute 0))
          (doseq [path [outside wrong-extension directory]]
            (let [[error requests] (request-error
                                    {:environment arc-env}
                                    [{:status 401 :headers {"www-authenticate" (str "Basic realm=" path)}}]
                                    scopes)]
              (is (= anomaly/fault (:cognitect.anomalies/category (ex-data error))))
              (is (= 1 (count requests)))
              (is (not (.contains (pr-str (Throwable->map error)) "outside-secret")))))
          (finally
            (Files/deleteIfExists outside)
            (Files/deleteIfExists wrong-extension)
            (Files/deleteIfExists directory)))))))

(deftest source-configuration-errors
  (doseq [env [{"IDENTITY_ENDPOINT" "http://localhost/token"}
               {"IDENTITY_HEADER" "secret"}
               {"IMDS_ENDPOINT" "http://localhost:40342"}
               {"MSI_ENDPOINT" "http://localhost/token"}
               (assoc app-env "IDENTITY_SERVER_THUMBPRINT" "thumbprint")
               (assoc app-env "IDENTITY_ENDPOINT" "http://secret@localhost/token")
               (assoc app-env "IDENTITY_ENDPOINT" "not-a-url")]]
    (is (some? (error-of #(mi/managed-identity-credential {:environment env})))))
  (is (true? (:cloazure/credential-unavailable
              (ex-data (error-of #(mi/managed-identity-credential {:environment {"IDENTITY_HEADER" "secret"}})))))))

(deftest imds-retries
  (let [delays (atom [])]
    (with-redefs [future/after (fn [ms] (swap! delays conj ms) (future/completed nil))]
      (doseq [status [404 410 429 500 501 502 503 504 599]]
        (let [[_ requests] (acquire {} [{:status status} token-response])]
          (is (= 2 (count requests)))))
      (reset! delays [])
      (let [[_ requests] (acquire {} (concat (repeat 7 {:status 410}) [token-response]))]
        (is (= 8 (count requests)))
        (is (= (vec (repeat 7 10000)) @delays)))
      (doseq [[headers expected] [[{"retry-after" "999"} 60000]
                                  [{"retry-after-ms" "12.5" "x-ms-retry-after-ms" "50" "retry-after" "1"} 13]
                                  [{"retry-after-ms" "invalid" "x-ms-retry-after-ms" "50" "retry-after" "1"} 50]]]
        (reset! delays [])
        (let [[_ requests] (acquire {} [{:status 429 :headers headers} token-response])]
          (is (= 2 (count requests)))
          (is (= [expected] @delays))))
      (let [[error requests] (request-error {} (repeat 4 {:status 503}) scopes)]
        (is (= 4 (count requests)))
        (is (= anomaly/busy (:cognitect.anomalies/category (ex-data error)))))
      (doseq [[status category] [[400 anomaly/unavailable] [401 anomaly/forbidden] [403 anomaly/forbidden]]]
        (let [[error requests] (request-error {} [{:status status}] scopes)]
          (is (= 1 (count requests)))
          (is (= status (:status (ex-data error))))
          (is (= category (:cognitect.anomalies/category (ex-data error)))))))))

(deftest cancellation-during-retry
  (let [timer (CompletableFuture.)
        token (cancel/token)
        http (transport/test-transport [{:status 410} token-response])
        c (mi/managed-identity-credential {:environment {} :http-client http})]
    (with-redefs [future/after (constantly timer)]
      (let [result (credential/get-token c (assoc scopes :cloazure/ctx {:cancel token}))]
        (cancel/cancel! token)
        (is (= anomaly/interrupted
               (:cognitect.anomalies/category
                (ex-data (error-of #(future/deref-unwrapped result))))))
        (is (.isCompletedExceptionally timer))
        (is (= 1 (count @http)))))))

(deftest arc-exchange-shares-call-cancellation
  (with-arc-file
    "arc-secret"
    (fn [_ path]
      (let [started (promise)
            pending (CompletableFuture.)
            completed (completion-signal pending)
            token (cancel/token)
            http (transport/test-transport
                  [{:status 401 :headers {"www-authenticate" (str "Basic realm=" path)}}
                   (fn [_] (deliver started true) pending)])
            c (mi/managed-identity-credential {:environment arc-env :http-client http})
            result (credential/get-token c (assoc scopes :cloazure/ctx {:cancel token}))]
        (is (= true (deref started 2000 :timed-out)))
        (cancel/cancel! token)
        (is (= anomaly/interrupted
               (:cognitect.anomalies/category
                (ex-data (error-of #(future/deref-unwrapped result))))))
        (is (= true (deref completed 2000 :timed-out)))
        (is (.isCancelled pending))
        (is (= 2 (count @http)))))))

(deftest plain-credential-does-not-cache
  (let [http (transport/test-transport [token-response token-response])
        c (mi/managed-identity-credential {:environment app-env :http-client http})]
    (dotimes [_ 2] (future/deref-unwrapped (credential/get-token c scopes)))
    (is (= 2 (count @http)))
    (is (= "#<ManagedIdentityCredential>" (str c)))))

(deftest streams-are-closed
  (let [closed (atom false)
        input (proxy [ByteArrayInputStream] [(json/encode {"access_token" "fake-token"
                                                           "expires_on" 4102444800})]
                (close [] (reset! closed true)))]
    (acquire {:environment app-env} [{:status 200 :body input}])
    (is @closed)))

(deftest no-secret-diagnostics
  (doseq [response [{:status 401 :headers {"x-secret" "service-secret"}
                     :body "{\"error\":\"service-secret\"}"}
                    {:status 200 :body "{\"access_token\":\"service-secret\",INVALID"}
                    (ex-info "service-secret" {:status "service-secret"
                                               :request {:headers {"authorization" "service-secret"}}})]]
    (let [[error _] (request-error {:environment app-env} [response] scopes)
          diagnostic (pr-str (Throwable->map error))]
      (is (not (.contains diagnostic "service-secret")))
      (is (not (.contains diagnostic "app-secret"))))))

(deftest synchronous-transport-errors-are-sanitized
  (let [c (mi/managed-identity-credential
           {:environment app-env
            :http-client (reify protocols/HttpClient
                           (send! [_ _] (throw (IllegalStateException. "service-secret"))))})
        error (error-of #(future/deref-unwrapped (credential/get-token c scopes)))]
    (is (= anomaly/fault (:cognitect.anomalies/category (ex-data error))))
    (is (not (.contains (pr-str (Throwable->map error)) "service-secret")))))

(deftest cancellation-and-deadlines
  (testing "a pre-cancelled call never sends"
    (let [token (cancel/token)
          _ (cancel/cancel! token)
          [error requests] (request-error {:environment app-env} []
                                          (assoc scopes :cloazure/ctx {:cancel token}))]
      (is (= anomaly/interrupted (:cognitect.anomalies/category (ex-data error))))
      (is (empty? requests))))
  (doseq [mode [:cancel :timeout :future]]
    (let [token (cancel/token)
          pending (CompletableFuture.)
          completed (completion-signal pending)
          http (transport/test-transport [pending])
          c (mi/managed-identity-credential {:environment app-env :http-client http})
          result (credential/get-token c
                                       (assoc scopes :cloazure/ctx
                                              (cond-> {:cancel token}
                                                (= :timeout mode) (assoc :timeout-ms 30))))]
      (case mode
        :cancel (cancel/cancel! token)
        :future (.cancel ^CompletableFuture result true)
        :timeout nil)
      (is (thrown? Exception (.get ^CompletableFuture result 2 TimeUnit/SECONDS)))
      ;; The result can fail before the transport's cancellation callback returns.
      (is (= true (deref completed 2000 :timed-out)) (str mode))
      (is (.isCancelled pending)))))

(deftest ^:live live-managed-identity
  (if (= "1" (System/getenv "CLOAZURE_LIVE_MANAGED_IDENTITY"))
    (let [c (mi/managed-identity-credential
             (cond-> {}
               (System/getenv "CLOAZURE_LIVE_MANAGED_IDENTITY_CLIENT_ID")
               (assoc :client-id (System/getenv "CLOAZURE_LIVE_MANAGED_IDENTITY_CLIENT_ID"))))
          token (future/deref-unwrapped (credential/get-token c scopes))]
      (is (and (string? (:token token)) (seq (:token token))) "A token was returned")
      (is (.isAfter ^Instant (:expires-on token) (Instant/now)) "The token has not expired"))
    (println "SKIP: live managed identity requires CLOAZURE_LIVE_MANAGED_IDENTITY=1 on an Azure host")))

(alter-meta! #'live-managed-identity assoc
             :kaocha/skip (not= "1" (System/getenv "CLOAZURE_LIVE_MANAGED_IDENTITY")))
