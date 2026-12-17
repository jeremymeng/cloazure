(ns cloazure.async-live-test
  "Live ARM acceptance through pipeline and descriptor-client adapters.
   Descriptor acceptance is read-only and requires AZURE_SUBSCRIPTION_ID
   with at least two resource groups to prove a real page boundary."
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.async :as adapter]
            [cloazure.client :as az]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.bearer-token :as bearer]
            [cloazure.core.serde.json :as json]
            [cloazure.descriptor.load :as load]
            [cloazure.http.jdk :as http]
            [cloazure.identity.cli :as cli])
  (:import (java.io InputStream)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(defn- arm-pipeline []
  (pipeline/build-pipeline
   (pipeline/assemble
    {:auth {:name :auth
            :policy (bearer/bearer-token-policy
                     (cli/azure-cli-credential
                      (if-let [tenant (System/getenv "AZURE_TENANT_ID")]
                        {:tenant-id tenant}
                        {}))
                     {:scopes ["https://management.azure.com/.default"]})}}
    [])
   (http/http-client {:connect-timeout-ms 10000 :read-timeout-ms 30000})))

(deftest ^:live arm-response-through-channel
  (let [token (cancel/token)
        out (adapter/invoke-chan
             (arm-pipeline)
             {:method :get :url "https://management.azure.com/subscriptions"
              :query {"api-version" "2022-12-01"}
              :cloazure/ctx {:cancel token :timeout-ms 60000}})
        deadline (async/timeout 70000)
        [response port] (async/alts!! [out deadline] :priority true)]
    (try
      (is (= out port) "ARM request must complete before the deadline")
      (is (not (instance? Throwable response)) "ARM request must succeed")
      (when (map? response)
        (with-open [^InputStream body (:body response)]
          (is (= 200 (:status response)))
          (is (pos? (.read body)))))
      (when (= out port)
        (let [[value closed-port] (async/alts!! [out (async/timeout 3000)] :priority true)]
          (is (= out closed-port) "Result channel must close")
          (is (nil? value))))
      (finally (cancel/cancel! token)))))

(deftest ^:live arm-descriptor-client-channels
  (let [subscription (or (System/getenv "AZURE_SUBSCRIPTION_ID")
                         (throw (ex-info "Set AZURE_SUBSCRIPTION_ID for descriptor-channel acceptance" {})))
        client (az/client
                {:descriptor (load/from-file (io/file "emitter" "test" "goldens" "descriptors"
                                                      "arm.resources" "2025-04-01.json"))
                 :params {:subscription-id subscription}
                 :credential (cli/azure-cli-credential
                              (if-let [tenant (System/getenv "AZURE_TENANT_ID")] {:tenant-id tenant} {}))
                 :opts {:timeout-ms 60000 :validate :both}})
        token (cancel/token)
        pages-seen (atom 0)
        supply (az/page-fn client {:op :resource-groups-list :request {:top 1}})
        out (adapter/items-chan
             (fn [request]
               (.thenApply ^CompletableFuture (supply request)
                           (fn [page]
                             (swap! pages-seen inc)
                             page)))
             {:cloazure/ctx {:cancel token}})
        deadline (async/timeout 120000)]
    (try
      (let [groups (loop [groups []]
                     (let [[value port] (async/alts!! [out deadline] :priority true)]
                       (cond
                         (= port deadline) (throw (ex-info "Descriptor item stream timed out" {}))
                         (instance? Throwable value) (throw value)
                         (nil? value) groups
                         :else (recur (conj groups value)))))]
        (is (< 1 @pages-seen) "Must fetch at least two real Azure pages")
        (is (< 1 (count groups)) "Subscription must have at least two resource groups")
        ;; Other live workers create and delete cloazure-* groups concurrently.
        (when-let [group (or (first (remove #(str/starts-with? (str (:name %)) "cloazure") groups))
                             (first groups))]
          (let [result-out (adapter/invoke-chan
                            (az/invoke-fn client)
                            {:op :resource-groups-get
                             :request {:resource-group-name (:name group)}
                             :cloazure/ctx {:cancel token}})
                [result port] (async/alts!! [result-out deadline] :priority true)]
            (is (= result-out port) "Descriptor invocation must finish before the deadline")
            (when (instance? Throwable result) (throw result))
            (is (true? (= (:id group) (:id result))) "Invocation must decode the same resource group")
            (is (= 200 (get-in (meta result) [:cloazure/response :status])))
            (let [[value closed-port] (async/alts!! [result-out (async/timeout 3000)] :priority true)]
              (is (= result-out closed-port))
              (is (nil? value))))))
      (finally (cancel/cancel! token)))))

(deftest ^:live arm-items-through-supplier
  (let [token (cancel/token)
        send (arm-pipeline)
        page-fn (fn [{:keys [continuation] :as request}]
                  (.thenApplyAsync
                   ^CompletableFuture
                   (send (cond-> (dissoc request :continuation)
                           continuation (assoc :url continuation :query {})))
                   (fn [response]
                     (let [body (json/decode (:body response))]
                       (when-not (= 200 (:status response))
                         (throw (ex-info "ARM page request failed"
                                         {:cognitect.anomalies/category
                                          :cognitect.anomalies/fault})))
                       {:items (get body "value") :continuation (get body "nextLink")}))))
        out (adapter/items-chan
             page-fn {:method :get :url "https://management.azure.com/subscriptions"
                      :query {"api-version" "2022-12-01"}
                      :cloazure/ctx {:cancel token :timeout-ms 60000}})
        deadline (async/timeout 70000)]
    (try
      (let [count-items (loop [n 0]
                          (let [[value port] (async/alts!! [out deadline] :priority true)]
                            (cond
                              (= port deadline) (throw (ex-info "ARM items timed out" {}))
                              (instance? Throwable value) (throw value)
                              (nil? value) n
                              :else (recur (inc n)))))]
        (is (pos? count-items) "The logged-in account must expose a subscription"))
      (finally (cancel/cancel! token)))))
