(ns cloazure.storage-fileshare.guide-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.identity :as identity]
            [cloazure.storage-fileshare.fixture :as fixture]))

(deftest ^:live file-share-guide
  (fixture/with-account
    (fn [{:keys [endpoint credential]}]
      (with-redefs [identity/azure-cli-credential (constantly credential)]
        (is (guide/run "docs/services/storage-fileshare.md"
                       {"https://my-account.file.core.windows.net" endpoint}))))))
