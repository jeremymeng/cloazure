(ns cloazure.contentsafety.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.contentsafety.fixture :as fixture])
  (:import (java.io PushbackReader)))

(set! *warn-on-reflection* true)

(defn- live-operations []
  (let [source (io/file "services" "contentsafety" "test" "cloazure" "contentsafety" "pilot_test.clj")]
    (with-open [reader (PushbackReader. (io/reader source))]
      (binding [*read-eval* false]
        (let [forms (vec (take-while #(not= ::eof %) (repeatedly #(read {:eof ::eof} reader))))]
          (into #{}
                (comp (mapcat #(tree-seq coll? seq %))
                      (keep #(when (map? %) (:op %))))
                forms))))))

(deftest declared-operations-have-live-tests
  (let [declared (edn/read-string (slurp (io/file "services" "contentsafety" "live-coverage.edn")))]
    (is (= (set (keys (:operations (fixture/descriptor)))) declared)
        "The test-only descriptor contains exactly the operations under test")
    (is (= #{} (set/difference declared (live-operations))))))
