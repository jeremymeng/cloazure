(ns cloazure.storage-queue.guide-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.identity :as identity]
            [cloazure.storage-queue.fixture :as fixture]))

(deftest ^:live queue-storage-guide
  (fixture/with-account
    (fn [{:keys [endpoint credential]}]
      (with-redefs [identity/azure-cli-credential (constantly credential)]
        (is (guide/run "docs/services/storage-queue.md"
                       {"https://my-account.queue.core.windows.net" endpoint}))))))
