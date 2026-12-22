(ns cloazure.storage-fileshare.sanitizers
  (:require [cloazure.test :as ct]))

(def playback-endpoint
  "Account endpoint used by the sanitized recording."
  "https://sanitizedfiles.file.core.windows.net")

(def recording-options
  "Redacts the account host and opaque continuation, file, and permission identifiers."
  {:sanitizers
   [(ct/general-regex-sanitizer
     {:regex "(?i)[a-z0-9]+(?=\\.file\\.core\\.windows\\.net)" :value "sanitizedfiles"})
    (ct/general-regex-sanitizer {:regex "(?<=<NextMarker>|<Marker>)[^<]+" :value "sanitized-marker"})
    (ct/general-regex-sanitizer {:regex "(?i)(?<=marker=)[^&#]+" :value "sanitized-marker"})
    (ct/general-regex-sanitizer {:regex "(?<=<FileId>|<DirectoryId>)[^<]+" :value "0"})
    (ct/header-regex-sanitizer {:key "x-ms-file-id" :value "0"})
    (ct/header-regex-sanitizer {:key "x-ms-file-parent-id" :value "0"})
    (ct/header-regex-sanitizer {:key "x-ms-file-permission-key" :value "sanitized-permission-key"})]})
