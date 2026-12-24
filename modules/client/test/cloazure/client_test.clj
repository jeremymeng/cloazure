(ns cloazure.client-test
  (:require [clojure.datafy :as data]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.body :as body]
            [cloazure.core.serde.json :as json]
            [cloazure.core.test-transport :as tt]
            [cloazure.descriptor.codec :as codec]
            [cloazure.descriptor.load :as load]
            [cloazure.facade-fixture.keyvault.secrets.v7-6 :as kv]
            [cloazure.facade-fixture.keyvault.secrets.v7-6.items :as kv-items]
            [cloazure.malli :as cm]
            [malli.core :as m])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream File InputStream)
           (java.nio.charset StandardCharsets)
           (java.time Duration Instant LocalDate LocalTime)
           (java.util.concurrent CancellationException CompletableFuture ExecutionException TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private fixtures (io/file "spec" "descriptor" "fixtures"))
(def ^:private goldens (io/file "emitter" "test" "goldens" "descriptors"))

(def ^:private readers
  {'cloazure/bytes #(byte-array (map unchecked-byte %))
   'cloazure/instant #(Instant/parse %)
   'cloazure/date #(LocalDate/parse %)
   'cloazure/time #(LocalTime/parse %)
   'cloazure/duration #(Duration/parse %)})

(def ^:private kv-mini (delay (load/from-file (io/file fixtures "kv-secrets-mini.json"))))
(def ^:private kv-golden (delay (load/from-file (io/file goldens "keyvault.secrets" "7.6.json"))))
(def ^:private appconfig-golden (delay (load/from-file (io/file goldens "appconfig" "2024-09-01.json"))))
(def ^:private arm-golden (delay (load/from-file (io/file goldens "arm.resources" "2025-04-01.json"))))
(def ^:private key-descriptor (delay (load/from-file (io/file fixtures "paging-continuation.json"))))

(defn- fake-credential
  ([] (fake-credential (atom [])))
  ([seen]
   (reify credential/TokenCredential
     (get-token [_ request]
       (swap! seen conj request)
       (future/completed {:token "fake-token" :expires-on (.plusSeconds (Instant/now) 3600)})))))

(defn- stream
  "Wire bodies arrive as streams from a real transport."
  [body]
  (cond
    (string? body) (ByteArrayInputStream. (.getBytes ^String body StandardCharsets/UTF_8))
    (bytes? body) (ByteArrayInputStream. ^bytes body)
    :else body))

(defn- respond
  [response]
  (update response :body stream))

(defn- comparable
  [x]
  (cond
    (bytes? x) [::bytes (vec x)]
    (instance? InputStream x) [::bytes (vec (body/->bytes x))]
    (map? x) (into {} (map (fn [[k v]] [k (comparable v)])) x)
    (vector? x) (mapv comparable x)
    :else x))

(def ^:private pipeline-headers #{"authorization" "x-api-key" "user-agent" "x-ms-client-request-id"})

(defn- sent
  "The wire request as the codec examples state it: before auth, telemetry
   and request-id policies."
  [request]
  (-> (select-keys request [:method :url :query :headers :body])
      (update :headers #(apply dissoc % pipeline-headers))))

(defn- kv-client
  ([transport] (kv-client transport {}))
  ([transport options]
   (az/client (merge {:descriptor @kv-mini
                      :endpoint "https://myvault.vault.azure.net"
                      :credential (fake-credential)
                      :pipeline {:transport transport :retry false}}
                     options))))

(defn- failure
  [f]
  (try (f) nil (catch ExceptionInfo e (ex-data e))))

(defn- category
  [f]
  (:cognitect.anomalies/category (failure f)))

(deftest every-fixture-example
  (let [files (filter (fn [^File f] (str/ends-with? (.getName f) ".examples.edn")) (.listFiles ^File fixtures))]
    (is (= 8 (count files)))
    (doseq [^File file files
            :let [{:keys [examples] :as companion} (edn/read-string {:readers readers} (slurp file :encoding "UTF-8"))
                  descriptor (load/from-file (io/file fixtures (:descriptor companion)))
                  auth-types (set (map :type (:auth descriptor)))]
            {:keys [operation client-params request wire-request wire-response result result-meta] :as example} examples]
      (testing (str (.getName file) ": " (:name example))
        (let [transport (tt/test-transport [(respond wire-response)])
              client (az/client (cond-> {:descriptor descriptor
                                         :params client-params
                                         :pipeline {:transport transport}}
                                  (contains? auth-types :oauth2)
                                  (assoc :credential (fake-credential) :scopes ["https://example.test/.default"])

                                  (= #{:api-key} auth-types)
                                  (assoc :credential (credential/key-credential "fixture-test-key"))))
              decoded (az/invoke client {:op (keyword operation) :request request})
              [actual] @transport]
          (is (= (comparable wire-request) (comparable (sent actual))))
          (is (= (comparable result) (comparable decoded)))
          (when result-meta
            (is (= result-meta (select-keys (meta decoded) [:cloazure/headers :cloazure/response])))))))))

(deftest static-key-vault-facade-delegates-to-the-client
  (doseq [[wrapper invocation call]
          [[kv/get-secret {:op :get-secret :request {:secret-name "s1"} :opts {:keys :wire}}
            (fn [f c {:keys [request opts]}] (f c request opts))]
           [kv/set-secret {:op :set-secret :request {:secret-name "s1" :parameters {:value "hello"}}}
            (fn [f c {:keys [request]}] (f c request))]
           [kv-items/get-secrets {:op :get-secrets :request {}} (fn [f c _] (vec (f c)))]]]
    (let [{:keys [op]} invocation
          paged? (= op :get-secrets)
          run (fn [invoke]
                (let [payload (if paged?
                                "{\"value\":[{\"id\":\"https://myvault.vault.azure.net/secrets/s1\"}]}"
                                "{\"value\":\"hello\",\"contentType\":\"text/plain\"}")
                      transport (tt/test-transport [(respond {:status 200 :headers {"content-type" "application/json"}
                                                              :body payload})])
                      client (-> (kv-client transport {:descriptor @kv-golden})
                                 (az/with-defaults {:api-version "7.6"}))]
                  [(invoke client) (mapv (comp comparable sent) @transport)]))
          [result requests :as expected] (run #(if paged? (vec (az/items % invocation)) (az/invoke % invocation)))]
      (testing (name op)
        (is (= 1 (count requests)))
        (is (= (cond paged? [{:id "https://myvault.vault.azure.net/secrets/s1"}]
                     (= op :get-secret) {:value "hello" :contentType "text/plain"}
                     :else {:value "hello" :content-type "text/plain"})
               result))
        (is (= expected (run #(call wrapper % invocation)))))))
  (is (= {:cloazure.client/op :set-secret :cloazure.client/wrapper :invoke}
         (select-keys (meta #'kv/set-secret) [:cloazure.client/op :cloazure.client/wrapper])))
  (is (str/includes? (:doc (meta #'kv/set-secret)) "Required request keys: [:parameters :secret-name]")))

(deftest static-key-vault-facade-docstrings-show-shapes
  (testing "nested request keys, without read-only properties"
    (let [doc (:doc (meta #'kv/set-secret))]
      (is (str/includes? doc (str "  Request shapes (:kebab keys):\n"
                                  "    :parameters SecretSetParameters\n"
                                  "      :value string, required\n"
                                  "      :tags map of string\n"
                                  "      :content-type string\n"
                                  "      :secret-attributes SecretAttributes\n"
                                  "        :enabled boolean\n"
                                  "        :not-before date-time\n"
                                  "        :expires date-time\n\n")))
      (is (not (str/includes? doc ":recovery-level")))))
  (testing "the result's top-level keys"
    (is (str/includes? (:doc (meta #'kv/get-secret))
                       (str "  Result (:kebab keys): SecretBundle\n"
                            "    :value string\n"
                            "    :id string\n"
                            "    :content-type string\n"
                            "    :attributes SecretAttributes\n"))))
  (is (str/includes? (:doc (meta #'kv-items/get-secrets)) "Each item (:kebab keys): SecretItem"))
  (is (str/includes? (:doc (meta #'kv/get-secret)) "(cloazure.client/doc client :get-secret)")))

(deftest header-collections-without-a-body
  (let [descriptor (-> (load/from-file (io/file fixtures "storage-xml.json"))
                       (assoc-in [:operations :list-items :responses 0 :type] nil))
        headers {"x-ms-meta-owner" "test" "x-ms-meta-project" "example"}
        transport (tt/test-transport (repeat 2 {:status 200 :headers headers}))
        client (az/client {:descriptor descriptor :credential (fake-credential)
                           :pipeline {:transport transport}})
        response (az/invoke client {:op :list-items :opts {:return :response}})]
    (is (= {:status 200 :body nil :headers headers} response))
    (is (= {:metadata {"owner" "test" "project" "example"}}
           (:cloazure/headers (meta response))))
    (is (nil? (az/invoke client {:op :list-items})))))

(deftest golden-key-vault-round-trip
  (let [created (Instant/ofEpochSecond 1767225600)
        expires (Instant/ofEpochSecond 1798761600)
        transport (tt/test-transport
                   [(fn [request]
                      {:status 200 :headers {"content-type" "application/json; charset=utf-8"}
                       :body (stream (json/encode-string
                                      (-> (json/decode (:body request))
                                          (assoc "id" "https://myvault.vault.azure.net/secrets/s1/v1")
                                          (assoc-in ["attributes" "created"] 1767225600))))})
                    {:status 200 :headers {"content-type" "application/json"}
                     :body (stream (str "{\"attributes\":{\"created\":1767225600,\"enabled\":true,\"exp\":1798761600,"
                                        "\"recoveryLevel\":\"Recoverable+Purgeable\"},\"contentType\":\"text/plain\","
                                        "\"id\":\"https://myvault.vault.azure.net/secrets/s1/v1\","
                                        "\"tags\":{\"Owner Name\":\"cloazure\"},\"value\":\"hello\"}"))}])
        client (az/client {:descriptor @kv-golden
                           :endpoint {:vault-base-url "https://myvault.vault.azure.net/"}
                           :credential (fake-credential)
                           :pipeline {:transport transport}})
        set-result (az/invoke client {:op :set-secret
                                      :request {:secret-name "s1"
                                                :parameters {:value "hello"
                                                             :content-type "text/plain"
                                                             :tags {"Owner Name" "cloazure"}
                                                             :secret-attributes {:enabled true :expires expires}}}})
        got (az/invoke client {:op :get-secret :request {:secret-name "s1"}})
        [put get] @transport]
    (testing "request encoding"
      (is (= :put (:method put)))
      (is (= "https://myvault.vault.azure.net/secrets/s1" (:url put)) "trailing endpoint slash is joined once")
      (is (= {"api-version" "7.6"} (:query put)))
      (is (= "application/json" (get-in put [:headers "content-type"])))
      (is (= "application/json" (get-in put [:headers "accept"])))
      (is (= {"attributes" {"enabled" true "exp" 1798761600} "contentType" "text/plain"
              "tags" {"Owner Name" "cloazure"} "value" "hello"}
             (json/decode (:body put))))
      (is (= "https://myvault.vault.azure.net/secrets/s1/" (:url get)) "optional path parameter expands empty"))
    (testing "decoded results"
      (is (= {:enabled true :expires expires :created created} (:attributes set-result)))
      (is (= {"Owner Name" "cloazure"} (:tags set-result)))
      (is (= {:value "hello" :content-type "text/plain" :tags {"Owner Name" "cloazure"}
              :id "https://myvault.vault.azure.net/secrets/s1/v1"
              :attributes {:enabled true :created created :expires expires
                           :recovery-level "Recoverable+Purgeable"}}
             got))
      (is (= 200 (get-in (meta got) [:cloazure/response :status])))
      (is (= {} (:cloazure/headers (meta got)))))))

(deftest status-matching-and-errors
  (let [error-body "{\"error\":{\"code\":\"SecretNotFound\",\"message\":\"A secret with (name/id) foo was not found in this key vault.\"}}"
        not-found {:status 404 :headers {"content-type" "application/json" "x-ms-request-id" "req-1"}
                   :body error-body}
        call (fn [response opts]
               (az/invoke (kv-client (tt/test-transport [(respond response)]))
                          {:op :get-secret :request {:secret-name "foo"} :opts opts}))]
    (testing "an undeclared status throws the core service error"
      (let [e (failure #(call not-found {}))]
        (is (= anomaly/not-found (:cognitect.anomalies/category e)))
        (is (= 404 (:status e)))
        (is (= "SecretNotFound" (:error-code e)))
        (is (= "req-1" (:request-id e)))
        (is (= {:code "SecretNotFound" :message "A secret with (name/id) foo was not found in this key vault."}
               (:error e)))))
    (testing "an undeclared success status is a fault, not a result"
      (is (= anomaly/fault (category #(call {:status 204 :headers {} :body nil} {}))))
      (is (= anomaly/fault (category #(call {:status 201 :headers {"content-type" "application/json"}
                                             :body "{\"value\":\"x\"}"} {})))))
    (testing ":throw? false returns the error response with a typed body"
      (let [transport (tt/test-transport [(respond not-found)])
            golden (az/client {:descriptor @kv-golden :endpoint "https://myvault.vault.azure.net"
                               :credential (fake-credential) :pipeline {:transport transport}})
            r (az/invoke golden {:op :get-secret :request {:secret-name "foo"} :opts {:throw? false}})]
        (is (= 404 (:status r)))
        (is (= {:error {:code "SecretNotFound"
                        :message "A secret with (name/id) foo was not found in this key vault."}}
               (:body r)))
        (is (= "SecretNotFound" (get-in r [:cloazure/error :error-code])))
        (is (= anomaly/not-found (get-in r [:cloazure/error :cognitect.anomalies/category])))
        (is (not (contains? (:cloazure/error r) :cloazure/response)))))
    (testing ":throw? false keeps non-JSON error bodies as text"
      (is (= "Service Unavailable"
             (:body (call {:status 503 :headers {"content-type" "text/plain"} :body "Service Unavailable"}
                          {:throw? false})))))
    (testing ":throw? false implies :return :response for success"
      (let [r (call {:status 200 :headers {"content-type" "application/json"} :body "{\"value\":\"v\"}"}
                    {:throw? false})]
        (is (= {:status 200 :headers {"content-type" "application/json"} :body {:value "v"}} r))))
    (testing ":return :response and :raw"
      (let [ok {:status 200 :headers {"content-type" "application/json" "etag" "\"e\""} :body "{\"value\":\"v\"}"}
            r (call ok {:return :response})
            raw (call ok {:return :raw})]
        (is (= {:status 200 :headers (:headers ok) :body {:value "v"}} r))
        (is (= {:e-tag "\"e\""} (:cloazure/headers (meta (:body r)))))
        (is (instance? InputStream (:body raw)))
        (is (= "{\"value\":\"v\"}" (slurp (:body raw))))
        (is (= "https://myvault.vault.azure.net/secrets/foo/" (get-in raw [:request :url])))))
    (testing ":return :raw with :throw? false returns an error response undecoded"
      (let [raw (call not-found {:return :raw :throw? false})]
        (is (= 404 (:status raw)))
        (is (= error-body (slurp (:body raw))))))))

(deftest url-building-and-reserved-characters
  (testing "path values are percent-encoded"
    (let [transport (tt/test-transport [{:status 200 :headers {} :body nil}])]
      (az/invoke (kv-client transport) {:op :get-secret :request {:secret-name "a/b c" :secret-version "v1"}
                                        :opts {:return :raw}})
      (is (= "https://myvault.vault.azure.net/secrets/a%2Fb%20c/v1" (:url (first @transport))))))
  (testing "allow-reserved keeps slashes in ARM resource ids"
    (let [transport (tt/test-transport [{:status 200 :headers {"content-type" "application/json"} :body "{}"}])
          client (az/client {:descriptor @arm-golden
                             :params {:subscription-id "sub"}
                             :credential (fake-credential)
                             :pipeline {:transport transport}})
          id "subscriptions/sub/resourceGroups/rg one/providers/Microsoft.Web/sites/app"]
      (az/invoke client {:op :resources-get-by-id :request {:resource-id id :api-version "2022-03-01"}})
      (is (= "https://management.azure.com/subscriptions/sub/resourceGroups/rg%20one/providers/Microsoft.Web/sites/app"
             (:url (first @transport))))
      (is (= {"api-version" "2022-03-01"} (:query (first @transport)))))))

(deftest client-parameter-precedence
  (let [ok {:status 200 :headers {"content-type" "application/json"} :body "{}"}
        run (fn [options request]
              (let [transport (tt/test-transport [ok])]
                (az/invoke (kv-client transport options) {:op :get-secret :request request})
                (first @transport)))]
    (is (= {"api-version" "7.5"} (:query (run {} {:secret-name "a"}))) "descriptor default")
    (is (= {"api-version" "7.4"} (:query (run {:params {:api-version "7.4"}} {:secret-name "a"}))) "client binding")
    (is (= {"api-version" "7.3"} (:query (run {:params {:api-version "7.4"}} {:secret-name "a" :api-version "7.3"})))
        "request override")
    (is (= "https://other.vault.azure.net/secrets/a/"
           (:url (run {} {:secret-name "a" :vault-base-url "https://other.vault.azure.net"}))))
    (is (= "https://myvault.vault.azure.net/secrets/a/"
           (:url (run {:endpoint {:vault-base-url "https://myvault.vault.azure.net"}} {:secret-name "a"}))))))

(deftest with-defaults-binds-client-parameters-without-changing-the-original
  (let [transport (tt/test-transport (repeat 4 {:status 204 :headers {} :body nil}))
        original (az/client {:descriptor @arm-golden
                             :endpoint "https://management.example.test"
                             :params {:api-version "2025-01-01"}
                             :credential (fake-credential)
                             :opts {:return :response}
                             :pipeline {:transport transport}})
        bound (az/with-defaults original {:subscription-id "bound"})
        groups (az/sub-client bound :resource-groups)
        rebound (az/with-defaults groups {:subscription-id "other"})
        check-group (fn [client params]
                      (az/invoke client {:op :resource-groups-check-existence
                                         :request (assoc params :resource-group-name "pilot")}))]
    (is (= anomaly/incorrect (category #(check-group original {}))) "The original still needs a subscription")
    (is (= 204 (:status (check-group groups {}))) "Client options are retained")
    (check-group groups {:subscription-id "explicit"})
    (check-group rebound {})
    (check-group groups {})
    (is (= ["bound" "explicit" "other" "bound"]
           (mapv #(second (re-find #"/subscriptions/([^/]+)/" (:url %))) @transport)))
    (is (every? #(str/starts-with? (:url %) "https://management.example.test/") @transport))
    (is (= (repeat 4 {"api-version" "2025-01-01"}) (map :query @transport)))
    (is (= (az/ops groups) (az/ops rebound)))
    (is (= anomaly/incorrect (category #(az/with-defaults groups {:resource-group-name "pilot"}))))
    (is (= anomaly/incorrect (category #(az/with-defaults groups [:subscription-id "bound"]))))
    (is (= anomaly/incorrect (category #(az/with-defaults (az/client {}) {:subscription-id "bound"}))))))

(deftest arm-existence-responses
  (let [check {:op :resource-groups-check-existence
               :request {:resource-group-name "pilot"}}
        make-client (fn [statuses opts]
                      (az/client {:descriptor @arm-golden
                                  :params {:subscription-id "sub"}
                                  :credential (fake-credential)
                                  :opts opts
                                  :pipeline {:retry false
                                             :transport (tt/test-transport
                                                         (mapv #(hash-map :status % :headers {} :body nil)
                                                               statuses))}}))]
    (testing "a declared 404 is a normal bodyless response, not an error"
      (let [groups (az/sub-client (make-client [204 404 404] {}) :resource-groups)]
        (is (nil? (az/invoke groups check)))
        (is (nil? (az/invoke groups check)))
        (is (= {:status 404 :headers {} :body nil}
               (az/invoke groups (assoc check :opts {:throw? false}))))))
    (testing "the helper returns booleans and cannot suppress undeclared errors"
      (let [groups (az/sub-client (make-client [204 404 403 500] {:return :raw :throw? false})
                                  :resource-groups)]
        (is (true? (az/exists? groups check)))
        (is (false? (az/exists? groups check)))
        (doseq [status [403 500]]
          (is (= status (:status (failure #(az/exists? groups check))))))))
    (testing "undeclared statuses still use the ordinary error paths"
      (let [groups (make-client [403 500 403] {})]
        (doseq [status [403 500]]
          (is (= status (:status (failure #(az/invoke groups check))))))
        (let [response (az/invoke groups (assoc check :opts {:throw? false}))]
          (is (= 403 (:status response)))
          (is (= anomaly/forbidden (get-in response [:cloazure/error :cognitect.anomalies/category]))))))
    (testing "the helper requires an existence operation and fixed result semantics"
      (let [groups (make-client [] {})]
        (is (= anomaly/incorrect (category #(az/exists? groups (assoc check :op :resource-groups-get)))))
        (doseq [opts [{:throw? false} {:return :raw}]]
          (is (= anomaly/incorrect (category #(az/exists? groups (assoc check :opts opts))))))))))

(deftest with-defaults-rebinds-the-endpoint-and-clears-an-optional-binding
  (let [transport (tt/test-transport (repeat 2 {:status 200 :headers {} :body nil}))
        original (kv-client transport {:params {:api-version "7.4"}})
        rebound (az/with-defaults original {:vault-base-url "https://other.vault.azure.net"
                                            :api-version nil})]
    (az/request rebound {:method :get :path "/raw"})
    (az/invoke rebound {:op :get-secret :request {:secret-name "pilot"} :opts {:return :raw}})
    (is (= ["https://other.vault.azure.net/raw" "https://other.vault.azure.net/secrets/pilot/"]
           (mapv :url @transport)))
    (is (= {"api-version" "7.5"} (:query (second @transport))))
    (is (= anomaly/incorrect (category #(az/with-defaults rebound {:vault-base-url nil}))))))

(deftest construction
  (let [transport (tt/test-transport [])]
    (testing "invalid options are incorrect"
      (doseq [options [{:descriptor {:operations {}}}
                       {:descriptor @kv-mini :credential (fake-credential)}
                       {:descriptor @kv-mini :endpoint {:vault-url "x"} :credential (fake-credential)}
                       {:descriptor @kv-mini :endpoint "x" :params {:nope 1} :credential (fake-credential)}
                       {:descriptor @kv-mini :endpoint "x" :credential (fake-credential) :typo 1}
                       {:descriptor @kv-mini :endpoint "x" :credential (fake-credential) :pipeline {:retries 1}}
                       {:descriptor @kv-mini :endpoint "x" :credential (fake-credential) :opts {:return :all}}
                       {:descriptor @kv-mini :endpoint "x" :credential (fake-credential) :client :nope}
                       {:descriptor @kv-mini :endpoint "x" :credential "secret"}]]
        (is (= anomaly/incorrect (category #(az/client options))) (pr-str (dissoc options :descriptor)))))
    (testing "oauth2 services need an explicit credential"
      (let [e (failure #(az/client {:descriptor @kv-mini :endpoint "x"}))]
        (is (= anomaly/incorrect (:cognitect.anomalies/category e)))
        (is (re-find #":credential" (:cognitect.anomalies/message e)))))
    (testing "api-key services need an explicit key credential"
      (is (= anomaly/incorrect (category #(az/client {:descriptor @key-descriptor})))))
    (testing "defaults: endpoint parameter default, retry, logging, no redirect"
      (let [c (az/client {:descriptor @arm-golden :credential (fake-credential) :pipeline {:transport transport}})]
        (is (= [:user-agent :request-id :retry :auth :logging] (mapv :name (:pipeline c))))
        (is (str/starts-with? (pr-str c) "#<cloazure.client.Client arm.resources 2025-04-01 :resources-client"))))
    (testing "pipeline options"
      (let [policy {:name :mine :position :per-retry :policy identity}
            c (az/client {:descriptor @arm-golden :credential (fake-credential)
                          :pipeline {:transport transport :retry false :logging false :redirect true
                                     :policies [policy]}})]
        (is (= [:user-agent :request-id :redirect :mine :auth] (mapv :name (:pipeline c))))))))

(deftest metadata-implementations-through-the-client
  (let [request (promise)
        recorded-transport (with-meta (fn [_] (throw (AssertionError. "not plain send")))
                             {'cloazure.core.protocols/send!
                              (fn [_ wire]
                                (deliver request wire)
                                (future/completed {:status 200 :headers {}}))})
        token (with-meta {}
                {'cloazure.core.credential/get-token
                 (fn [_ _]
                   (future/completed {:token "metadata-token"
                                      :expires-on (.plusSeconds (Instant/now) 3600)}))})
        c (kv-client recorded-transport {:credential token})]
    (az/request c {:method :get :path "/check"})
    (is (= "Bearer metadata-token" (get-in @request [:headers "authorization"])))))

(deftest inspect-and-navigate-a-client
  (let [c (kv-client (tt/test-transport []) {:opts {:headers {"x-private" "do-not-show"}}})
        {:keys [operations sub-clients] :as view} (data/datafy c)]
    (is (nil? (:send c)))
    (is (not (associative? c)))
    (is (= (az/ops c) operations))
    (is (= (az/doc c :get-deleted-secret) (data/nav operations 0 (first operations))))
    (is (= [:get-deleted-secret] (az/ops (data/nav sub-clients 0 (first sub-clients)))))
    (is (not-any? #(contains? view %) [:pipeline :opts :client-params]))
    (is (= (pr-str c) (str/trim-newline (with-out-str (pprint/pprint c)))))))

(deftest descriptor-api-key-auth-and-rotation
  (let [key (credential/key-credential "first-test-key")
        transport (tt/test-transport (repeat 2 {:status 200 :headers {} :body nil}))
        client (az/client {:descriptor @key-descriptor :credential key
                           :pipeline {:transport transport}})
        call #(az/invoke client {:op :list-items :opts {:return :raw}})]
    (call)
    (credential/update-key! key "second-test-key")
    (call)
    (is (= ["first-test-key" "second-test-key"]
           (mapv #(get-in % [:headers "x-api-key"]) @transport)))
    (is (not-any? #(contains? (:headers %) "authorization") @transport))))

(deftest descriptor-auth-selection
  (let [both (load/from-file (io/file "services" "contentsafety" "test-descriptor.json"))
        ok (fn [] (tt/test-transport [{:status 200 :headers {"content-type" "application/json"}
                                       :body "{\"categoriesAnalysis\":[]}"}]))
        send (fn [options]
               (let [transport (ok)]
                 (az/invoke (az/client (merge {:descriptor both :endpoint "https://cs.example.test"
                                               :pipeline {:transport transport}}
                                              options))
                            {:op :analyze-text :request {:body {:text "x"}}})
                 (first @transport)))]
    (testing "with oauth2 and api-key declared, the credential type selects the scheme"
      (let [keyed (send {:credential (credential/key-credential "k1")})
            seen (atom [])
            bearer (send {:credential (fake-credential seen)})]
        (is (= "k1" (get-in keyed [:headers "ocp-apim-subscription-key"])))
        (is (not (contains? (:headers keyed) "authorization")))
        (is (= "Bearer fake-token" (get-in bearer [:headers "authorization"])))
        (is (not (contains? (:headers bearer) "ocp-apim-subscription-key")))
        (is (= [{:scopes ["https://cognitiveservices.azure.com/.default"]}] @seen))))
    (testing ":api-key-header overrides the descriptor's header name"
      (let [sent (send {:credential (credential/key-credential "k2") :api-key-header "X-Custom-Key"})]
        (is (= "k2" (get-in sent [:headers "x-custom-key"])))
        (is (not (contains? (:headers sent) "ocp-apim-subscription-key")))))
    (testing "invalid combinations are incorrect"
      (doseq [options [{:credential (fake-credential) :api-key-header "x"}
                       {:credential (credential/key-credential "k") :scopes ["s"]}
                       {:credential (credential/key-credential "k") :insecure-allow-credential-with-http? "yes"}]]
        (is (= anomaly/incorrect (category #(send options))) (pr-str (dissoc options :credential))))
      (is (= anomaly/incorrect (category #(az/client {:descriptor both}))))
      (is (= anomaly/incorrect (category #(az/client {:descriptor @kv-mini :endpoint "x"
                                                      :credential (credential/key-credential "k")})))
          "An oauth2-only service rejects an API key")
      (is (= anomaly/incorrect
             (category #(az/client {:descriptor (update @key-descriptor :auth conj
                                                        {:type :api-key :in :header :name "x-other"})
                                    :credential (credential/key-credential "k")})))
          "Several API-key headers need :api-key-header"))
    (testing "query and cookie API keys are unsupported"
      (doseq [location [:query :cookie]
              :let [descriptor (assoc @key-descriptor :auth [{:type :api-key :in location :name "key"}])]]
        (is (= anomaly/unsupported (category #(az/client {:descriptor descriptor}))))
        (is (= anomaly/unsupported
               (category #(az/client {:descriptor descriptor :credential (credential/key-credential "k")}))))))
    (testing "HTTP endpoints need the explicit opt-in"
      (is (= anomaly/incorrect
             (category #(send {:credential (credential/key-credential "k") :endpoint "http://localhost:5000"}))))
      (is (= "k" (get-in (send {:credential (credential/key-credential "k") :endpoint "http://localhost:5000"
                                :insecure-allow-credential-with-http? true})
                         [:headers "ocp-apim-subscription-key"]))))))

(deftest auth-policy
  (let [seen (atom [])
        transport (tt/test-transport (repeat 2 {:status 200 :headers {} :body nil}))
        client (kv-client transport {:credential (fake-credential seen)})]
    (az/invoke client {:op :get-secret :request {:secret-name "a"} :opts {:return :raw}})
    (is (= "Bearer fake-token" (get-in (first @transport) [:headers "authorization"])))
    (is (= [{:scopes ["https://vault.azure.net/.default"]}] @seen))
    (is (re-matches #"azsdk-clj-keyvault\.secrets/\S+ \(Clojure .*\)"
                    (get-in (first @transport) [:headers "user-agent"])))
    (is (string? (get-in (first @transport) [:headers "x-ms-client-request-id"]))))
  (let [seen (atom [])
        transport (tt/test-transport [{:status 200 :headers {} :body nil}])
        client (kv-client transport {:credential (fake-credential seen) :scopes ["https://other/.default"]
                                     :tenant-id "t1"})]
    (az/invoke client {:op :get-secret :request {:secret-name "a"} :opts {:return :raw}})
    (is (= [{:scopes ["https://other/.default"] :tenant-id "t1"}] @seen))))

(deftest ops-and-doc
  (let [client (kv-client (tt/test-transport []))
        sub (kv-client (tt/test-transport []) {:client :deleted-secrets})]
    (is (= [:get-deleted-secret :get-secret :set-secret] (az/ops client)))
    (is (= [:get-deleted-secret] (az/ops sub)))
    (let [d (az/doc client :set-secret)]
      (is (= {:method :put :path "/secrets/{secret-name}"} (:http d)))
      (is (= :basic (:kind d)))
      (is (= #{:secret-name :api-version :parameters :vault-base-url} (set (map :name (:params d)))))
      (is (= {:name :parameters :in :body :required true :client-param false}
             (dissoc (some #(when (= :parameters (:name %)) %) (:params d)) :type)))
      (is (true? (:client-param (some #(when (= :api-version (:name %)) %) (:params d)))))
      (is (= [200 201] (:status (first (:responses d))))))
    (is (= (az/doc client "get-secret") (az/doc client :get-secret)))
    (testing "with cloazure.malli, doc carries the request and result forms"
      (let [{:keys [request result]} (:malli (az/doc client :get-secret))]
        (is (= [:secret-name :string] (some #(when (= :secret-name (first %)) %) (rest request))))
        (is (= [:ref :keyvault.secrets/SecretBundle] (last result))))
      (is (= :contentType (-> (az/doc (kv-client (tt/test-transport []) {:opts {:keys :wire}}) :get-secret)
                              (get-in [:malli :result 1 :registry :keyvault.secrets/SecretBundle])
                              (->> (some #(when (and (vector? %) (= :contentType (first %))) (first %))))))
          "in the client's default key style"))
    (testing "without cloazure.malli, doc has no :malli"
      (with-redefs [requiring-resolve (fn [_] (throw (java.io.FileNotFoundException. "absent")))]
        (is (not (contains? (az/doc client :get-secret {:schema? true}) :malli)))))
    (testing "schemas are included by default but can be skipped without resolving Malli"
      (let [d (az/doc client :get-secret)]
        (is (= d (az/doc client :get-secret {:schema? true})))
        (with-redefs [requiring-resolve (fn [sym] (throw (ex-info "Unexpected resolution" {:sym sym})))]
          (is (= (dissoc d :malli) (az/doc client :get-secret {:schema? false}))))))
    (doseq [opts [{:schema? :yes} {:schemas? false}]]
      (is (= anomaly/incorrect (category #(az/doc client :get-secret opts)))))
    (is (= anomaly/incorrect (category #(az/doc client :nope))))
    (is (= anomaly/incorrect (category #(az/doc sub :get-secret))) "sub-clients narrow operations")))

(deftest request-examples
  (let [transport (tt/test-transport [])]
    (doseq [[descriptor config sub op path-key]
            [[@kv-golden {:endpoint "https://myvault.vault.azure.net"} nil :set-secret (constantly :secret-name)]
             [@appconfig-golden {:endpoint "https://example.azconfig.io"} nil :put-key-value (constantly :key)]
             [@arm-golden {:params {:subscription-id "bound"}} :resources :resources-create-or-update
              {:kebab :resource-group-name :wire :resourceGroupName}]]
            key-style [:kebab :wire]]
      (testing (str op " in " key-style " style")
        (let [opts {:keys key-style}
              root (az/client (merge {:descriptor descriptor
                                      :credential (fake-credential)
                                      :pipeline {:transport transport}
                                      :opts opts}
                                     config))
              client (if sub (az/sub-client root sub) root)
              sample (az/example client op)
              other (az/example client op {:seed 19 :size 4})]
          (is (= sample (az/example client (name op) {:seed 42 :size 6})))
          (is (not= sample other))
          (is (some map? (map (if (= op :put-key-value) :entity :parameters) [sample other])))
          (doseq [request [sample other]]
            (is (string? (get request (path-key key-style))))
            (is (m/validate (:request (cm/operation-schemas descriptor op opts)) request))
            (let [encoded (codec/encode-request descriptor op (:client-params client) request opts)]
              (is (= :put (:method encoded)))
              (when-let [endpoint (:endpoint config)]
                (is (= endpoint (:endpoint encoded))))
              (when sub
                (is (str/starts-with? (:path encoded) "/subscriptions/bound/"))
                (is (not (contains? request (if (= :wire key-style) :subscriptionId :subscription-id))))))))))
    (is (empty? @transport) "example generation never sends a request")))

(deftest request-example-errors
  (let [client (kv-client (tt/test-transport []))
        sub (az/sub-client client :deleted-secrets)
        resolve! requiring-resolve
        missing (fn [sym f]
                  (with-redefs [requiring-resolve (fn [requested]
                                                    (if (= sym requested)
                                                      (throw (java.io.FileNotFoundException. "absent"))
                                                      (resolve! requested)))]
                    (failure f)))]
    (doseq [[sym dependency] [['cloazure.malli/request-example "cloazure-malli"]
                              ['clojure.test.check.generators/generate "org.clojure/test.check"]]]
      (let [data (missing sym #(az/example client :set-secret))]
        (is (= anomaly/incorrect (:cognitect.anomalies/category data)))
        (is (str/includes? (:cognitect.anomalies/message data) dependency))))
    (doseq [[c op] [[client :no-such-op] [sub :set-secret]]]
      (is (= (az/ops c) (:cloazure.client/ops (failure #(az/example c op))))))
    (is (= anomaly/incorrect (category #(az/example client :set-secret {:size -1}))))))

(deftest did-you-mean-hints
  (let [client (kv-client (tt/test-transport []))
        data (failure #(az/invoke client {:op :get-secrte :request {:secret-name "s"}}))]
    (is (= anomaly/incorrect (:cognitect.anomalies/category data)))
    (is (= [:get-secret] (:cloazure/suggestions data)))
    (is (str/ends-with? (:cognitect.anomalies/message data) "; did you mean :get-secret?"))
    (is (= [:deleted-secrets] (:cloazure/suggestions (failure #(az/sub-client client :deleted-secret)))))
    (is (= [:endpoint] (:cloazure/suggestions (failure #(kv-client (tt/test-transport []) {:endpiont "x"})))))
    (is (not (contains? (failure #(az/invoke client {:op :zzz})) :cloazure/suggestions)))))

(deftest invoke-validates-the-selected-patch-media-type
  (let [transport (tt/test-transport [{:status 200 :headers {"content-type" "application/json"}
                                       :body "{\"status\":\"ready\"}"}])
        client (az/client {:descriptor @appconfig-golden
                           :endpoint "https://example.azconfig.io"
                           :credential (fake-credential)
                           :pipeline {:transport transport}
                           :opts {:validate :request}})
        request {:name "snapshot" :content-type "application/merge-patch+json" :entity {:status nil}}]
    (is (= :request (:cloazure.malli/direction
                     (failure #(az/invoke client {:op :update-snapshot
                                                  :request (assoc request :content-type "application/json")})))))
    (is (= "ready" (:status (az/invoke client {:op :update-snapshot :request request}))))
    (is (= ["{\"status\":null}"] (mapv :body @transport)))
    (is (m/validate (cm/request-schema @appconfig-golden :update-snapshot)
                    (az/example client :update-snapshot)))))

(deftest per-call-options
  (let [transport (tt/test-transport (repeat 3 {:status 200 :headers {"content-type" "application/json"} :body "{\"value\":\"v\",\"contentType\":\"c\"}"}))
        client (kv-client transport {:opts {:headers {"x-custom" "client"} :timeout-ms 60000}})]
    (testing "extra headers merge and ctx options are copied"
      (az/invoke client {:op :get-secret :request {:secret-name "a"}
                         :opts {:headers {:If-Match "\"e\""} :try-timeout-ms 5000}})
      (let [r (first @transport)]
        (is (= "\"e\"" (get-in r [:headers "if-match"])))
        (is (= "client" (get-in r [:headers "x-custom"])))
        (is (= 5000 (get-in r [:cloazure/ctx :try-timeout-ms])))
        (is (= 60000 (get-in r [:cloazure/ctx :timeout-ms])))))
    (testing ":keys :wire"
      (is (= {:value "v" :contentType "c"}
             (az/invoke client {:op :get-secret :request {:secret-name "a"} :opts {:keys :wire}}))))
    (testing ":validate checks requests and results with cloazure.malli"
      (is (= {:value "v" :content-type "c"}
             (az/invoke client {:op :get-secret :request {:secret-name "a"} :opts {:validate :both}})))
      (let [data (failure #(az/invoke client {:op :get-secret :request {:secret-name 1} :opts {:validate :request}}))]
        (is (= anomaly/incorrect (:cognitect.anomalies/category data)))
        (is (= [[:secret-name]] (map :in (:cloazure.malli/errors data)))))
      (let [bad (kv-client (tt/test-transport [{:status 200 :headers {"content-type" "application/json"}
                                                :body "{\"contentType\":\"c\"}"}]))
            data (failure #(az/invoke bad {:op :get-secret :request {:secret-name "a"} :opts {:validate :response}}))]
        (is (= anomaly/fault (:cognitect.anomalies/category data)))
        (is (= :response (:cloazure.malli/direction data)))))
    (testing ":validate needs cloazure.malli"
      (with-redefs [requiring-resolve (fn [_] (throw (java.io.FileNotFoundException. "absent")))]
        (is (= anomaly/unsupported
               (category #(az/invoke client {:op :get-secret :request {:secret-name "a"} :opts {:validate :request}}))))))
    (testing "invalid invocations"
      (doseq [invocation [{:request {:secret-name "a"}}
                          {:op :nope}
                          {:op :get-secret :request {:secret-name "a" :typo 1}}
                          {:op :get-secret :request {}}
                          {:op :get-secret :request {:secret-name "a"} :opts {:throw? "no"}}
                          {:op :get-secret :reqest {}}]]
        (is (= anomaly/incorrect (category #(az/invoke client invocation))) (pr-str invocation))))))

(deftest async-invocation
  (is (= anomaly/incorrect (category #(az/await nil))))
  (testing "invoke-async returns a CompletableFuture and never throws"
    (let [client (kv-client (tt/test-transport [{:status 200 :headers {"content-type" "application/json"} :body "{\"value\":\"v\"}"}]))
          f (az/invoke-async client {:op :get-secret :request {:secret-name "a"}})]
      (is (instance? CompletableFuture f))
      (is (= {:value "v"} (.get ^CompletableFuture f 5 TimeUnit/SECONDS)))
      (is (= {:value "v"} (az/await f)))
      (let [bad (az/invoke-async client {:op :nope})]
        (is (.isCompletedExceptionally ^CompletableFuture bad))
        (is (= anomaly/incorrect (category #(az/await bad)))))))
  (testing "service errors fail the future with the same ex-info"
    (let [client (kv-client (tt/test-transport [{:status 403 :headers {} :body nil}]))
          f (az/invoke-async client {:op :get-secret :request {:secret-name "a"}})]
      (is (= anomaly/forbidden
             (try (.get ^CompletableFuture f 5 TimeUnit/SECONDS) nil
                  (catch ExecutionException e (:cognitect.anomalies/category (ex-data (.getCause e)))))))
      (is (= anomaly/forbidden (category #(az/await f))))))
  (testing "cancelling the returned future cancels the call's token and transport"
    (let [pending (CompletableFuture.)
          client (kv-client (tt/test-transport [pending]))
          ^CompletableFuture f (az/invoke-async client {:op :get-secret :request {:secret-name "a"}})]
      (is (not (.isDone f)))
      (is (true? (.cancel f true)))
      (is (.isCancelled pending) "the scripted transport future is cancelled by the token")
      (is (thrown? CancellationException (.get f)))))
  (testing "a caller :cancel token interrupts the call"
    (let [pending (CompletableFuture.)
          token (cancel/token)
          client (kv-client (tt/test-transport [pending]))
          f (az/invoke-async client {:op :get-secret :request {:secret-name "a"} :opts {:cancel token}})]
      (cancel/cancel! token)
      (is (= anomaly/interrupted (category #(az/await f))))
      (is (.isCancelled pending))))
  (testing ":timeout-ms fails the call as unavailable"
    (let [client (kv-client (tt/test-transport [(CompletableFuture.)]))]
      (is (= anomaly/unavailable
             (category #(az/invoke client {:op :get-secret :request {:secret-name "a"} :opts {:timeout-ms 50}})))))))

;; Base layer: no descriptor ------------------------------------------------------

(defn- base-client
  ([transport] (base-client transport {}))
  ([transport options]
   (az/client (merge {:endpoint "https://management.azure.com/"
                      :api-version "2022-12-01"
                      :pipeline {:transport transport :retry false}}
                     options))))

(deftest raw-requests
  (testing "path, query, api-version and JSON decoding with string keys"
    (let [transport (tt/test-transport [(respond {:status 200 :headers {"content-type" "application/json; charset=utf-8"}
                                                  :body "{\"value\":[{\"subscriptionId\":\"s1\"}]}"})])
          result (az/request (base-client transport) {:path "/subscriptions" :query {:top 5 "$filter" ["a" "b"]}})
          [sent-request] @transport]
      (is (= {"value" [{"subscriptionId" "s1"}]} result))
      (is (= {:status 200 :headers {"content-type" "application/json; charset=utf-8"}}
             (:cloazure/response (meta result))))
      (is (= :get (:method sent-request)))
      (is (= "https://management.azure.com/subscriptions" (:url sent-request)))
      (is (= {"top" "5" "$filter" ["a" "b"] "api-version" "2022-12-01"} (:query sent-request)))
      (is (string? (get-in sent-request [:headers "x-ms-client-request-id"])))
      (is (str/starts-with? (get-in sent-request [:headers "user-agent"]) "azsdk-clj-client/"))))
  (testing "a request's api-version wins; :url bypasses the endpoint"
    (let [transport (tt/test-transport [{:status 204 :headers {} :body nil}])]
      (is (nil? (az/request (base-client transport) {:method :DELETE :url "https://other.example/x"
                                                     :query {"api-version" "1"}})))
      (is (= [:delete "https://other.example/x" {"api-version" "1"}]
             ((juxt :method :url :query) (first @transport))))))
  (testing "map bodies are sent as JSON; other bodies as-is"
    (let [transport (tt/test-transport (repeat 2 {:status 200 :headers {"content-type" "text/plain"} :body "ok"}))
          client (base-client transport)]
      (is (= "ok" (az/request client {:method :put :path "x" :body {:location "westus" "tags" {"a b" "c"}}})))
      (az/request client {:method :post :path "y" :headers {"Content-Type" "application/octet-stream"}
                          :body (byte-array [1 2])})
      (let [[put post] @transport]
        (is (= "https://management.azure.com/x" (:url put)))
        (is (= "{\"location\":\"westus\",\"tags\":{\"a b\":\"c\"}}" (:body put)))
        (is (= "application/json" (get-in put [:headers "content-type"])))
        (is (= [1 2] (vec (:body post))))
        (is (= "application/octet-stream" (get-in post [:headers "content-type"]))))))
  (testing "binary responses are bytes; :response and :raw"
    (let [ok {:status 200 :headers {"content-type" "application/octet-stream"} :body (byte-array [7])}
          client (base-client (tt/test-transport [(respond ok) (respond ok) (respond ok)]))]
      (is (= [7] (vec (az/request client {:path "b"}))))
      (is (= 200 (:status (az/request client {:path "b" :opts {:return :response}}))))
      (is (instance? InputStream (:body (az/request client {:path "b" :opts {:return :raw}}))))))
  (testing "status 400 or more is a service error; 3xx is not"
    (let [error {:status 404 :headers {"content-type" "application/json" "x-ms-error-code" "SubscriptionNotFound"}
                 :body "{\"error\":{\"code\":\"SubscriptionNotFound\",\"message\":\"nope\"}}"}
          client (base-client (tt/test-transport [(respond error) (respond error)
                                                  {:status 304 :headers {} :body nil}]))
          e (failure #(az/request client {:path "/subscriptions/x"}))
          r (az/request client {:path "/subscriptions/x" :opts {:throw? false}})]
      (is (= anomaly/not-found (:cognitect.anomalies/category e)))
      (is (= "SubscriptionNotFound" (:error-code e)))
      (is (= 404 (:status r)))
      (is (= {"error" {"code" "SubscriptionNotFound" "message" "nope"}} (:body r)))
      (is (= "SubscriptionNotFound" (get-in r [:cloazure/error :error-code])))
      (is (nil? (az/request client {:path "/cached"})))))
  (testing "auth needs explicit scopes without a descriptor"
    (let [seen (atom [])
          transport (tt/test-transport [{:status 200 :headers {} :body nil}])]
      (is (= anomaly/incorrect (category #(base-client transport {:credential (fake-credential)}))))
      (az/request (base-client transport {:credential (fake-credential seen)
                                          :scopes ["https://management.azure.com/.default"]})
                  {:path "/subscriptions"})
      (is (= [{:scopes ["https://management.azure.com/.default"]}] @seen))
      (is (= "Bearer fake-token" (get-in (first @transport) [:headers "authorization"])))))
  (testing "invalid base clients and requests"
    (doseq [options [{:endpoint "not a url"} {:endpoint "https://x" :params {:a 1}}
                     {:endpoint "https://x" :client :c} {:api-version 1}]]
      (is (= anomaly/incorrect (category #(az/client options))) (pr-str options)))
    (let [client (az/client {:pipeline {:transport (tt/test-transport [])}})]
      (is (= anomaly/incorrect (category #(az/request client {:path "/x"}))) "no endpoint")
      (is (= anomaly/incorrect (category #(az/request client {:url "https://x" :body 42}))))
      (is (= anomaly/incorrect (category #(az/request client {:url "https://x" :pth "/"}))))
      (is (= anomaly/incorrect (category #(az/ops client))) "operations need a descriptor")
      (is (= anomaly/incorrect (category #(az/invoke client {:op :x})))))))

(deftest descriptor-layer-on-a-base-client
  (let [transport (tt/test-transport (repeat 3 {:status 200 :headers {"content-type" "application/json"}
                                                :body "{\"value\":\"v\"}"}))
        base (az/client {:endpoint "https://myvault.vault.azure.net" :credential (fake-credential)
                         :scopes ["https://vault.azure.net/.default"] :pipeline {:transport transport}})
        kv (az/with-descriptor base {:descriptor @kv-golden})]
    (is (= {:value "v"} (az/invoke kv {:op :get-secret :request {:secret-name "a"}})))
    (is (some #{:set-secret} (az/ops kv)))
    (is (= {"value" "v"} (az/request kv {:path "/secrets/a" :query {"api-version" "7.6"}}))
        "raw requests still work on a descriptor client")
    (let [[op raw] @transport]
      (is (= "https://myvault.vault.azure.net/secrets/a/" (:url op)))
      (is (= {"api-version" "7.6"} (:query op)))
      (is (= "https://myvault.vault.azure.net/secrets/a" (:url raw)))
      (is (= (:pipeline base) (:pipeline kv)) "the pipeline is shared"))
    (let [kv2 (az/client {:descriptor @kv-golden :endpoint "https://v2.vault.azure.net" :api-version "7.5"
                          :credential (fake-credential) :pipeline {:transport transport}})]
      (az/invoke kv2 {:op :get-secret :request {:secret-name "a"}})
      (is (= "https://v2.vault.azure.net" (:endpoint kv2)) "the expanded endpoint is the base URL")
      (is (= {"api-version" "7.5"} (:query (last @transport))) ":api-version defaults the client param"))))
