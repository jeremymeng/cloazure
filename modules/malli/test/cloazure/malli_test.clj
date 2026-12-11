(ns cloazure.malli-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.malli]))

(set! *warn-on-reflection* true)

(deftest namespace-loads
  (is (string? (:doc (meta (find-ns 'cloazure.malli))))))
