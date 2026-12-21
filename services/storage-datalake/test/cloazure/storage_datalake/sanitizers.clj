(ns cloazure.storage-datalake.sanitizers
  (:require [cloazure.test :as ct]))

(def playback-endpoint
  "Account endpoint used by the sanitized recording."
  "https://sanitizedlake.dfs.core.windows.net")

(def recording-options
  "Redacts account hosts and opaque paging tokens in requests and responses."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)[a-z0-9]+(?=\\.(?:dfs|blob)\\.core\\.windows\\.net)" :value "sanitizedlake"})
    (ct/body-key-sanitizer
     {:json-path "$..name"
      :regex (ct/allow-only-regex "(?:pilot-(?:alpha|beta)|folder(?:/renamed\\.bin)?)")})
    (ct/general-regex-sanitizer {:regex "(?i)(?<=continuation=)[^&#]+" :value "sanitized-continuation"})
    (ct/header-regex-sanitizer {:key "x-ms-continuation" :value "sanitized-continuation"})
    (ct/general-regex-sanitizer {:regex "(?<=<NextMarker>|<Marker>)[^<]+" :value "sanitized-marker"})
    (ct/general-regex-sanitizer {:regex "(?i)(?<=marker=)[^&#]+" :value "sanitized-marker"})]
   :remove-sanitizers ["AZSDK3493"]})
