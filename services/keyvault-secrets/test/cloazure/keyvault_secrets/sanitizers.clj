(ns cloazure.keyvault-secrets.sanitizers
  "Recording options for the Key Vault Secrets pilot (services/keyvault-secrets/ADR.md,
   ADR 0020 Key Vault and per-service sanitizer removal amendments)."
  (:require [cloazure.test :as ct]))

(def recording-options
  "Scoped test-proxy configuration for the Key Vault lifecycle test."
  {:sanitizers
   [;; The backup and restore wire field is "value", but its TypeRef is base64url.
    ;; Keep the defaults and replace that already-redacted field with one zero byte.
    (ct/body-key-sanitizer
     {:json-path "$.value" :value "AA"
      :condition {:uri-regex "/secrets/(?:[^/?]+/backup|restore)(?:\\?|$)"}})
    (ct/remove-header-sanitizer {:headers ["x-ms-keyvault-network-info"]})
    ;; Keeps only host-redacted synthetic pilot- secret IDs and versions.
    (ct/body-key-sanitizer
     {:json-path "$..id"
      :regex (ct/allow-only-regex
              "https://sanitized-vault\\.vault\\.azure\\.net(?::443)?/secrets/pilot-[a-z0-9-]+(?:/[a-f0-9]{32})?")})]
   ;; $..id: versioned IDs must replay (ADR 0020 Key Vault amendment).
   :remove-sanitizers ["AZSDK3430"]})
