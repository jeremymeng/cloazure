(ns cloazure.descriptor.cache
  "The local descriptor cache (docs/architecture.md §6.2, ADR 0031).

  Layout under the cache directory (default ~/.cloazure/cache):

    descriptors/<owner>_<repo>/<commit>/index.json
    descriptors/<owner>_<repo>/<commit>/descriptors/<service>/<api-version>.json
    descriptors/<owner>_<repo>/refs/tags/<tag>.edn      {:commit ...}
    descriptors/<owner>_<repo>/refs/heads/<branch>.edn  {:commit ...}

  A commit's files never change. Descriptor files are checked against the
  sha256 in their commit's index.json on every read."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [cloazure.core.util :as util])
  (:import (java.io File)
           (java.nio.charset StandardCharsets)
           (java.nio.file CopyOption Files OpenOption StandardCopyOption)
           (java.security MessageDigest)
           (java.util UUID)))

(set! *warn-on-reflection* true)

(def ^:private ^OpenOption/1 no-open-options (make-array OpenOption 0))

(defn default-dir
  "~/.cloazure/cache, shared with local TypeSpec loading."
  ^File []
  (io/file (System/getProperty "user.home") ".cloazure" "cache"))

(defn sha256-hex
  "Lower-case hex SHA-256 of bytes."
  [^bytes bs]
  (util/hex (.digest (MessageDigest/getInstance "SHA-256") bs)))

(defn repo-dir
  "The cache directory of one descriptors repository."
  ^File [cache-dir repo]
  (io/file cache-dir "descriptors" (str/replace repo "/" "_")))

(defn commit-file
  "A file of repo at commit; rel is the '/'-separated path in the repository."
  ^File [cache-dir repo commit rel]
  (apply io/file (repo-dir cache-dir repo) commit (str/split rel #"/")))

(defn- ref-file
  ^File [cache-dir repo kind ref]
  (io/file (repo-dir cache-dir repo) "refs" (name kind) (str (str/replace ref "/" "%2F") ".edn")))

(defn read-ref
  "The recorded commit of a :tags or :heads ref, or nil."
  [cache-dir repo kind ref]
  (let [f (ref-file cache-dir repo kind ref)]
    (when (.isFile f)
      (:commit (edn/read-string (slurp f :encoding "UTF-8"))))))

(defn write!
  "Writes bytes to file atomically: readers see the old file or the whole new one."
  [^File file ^bytes bs]
  (let [dir (.getParentFile file)
        _ (.mkdirs dir)
        staged (io/file dir (str "." (.getName file) ".tmp-" (UUID/randomUUID)))]
    (try
      (Files/write (.toPath staged) bs no-open-options)
      (Files/move (.toPath staged) (.toPath file)
                  (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
      file
      (finally (Files/deleteIfExists (.toPath staged))))))

(defn write-ref!
  "Records the commit a :tags or :heads ref resolved to."
  [cache-dir repo kind ref commit]
  (write! (ref-file cache-dir repo kind ref) (.getBytes (pr-str {:commit commit}) StandardCharsets/UTF_8)))

(defn read-bytes
  "The bytes of file, or nil when it does not exist."
  [^File file]
  (when (.isFile file)
    (Files/readAllBytes (.toPath file))))
