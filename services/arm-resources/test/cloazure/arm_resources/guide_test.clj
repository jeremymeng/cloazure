(ns cloazure.arm-resources.guide-test
  "Runs the ARM Resources guide against a disposable resource group, so its
   examples can't drift from the API (issue #108)."
  (:require [clojure.test :refer [deftest is]]
            [cloazure.arm-resources.fixture :as fixture]
            [cloazure.client :as az]
            [cloazure.dev.guide :as guide]))

(set! *warn-on-reflection* true)

(defn- delete-if-present!
  "Deletes the guide's group if a failed run left it behind. The fixture
   checked that no group of this run-unique name existed before the run."
  [{:keys [subscription credential] {:keys [crud]} :groups}]
  (let [groups (-> (az/client {:descriptor (fixture/descriptor) :credential credential})
                   (az/with-defaults {:subscription-id subscription})
                   (az/sub-client :resource-groups))
        exists? #(az/exists? groups {:op :resource-groups-check-existence
                                     :request {:resource-group-name crud}})]
    (when (exists?)
      (az/wait (az/begin groups {:op :resource-groups-delete :request {:resource-group-name crud}})
               {:timeout-ms 1800000})
      (when (exists?)
        (throw (ex-info "The guide's resource group still exists after deletion" {}))))))

(deftest ^:live arm-resources-guide
  (fixture/with-resources
    (fn [{:keys [subscription] {:keys [crud]} :groups :as context}]
      (try
        (is (guide/run "docs/services/arm-resources.md"
                       {"00000000-0000-0000-0000-000000000000" subscription
                        "my-resource-group" crud
                        ;; Exercise the current emitter's descriptor before it is published.
                        "(descriptor/load-descriptor {:service \"arm.resources\" :api-version \"2025-04-01\"})"
                        "(cloazure.arm-resources.fixture/descriptor)"}))
        (finally
          (delete-if-present! context))))))
