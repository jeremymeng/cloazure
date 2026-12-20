(ns cloazure.storage-blob.sanitizers
  (:require [cloazure.test :as ct]))

(def playback-endpoint
  "Account endpoint used by the sanitized recording."
  "https://sanitizedblobs.blob.core.windows.net")

(def recording-options
  "Redacts the account host and opaque continuation markers."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)[a-z0-9]+(?=\\.blob\\.core\\.windows\\.net)" :value "sanitizedblobs"})
    (ct/general-regex-sanitizer {:regex "(?<=<NextMarker>|<Marker>)[^<]+" :value "sanitized-marker"})
    (ct/general-regex-sanitizer {:regex "(?i)(?<=marker=)[^&#]+" :value "sanitized-marker"})]})
