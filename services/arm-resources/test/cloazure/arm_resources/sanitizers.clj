(ns cloazure.arm-resources.sanitizers
  (:require [clojure.string :as str]))

(def ^:private zero-guid "00000000-0000-0000-0000-000000000000")

(def polling-url
  "Synthetic replacement for the signed Location and its matching poll requests."
  (str "https://management.azure.com/subscriptions/" zero-guid
       "/operationresults/arm-pilot-delete?api-version=2025-04-01"))

(def ^:private live-poll-pattern
  (str "(?i)https://(?:[a-z0-9-]+\\.)+azure\\.com(?::443)?/subscriptions/"
       "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
       "/operationresults/[^/?\\s\"'<>]+\\?[^\\s\"'<>]+"))

(def continuation-pattern
  "Captures an opaque cursor in a URI or a JSON-escaped nextLink."
  (str "(?i)(?:[?&]|\\\\u0026)(?:\\$|%24|\\\\u0024)?skiptoken="
       "(?<token>[^&\\s\"'<>]+?)(?=&|\\\\u0026|[\\s\"'<>]|\\z)"))

(def recording-options
  "Scoped test-proxy configuration for the ARM lifecycle test; see ADR.md."
  {:sanitizers
   [{:Name "GeneralRegexSanitizer"
     :Body {:regex live-poll-pattern :value polling-url}}
    {:Name "HeaderRegexSanitizer"
     :Body {:key "Location"
            :regex (str "\\A(?!" (str/escape polling-url {\. "\\." \? "\\?"}) "\\z)[\\s\\S]*\\z")
            :value "Sanitized"}}
    {:Name "HeaderRegexSanitizer"
     :Body {:key "Retry-After" :value "0"}}
    {:Name "GeneralRegexSanitizer"
     :Body {:regex continuation-pattern :groupForReplace "token" :value "Sanitized"}}]
   ;; Allow only sanitized ARM delete polling URLs in place of example.com.
   :remove-sanitizers ["AZSDK2003"]})
