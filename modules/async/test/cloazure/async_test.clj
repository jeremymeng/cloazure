(ns cloazure.async-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.async]))

(set! *warn-on-reflection* true)

(deftest namespace-loads
  (is (string? (:doc (meta (find-ns 'cloazure.async))))))
