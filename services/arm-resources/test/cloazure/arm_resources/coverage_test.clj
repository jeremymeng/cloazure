(ns cloazure.arm-resources.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.arm-resources.fixture :as fixture])
  (:import (java.io PushbackReader)))

(set! *warn-on-reflection* true)

(defn- live-operations []
  (with-open [reader (PushbackReader. (io/reader (io/file "services" "arm-resources" "test" "cloazure"
                                                          "arm_resources" "pilot_test.clj")))]
    (binding [*read-eval* false]
      (into #{}
            (comp (filter #(and (seq? %) (= 'deftest (first %)) (:live (meta (second %)))))
                  (mapcat #(tree-seq coll? seq (drop 2 %)))
                  (keep #(when (map? %) (:op %))))
            (take-while #(not= ::eof %) (repeatedly #(read {:eof ::eof} reader)))))))

(deftest declared-operations-have-live-tests
  (let [declared (edn/read-string (slurp (io/file "services" "arm-resources" "live-coverage.edn")))
        available (set (keys (:operations (fixture/descriptor))))]
    (is (seq declared))
    (is (= #{} (set/difference declared available)) "Scope must name real descriptor operations")
    (is (= #{} (set/difference declared (live-operations))) "Each operation needs a ^:live test reference")))
