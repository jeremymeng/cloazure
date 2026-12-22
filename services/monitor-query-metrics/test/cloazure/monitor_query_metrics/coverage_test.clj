(ns cloazure.monitor-query-metrics.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.monitor-query-metrics.fixture :as fixture])
  (:import (java.io PushbackReader)))

(set! *warn-on-reflection* true)

(defn- live-operations []
  (with-open [reader (PushbackReader.
                      (io/reader (io/file "services" "monitor-query-metrics" "test" "cloazure"
                                          "monitor_query_metrics" "pilot_test.clj")))]
    (binding [*read-eval* false]
      (let [forms (vec (take-while #(not= ::eof %) (repeatedly #(read {:eof ::eof} reader))))
            live (filter #(and (seq? %) (= 'deftest (first %)) (:live (meta (second %)))) forms)
            called (into #{} (comp (mapcat #(tree-seq coll? seq %)) (filter symbol?)) live)
            scenarios (filter #(and (seq? %) (= 'defn- (first %)) (called (second %))) forms)]
        (into #{}
              (comp (mapcat #(tree-seq coll? seq %))
                    (keep #(when (map? %) (:op %))))
              (concat live scenarios))))))

(deftest declared-operations-have-live-tests
  (let [declared (edn/read-string (slurp (io/file "services" "monitor-query-metrics" "live-coverage.edn")))
        ops (set (keys (:operations (fixture/descriptor))))]
    (is (seq declared))
    (is (= #{} (set/difference declared ops)) "The released descriptor defines every in-scope operation")
    (is (= declared (live-operations)) "The live scenario exercises exactly the declared scope")))

(deftest guide-operations-are-in-the-released-descriptor
  (let [ops (set (keys (:operations (fixture/descriptor))))]
    (is (= #{} (set/difference (guide/ops "docs/services/monitor-query-metrics.md") ops)))))
