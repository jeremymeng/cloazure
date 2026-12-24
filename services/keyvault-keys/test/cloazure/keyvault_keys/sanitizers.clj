(ns cloazure.keyvault-keys.sanitizers
  (:require [cloazure.test :as ct]))

(def playback-endpoint
  "The sanitized vault endpoint used during playback."
  "https://sanitized-vault.vault.azure.net")

(def recording-options
  "Retains only synthetic key IDs and replayable replacements for signing bytes."
  {:sanitizers
   [(ct/remove-header-sanitizer {:headers ["x-ms-keyvault-network-info"]})
    (ct/body-key-sanitizer
     {:json-path "$..kid"
      :regex (ct/allow-only-regex
              "https://sanitized-vault\\.vault\\.azure\\.net(?::443)?/keys/pilot-(?:primary|secondary)(?:/[a-f0-9]{32})?")})
    (ct/body-key-sanitizer
     {:json-path ct/non-boolean-value-path :value "AA"
      :condition {:uri-regex "/(?:sign|verify)(?:\\?|$)"}})
    (ct/body-key-sanitizer
     {:json-path "$.digest" :value "AA"
      :condition {:uri-regex "/verify(?:\\?|$)"}})]})
