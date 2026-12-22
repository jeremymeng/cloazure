(ns cloazure.monitor-query-metrics.sanitizers
  (:require [cloazure.test :as ct])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)))

(def playback-endpoint
  "Regional endpoint used by the sanitized recording."
  "https://sanitizedregion.metrics.monitor.azure.com")

(def playback-group
  "Resource group name used by the sanitized recording."
  "cloazure-test-monitor-metrics-sanitized")

(def playback-account
  "Storage account name used by the sanitized recording."
  "sanitizedaccount")

(def playback-window
  "Query window the playback test sends; the recording's windows are
   rewritten to it, since live runs query relative to the current time."
  {:start-time "2026-01-01T00:00:00Z" :end-time "2026-01-01T03:00:00Z"})

(defn- encoded [s]
  (URLEncoder/encode ^String s StandardCharsets/UTF_8))

(def recording-options
  "Redacts the region, the random resource group and account names, and the
   query window. The default GUID sanitizer covers the subscription ID."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)[a-z0-9]+(?=\\.metrics\\.monitor\\.azure\\.com)" :value "sanitizedregion"})
    (ct/general-regex-sanitizer
     {:regex "(?i)cloazure-test-monitor-metrics-[a-z0-9]+" :value playback-group})
    (ct/general-regex-sanitizer
     {:regex "(?i)cloazuremq[a-z0-9]+" :value playback-account})
    (ct/general-regex-sanitizer
     {:regex "(?<=[?&]starttime=)[^&#]+" :value (encoded (:start-time playback-window))})
    (ct/general-regex-sanitizer
     {:regex "(?<=[?&]endtime=)[^&#]+" :value (encoded (:end-time playback-window))})]})
