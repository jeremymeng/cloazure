(ns cloazure.core.cancel-test
  (:require [cloazure.core.cancel :as cancel]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- thrown [f]
  (try (f) nil (catch ExceptionInfo error error)))

(deftest cancel-once-with-reason
  (let [t (cancel/token)
        timeout (ex-info "timed out" {:cognitect.anomalies/category :cognitect.anomalies/unavailable})]
    (is (cancel/token? t))
    (is (not (cancel/cancelled? t)))
    (is (nil? (cancel/throw-if-cancelled! t)))
    (is (true? (cancel/cancel! t timeout)))
    (is (false? (cancel/cancel! t)))
    (is (cancel/cancelled? t))
    (is (identical? timeout (thrown #(cancel/throw-if-cancelled! t)))))
  (let [t (cancel/token)]
    (cancel/cancel! t)
    (is (= :cognitect.anomalies/interrupted
           (:cognitect.anomalies/category (ex-data (thrown #(cancel/throw-if-cancelled! t)))))))
  (testing "nil is a token that is never cancelled"
    (is (not (cancel/cancelled? nil)))
    (is (nil? (cancel/throw-if-cancelled! nil)))
    (is (false? ((cancel/on-cancel nil (fn [_] (throw (AssertionError. "unexpected"))))))))
  (doseq [bad [#(cancel/cancelled? :not-a-token)
               #(cancel/cancel! nil)
               #(cancel/cancel! (cancel/token) (RuntimeException. "no category"))
               #(cancel/cancel! (cancel/token) (ex-info "no category" {}))]]
    (is (= :cognitect.anomalies/incorrect
           (:cognitect.anomalies/category (ex-data (thrown bad)))))))

(deftest on-cancel-registration
  (let [t (cancel/token)
        calls (atom [])
        unregister-a (cancel/on-cancel t #(swap! calls conj [:a %]))
        unregister-b (cancel/on-cancel t #(swap! calls conj [:b %]))
        _ (cancel/on-cancel t (fn [_] (throw (IllegalStateException. "ignored"))))
        _ (cancel/on-cancel t #(swap! calls conj [:c %]))]
    (is (true? (unregister-a)))
    (is (false? (unregister-a)))
    (cancel/cancel! t)
    (is (= [:b :c] (mapv first @calls)))
    (is (apply identical? (map second @calls)))
    (is (false? (unregister-b)))
    (testing "registering after cancellation runs the callback at once"
      (let [late (atom nil)
            unregister (cancel/on-cancel t #(reset! late %))]
        (is (identical? (second (first @calls)) @late))
        (is (false? (unregister)))))))

(deftest callback-errors-reach-the-handler
  (let [t (cancel/token)
        seen (atom [])
        boom (IllegalStateException. "boom")
        previous (cancel/set-callback-error-handler!
                  (fn [e reason]
                    (swap! seen conj [e reason])
                    (throw (RuntimeException. "handler failures are ignored"))))]
    (try
      (cancel/on-cancel t (fn [_] (throw boom)))
      (cancel/on-cancel t #(swap! seen conj [:after %]))
      (cancel/cancel! t)
      (let [[[e reason] [label after-reason]] @seen]
        (is (identical? boom e))
        (is (= :after label))
        (is (identical? reason after-reason)))
      (finally (cancel/set-callback-error-handler! previous)))))
