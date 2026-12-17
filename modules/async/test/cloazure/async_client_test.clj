(ns cloazure.async-client-test
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [cloazure.async :as adapter]
            [cloazure.client :as az]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.test-transport :as tt]
            [cloazure.descriptor.load :as load])
  (:import (clojure.lang ExceptionInfo)
           (java.time Instant)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private descriptor
  (delay (load/from-file (io/file "spec" "descriptor" "fixtures" "kv-secrets-mini.json"))))

(defn- client [transport]
  (az/client
   {:descriptor @descriptor
    :endpoint "https://example.vault.azure.net"
    :credential (reify credential/TokenCredential
                  (get-token [_ _]
                    (future/completed {:token "fake-token" :expires-on (.plusSeconds (Instant/now) 3600)})))
    :pipeline {:transport transport :retry false}}))

(defn- take-result [out]
  (let [[value port] (async/alts!! [out (async/timeout 5000)] :priority true)]
    (is (= out port) "Channel must complete before the deadline")
    value))

(deftest descriptor-invocation-channel
  (testing "success preserves invocation options and closes the channel"
    (let [transport (tt/test-transport
                     [{:status 200 :headers {"content-type" "application/json"} :body "{\"value\":\"v\"}"}])
          out (adapter/invoke-chan (az/invoke-fn (client transport))
                                   {:op :get-secret :request {:secret-name "a"}
                                    :opts {:return :response :headers {"x-test" "kept"}}
                                    :cloazure/ctx {:timeout-ms 1}})
          result (take-result out)]
      (is (= 200 (:status result)))
      (is (= {:value "v"} (:body result)))
      (is (= "kept" (get-in (first @transport) [:headers "x-test"])))
      (is (nil? (take-result out)))))
  (testing "a service error is an ex-info value with service anomaly data"
    (let [transport (tt/test-transport
                     [{:status 404 :headers {"content-type" "application/json" "x-ms-request-id" "request-1"}
                       :body "{\"error\":{\"code\":\"SecretNotFound\",\"message\":\"missing\"}}"}])
          out (adapter/invoke-chan (az/invoke-fn (client transport))
                                   {:op :get-secret :request {:secret-name "missing"}})
          error (take-result out)]
      (is (instance? ExceptionInfo error))
      (is (= {:cognitect.anomalies/category anomaly/not-found
              :status 404 :error-code "SecretNotFound" :request-id "request-1"}
             (select-keys (ex-data error)
                          [:cognitect.anomalies/category :status :error-code :request-id])))
      (is (nil? (take-result out))))))

(deftest descriptor-item-stream
  (let [paging (load/from-file (io/file "spec" "descriptor" "fixtures" "paging-next-link.json"))
        page-client #(az/client {:descriptor paging :pipeline {:transport % :retry false}})
        json-page (fn [body] {:status 200 :headers {"content-type" "application/json"} :body body})]
    (testing "items cross a nextLink page boundary, carry the context token, then the channel closes"
      (let [token (cancel/token)
            transport (tt/test-transport
                       [(json-page "{\"nextLink\":\"https://example.test/items?skip=1\",\"value\":[\"a\"]}")
                        (json-page "{\"value\":[\"b\"]}")])
            out (adapter/items-chan (az/page-fn (page-client transport) {:op :list-items})
                                    {:cloazure/ctx {:cancel token}})]
        (is (= ["a" "b" nil] [(take-result out) (take-result out) (take-result out)]))
        (is (= 2 (count @transport)))
        (is (every? #(cancel/token? (get-in % [:cloazure/ctx :cancel])) @transport))))
    (testing "a failed page is an ex-info value after earlier items, then the channel closes"
      (let [transport (tt/test-transport
                       [(json-page "{\"nextLink\":\"https://example.test/items?skip=1\",\"value\":[\"a\"]}")
                        {:status 403 :headers {"content-type" "application/json"}
                         :body "{\"error\":{\"code\":\"Forbidden\",\"message\":\"no\"}}"}])
            out (adapter/items-chan (az/page-fn (page-client transport) {:op :list-items}) {})]
        (is (= "a" (take-result out)))
        (is (= anomaly/forbidden (:cognitect.anomalies/category (ex-data (take-result out)))))
        (is (nil? (take-result out)))))
    (testing "cancelling the token interrupts a pending page and aborts its transport call"
      (let [token (cancel/token)
            pending (CompletableFuture.)
            started (CompletableFuture.)
            transport (tt/test-transport
                       [(json-page "{\"nextLink\":\"https://example.test/items?skip=1\",\"value\":[\"a\"]}")
                        (fn [request] (.complete started request) pending)])
            out (adapter/items-chan (az/page-fn (page-client transport) {:op :list-items})
                                    {:cloazure/ctx {:cancel token}})]
        (try
          (is (= "a" (take-result out)))
          (.get started 5 TimeUnit/SECONDS)
          (cancel/cancel! token)
          (is (= anomaly/interrupted (:cognitect.anomalies/category (ex-data (take-result out)))))
          (is (nil? (take-result out)))
          (is (.isCancelled pending) "Cancellation must abort the underlying page request")
          (finally (cancel/cancel! token)))))))

(deftest invocation-token-bridge
  (testing "context token overrides opts and reaches the pending transport"
    (let [token (cancel/token)
          other (cancel/token)
          pending (CompletableFuture.)
          started (CompletableFuture.)
          transport (tt/test-transport [(fn [request] (.complete started request) pending)])
          out (adapter/invoke-chan (az/invoke-fn (client transport))
                                   {:op :get-secret :request {:secret-name "a"}
                                    :opts {:cancel other}
                                    :cloazure/ctx {:cancel token}})]
      (try
        (is (cancel/token? (get-in (.get started 5 TimeUnit/SECONDS) [:cloazure/ctx :cancel])))
        (cancel/cancel! token)
        (is (= anomaly/interrupted (:cognitect.anomalies/category (ex-data (take-result out)))))
        (is (.isCancelled pending) "Cancellation must abort the underlying call")
        (is (not (cancel/cancelled? other)))
        (finally (cancel/cancel! token)))))
  (testing "absent or nil context token preserves the invocation opts token"
    (doseq [ctx [nil {:cancel nil}]]
      (let [token (cancel/token)
            transport (tt/test-transport [{:status 200 :headers {"content-type" "application/json"}
                                           :body "{\"value\":\"v\"}"}])
            c (client transport)
            seen (atom nil)]
        (with-redefs [az/invoke-async (fn [_ invocation]
                                        (reset! seen invocation)
                                        (future/completed {:value "v"}))]
          (let [result ((az/invoke-fn c)
                        {:op :get-secret :request {:secret-name "a"}
                         :opts {:cancel token} :cloazure/ctx ctx})]
            (is (= {:value "v"} (.get ^CompletableFuture result 5 TimeUnit/SECONDS)))
            (is (identical? token (get-in @seen [:opts :cancel])))
            (is (not (contains? @seen :cloazure/ctx)))))))))
