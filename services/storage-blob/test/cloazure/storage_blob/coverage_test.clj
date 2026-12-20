(ns cloazure.storage-blob.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.storage-blob.fixture :as fixture]))

(defn- lifecycle-operations []
  (let [forms (binding [*read-eval* false]
                (read-string
                 (str "(" (slurp "services/storage-blob/test/cloazure/storage_blob/pilot_test.clj") ")")))
        scenario (some #(when (and (seq? %) (= 'lifecycle (second %))) %) forms)]
    (into #{}
          (keep (fn [form]
                  (cond
                    (map? form) (:op form)
                    (and (seq? form) (= 'response (first form))) (nth form 2))))
          (tree-seq coll? seq scenario))))

(deftest declared-operations-match-the-live-scenario
  (let [declared (edn/read-string (slurp "services/storage-blob/live-coverage.edn"))
        ops (set (keys (:operations (fixture/descriptor))))]
    (is (seq declared))
    (is (= #{} (set/difference declared ops)))
    (is (= declared (lifecycle-operations)))
    (is (= #{} (set/difference (guide/ops "docs/services/storage-blob.md") declared)))))
