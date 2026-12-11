(ns cloazure.descriptor-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.descriptor]))

(set! *warn-on-reflection* true)

(deftest namespace-loads
  (is (string? (:doc (meta (find-ns 'cloazure.descriptor))))))
