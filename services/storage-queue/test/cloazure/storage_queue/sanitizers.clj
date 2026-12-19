(ns cloazure.storage-queue.sanitizers
  (:require [cloazure.test :as ct]))

(def playback-endpoint
  "Account endpoint used by the sanitized recording."
  "https://sanitizedqueue.queue.core.windows.net")

(def recording-options
  "Redacts Queue hosts and receipts consistently across responses and follow-up requests."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)[a-z0-9]+(?=\\.queue\\.core\\.windows\\.net)" :value "sanitizedqueue"})
    (ct/general-regex-sanitizer
     {:regex "(?<=<PopReceipt>)[^<]+" :value "sanitized-receipt"})
    (ct/general-regex-sanitizer
     {:regex "(?i)(?<=popreceipt=)[^&#]+" :value "sanitized-receipt"})
    (ct/header-regex-sanitizer {:key "x-ms-popreceipt" :value "sanitized-receipt"})]})
