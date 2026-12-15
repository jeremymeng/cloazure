(ns cloazure.async-test
  (:require [clojure.core.async :as async]
            [clojure.test :refer [deftest is testing]]
            [cloazure.async :as adapter]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future])
  (:import (java.util.concurrent CompletableFuture CompletionException ExecutionException)))

(set! *warn-on-reflection* true)

(defn- take!! [channel]
  (let [deadline (async/timeout 3000)
        [value port] (async/alts!! [channel deadline] :priority true)]
    (when (= port deadline)
      (throw (ex-info "Channel did not become ready" {})))
    value))

(defn- category [error]
  (:cognitect.anomalies/category (ex-data error)))

(deftest future-results
  (testing "completion does not need a reader, and closes after one value"
    (let [source (CompletableFuture.)
          out (adapter/future->chan source)
          completed (promise)]
      (async/thread (deliver completed (.complete source {:answer 42})))
      (is (true? (deref completed 3000 :timeout)))
      (is (= {:answer 42} (take!! out)))
      (is (nil? (take!! out)))))
  (testing "a nil success (e.g. 204 No Content) is the ::nil sentinel"
    (let [out (adapter/future->chan (future/completed nil))]
      (is (= ::adapter/nil (take!! out)))
      (is (nil? (take!! out)))))
  (testing "invalid futures are error values"
    (let [out (adapter/future->chan :not-a-future)]
      (is (= anomaly/incorrect (category (take!! out))))
      (is (nil? (take!! out)))))
  (testing "nested wrappers preserve the original service exception"
    (let [error (ex-info "Not found" {:cognitect.anomalies/category anomaly/not-found
                                      :status 404})
          out (adapter/future->chan
               (future/failed (CompletionException. (ExecutionException. error))))]
      (is (identical? error (take!! out)))
      (is (nil? (take!! out)))))
  (testing "Java cancellation is an interrupted anomaly"
    (let [source (CompletableFuture.)
          out (adapter/future->chan source)]
      (.cancel source true)
      (is (= anomaly/interrupted (category (take!! out)))))))

(deftest future-cancellation
  (testing "explicit token cancellation wins over a late result"
    (let [token (cancel/token)
          source (CompletableFuture.)
          out (adapter/future->chan source {:cancel token})
          reason (ex-info "Stop" {:cognitect.anomalies/category anomaly/interrupted})]
      (cancel/cancel! token reason)
      (.complete source :late)
      (is (identical? reason (take!! out)))
      (is (nil? (take!! out)))))
  (testing "completion unregisters its listener; later cancellation adds no value"
    (let [token (cancel/token)
          out (adapter/future->chan (future/completed :done) {:cancel token})]
      (cancel/cancel! token)
      (is (= :done (take!! out)))
      (is (nil? (take!! out)))))
  (testing "closing is not cancellation"
    (let [token (cancel/token)
          source (CompletableFuture.)
          out (adapter/future->chan source {:cancel token})]
      (async/close! out)
      (is (not (cancel/cancelled? token)))
      (is (not (.isCancelled source)))
      (.complete source :done)
      (is (nil? (take!! out)))))
  (testing "concurrent completion/cancellation yields exactly one terminal value"
    (dotimes [_ 40]
      (let [source (CompletableFuture.)
            token (cancel/token)
            gate (promise)
            out (adapter/future->chan source {:cancel token})]
        (async/thread @gate (.complete source :done))
        (async/thread @gate (cancel/cancel! token))
        (deliver gate true)
        (let [value (take!! out)]
          (is (or (= :done value) (= anomaly/interrupted (category value)))))
        (is (nil? (take!! out)))))))

(deftest invoking-functions
  (let [token (cancel/token)
        request {:op :get :cloazure/ctx {:cancel token :timeout-ms 100}}
        observed (promise)
        out (adapter/invoke-chan
             (fn [actual]
               (deliver observed [actual (.getName (Thread/currentThread))])
               (future/completed :result))
             request)
        [actual thread-name] (deref observed 0 nil)]
    (is (= request actual))
    (is (= (.getName (Thread/currentThread)) thread-name) "invoke-fn runs on the calling thread")
    (is (= :result (take!! out)))
    (is (nil? (take!! out))))
  (testing "synchronous errors and malformed return values become channel errors"
    (let [error (ex-info "Failed" {:cognitect.anomalies/category anomaly/fault})]
      (is (identical? error (take!! (adapter/invoke-chan (fn [_] (throw error)) {})))))
    (doseq [[invoke request] [[(constantly :wrong) {}]
                              [nil {}]
                              [identity {:cloazure/ctx {:cancel :wrong}}]
                              [identity nil]]]
      (is (= anomaly/incorrect (category (take!! (adapter/invoke-chan invoke request)))))))
  (testing "already-cancelled calls never invoke the function"
    (let [token (cancel/token)
          called? (atom false)]
      (cancel/cancel! token)
      (is (= anomaly/interrupted
             (category (take!! (adapter/invoke-chan
                                (fn [_] (reset! called? true) (future/completed :wrong))
                                {:cloazure/ctx {:cancel token}})))))
      (is (false? @called?))))
  (testing "cancellation wins over a call whose future never completes"
    (let [token (cancel/token)
          source (CompletableFuture.)
          out (adapter/invoke-chan (constantly source) {:cloazure/ctx {:cancel token}})]
      (cancel/cancel! token)
      (is (= anomaly/interrupted (category (take!! out))))
      (is (nil? (take!! out)))
      (is (not (.isDone source)) "the adapter does not cancel the future itself"))))
(deftest item-order-and-back-pressure
  (let [calls (atom [])
        first-called (promise)
        token (cancel/token)
        request {:op :list :cloazure/ctx {:cancel token}}
        out (adapter/items-chan
             (fn [{:keys [continuation] :as actual}]
               (swap! calls conj actual)
               (deliver first-called true)
               (future/completed
                (case continuation
                  nil {:items [1 2] :continuation :empty}
                  :empty {:items [] :continuation :last}
                  :last {:items [3] :continuation nil})))
             request)]
    (is (true? (deref first-called 3000 :timeout)))
    (is (= 1 (take!! out)))
    ;; The second rendezvous has no reader yet: no next page may start.
    (is (= 1 (count @calls)))
    (is (= 2 (take!! out)))
    (is (= 3 (take!! out)))
    (is (nil? (take!! out)))
    (is (= [nil :empty :last] (mapv :continuation @calls)))
    (is (every? #(= (:cloazure/ctx request) (:cloazure/ctx %)) @calls))))

(deftest bounded-item-buffer
  (let [next-page (promise)
        out (adapter/items-chan
             (fn [{:keys [continuation]}]
               (if continuation
                 (do (deliver next-page true) (future/completed {:items [3]}))
                 (future/completed {:items [1 2] :continuation :next})))
             {} {:buffer-size 2})]
    (is (true? (deref next-page 3000 :timeout)))
    (is (= [1 2 3] (mapv (fn [_] (take!! out)) (range 3))))
    (is (nil? (take!! out)))))

(deftest terminal-item-errors
  (testing "a page error follows earlier items exactly once and stops fetching"
    (let [error (ex-info "Forbidden" {:cognitect.anomalies/category anomaly/forbidden})
          calls (atom 0)
          out (adapter/items-chan
               (fn [{:keys [continuation]}]
                 (swap! calls inc)
                 (if continuation (future/failed error)
                     (future/completed {:items [:first] :continuation :next})))
               {})]
      (is (= :first (take!! out)))
      (is (identical? error (take!! out)))
      (is (nil? (take!! out)))
      (is (= 2 @calls))))
  (testing "malformed pages, nil items and invalid buffers terminate explicitly"
    (doseq [[page options] [[{} {}]
                            [{:items nil} {}]
                            [{:items [nil]} {}]
                            [{:items []} {:buffer-size -1}]
                            [{:items []} {:buffer-size 1.5}]]]
      (let [out (adapter/items-chan (constantly (future/completed page)) {} options)]
        (is (= anomaly/incorrect (category (take!! out))))
        (is (nil? (take!! out)))))))

(deftest item-cancellation
  (testing "cancellation unblocks a pending item put and drops unaccepted items"
    (let [token (cancel/token)
          out (adapter/items-chan (constantly (future/completed {:items [1 2 3]}))
                                  {:cloazure/ctx {:cancel token}})]
      (is (= 1 (take!! out)))
      (cancel/cancel! token)
      (is (= anomaly/interrupted (category (take!! out))))
      (is (nil? (take!! out)))))
  (testing "a pending page is interrupted even when its future never completes"
    (let [token (cancel/token)
          started (promise)
          source (CompletableFuture.)
          out (adapter/items-chan
               (fn [_] (deliver started true) source)
               {:cloazure/ctx {:cancel token}})]
      (is (true? (deref started 3000 :timeout)))
      (cancel/cancel! token)
      (is (= anomaly/interrupted (category (take!! out))))
      (is (nil? (take!! out)))
      (.complete source {:items [:late]})))
  (testing "buffered items stay ordered ahead of the cancellation error"
    (let [token (cancel/token)
          next-page (promise)
          source (CompletableFuture.)
          out (adapter/items-chan
               (fn [{:keys [continuation]}]
                 (if continuation
                   (do (deliver next-page true) source)
                   (future/completed {:items [1 2] :continuation :next})))
               {:cloazure/ctx {:cancel token}} {:buffer-size 2})]
      (is (true? (deref next-page 3000 :timeout)))
      (cancel/cancel! token)
      (is (= [1 2] [(take!! out) (take!! out)]))
      (is (= anomaly/interrupted (category (take!! out))))
      (is (nil? (take!! out)))
      (.complete source {:items []}))))

(deftest parked-item-streams
  (testing "pages are requested from a parked go block, not a dedicated thread"
    (let [thread-name (promise)
          out (adapter/items-chan
               (fn [_]
                 (deliver thread-name (.getName (Thread/currentThread)))
                 (future/completed {:items [:only]}))
               {})]
      (is (= :only (take!! out)))
      (is (nil? (take!! out)))
      (is (.startsWith ^String (deref thread-name 3000 "timeout") "async-dispatch")))))

(deftest rethrowing-takes
  (let [error (ex-info "Forbidden" {:cognitect.anomalies/category anomaly/forbidden})]
    (testing "<?? returns values, rethrows exception values and maps ::nil to nil"
      (is (= :value (adapter/<?? (adapter/future->chan (future/completed :value)))))
      (is (nil? (adapter/<?? (adapter/future->chan (future/completed nil)))))
      (is (identical? error (try (adapter/<?? (adapter/future->chan (future/failed error)))
                                 (catch Throwable thrown thrown)))))
    (testing "<? does the same inside a go block"
      (let [out (async/go
                  [(adapter/<? (adapter/future->chan (future/completed :value)))
                   (adapter/<? (adapter/future->chan (future/completed nil)))
                   (try (adapter/<? (adapter/future->chan (future/failed error)))
                        (catch Throwable thrown thrown))])
            [value none thrown] (take!! out)]
        (is (= :value value))
        (is (nil? none))
        (is (identical? error thrown))))
    (testing "<?? on a drained item stream returns nil at closure"
      (let [out (adapter/items-chan (constantly (future/completed {:items [1 2]})) {})]
        (is (= [1 2 nil] [(adapter/<?? out) (adapter/<?? out) (adapter/<?? out)]))))))