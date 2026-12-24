(ns cloazure.keyvault-certificates.guide-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.identity :as identity]
            [cloazure.keyvault-certificates.fixture :as fixture]))

(deftest ^:live key-vault-certificates-guide
  (fixture/with-vault
    (fn [{:keys [endpoint credential]}]
      (with-redefs [identity/azure-cli-credential (constantly credential)]
        (is (guide/run "docs/services/keyvault-certificates.md"
                       {"https://my-vault.vault.azure.net" endpoint}))))))
