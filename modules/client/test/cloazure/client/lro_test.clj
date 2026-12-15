(ns cloazure.client.lro-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.core.test-transport :as tt]
            [cloazure.descriptor.load :as load])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(def ^:private fixtures (io/file "spec" "descriptor" "fixtures"))
(def ^:private jobs (delay (load/from-file (io/file fixtures "lro-operation-location.json"))))
(def ^:private arm (delay (load/from-file (io/file fixtures "arm-resource-group-mini.json"))))
(def ^:private kv-golden
  (delay (load/from-file (io/file "emitter" "test" "goldens" "descriptors" "keyvault.secrets" "7.6.json"))))

(defn- examples
  [file]
  (into {} (map (juxt :operation identity))
        (:examples (edn/read-string (slurp (io/file fixtures file))))))

(defn- response
  ([status] (response status nil {}))
  ([status body] (response status body {}))
  ([status body headers]
   {:status status
    :headers (cond-> headers body (assoc "content-type" "application/json"))
    :body (when body (ByteArrayInputStream. (.getBytes (json/encode-string body) StandardCharsets/UTF_8)))}))

(defn- wire
  "A fixture example's wire response as a test-transport step."
  [{:keys [status headers body]}]
  {:status status :headers headers
   :body (when body (ByteArrayInputStream. (.getBytes ^String body StandardCharsets/UTF_8)))})

(def ^:private fake-credential
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "fake-token" :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- client
  ([descriptor transport] (client descriptor transport {}))
  ([descriptor transport options]
   (az/client (merge {:descriptor descriptor
                      :pipeline {:transport transport :retry false}}
                     options))))

(defn- arm-client
  [transport]
  (client @arm transport {:credential fake-credential
                          :params {:subscription-id "00000000-0000-0000-0000-000000000001"}}))

(defn- sent
  [request]
  (-> (select-keys request [:method :url :query :headers])
      (update :headers #(dissoc % "authorization" "user-agent" "x-ms-client-request-id"))))

(defn- wait!
  [poller]
  (az/wait poller {:interval-ms 0 :timeout-ms 10000}))

(defn- failure
  [f]
  (try (f) nil (catch ExceptionInfo e (ex-data e))))

(deftest operation-location-fixture
  (let [{:strs [begin-job begin-original]} (examples "lro-operation-location.examples.edn")]
    (testing "begin-job polls Operation-Location; the result is the page under result-path"
      (let [transport (tt/test-transport
                       [(wire (:wire-response begin-job))
                        (response 200 {"status" "Running"})
                        (response 200 {"status" "Succeeded"
                                       "result" {"value" ["a" "b"] "nextLink" "https://example.test/jobs/1/page2"}})])
            c (client @jobs transport)
            poller (az/begin c {:op :begin-job})]
        (is (= (select-keys (:wire-request begin-job) [:method :url :query :headers]) (sent (first @transport))))
        (is (= :in-progress (az/status poller)))
        (let [result (wait! poller)]
          (is (= {:value ["a" "b"] :next-link "https://example.test/jobs/1/page2"} result))
          (is (= 200 (get-in (meta result) [:cloazure/response :status]))))
        (is (= [[:get "https://example.test/jobs/1"] [:get "https://example.test/jobs/1"]]
               (mapv (juxt :method :url) (rest @transport))))
        (is (= [true :succeeded] [(az/done? poller) (az/status poller)]))
        (is (= (az/result poller) (az/wait poller)))))
    (testing "items of an lro-paging operation start with the LRO result and follow next links"
      (let [transport (tt/test-transport
                       [(wire (:wire-response begin-job))
                        (response 200 {"status" "Succeeded"
                                       "result" {"value" ["a"] "nextLink" "https://example.test/jobs/1/page2"}})
                        (response 200 {"value" ["b" "c"]})])
            c (client @jobs transport)]
        (is (= ["a" "b" "c"] (az/items c {:op :begin-job})))
        (is (= {:method :get :url "https://example.test/jobs/1/page2" :query {} :headers {}}
               (sent (last @transport))))))
    (testing "begin-original (original-uri, no result) polls the resource and returns nil"
      (let [transport (tt/test-transport [(wire (:wire-response begin-original))
                                          (response 202)
                                          (response 200 {"status" "done"})])
            poller (az/begin (client @jobs transport) {:op :begin-original})]
        (is (nil? (wait! poller)))
        (is (= ["https://example.test/jobs/original" "https://example.test/jobs/original"]
               (mapv :url (rest @transport))))))))

(deftest arm-fixture
  (let [{:strs [create-resource-group delete-resource]} (examples "arm-resource-group-mini.examples.edn")]
    (testing "create-resource-group polls Azure-AsyncOperation and reads the group from the original URI"
      (let [transport (tt/test-transport
                       [(wire (:wire-response create-resource-group))
                        (response 200 {"status" "InProgress"} {"retry-after-ms" "1"})
                        (response 200 {"status" "Succeeded"})
                        (response 200 {"location" "westus" "properties" {"provisioningState" "Succeeded"}
                                       "tags" {"OwnerName" "fixture"}})])
            c (arm-client transport)
            poller (az/begin c {:op :create-resource-group :request (:request create-resource-group)})]
        (is (= (:body (:wire-request create-resource-group)) (:body (first @transport))))
        (is (= {:location "westus" :properties {:provisioning-state "Succeeded"} :tags {"OwnerName" "fixture"}}
               (wait! poller)))
        (is (= [["https://management.azure.com/operations/1" {}]
                ["https://management.azure.com/operations/1" {}]
                [(:url (:wire-request create-resource-group)) {"api-version" "2024-03-01"}]]
               (mapv (juxt :url :query) (rest @transport))))
        (testing "polls carry auth but not the initial request's content-type"
          (is (every? #(= "Bearer fake-token" (get-in % [:headers "authorization"])) (rest @transport)))
          (is (not-any? #(contains? (:headers %) "content-type") (rest @transport))))))
    (testing "delete-resource polls Location to a 204 with no result"
      (let [transport (tt/test-transport [(wire (:wire-response delete-resource))
                                          (response 202 nil {"location" "https://management.azure.com/operations/3"})
                                          (response 204)])
            poller (az/begin (arm-client transport) {:op :delete-resource :request (:request delete-resource)})]
        (is (nil? (wait! poller)))
        (is (= ["https://management.azure.com/operations/2" "https://management.azure.com/operations/3"]
               (mapv :url (rest @transport))))))))

(deftest resume-tokens
  (let [transport (tt/test-transport
                   [(response 202 nil {"azure-asyncoperation" "https://management.azure.com/operations/1"})
                    (response 200 {"status" "Succeeded"})
                    (response 200 {"location" "westus"})])
        c (arm-client transport)
        token (az/resume-token (az/begin c {:op :create-resource-group
                                            :request {:resource-group-name "rg" :parameters {:location "westus"}}}))]
    (is (string? token))
    (testing "another client of the service resumes and decodes the result"
      (is (= {:location "westus"} (wait! (az/begin (arm-client transport) {:resume-token token})))))
    (testing "the token must match the service and operation"
      (is (= anomaly/incorrect (:cognitect.anomalies/category
                                (failure #(az/begin (client @jobs transport) {:resume-token token})))))
      (is (= anomaly/incorrect (:cognitect.anomalies/category
                                (failure #(az/begin c {:resume-token token :op :delete-resource})))))
      (is (= anomaly/incorrect (:cognitect.anomalies/category
                                (failure #(az/begin c {:resume-token "{:op :x}"}))))))))

(deftest key-vault-client-side-polling
  (let [deleted {"recoveryId" "https://v.vault.azure.net/deletedsecrets/s" "id" "https://v.vault.azure.net/secrets/s/1"
                 "deletedDate" 1767225600 "attributes" {"enabled" true}}
        transport (tt/test-transport [(response 200 deleted)
                                      (response 404 {"error" {"code" "SecretNotFound" "message" "not yet"}})
                                      (response 200 deleted)])
        c (client @kv-golden transport {:endpoint "https://v.vault.azure.net" :credential fake-credential})
        poller (az/begin c {:op :delete-secret :request {:secret-name "s"}
                            :poll {:op :get-deleted-secret :request {:secret-name "s"}}})
        result (wait! poller)]
    (is (= "https://v.vault.azure.net/deletedsecrets/s" (:recovery-id result)))
    (is (= (Instant/ofEpochSecond 1767225600) (:deleted-date result)))
    (is (= [[:delete "https://v.vault.azure.net/secrets/s"]
            [:get "https://v.vault.azure.net/deletedsecrets/s"]
            [:get "https://v.vault.azure.net/deletedsecrets/s"]]
           (mapv (juxt :method :url) @transport)))
    (is (= {"api-version" "7.6"} (:query (last @transport))))
    (testing "a poll status that is neither pending nor declared is the service error"
      (let [transport (tt/test-transport [(response 200 deleted) (response 403 {"error" {"code" "Forbidden"}})])
            c (client @kv-golden transport {:endpoint "https://v.vault.azure.net" :credential fake-credential})
            poller (az/begin c {:op :delete-secret :request {:secret-name "s"}
                                :poll {:op :get-deleted-secret :request {:secret-name "s"}}})]
        (is (= anomaly/forbidden (:cognitect.anomalies/category (failure #(wait! poller)))))))))

(deftest raw-requests
  (let [transport (tt/test-transport [(response 202 nil {"location" "https://management.azure.com/ops/1"})
                                      (response 200 {"name" "x"})])
        c (az/client {:endpoint "https://management.azure.com" :api-version "2022-12-01"
                      :pipeline {:transport transport :retry false}})
        poller (az/begin c {:method :post :path "/things/x/export" :lro {:final-state-via :location}})]
    (is (= {"name" "x"} (wait! poller)))
    (is (= {"api-version" "2022-12-01"} (:query (first @transport))))
    (testing "a raw token resumes on a raw client"
      (let [transport (tt/test-transport [(response 200 {"name" "y"})])
            c2 (az/client {:pipeline {:transport transport :retry false}})]
        (is (= {"name" "y"} (wait! (az/begin c2 {:resume-token (az/resume-token poller)}))))))))

(deftest failures-and-cancellation
  (let [c (client @jobs (tt/test-transport []))]
    (testing "invalid invocations"
      (doseq [inv [{:op :nope} {:op :begin-job :opts {:return :raw}}
                   {:op :begin-job :poll {:op :begin-original}} {:op :begin-job :extra 1}]]
        (is (= anomaly/incorrect (:cognitect.anomalies/category (failure #(az/begin c inv)))) (pr-str inv)))
      (is (.isCompletedExceptionally ^CompletableFuture (az/begin-async c {:op :nope})))
      (let [data (failure #(az/wait :not-a-poller))
            pending (az/wait-async :not-a-poller)]
        (is (= anomaly/incorrect (:cognitect.anomalies/category data)))
        (is (.isCompletedExceptionally ^CompletableFuture pending))
        (is (= data (failure #(az/await pending)))))))
  (testing "a non-LRO operation needs :poll"
    (let [c (client @kv-golden (tt/test-transport []) {:endpoint "https://v.vault.azure.net"
                                                       :credential fake-credential})]
      (is (= anomaly/incorrect (:cognitect.anomalies/category
                                (failure #(az/begin c {:op :get-secret :request {:secret-name "s"}})))))))
  (testing "a failed operation fails wait and result"
    (let [transport (tt/test-transport [(response 202 nil {"operation-location" "https://example.test/ops/1"})
                                        (response 200 {"status" "Failed" "error" {"code" "JobFailed" "message" "no"}})])
          poller (az/begin (client @jobs transport) {:op :begin-job})
          data (failure #(wait! poller))]
      (is (= [anomaly/fault :failed "JobFailed"]
             ((juxt :cognitect.anomalies/category :cloazure.lro/status :error-code) data)))
      (is (= :failed (az/status poller)))
      (is (= :failed (:cloazure.lro/status (failure #(az/result poller)))))))
  (testing "poll! steps once; result needs a done operation"
    (let [transport (tt/test-transport [(response 202 nil {"operation-location" "https://example.test/ops/1"})
                                        (response 200 {"status" "Running"})])
          poller (az/begin (client @jobs transport) {:op :begin-job})]
      (is (= :in-progress (az/poll! poller)))
      (is (= anomaly/incorrect (:cognitect.anomalies/category (failure #(az/result poller)))))))
  (testing "a cancel token stops waiting and cancels the in-flight poll"
    (let [pending (CompletableFuture.)
          transport (tt/test-transport [(response 202 nil {"operation-location" "https://example.test/ops/1"})
                                        pending])
          poller (az/begin (client @jobs transport) {:op :begin-job})
          token (cancel/token)
          waiting (az/wait-async poller {:interval-ms 0 :cancel token})]
      (Thread/sleep 100)
      (cancel/cancel! token)
      (is (= anomaly/interrupted (:cognitect.anomalies/category (failure #(az/await waiting)))))
      (is (.isCancelled pending))
      (is (= :in-progress (az/status poller)) "the poller can wait again"))))
