(ns cloazure.descriptor.resolve
  "Resolves a published descriptor by service and api-version
  (docs/architecture.md §6.2, ADR 0031). First hit wins:

    1. classpath  cloazure/descriptors/<service>/<api-version>.json, from a
                  descriptor jar or `prefetch` into resources/;
    2. cache      <cache-dir>/descriptors/<repo>/<commit>/..., see
                  cloazure.descriptor.cache;
    3. fetch      the file at the resolved commit, from GitHub or a mirror,
                  verified against the sha256 in that commit's index.json.

  Fetching is disabled by {:fetch? false} or CLOAZURE_OFFLINE=1."
  (:refer-clojure :exclude [load])
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.descriptor.cache :as cache]
            [cloazure.descriptor.fetch :as fetch]
            [cloazure.descriptor.load :as load]
            [cloazure.descriptor.typespec :as typespec]
            [jsonista.core :as json])
  (:import (clojure.lang ExceptionInfo)
           (com.fasterxml.jackson.core JsonProcessingException)
           (java.io File)
           (java.nio.file Files Path)))

(set! *warn-on-reflection* true)

(def ^:private ^:dynamic *getenv*
  (fn [k] (System/getenv ^String k)))

(def offline-env
  "Set to 1 or true to turn every fetch into an error."
  "CLOAZURE_OFFLINE")

(def mirror-env
  "Base URL of a mirror serving <url>/<commit>/<path> of cloazure-descriptors."
  "CLOAZURE_DESCRIPTORS_MIRROR")

(defn- fail!
  ([category reason message data] (fail! category reason message data nil))
  ([category reason message data cause]
   (throw (ex-info message
                   (assoc data
                          :cognitect.anomalies/category category
                          :cognitect.anomalies/message message
                          :cloazure.descriptor/reason reason)
                   cause))))

;; ---------------------------------------------------------------------------
;; Options

(def ^:private service-pattern #"[a-z0-9]+([.-][a-z0-9]+)*")
(def ^:private api-version-pattern #"[A-Za-z0-9][A-Za-z0-9._-]*")
(def ^:private ref-pattern #"[A-Za-z0-9][A-Za-z0-9._/-]*")

(defn- incorrect!
  [message value]
  (fail! anomaly/incorrect :invalid-options message {:cloazure.descriptor/value value}))

(defn- offline-env?
  []
  (contains? #{"1" "true"} (some-> (*getenv* offline-env) str/trim str/lower-case)))

(defn- context
  "Validated options with defaults: :repo, :ref, :cache-dir, :mirror-url and
  :offline?."
  [{:keys [service api-version ref fetch? mirror-url descriptors-repo cache-dir] :as opts}]
  (when-not (map? opts) (incorrect! "Expected an options map" nil))
  (when-not (and (string? service) (re-matches service-pattern service))
    (incorrect! "Expected :service to be a descriptor service id, e.g. \"keyvault.secrets\"" service))
  (when-not (and (string? api-version) (re-matches api-version-pattern api-version)
                 (not (str/ends-with? api-version ".")))
    (incorrect! "Expected :api-version to be an api-version string, e.g. \"7.5\"" api-version))
  (when (and (some? ref) (not (and (string? ref) (re-matches ref-pattern ref)
                                   (not-any? #{"." ".."} (str/split ref #"/")))))
    (incorrect! "Expected :ref to be a cloazure-descriptors tag, branch or full commit SHA" ref))
  (when (and (some? fetch?) (not (boolean? fetch?)))
    (incorrect! "Expected :fetch? to be a boolean" fetch?))
  (when (and (some? descriptors-repo)
             (not (and (string? descriptors-repo) (re-matches #"[\w.-]+/[\w.-]+" descriptors-repo))))
    (incorrect! "Expected :descriptors-repo to be a GitHub owner/name" descriptors-repo))
  (when (and (some? cache-dir) (not (and (or (string? cache-dir) (instance? File cache-dir)
                                             (instance? Path cache-dir))
                                         (seq (str cache-dir)))))
    (incorrect! "Expected :cache-dir to be a directory path" cache-dir))
  (let [mirror (or mirror-url (not-empty (some-> (*getenv* mirror-env) str/trim)))]
    (when (and (some? mirror) (not (and (string? mirror) (re-matches #"(?i)https?://\S+" mirror))))
      (incorrect! (str "Expected :mirror-url or " mirror-env " to be an http(s) URL") mirror))
    {:service service
     :api-version api-version
     :repo (or descriptors-repo typespec/default-descriptors-repo)
     :ref (or ref typespec/default-ref)
     :cache-dir (io/file (str (or cache-dir (cache/default-dir))))
     :mirror-url mirror
     :offline? (or (false? fetch?) (offline-env?))}))

(defn- offline!
  [{:keys [service api-version ref]} what]
  (fail! anomaly/unavailable :offline
         (str "Descriptor " service " " api-version " at " ref " is not on the classpath and "
              what " is not cached, and fetching is disabled ({:fetch? false} or "
              offline-env "). Run `clojure -T:cloazure prefetch` while online, or allow fetching.")
         {:cloazure.descriptor/service service
          :cloazure.descriptor/api-version api-version
          :cloazure.descriptor/ref ref}))

;; ---------------------------------------------------------------------------
;; Ref -> commit

(defn- resolve-commit
  "The commit of :ref. A full SHA is used as is. A tag is resolved once and
  recorded, since release tags don't move. A branch is resolved on every call
  while fetching is allowed; its last resolution is used offline or when
  GitHub can't be reached."
  [{:keys [repo ref cache-dir offline?] :as ctx}]
  (or (when (typespec/sha? ref) ref)
      (cache/read-ref cache-dir repo :tags ref)
      (let [last-known (cache/read-ref cache-dir repo :heads ref)]
        (if offline?
          (if last-known
            (do (log/warn "Offline; using the last resolution of branch" ref "in" repo ":" last-known)
                last-known)
            (offline! ctx (str "ref " ref)))
          (let [resolved (try
                           (fetch/ref-commit ctx ref)
                           (catch ExceptionInfo e
                             (if (and last-known
                                      (= anomaly/unavailable (:cognitect.anomalies/category (ex-data e))))
                               (do (log/warn "Could not resolve branch" ref "in" repo
                                             "; using its last resolution" last-known)
                                   {:commit last-known :stale? true})
                               (throw e))))]
            (when-not resolved
              (fail! anomaly/not-found :ref-not-found (str "No tag or branch " ref " in " repo)
                     {:cloazure.descriptor/ref ref}))
            (when-not (typespec/sha? (:commit resolved))
              (fail! anomaly/fault :invalid-ref (str repo " resolved " ref " to " (pr-str (:commit resolved)))
                     {:cloazure.descriptor/ref ref}))
            (when-not (:stale? resolved)
              (cache/write-ref! cache-dir repo (if (:tag? resolved) :tags :heads) ref (:commit resolved)))
            (:commit resolved))))))

;; ---------------------------------------------------------------------------
;; index.json

(defn- parse-index
  [^bytes bs source]
  (let [index (try
                (json/read-value bs)
                (catch JsonProcessingException e
                  (fail! anomaly/fault :invalid-index (str "Invalid index.json from " source)
                         {:cloazure.descriptor/source source} e)))]
    (when-not (and (map? index) (map? (get index "services")))
      (fail! anomaly/fault :invalid-index (str "Invalid index.json from " source)
             {:cloazure.descriptor/source source}))
    (when-not (= 1 (get index "index-version"))
      (fail! anomaly/unsupported :unsupported-index-version
             (str "Unsupported index-version " (pr-str (get index "index-version")) " in index.json from " source
                  "; upgrade cloazure-descriptor")
             {:cloazure.descriptor/source source}))
    index))

(defn- index
  "index.json at commit, from the cache or fetched."
  [{:keys [repo cache-dir offline?] :as ctx} commit]
  (let [file (cache/commit-file cache-dir repo commit "index.json")
        cached (cache/read-bytes file)
        parsed (when cached
                 (try
                   (parse-index cached (str file))
                   (catch ExceptionInfo e
                     (log/warn "Ignoring unreadable cached" (str file) ":" (ex-message e))
                     (Files/deleteIfExists (.toPath file))
                     nil)))]
    (or parsed
        (do (when offline? (offline! ctx "its index.json"))
            (let [bs (fetch/file-bytes ctx commit "index.json")
                  parsed (parse-index bs (fetch/file-url ctx commit "index.json"))]
              (cache/write! file bs)
              parsed)))))

(defn- entry
  [{:keys [repo ref service api-version]} commit index]
  (let [where (str repo " at " ref (when (not= ref commit) (str " (" commit ")")))
        versions (get-in index ["services" service "api-versions"])
        _ (when-not (map? versions)
            (fail! anomaly/not-found :service-not-found (str "No service " service " in " where)
                   {:cloazure.descriptor/service service
                    :cloazure.descriptor/available (vec (sort (keys (get index "services"))))}))
        {:strs [path sha256] :as e} (get versions api-version)]
    (when-not e
      (fail! anomaly/not-found :api-version-not-found
             (str "No api-version " api-version " of " service " in " where)
             {:cloazure.descriptor/service service
              :cloazure.descriptor/api-version api-version
              :cloazure.descriptor/available (vec (sort (keys versions)))}))
    (when-not (and (string? path) (re-matches #"[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*\.json" path)
                   (not-any? #{"." ".."} (str/split path #"/"))
                   (string? sha256) (re-matches #"[0-9a-f]{64}" sha256))
      (fail! anomaly/fault :invalid-index (str "Invalid index.json entry for " service " " api-version " in " where)
             {:cloazure.descriptor/entry e}))
    {:path path :sha256 sha256}))

;; ---------------------------------------------------------------------------
;; Resolution

(defn- checksum-mismatch!
  [what expected actual]
  (fail! anomaly/fault :checksum-mismatch
         (str what " does not match its sha256 in index.json (expected " expected ", got " actual ")")
         {:cloazure.descriptor/expected-sha256 expected
          :cloazure.descriptor/actual-sha256 actual}))

(defn- cached-or-fetched
  [{:keys [repo cache-dir offline?] :as ctx} commit {:keys [path sha256]}]
  (let [file (cache/commit-file cache-dir repo commit path)
        cached (cache/read-bytes file)
        cached-sha (some-> cached cache/sha256-hex)]
    (if (= sha256 cached-sha)
      {:from :cache :file file}
      (do
        (when cached
          (Files/deleteIfExists (.toPath file))
          (if offline?
            (checksum-mismatch! (str "Cached " file) sha256 cached-sha)
            (log/warn "Cached" (str file) "does not match its sha256 in index.json; fetching it again")))
        (when offline? (offline! ctx "the descriptor"))
        (let [bs (fetch/file-bytes ctx commit path)
              actual (cache/sha256-hex bs)]
          (when-not (= sha256 actual)
            (checksum-mismatch! (fetch/file-url ctx commit path) sha256 actual))
          (cache/write! file bs)
          {:from :fetch :file file})))))

(defn fetch-file
  "Resolves a descriptor from the cache or by fetching it, skipping the
  classpath. Returns {:from (:cache or :fetch) :file <verified JSON file>
  :service :api-version :descriptors-repo :ref :commit :sha256}. Takes load's
  options."
  [opts]
  (let [{:keys [service api-version repo ref] :as ctx} (context opts)
        commit (resolve-commit ctx)
        e (entry ctx commit (index ctx commit))
        result (cached-or-fetched ctx commit e)]
    (assoc result
           :service service
           :api-version api-version
           :descriptors-repo repo
           :ref ref
           :commit commit
           :sha256 (:sha256 e))))

(defn classpath-resource
  "The classpath resource name of a descriptor."
  [service api-version]
  (str "cloazure/descriptors/" service "/" api-version ".json"))

(defn locate
  "Where load would read a descriptor from, without parsing it:
  {:from :classpath :resource <name>} or fetch-file's result."
  [opts]
  (let [{:keys [service api-version]} (context opts)
        resource (classpath-resource service api-version)]
    (if (io/resource resource)
      {:from :classpath :resource resource :service service :api-version api-version}
      (fetch-file opts))))

(defn load
  "Resolves and loads a published descriptor (architecture §6.2).

  Options:
    :service      descriptor service id, e.g. \"keyvault.secrets\" (required)
    :api-version  e.g. \"7.5\" (required)
    :ref          cloazure-descriptors tag, branch or full commit SHA (40 or
                  64 hex digits); defaults to typespec/default-ref. A tag is
                  resolved to its commit once and recorded in the cache; a
                  branch on every load while fetching is allowed.
    :fetch?       false turns a classpath and cache miss into an error, as
                  does CLOAZURE_OFFLINE=1 (or true) in the environment.
    :mirror-url   base URL serving <mirror-url>/<commit>/<path>, used instead
                  of raw.githubusercontent.com/<repo>; defaults to
                  CLOAZURE_DESCRIPTORS_MIRROR. GITHUB_TOKEN is sent only to
                  GitHub, never to a mirror.
    :descriptors-repo  defaults to typespec/default-descriptors-repo.
    :cache-dir    defaults to ~/.cloazure/cache.

  A descriptor on the classpath at cloazure/descriptors/<service>/<api-version>.json
  wins whatever :ref is. Cached and fetched files are verified against the
  sha256 in index.json at the resolved commit.

  The result has :cloazure.descriptor/resolution: :from (:classpath, :cache
  or :fetch), and :resource or :file, :descriptors-repo, :ref, :commit and
  :sha256. Errors are ex-info with a Cognitect anomaly category and
  :cloazure.descriptor/reason, e.g. :offline (unavailable), :ref-not-found,
  :service-not-found, :api-version-not-found (not-found) and
  :checksum-mismatch (fault)."
  [opts]
  (let [{:keys [from resource file service api-version] :as located} (locate opts)
        descriptor (if (= :classpath from)
                     (load/from-resource resource)
                     (load/from-file file))
        actual [(get-in descriptor [:service :id]) (get-in descriptor [:service :api-version])]]
    (when-not (= [service api-version] actual)
      (fail! anomaly/incorrect :descriptor-mismatch
             (str (or resource file) " holds " (str/join " " actual) ", not " service " " api-version)
             {:cloazure.descriptor/service service :cloazure.descriptor/api-version api-version}))
    (assoc descriptor :cloazure.descriptor/resolution
           (cond-> (dissoc located :service :api-version)
             file (assoc :file (str file))))))
