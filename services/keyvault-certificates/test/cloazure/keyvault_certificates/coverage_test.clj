(ns cloazure.keyvault-certificates.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.keyvault-certificates.fixture :as fixture])
  (:import (java.io PushbackReader)))

(defn- live-operations []
  (with-open [reader (PushbackReader.
                      (io/reader (io/file "services" "keyvault-certificates" "test" "cloazure"
                                          "keyvault_certificates" "pilot_test.clj")))]
    (binding [*read-eval* false]
      (let [forms (vec (take-while #(not= ::eof %) (repeatedly #(read {:eof ::eof} reader))))
            live (filter #(and (seq? %) (= 'deftest (first %)) (:live (meta (second %)))) forms)
            helpers (into {} (keep #(when (and (seq? %) (= 'defn- (first %)))
                                      [(second %) %])) forms)]
        (loop [visited #{} forms live ops #{}]
          (let [nodes (mapcat #(tree-seq coll? seq %) forms)
                called (into #{} (filter #(and (symbol? %) (contains? helpers %))) nodes)
                next-helpers (set/difference called visited)
                ops (into ops (keep #(when (map? %) (:op %))) nodes)]
            (if (seq next-helpers)
              (recur (into visited next-helpers) (map helpers next-helpers) ops)
              ops)))))))

(deftest live-scenario-and-guide-use-the-published-contract
  (let [declared (edn/read-string (slurp "services/keyvault-certificates/live-coverage.edn"))
        {:keys [auth operations]} (fixture/descriptor)]
    (is (= ["https://vault.azure.net/.default"] (get-in auth [0 :scopes])))
    (is (nil? (get-in operations [:create-certificate :lro]))
        "The guide polls the pending operation's body instead of using the generic LRO engine")
    (is (= declared (live-operations)))
    (is (= declared (guide/ops "docs/services/keyvault-certificates.md")))
    (is (every? #(contains? operations %) declared))))
