(ns cloazure.client-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.client]))

(set! *warn-on-reflection* true)

(deftest namespace-loads
  (is (string? (:doc (meta (find-ns 'cloazure.client))))))
