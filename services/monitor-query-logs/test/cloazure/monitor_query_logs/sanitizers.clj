(ns cloazure.monitor-query-logs.sanitizers
  (:require [cloazure.test :as ct]))

(def playback-group
  "Resource group name used by the sanitized recording."
  "cloazure-test-monitor-logs-sanitized")

(def playback-workspace
  "Workspace name used by the sanitized recording."
  "sanitizedworkspace")

(def recording-options
  "Redacts the random resource group and workspace names. The default GUID
   sanitizer already covers the workspace and subscription IDs."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)cloazure-test-monitor-logs-[a-z0-9]+" :value playback-group})
    (ct/general-regex-sanitizer
     {:regex "(?i)cloazurelaw[a-z0-9]+" :value playback-workspace})]})
