(ns cloazure.loadtesting.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.loadtesting.fixture :as fixture])
  (:import (java.io PushbackReader)))

(set! *warn-on-reflection* true)

(defn- live-operations []
  (let [source (io/file "services" "loadtesting" "test" "cloazure" "loadtesting" "pilot_test.clj")]
    (with-open [reader (PushbackReader. (io/reader source))]
      (binding [*read-eval* false]
        (into #{}
              (comp (filter #(and (seq? %) (= 'deftest (first %))
                                  (:live (meta (second %)))))
                    (mapcat #(tree-seq coll? seq (drop 2 %)))
                    (keep #(when (map? %) (:op %))))
              (take-while #(not= ::eof %)
                          (repeatedly #(read {:eof ::eof} reader))))))))

(deftest declared-operations-have-live-tests
  (let [declared (edn/read-string (slurp (io/file "services" "loadtesting" "live-coverage.edn")))
        descriptor (fixture/descriptor)
        available (set (keys (:operations descriptor)))]
    (is (seq declared))
    (is (= #{} (set/difference declared available)) "Scope must name real descriptor operations")
    (is (= #{} (set/difference declared (live-operations))) "Each operation needs a ^:live test reference")
    (is (= ["application/merge-patch+json"]
           (get-in descriptor [:operations :create-or-update-test :body :content-types]))
        "The pilot's PATCH must declare JSON Merge Patch")))
