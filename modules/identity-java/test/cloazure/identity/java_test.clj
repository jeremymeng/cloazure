(ns cloazure.identity.java-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.identity.java]))

(set! *warn-on-reflection* true)

(deftest namespace-loads
  (is (string? (:doc (meta (find-ns 'cloazure.identity.java))))))
