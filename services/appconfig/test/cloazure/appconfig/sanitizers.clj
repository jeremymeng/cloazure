(ns cloazure.appconfig.sanitizers
  "Recording options for the App Configuration pilot (ADR 0029 decision 8).
   They replace four central test-proxy sanitizers with allow-lists that keep
   only synthetic pilot values on the redacted store host."
  (:require [cloazure.test :as ct]))

(defn- allow-only
  "Replaces a JSON value with Sanitized unless the whole value matches pattern."
  [json-path pattern]
  (ct/body-key-sanitizer {:json-path json-path :regex (ct/allow-only-regex pattern)}))

(def recording-options
  "Scoped test-proxy configuration for the App Configuration lifecycle test."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)[a-z0-9-]+(?=\\.azconfig\\.io)" :value "sanitized-store"})
    (ct/header-regex-sanitizer
     {:key "Operation-Location"
      :regex (ct/allow-only-regex
              "https://sanitized-store\\.azconfig\\.io/operations\\?snapshot=pilot-[a-z0-9-]+&api-version=[a-z0-9-]+")})
    (allow-only "$.key" "pilot/[a-z0-9/-]+")
    (allow-only "$..name" "pilot[a-z0-9/-]*")
    (allow-only "$..etag" "[A-Za-z0-9_-]{1,64}")]
   ;; Operation-Location, $.key, $..etag and $..name (ADR 0020 amendment).
   :remove-sanitizers ["AZSDK2030" "AZSDK3447" "AZSDK3490" "AZSDK3493"]})
