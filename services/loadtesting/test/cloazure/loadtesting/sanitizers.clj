(ns cloazure.loadtesting.sanitizers
  "Recording options for the Load Testing pilot (services/loadtesting/README.md).
   They add to the central test-proxy sanitizers and remove none."
  (:require [cloazure.test :as ct]))

(def playback-host
  "Data-plane host the recording keeps in place of the live resource's host."
  "sanitized.cnt-prod.loadtesting.azure.com")

(def recording-options
  "Options for ct/call-with-recording in record and playback modes."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)[a-z0-9.-]+\\.cnt-prod\\.loadtesting\\.azure\\.com" :value playback-host})
    ;; The signed-in principal's name or e-mail address.
    (ct/body-key-sanitizer {:json-path "$..createdBy"})
    (ct/body-key-sanitizer {:json-path "$..lastModifiedBy"})]})
