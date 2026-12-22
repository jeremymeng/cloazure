(ns cloazure.storage-blob.guide-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.identity :as identity]
            [cloazure.storage-blob.fixture :as fixture]))

(deftest ^:live blob-guide
  (fixture/with-account
    (fn [{:keys [endpoint credential]}]
      (with-redefs [identity/azure-cli-credential (constantly credential)]
        (is (guide/run "docs/services/storage-blob.md"
                       {"https://my-account.blob.core.windows.net" endpoint}))))))
