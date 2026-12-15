(ns cloazure.core.future-test
  (:require [cloazure.core.future :as future]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.util.concurrent CancellationException CompletableFuture CompletionException
                                 ExecutionException TimeUnit TimeoutException)))

(set! *warn-on-reflection* true)

(defn- await-result [^CompletableFuture stage]
  (.get stage 5 TimeUnit/SECONDS))

(defn- observed-ex-info [stage]
  (try
    (future/deref-unwrapped stage)
    nil
    (catch ExceptionInfo error error)))

(deftest future-composition
  (testing "then transforms values and flattens a pending returned future"
    (let [source (CompletableFuture.)
          nested (CompletableFuture.)
          result (-> source (future/then inc) (future/then (fn [value]
                                                             (future/then nested #(+ value %)))))]
      (.complete source 20)
      (is (not (.isDone result)))
      (.complete nested 21)
      (is (= 42 (await-result result)))))
  (testing "catch only recovers failures and sees the original cause"
    (let [error (ex-info "request failed" {:status 503})
          stage (future/failed (CompletionException. (ExecutionException. error)))
          recovered (future/recover stage #(future/completed [(:status (ex-data %)) %]))]
      (is (= [503 error] (await-result recovered)))
      (is (= :fallback (await-result (future/recover stage (constantly :fallback)))))
      (is (nil? (await-result (future/recover (future/completed nil) (constantly :unexpected)))))
      (is (identical? error (observed-ex-info (future/then stage (constantly :unexpected))))))))

(deftest combining-futures
  (testing "all waits for every input and preserves input order, including nil"
    (let [first-stage (CompletableFuture.)
          second-stage (CompletableFuture.)
          result (future/all [first-stage second-stage])]
      (.complete second-stage :second)
      (is (not (.isDone result)))
      (.complete first-stage nil)
      (is (= [nil :second] (await-result result)))
      (is (= [] (await-result (future/all []))))))
  (testing "all propagates failures"
    (let [error (ex-info "broken input" {:status 404})]
      (is (identical? error (observed-ex-info (future/all [(future/completed :ok)
                                                           (future/failed error)])))))))

(deftest piping-futures
  (let [source (CompletableFuture.)
        target (CompletableFuture.)]
    (future/pipe! source target)
    (.complete source :value)
    (is (= :value (await-result target))))
  (let [error (ex-info "request failed" {:status 503})
        wrapped (CompletionException. (ExecutionException. error))
        target (future/pipe! (future/failed wrapped) (CompletableFuture.))]
    (is (identical? error (try (await-result target)
                               (catch ExecutionException wrapped (ex-cause wrapped))))))
  (let [source (CompletableFuture.)
        target (future/pipe! source (CompletableFuture.))]
    (.cancel target true)
    (is (.complete source :later))))

(deftest delay-and-timeout
  (testing "delay completes with nil after the given interval"
    (let [start (System/nanoTime)]
      (is (nil? (await-result (future/after 15))))
      (is (<= 15000000 (- (System/nanoTime) start)))))
  (testing "timeout forwards a source that completes before the deadline"
    (let [error (ex-info "source failure" {:status 403})]
      (is (= :ok (await-result (future/timeout (future/completed :ok) 1000))))
      (is (identical? error (observed-ex-info (future/timeout (future/failed error) 1000))))))
  (testing "expiration fails the derived future but leaves the source usable"
    (let [source (CompletableFuture.)
          timed (future/timeout source 10)
          error (try
                  (await-result timed)
                  (catch ExecutionException wrapped (.getCause wrapped)))]
      (is (= :cognitect.anomalies/unavailable (:cognitect.anomalies/category (ex-data error))))
      (is (instance? TimeoutException (ex-cause error)))
      (is (.complete source :late))
      (is (= :late (await-result source))))))

(deftest unwrapping-failures
  (let [error (ex-info "request not found" {:cognitect.anomalies/category :cognitect.anomalies/not-found
                                            :status 404})]
    (doseq [cause [error
                   (ExecutionException. error)
                   (CompletionException. error)
                   (ExecutionException. (CompletionException. (ExecutionException. error)))]]
      (is (identical? error (observed-ex-info (future/failed cause)))))
    (is (identical? error (observed-ex-info (future/then (future/completed nil)
                                                         (fn [_] (throw error)))))))
  (testing "Cancellation is reported with the interrupted category"
    (let [stage (CompletableFuture.)]
      (.cancel stage true)
      (let [error (observed-ex-info stage)]
        (is (= :cognitect.anomalies/interrupted (:cognitect.anomalies/category (ex-data error))))
        (is (instance? CancellationException (ex-cause error)))))))
