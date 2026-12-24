(ns cloazure.keyvault-certificates.sanitizers
  (:require [cloazure.test :as ct]))

(def playback-endpoint
  "The sanitized vault endpoint used during playback."
  "https://sanitized-vault.vault.azure.net")

(def certificate-id-pattern
  "Only the synthetic certificate's IDs may survive recording."
  "https://sanitized-vault\\.vault\\.azure\\.net(?::443)?/certificates/pilot-self-signed(?:/(?:pending|policy|[a-f0-9]{32}))?")

(def recording-options
  "Retains the synthetic public certificate, but not operation diagnostics or CSR bytes."
  {:sanitizers
   [(ct/remove-header-sanitizer {:headers ["x-ms-keyvault-network-info"
                                           "x-ms-keyvault-rbac-assignment-id"]})
    (ct/body-key-sanitizer {:json-path "$..id" :regex (ct/allow-only-regex certificate-id-pattern)})
    (ct/body-key-sanitizer {:json-path "$..csr" :value "AA"})
    (ct/body-key-sanitizer {:json-path "$..status_details"})
    (ct/body-key-sanitizer {:json-path "$..message"})]
   :remove-sanitizers ["AZSDK3430"]})
