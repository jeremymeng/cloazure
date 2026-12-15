(ns cloazure.keyvault-secrets.guide-test
  "Runs the Key Vault Secrets guide and the root README against a disposable
   vault, so their examples can't drift from the API (issue #108)."
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.keyvault-secrets.fixture :as fixture]))

(set! *warn-on-reflection* true)

(deftest ^:live key-vault-guide-and-readme
  (fixture/with-vault
    (fn [{:keys [endpoint subscription group]}]
      (let [placeholders {"https://my-vault.vault.azure.net" endpoint}]
        ;; The guide lists every secret in the vault, so it runs first.
        (is (guide/run "docs/services/keyvault-secrets.md" placeholders))
        ;; The README's ARM example reads the fixture's own resource group.
        (is (guide/run "README.md" (assoc placeholders
                                          "00000000-0000-0000-0000-000000000000" subscription
                                          "my-resource-group" group)))))))
