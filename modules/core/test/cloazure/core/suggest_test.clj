(ns cloazure.core.suggest-test
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.suggest :as suggest]
            [clojure.test :refer [deftest is]]))

(set! *warn-on-reflection* true)

(deftest distance
  (is (= 0 (suggest/distance "abc" "abc")))
  (is (= 1 (suggest/distance "get-secret" "get-secrte")) "a transposition costs one edit")
  (is (= 3 (suggest/distance "kitten" "sitting"))))

(deftest suggestions
  (let [ops [:get-secret :set-secret :delete-secret :list-secrets :purge-deleted-secret]]
    (is (= [:get-secret :set-secret] (suggest/suggestions :bet-secret ops)) "ties are kept, in name order")
    (is (= [:get-secret] (suggest/suggestions "get-secrte" ops)) "only the closest; string input")
    (is (= [:get-secret] (suggest/suggestions :Get-Secret ops)) "case-insensitive")
    (is (= [] (suggest/suggestions :bogus ops)) "a far-off name gets no suggestion")
    (is (= [] (suggest/suggestions 42 ops))))
  (is (= [:a :b :c] (suggest/suggestions :x [:d :c :b :a])) "at most three")
  (is (= [] (suggest/suggestions :abc [:xyz])) "short names allow one edit"))

(deftest hint-and-data
  (is (= "; did you mean :a or :b?" (suggest/hint [:a :b])))
  (is (= "" (suggest/hint [])))
  (is (nil? (suggest/data [])))
  (is (= {:cloazure/suggestions [:a]} (suggest/data [:a]))))

(deftest check-keys-suggests
  (let [e (try (anomaly/check-keys! {:endpiont "x"} #{:endpoint :credential} "client option")
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= "Unknown client option keys [:endpiont]; expected some of [:credential :endpoint]; did you mean :endpoint?"
           (ex-message e)))
    (is (= [:endpoint] (:cloazure/suggestions (ex-data e)))))
  (let [e (try (anomaly/check-keys! {:zzz 1} #{:endpoint} "client option")
               (catch clojure.lang.ExceptionInfo e e))]
    (is (not (contains? (ex-data e) :cloazure/suggestions)))))
