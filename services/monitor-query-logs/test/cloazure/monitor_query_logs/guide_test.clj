(ns cloazure.monitor-query-logs.guide-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.identity :as identity]
            [cloazure.monitor-query-logs.fixture :as fixture]))

(deftest ^:live logs-query-guide
  (fixture/with-workspace
    (fn [{:keys [workspace-id resource-id credential]}]
      (with-redefs [identity/azure-cli-credential (constantly credential)]
        (is (guide/run "docs/services/monitor-query-logs.md"
                       {"00000000-0000-0000-0000-000000000000" workspace-id
                        "/subscriptions/my-subscription/resourceGroups/my-group/providers/Microsoft.OperationalInsights/workspaces/my-workspace"
                        resource-id}))))))
