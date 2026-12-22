(ns cloazure.monitor-query-metrics.guide-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.identity :as identity]
            [cloazure.monitor-query-metrics.fixture :as fixture]))

(deftest ^:live metrics-query-guide
  (fixture/with-account
    (fn [{:keys [endpoint resource-id credential]}]
      (with-redefs [identity/azure-cli-credential (constantly credential)]
        (is (guide/run "docs/services/monitor-query-metrics.md"
                       {"https://eastus.metrics.monitor.azure.com" endpoint
                        "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/my-group/providers/Microsoft.Storage/storageAccounts/myaccount"
                        resource-id}))))))
