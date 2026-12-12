(ns cloazure.async-live-test
  "Live ARM acceptance through the existing pipeline; no generic client needed."
  (:require [clojure.core.async :as async]
            [clojure.test :refer [deftest is]]
            [cloazure.async :as adapter]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.bearer-token :as bearer]
            [cloazure.core.serde.json :as json]
            [cloazure.http.jdk :as http]
            [cloazure.identity.cli :as cli])
  (:import (java.io InputStream)
           (java.util.concurrent CompletableFuture)
           (java.util.function Function)))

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

(deftest ^:live arm-items-through-supplier
  (let [token (cancel/token)
        send (arm-pipeline)
        page-fn (fn [{:keys [continuation] :as request}]
                  (.thenApplyAsync
                   ^CompletableFuture
                   (send (cond-> (dissoc request :continuation)
                           continuation (assoc :url continuation :query {})))
                   (reify Function
                     (apply [_ response]
                       (let [body (json/decode (:body response))]
                         (when-not (= 200 (:status response))
                           (throw (ex-info "ARM page request failed"
                                           {:cognitect.anomalies/category
                                            :cognitect.anomalies/fault})))
                         {:items (get body "value") :continuation (get body "nextLink")})))))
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
