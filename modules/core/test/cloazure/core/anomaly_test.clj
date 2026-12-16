(ns cloazure.core.anomaly-test
  (:require [cloazure.core.anomaly :as anomaly]
            [clojure.test :refer [deftest is testing]]))

(set! *warn-on-reflection* true)

(deftest status-categories
  (testing "Explicit HTTP error categories"
    (doseq [[status category] {400 :cognitect.anomalies/incorrect
                               401 :cognitect.anomalies/forbidden
                               403 :cognitect.anomalies/forbidden
                               404 :cognitect.anomalies/not-found
                               408 :cognitect.anomalies/unavailable
                               409 :cognitect.anomalies/conflict
                               412 :cognitect.anomalies/conflict
                               422 :cognitect.anomalies/incorrect
                               429 :cognitect.anomalies/busy
                               501 :cognitect.anomalies/unsupported
                               503 :cognitect.anomalies/busy}]
      (is (= category (anomaly/status->category status)) (str "HTTP " status))))
  (testing "Only 2xx are uncategorized"
    (doseq [status [200 204 299]]
      (is (nil? (anomaly/status->category status)) (str "HTTP " status))))
  (testing "Other client errors are incorrect; other failures are faults"
    (doseq [status [405 499]]
      (is (= :cognitect.anomalies/incorrect (anomaly/status->category status)) (str "HTTP " status)))
    (doseq [status [100 199 300 399 500 502 599 600 nil "200"]]
      (is (= :cognitect.anomalies/fault (anomaly/status->category status)) (pr-str status)))))

(deftest check-options-failure-function
  (let [rules [[:a string? ":a must be a string"]
               [:b boolean? ":b must be a boolean"]]
        caught (fn [options]
                 (try (anomaly/check-options! options rules
                                              (fn [message k value]
                                                (anomaly/incorrect! message {::key k ::value value})))
                      nil
                      (catch clojure.lang.ExceptionInfo e (ex-data e))))]
    (is (nil? (caught {:a "x" :b nil})))
    (is (= {:cognitect.anomalies/category :cognitect.anomalies/incorrect
            :cognitect.anomalies/message ":b must be a boolean"
            ::key :b
            ::value "no"}
           (caught {:a "x" :b "no"})))
    (is (= :a (::key (caught {:a 1 :b "no"}))) "the first invalid rule wins")))
