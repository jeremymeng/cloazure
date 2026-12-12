(ns cloazure.keyvault-secrets.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.descriptor.load :as load])
  (:import (java.io PushbackReader)))

(set! *warn-on-reflection* true)

(defn- live-operations []
  (let [source (io/file "services" "keyvault-secrets" "test" "cloazure"
                        "keyvault_secrets" "pilot_test.clj")]
    (if (.isFile source)
      (with-open [reader (PushbackReader. (io/reader source))]
        (binding [*read-eval* false]
          (into #{}
                (comp (filter #(and (seq? %) (= 'deftest (first %))
                                    (:live (meta (second %)))))
                      (mapcat #(tree-seq coll? seq (drop 2 %)))
                      (keep #(when (map? %) (:op %))))
                (take-while #(not= ::eof %)
                            (repeatedly #(read {:eof ::eof} reader))))))
      #{})))

(deftest declared-operations-have-live-tests
  (let [declared (edn/read-string (slurp (io/file "services" "keyvault-secrets" "live-coverage.edn")))
        descriptor (load/from-file (io/file "emitter" "test" "goldens" "descriptors"
                                            "keyvault.secrets" "7.6.json"))]
    (is (= (set (keys (:operations descriptor))) declared)
        "The pilot covers the complete Key Vault Secrets 7.6 descriptor")
    (is (= #{} (set/difference declared (live-operations)))
        "Each in-scope operation must appear as :op inside a ^:live test")))
