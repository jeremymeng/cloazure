(ns cloazure.monitor-query-logs.sanitizers
  (:require [cloazure.test :as ct]))

(def playback-group
  "Resource group name used by the sanitized recording."
  "cloazure-test-monitor-logs-sanitized")

(def playback-workspace
  "Workspace name used by the sanitized recording."
  "sanitizedworkspace")

(defn- allow-only
  "Replaces a JSON value with Sanitized unless the whole value matches pattern."
  [json-path pattern]
  (ct/body-key-sanitizer {:json-path json-path :regex (ct/allow-only-regex pattern)}))

(def recording-options
  "Redacts the random resource group and workspace names. The default GUID
   sanitizer already covers the workspace and subscription IDs. Table and
   column names and batch request IDs are synthetic, so they replay as-is."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)cloazure-test-monitor-logs-[a-z0-9]+" :value playback-group})
    (ct/general-regex-sanitizer
     {:regex "(?i)cloazurelaw[a-z0-9]+" :value playback-workspace})
    (allow-only "$..name" "PrimaryResult|answer|name|at|x")
    (allow-only "$..id" "ok|invalid")]
   ;; $..id and $..name (ADR 0020 per-service sanitizer removal amendment).
   :remove-sanitizers ["AZSDK3430" "AZSDK3493"]})
