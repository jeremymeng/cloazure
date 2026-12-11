(ns cloazure.test-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.test]))

(set! *warn-on-reflection* true)

(deftest namespace-loads
  (is (string? (:doc (meta (find-ns 'cloazure.test))))))
