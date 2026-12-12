(ns cloazure.otel-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.test-transport :as tt]
            [cloazure.descriptor.load :as load]
            [cloazure.otel :as otel])
  (:import (clojure.lang ExceptionInfo)
           (io.opentelemetry.api.common AttributeKey)
           (io.opentelemetry.api.trace SpanKind StatusCode)
           (io.opentelemetry.context Context)
           (io.opentelemetry.sdk OpenTelemetrySdk)
           (io.opentelemetry.sdk.testing.exporter InMemorySpanExporter)
           (io.opentelemetry.sdk.trace SdkTracerProvider)
           (io.opentelemetry.sdk.trace.data SpanData)
           (io.opentelemetry.sdk.trace.export SimpleSpanProcessor)
           (java.time Instant)))

(set! *warn-on-reflection* true)

(def ^:private kv-golden
  (delay (load/from-file (io/file "emitter" "test" "goldens" "descriptors" "keyvault.secrets" "7.6.json"))))

(defn- sdk
  "An OpenTelemetry SDK exporting to an in-memory exporter."
  []
  (let [exporter (InMemorySpanExporter/create)
        provider (-> (SdkTracerProvider/builder)
                     (.addSpanProcessor (SimpleSpanProcessor/create exporter))
                     (.build))]
    {:exporter exporter
     :otel (-> (OpenTelemetrySdk/builder) (.setTracerProvider provider) (.build))}))

(defn- spans
  [{:keys [^InMemorySpanExporter exporter]}]
  (vec (.getFinishedSpanItems exporter)))

(defn- attr
  [^SpanData span k]
  (let [attrs (.getAttributes span)]
    (or (.get attrs (AttributeKey/stringKey k))
        (.get attrs (AttributeKey/longKey k)))))

(defn- by-kind
  [spans kind]
  (filterv #(= kind (.getKind ^SpanData %)) spans))

(def ^:private fake-credential
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "fake-token" :expires-on (.plusSeconds (Instant/now) 3600)}))))

(def ^:private secret-body
  "{\"value\":\"v\",\"id\":\"https://myvault.vault.azure.net/secrets/s1/v1\"}")

(defn- kv-client
  [transport tracing]
  (az/client {:descriptor @kv-golden
              :endpoint "https://myvault.vault.azure.net"
              :credential fake-credential
              :pipeline {:transport transport
                         :retry {:base-delay-ms 1 :max-delay-ms 1}
                         :tracing tracing}}))

(defn- traceparent
  [^SpanData span]
  (str "00-" (.getTraceId span) "-" (.getSpanId span) "-01"))

(deftest operation-and-attempt-spans
  (let [telemetry (sdk)
        transport (tt/test-transport
                   [{:status 503 :headers {"x-ms-request-id" "service-1"}}
                    {:status 200 :headers {"content-type" "application/json" "x-ms-request-id" "service-2"}
                     :body secret-body}])
        client (kv-client transport (otel/tracing {:open-telemetry (:otel telemetry)
                                                   :namespace "Microsoft.KeyVault"}))]
    (is (= "v" (:value (az/invoke client {:op :get-secret :request {:secret-name "s1"}}))))
    (let [all (spans telemetry)
          [^SpanData op] (by-kind all SpanKind/INTERNAL)
          [^SpanData first-try ^SpanData retry :as attempts] (by-kind all SpanKind/CLIENT)
          [sent-first sent-retry] @transport
          client-request-id (get-in sent-first [:headers "x-ms-client-request-id"])]
      (is (= 3 (count all)))
      (testing "operation span"
        (is (= "key-vault-client.get-secret" (.getName op)))
        (is (= "Microsoft.KeyVault" (attr op "azure.resource_provider.namespace")))
        (is (= client-request-id (attr op "azure.client.request.id")))
        (is (= StatusCode/UNSET (.getStatusCode (.getStatus op))))
        (is (not (.isValid (.getParentSpanContext op))) "a root span without a current context"))
      (testing "one CLIENT span per attempt, children of the operation span"
        (is (= ["GET" "GET"] (mapv #(.getName ^SpanData %) attempts)))
        (is (every? #(= (.getSpanId op) (.getParentSpanId ^SpanData %)) attempts))
        (is (every? #(= (.getTraceId op) (.getTraceId ^SpanData %)) attempts)))
      (testing "attempt attributes"
        (is (= "GET" (attr first-try "http.request.method")))
        (is (= "myvault.vault.azure.net" (attr first-try "server.address")))
        (is (= 443 (attr first-try "server.port")))
        (is (= "https://myvault.vault.azure.net/secrets/s1/?api-version=7.6" (attr first-try "url.full")))
        (is (= client-request-id (attr first-try "azure.client.request.id")))
        (is (str/starts-with? (attr first-try "user_agent.original") "azsdk-clj-"))
        (is (= 503 (attr first-try "http.response.status_code")))
        (is (= "service-1" (attr first-try "azure.service.request.id")))
        (is (= "503" (attr first-try "error.type")))
        (is (= StatusCode/ERROR (.getStatusCode (.getStatus first-try))))
        (is (nil? (attr first-try "http.request.resend_count")))
        (is (= 200 (attr retry "http.response.status_code")))
        (is (= "service-2" (attr retry "azure.service.request.id")))
        (is (= 1 (attr retry "http.request.resend_count")))
        (is (nil? (attr retry "error.type")))
        (is (not-any? #(str/starts-with? (.getKey ^AttributeKey %) "az.")
                      (mapcat #(keys (.asMap (.getAttributes ^SpanData %))) all))
            "no deprecated az.* attributes")
        (is (= StatusCode/UNSET (.getStatusCode (.getStatus retry)))))
      (testing "each attempt sends its own span as traceparent"
        (is (= (traceparent first-try) (get-in sent-first [:headers "traceparent"])))
        (is (= (traceparent retry) (get-in sent-retry [:headers "traceparent"])))))))

(deftest error-status-and-failures
  (testing "an error status marks both spans"
    (let [telemetry (sdk)
          client (kv-client (tt/test-transport [{:status 404 :headers {"content-type" "application/json"}
                                                 :body "{\"error\":{\"code\":\"SecretNotFound\",\"message\":\"m\"}}"}])
                            (otel/tracing {:open-telemetry (:otel telemetry)}))]
      (is (thrown? ExceptionInfo (az/invoke client {:op :get-secret :request {:secret-name "s1"}})))
      (let [all (spans telemetry)]
        (is (= 2 (count all)))
        (is (every? #(= "404" (attr % "error.type")) all))
        (is (every? #(= StatusCode/ERROR (.getStatusCode (.getStatus ^SpanData %))) all))
        (is (= "Microsoft.KeyVault" (attr (first (by-kind all SpanKind/INTERNAL)) "azure.resource_provider.namespace"))
            "from the descriptor"))))
  (testing "a transport failure records its anomaly category"
    (let [telemetry (sdk)
          failure (ex-info "connect failed" {:cognitect.anomalies/category :cognitect.anomalies/unavailable})
          client (az/client {:descriptor @kv-golden
                             :endpoint "https://myvault.vault.azure.net"
                             :credential fake-credential
                             :pipeline {:transport (tt/test-transport [failure]) :retry false
                                        :tracing (otel/tracing {:open-telemetry (:otel telemetry)})}})]
      (is (thrown? ExceptionInfo (az/invoke client {:op :get-secret :request {:secret-name "s1"}})))
      (let [all (spans telemetry)]
        (is (= 2 (count all)))
        (is (every? #(= "cognitect.anomalies/unavailable" (attr % "error.type")) all))))))

(deftest resource-provider-namespace-source
  (let [ok {:status 200 :headers {"content-type" "application/json"} :body secret-body}
        namespace-of (fn [descriptor tracing-opts]
                       (let [telemetry (sdk)
                             client (az/client {:descriptor descriptor
                                                :endpoint "https://myvault.vault.azure.net"
                                                :credential fake-credential
                                                :pipeline {:transport (tt/test-transport [ok]) :retry false
                                                           :tracing (otel/tracing (assoc tracing-opts :open-telemetry
                                                                                         (:otel telemetry)))}})]
                         (az/invoke client {:op :get-secret :request {:secret-name "s1"}})
                         (attr (first (by-kind (spans telemetry) SpanKind/INTERNAL))
                               "azure.resource_provider.namespace")))]
    (is (= "Microsoft.KeyVault" (get-in @kv-golden [:service :resource-provider-namespace])))
    (testing "the descriptor's namespace by default (ADR 0028)"
      (is (= "Microsoft.KeyVault" (namespace-of @kv-golden {}))))
    (testing "the :namespace option overrides the descriptor"
      (is (= "Contoso.Override" (namespace-of @kv-golden {:namespace "Contoso.Override"}))))
    (testing "a descriptor without a namespace and no option: no attribute"
      (is (nil? (namespace-of (update @kv-golden :service dissoc :resource-provider-namespace) {}))))))

(deftest raw-requests-and-parents
  (let [telemetry (sdk)
        ^OpenTelemetrySdk o (:otel telemetry)
        transport (tt/test-transport [{:status 200 :headers {}}])
        client (az/client {:endpoint "https://example.com"
                           :pipeline {:transport transport :retry false
                                      :tracing (otel/tracing {:open-telemetry o
                                                              :additional-allowed-query-params ["Mode"]})}})
        parent (-> (.getTracer o "test") (.spanBuilder "parent") (.startSpan))]
    (with-open [_ (.makeCurrent (.with (Context/current) parent))]
      (az/request client {:path "/x" :query {"mode" "a" "secret" "s"}}))
    (.end parent)
    (let [[^SpanData attempt ^SpanData root :as all] (spans telemetry)]
      (testing "a raw request has an attempt span only, under the current span"
        (is (= 2 (count all)))
        (is (= "parent" (.getName root)))
        (is (= SpanKind/CLIENT (.getKind attempt)))
        (is (= (.getSpanId root) (.getParentSpanId attempt))))
      (testing "url.full keeps allowed query values only"
        (is (= "https://example.com/x?mode=a&secret=REDACTED" (attr attempt "url.full")))))))

(deftest paging-spans
  (let [telemetry (sdk)
        page (fn [body] {:status 200 :headers {"content-type" "application/json"} :body body})
        transport (tt/test-transport
                   [(page "{\"value\":[{\"id\":\"https://myvault.vault.azure.net/secrets/a\"}],\"nextLink\":\"https://myvault.vault.azure.net/secrets?skip=1\"}")
                    (page "{\"value\":[{\"id\":\"https://myvault.vault.azure.net/secrets/b\"}]}")])
        client (kv-client transport (otel/tracing {:open-telemetry (:otel telemetry)}))]
    (is (= 2 (count (az/items client {:op :get-secrets}))))
    (let [all (spans telemetry)
          ops (by-kind all SpanKind/INTERNAL)]
      (testing "each page request is an operation span named after the paging operation"
        (is (= ["key-vault-client.get-secrets" "key-vault-client.get-secrets"] (mapv #(.getName ^SpanData %) ops)))
        (is (= 2 (count (by-kind all SpanKind/CLIENT))))))))

(deftest nested-operations
  (let [telemetry (sdk)
        policy (otel/operation-policy {:open-telemetry (:otel telemetry)})
        inner (policy (fn [_] (future/completed {:status 200 :headers {}})))
        outer (policy (fn [request] (inner (assoc-in request [:cloazure/ctx :operation :op] :inner))))]
    @(outer {:method :get :url "https://example.com" :headers {}
             :cloazure/ctx {:operation {:client :c :op :outer}}})
    (testing "an operation inside another operation span gets no span of its own"
      (is (= ["c.outer"] (mapv #(.getName ^SpanData %) (spans telemetry)))))))

(deftest without-tracing
  (testing "no tracing option: no traceparent"
    (let [transport (tt/test-transport [{:status 200 :headers {}}])
          client (az/client {:endpoint "https://example.com" :pipeline {:transport transport :retry false}})]
      (az/request client {:path "/x"})
      (is (not (contains? (:headers (first @transport)) "traceparent")))
      (is (not-any? #{:tracing :tracing-operation} (map :name (:pipeline client))))))
  (testing "the no-op global OpenTelemetry sends no traceparent"
    (let [transport (tt/test-transport [{:status 200 :headers {}}])
          client (az/client {:endpoint "https://example.com"
                             :pipeline {:transport transport :retry false :tracing (otel/tracing)}})]
      (az/request client {:path "/x"})
      (is (not (contains? (:headers (first @transport)) "traceparent")))))
  (testing "pipeline placement"
    (let [client (kv-client (tt/test-transport []) (otel/tracing))]
      (is (= [:user-agent :request-id :tracing-operation :retry :auth :tracing :logging]
             (mapv :name (:pipeline client))))))
  (testing "invalid options"
    (is (thrown? ExceptionInfo (otel/tracing {:namespace :kv})))
    (is (thrown? ExceptionInfo (az/client {:endpoint "https://example.com"
                                           :pipeline {:tracing {:attempt "x"}}})))))
