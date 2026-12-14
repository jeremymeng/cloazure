(ns cloazure.loadtesting.guide-test
  "Runs the Load Testing guide against a disposable Load Testing resource, so
   its examples can't drift from the API (issue #108)."
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.loadtesting.fixture :as fixture]))

(set! *warn-on-reflection* true)

(deftest ^:live load-testing-guide
  (fixture/with-resource
    (fn [{:keys [endpoint]}]
      (is (guide/run "docs/services/loadtesting.md"
                     {"0123abcd-0000-0000-0000-000000000000.westus2.cnt-prod.loadtesting.azure.com" endpoint
                      "path/to/sample.jmx" "docs/services/loadtesting-sample.jmx"})))))
