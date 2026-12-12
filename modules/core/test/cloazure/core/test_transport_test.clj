(ns cloazure.core.test-transport-test
  (:refer-clojure :exclude [await])
  (:require [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [cloazure.core.protocols :as protocols]
            [cloazure.core.test-transport :as transport]
            [clojure.test :refer [deftest is]])
  (:import (clojure.lang ExceptionInfo)
           (java.util.concurrent CompletableFuture TimeUnit)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(def ^:private request {:method :get :url "https://example.test"})

(defn- await [^CompletableFuture stage]
  (future/deref-unwrapped (.orTimeout stage 5 TimeUnit/SECONDS)))

(deftest scripted-responses-errors-and-exhaustion
  (let [error (ex-info "offline" {:cognitect.anomalies/category :cognitect.anomalies/unavailable})
        stub (transport/test-transport [{:status 404}
                                        (fn [req] {:status 201 :headers {"seen" (name (:method req))}})
                                        error])
        first-response (await (protocols/send! stub request))]
    (is (= {:status 404 :headers {} :body nil :request request} first-response))
    (is (= "get" (get-in (await (protocols/send! stub request)) [:headers "seen"])))
    (is (identical? error (try (await (protocols/send! stub request))
                               (catch ExceptionInfo cause cause))))
    (is (= :cognitect.anomalies/fault
           (try (await (protocols/send! stub request))
                (catch ExceptionInfo cause (:cognitect.anomalies/category (ex-data cause))))))
    (is (= (repeat 4 request) @stub))))

(deftest pending-and-concurrent-scripts
  (let [pending (CompletableFuture.)
        stub (transport/test-transport [pending])
        ^CompletableFuture result (protocols/send! stub request)]
    (is (not (.isDone result)))
    (.complete pending {:status 202})
    (is (= {:status 202 :headers {} :body nil :request request} (await result))))
  (let [stub (transport/test-transport (mapv #(hash-map :status 200 :headers {"script-index" (str %)})
                                             (range 20)))
        sends (mapv (fn [n]
                      (CompletableFuture/supplyAsync
                       (reify java.util.function.Supplier
                         (get [_] (await (protocols/send! stub (assoc request :query {"n" (str n)})))))))
                    (range 20))
        responses (await (future/all sends))]
    (is (= (set (map str (range 20))) (set (map #(get-in % [:headers "script-index"]) responses))))
    (is (= 20 (count @stub)))
    (is (= @stub (mapv :request (sort-by #(parse-long (get-in % [:headers "script-index"])) responses))))))

(deftest cancellation-cancels-pending-script-before-failing-response
  (let [token (cancel/token)
        pending (CompletableFuture.)
        stub (transport/test-transport [pending])
        ^CompletableFuture result (protocols/send! stub (assoc request :cloazure/ctx {:cancel token}))
        seen (promise)
        reason (ex-info "stop" {:cognitect.anomalies/category :cognitect.anomalies/interrupted})]
    ;; Observers of the failed response, which may run on another thread,
    ;; must already see the pending script cancelled.
    (.whenComplete result (reify BiConsumer (accept [_ _ _] (deliver seen (.isCancelled pending)))))
    (cancel/cancel! token reason)
    (is (true? (deref seen 0 :not-completed)))
    (is (identical? reason (try (await result) (catch ExceptionInfo cause cause))))))
