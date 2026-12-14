(ns cloazure.contentsafety.sanitizers
  "Recording options for the Content Safety API-key test (ADR 0034). The
   mandatory cloazure.test defaults already redact the Ocp-Apim-Subscription-Key
   header; this adds the account host. No central sanitizer is removed."
  (:require [cloazure.test :as ct]))

(def recording-options
  "Replaces the account subdomain with `sanitized-account`."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)[a-z0-9-]+(?=\\.cognitiveservices\\.azure\\.com)" :value "sanitized-account"})]})
