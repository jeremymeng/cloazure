(ns cloazure.otel-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.otel]))

(set! *warn-on-reflection* true)

(deftest namespace-loads
  (is (string? (:doc (meta (find-ns 'cloazure.otel))))))
