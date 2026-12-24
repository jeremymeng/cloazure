(ns cloazure.keyvault-keys.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.keyvault-keys.fixture :as fixture])
  (:import (java.io PushbackReader)))

(defn- live-operations []
  (with-open [reader (PushbackReader.
                      (io/reader (io/file "services" "keyvault-keys" "test" "cloazure"
                                          "keyvault_keys" "pilot_test.clj")))]
    (binding [*read-eval* false]
      (let [forms (vec (take-while #(not= ::eof %) (repeatedly #(read {:eof ::eof} reader))))
            live (filter #(and (seq? %) (= 'deftest (first %)) (:live (meta (second %)))) forms)
            called (into #{} (comp (mapcat #(tree-seq coll? seq %)) (filter symbol?)) live)
            scenarios (filter #(and (seq? %) (= 'defn- (first %)) (called (second %))) forms)]
        (into #{}
              (comp (mapcat #(tree-seq coll? seq %)) (keep #(when (map? %) (:op %))))
              (concat live scenarios))))))

(deftest live-scenario-and-guide-use-the-pinned-contract
  (let [declared (edn/read-string (slurp (io/file "services" "keyvault-keys" "live-coverage.edn")))
        descriptor (fixture/descriptor)
        ops (set (keys (:operations descriptor)))]
    (is (= ["https://vault.azure.net/.default"] (get-in descriptor [:auth 0 :scopes])))
    (is (seq declared))
    (is (= #{} (set/difference declared ops)))
    (is (= declared (live-operations)))
    (is (= #{} (set/difference (guide/ops "docs/services/keyvault-keys.md") ops)))))
