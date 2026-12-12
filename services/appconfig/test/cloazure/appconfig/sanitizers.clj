(ns cloazure.appconfig.sanitizers
  "Recording options for the App Configuration pilot (ADR 0029 decision 8).
   They replace four central test-proxy sanitizers with allow-lists that keep
   only synthetic pilot values on the redacted store host.")

(defn- sanitizer [type body] {:Name type :Body body})

(defn- allow-only
  "Replaces a JSON value with Sanitized unless the whole value matches pattern."
  [json-path pattern]
  (sanitizer "BodyKeySanitizer"
             {:jsonPath json-path :regex (str "(?s)\\A(?!" pattern "\\z).*\\z") :value "Sanitized"}))

(def recording-options
  {:sanitizers
   [(sanitizer "GeneralRegexSanitizer"
               {:regex "(?i)[a-z0-9-]+(?=\\.azconfig\\.io)" :value "sanitized-store"})
    (sanitizer "HeaderRegexSanitizer"
               {:key "Operation-Location"
                :regex "(?s)\\A(?!https://sanitized-store\\.azconfig\\.io/operations\\?snapshot=pilot-[a-z0-9-]+&api-version=[a-z0-9-]+\\z).*\\z"
                :value "Sanitized"})
    (allow-only "$.key" "pilot/[a-z0-9/-]+")
    (allow-only "$..name" "pilot[a-z0-9/-]*")
    (allow-only "$..etag" "[A-Za-z0-9_-]{1,64}")]
   ;; Operation-Location, $.key, $..etag and $..name (ADR 0020 amendment).
   :remove-sanitizers ["AZSDK2030" "AZSDK3447" "AZSDK3490" "AZSDK3493"]})
