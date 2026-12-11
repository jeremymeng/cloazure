(ns cloazure.core-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.core]))

(set! *warn-on-reflection* true)

(deftest namespace-loads
  (is (string? (:doc (meta (find-ns 'cloazure.core))))))
