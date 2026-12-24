(ns cloazure.keyvault-keys.guide-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.identity :as identity]
            [cloazure.keyvault-keys.fixture :as fixture]))

(deftest ^:live key-vault-keys-guide
  (fixture/with-vault
    (fn [{:keys [endpoint credential]}]
      (with-redefs [identity/azure-cli-credential (constantly credential)]
        (is (guide/run "docs/services/keyvault-keys.md"
                       {"https://my-vault.vault.azure.net" endpoint}))))))
