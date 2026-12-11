(ns cloazure.http.jdk-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.http.jdk]))

(set! *warn-on-reflection* true)

(deftest namespace-loads
  (is (string? (:doc (meta (find-ns 'cloazure.http.jdk))))))
