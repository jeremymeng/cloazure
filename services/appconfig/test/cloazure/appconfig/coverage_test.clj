(ns cloazure.appconfig.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.appconfig.fixture :as fixture])
  (:import (java.io PushbackReader)))

(set! *warn-on-reflection* true)

(defn- live-test-forms
  "^:live deftests and the top-level defns they call by name, such as the
   scenario functions they share with the playback tests."
  [forms]
  (let [live (filter #(and (seq? %) (= 'deftest (first %)) (:live (meta (second %)))) forms)
        called (into #{} (comp (mapcat #(tree-seq coll? seq %)) (filter symbol?)) live)]
    (concat live (filter #(and (seq? %) ('#{defn defn-} (first %)) (called (second %))) forms))))

(defn- live-operations []
  (let [source (io/file "services" "appconfig" "test" "cloazure" "appconfig" "pilot_test.clj")]
    (if (.isFile source)
      (with-open [reader (PushbackReader. (io/reader source))]
        (binding [*read-eval* false]
          (into #{}
                (comp (mapcat #(tree-seq coll? seq (drop 2 %)))
                      (keep #(when (map? %) (:op %))))
                (live-test-forms (take-while #(not= ::eof %)
                                             (repeatedly #(read {:eof ::eof} reader)))))))
      #{})))

(deftest declared-operations-have-live-tests
  (let [declared (edn/read-string (slurp (io/file "services" "appconfig" "live-coverage.edn")))]
    (is (= (set (keys (:operations (fixture/descriptor)))) declared)
        "The pilot covers the complete App Configuration 2026-04-01 descriptor")
    (is (= #{} (set/difference declared (live-operations)))
        "Each in-scope operation must appear as :op inside a ^:live test")))
