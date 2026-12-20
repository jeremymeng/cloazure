(ns cloazure.storage-datalake.guide-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.identity :as identity]
            [cloazure.storage-datalake.fixture :as fixture]))

(deftest ^:live datalake-guide
  (fixture/with-account
    (fn [{:keys [endpoint credential]}]
      (with-redefs [identity/azure-cli-credential (constantly credential)]
        (is (guide/run "docs/services/storage-datalake.md"
                       {"https://my-account.dfs.core.windows.net" endpoint}))))))
