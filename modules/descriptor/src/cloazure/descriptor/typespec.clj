(ns cloazure.descriptor.typespec
  "Compiles TypeSpec into a descriptor locally (docs/architecture.md §6.3,
  ADR 0014, ADR 0022).

  For development and unreleased specs only; production code loads published
  descriptors (§6.2). Needs Node.js 22+ (the pinned @typespec/compiler's
  minimum), npm and git on PATH.

  The TypeSpec toolchain is always the one cloazure-descriptors pins, never the
  specs repo's: its package.json, package-lock.json and toolchain/emitter.edn
  are fetched at :ref, installed with `npm ci` into
  <cache-dir>/toolchain/<key>/ (key = lockfile hash and emitter commit), and the
  emitter tarball for that commit is installed into the same node_modules. The
  tarball is the one a cloazure-descriptors release attaches, checked against
  the :sha256 pinned in toolchain/emitter.edn; it is built from source only
  when asked to with :build-emitter?."
  (:refer-clojure :exclude [load])
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.process :as process]
            [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.util :as util]
            [cloazure.descriptor.cache :as cache]
            [cloazure.descriptor.fetch :as fetch]
            [cloazure.descriptor.load :as load]
            [clojure.tools.logging :as log]
            [jsonista.core :as json])
  (:import (java.io File IOException)
           (java.net URI)
           (java.net.http HttpRequest HttpResponse$BodyHandlers)
           (java.nio.channels FileChannel)
           (java.nio.charset StandardCharsets)
           (java.nio.file CopyOption FileAlreadyExistsException FileVisitOption Files LinkOption
                          OpenOption Path StandardCopyOption StandardOpenOption)
           (java.nio.file.attribute FileAttribute)
           (java.security MessageDigest)
           (java.time Duration)
           (java.util UUID)
           (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(def default-descriptors-repo
  "GitHub repository that pins the TypeSpec toolchain."
  "jeremymeng/cloazure-descriptors")

;; Release 2026.12.2 of cloazure-descriptors, whose toolchain/emitter.edn pins
;; the emitter tarball's :sha256. That repo uses SHA-256 object ids, so its
;; commit SHAs have 64 hex digits.
(def default-ref
  "cloazure-descriptors tag or commit whose toolchain compiles TypeSpec."
  "2026.12.2")

(def default-spec-repo
  "Repository of :spec sources when :repo is omitted."
  "Azure/azure-rest-api-specs")

(def ^:private emitter-name "@cloazure/typespec-emitter")

(def ^:private ^:dynamic *commands*
  "Executables, looked up on PATH. npm is a .cmd shim on Windows."
  {:node "node"
   :npm (if (str/starts-with? (System/getProperty "os.name") "Windows") "npm.cmd" "npm")
   :git "git"})

(def ^:private ^:dynamic *base-url* "https://raw.githubusercontent.com")

(def ^:private ^:dynamic *api-url* "https://api.github.com")

(def ^:private ^:dynamic *github-url*
  "Base of git remotes and release downloads."
  "https://github.com")

;; ---------------------------------------------------------------------------
;; Errors

(defn- fail!
  ([category reason message] (fail! category reason message {} nil))
  ([category reason message data] (fail! category reason message data nil))
  ([category reason message data cause]
   (anomaly/fail! category message (assoc data :cloazure.descriptor/reason reason) cause)))

;; ---------------------------------------------------------------------------
;; Hashing and files

(defn- digest
  ^MessageDigest [algorithm]
  (MessageDigest/getInstance algorithm))

(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn- sha256-hex
  [& parts]
  (let [md (digest "SHA-256")]
    (doseq [part parts]
      (.update md (if (bytes? part) ^bytes part (utf8 (str part))))
      (.update md (byte-array [0])))
    (util/hex (.digest md))))

(defn git-blob-sha1
  "Git's SHA-1 blob id of a file, after the CRLF to LF normalization that
  cloazure-descriptors' `* text=auto eol=lf` applies to text files. Matches the
  generator's overlay-git-blob even in its SHA-256 repository."
  [file]
  (let [raw (Files/readAllBytes (.toPath (io/file file)))
        ^bytes bs (if (some zero? raw)
                    raw
                    (.getBytes (str/replace (String. raw StandardCharsets/ISO_8859_1) "\r\n" "\n")
                               StandardCharsets/ISO_8859_1))
        md (digest "SHA-1")]
    (.update md (utf8 (str "blob " (alength bs) "\u0000")))
    (.update md bs)
    (util/hex (.digest md))))

(defn- path ^Path [x & more]
  (.toPath ^File (apply io/file x more)))

(def ^:private no-link-options (make-array LinkOption 0))
(def ^:private no-visit-options (make-array FileVisitOption 0))
(def ^:private no-file-attrs (make-array FileAttribute 0))
(def ^:private ^OpenOption/1 no-open-options (make-array OpenOption 0))

(defn- directory? [x] (Files/isDirectory (path x) no-link-options))

(defn- mkdirs! ^Path [x] (Files/createDirectories (path x) no-file-attrs))

(defn- delete-tree!
  [x]
  (let [root (path x)]
    (when (Files/exists root no-link-options)
      (with-open [s (Files/walk root no-visit-options)]
        (doseq [^Path p (reverse (vec (.toArray s)))]
          (.setWritable (.toFile p) true)
          (Files/deleteIfExists p))))))

(defn- relative-files
  "Regular files under root as sorted '/'-separated relative paths, skipping
  directories whose names are in skip."
  [root skip]
  (let [root (path root)]
    (with-open [s (Files/walk root no-visit-options)]
      (->> (iterator-seq (.iterator s))
           (filter #(Files/isRegularFile ^Path % no-link-options))
           (map #(.relativize root ^Path %))
           (remove (fn [^Path rel] (some #(contains? skip (str %)) (butlast (iterator-seq (.iterator rel))))))
           (map #(str/replace (str %) File/separatorChar \/))
           sort
           vec))))

(defn- content-hash
  "SHA-256 over the relative paths and bytes of files."
  [root files]
  (let [md (digest "SHA-256")]
    (doseq [rel files
            :let [bs (Files/readAllBytes (path root rel))]]
      (.update md (utf8 (str rel "\u0000" (alength ^bytes bs) "\u0000")))
      (.update md ^bytes bs))
    (util/hex (.digest md))))

(defn- move-into!
  "Atomically moves a staged file or directory to target. Returns false when
  another process got there first."
  [staged target]
  (try
    (Files/move (path staged) (path target)
                (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE]))
    true
    (catch FileAlreadyExistsException _ (delete-tree! staged) false)
    (catch java.nio.file.DirectoryNotEmptyException _ (delete-tree! staged) false)))

(defonce ^:private jvm-locks (atom {}))

(defn- with-lock
  "Runs f holding a lock on lock-file, across threads and processes."
  [lock-file f]
  (let [file (io/file lock-file)
        k (.getCanonicalPath file)
        [monitor] (get (swap! jvm-locks update k
                              (fn [[monitor users]] (if monitor [monitor (inc users)] [(Object.) 1])))
                       k)]
    (try
      (mkdirs! (.getParentFile file))
      (locking monitor
        (with-open [ch (FileChannel/open (.toPath file)
                                         (into-array OpenOption [StandardOpenOption/CREATE
                                                                 StandardOpenOption/WRITE]))
                    _lock (.lock ch)]
          (f)))
      (finally
        ;; Count waiters as well as holders so they cannot split across monitors.
        (swap! jvm-locks (fn [locks]
                           (let [[monitor users] (get locks k)]
                             (if (= 1 users)
                               (dissoc locks k)
                               (assoc locks k [monitor (dec users)])))))))))

;; ---------------------------------------------------------------------------
;; Processes

(defn- exec!
  "Runs a command and returns its combined output; throws on a non-zero exit."
  [command args {:keys [dir timeout-minutes] :or {timeout-minutes 30}}]
  (let [exe (get *commands* command)
        ^Process process (try
                           (apply process/start {:dir dir :err :stdout
                                                 :env {"NO_UPDATE_NOTIFIER" "1"
                                                       "npm_config_update_notifier" "false"
                                                       "npm_config_fund" "false"
                                                       "npm_config_audit" "false"}}
                                  exe (map str args))
                           (catch IOException e
                             (fail! anomaly/unsupported (keyword (str (name command) "-missing"))
                                    (case command
                                      :node "Node.js was not found on PATH. Loading TypeSpec needs Node.js 22 or later; install it and retry."
                                      :npm "npm was not found on PATH. Loading TypeSpec needs Node.js 22 or later with npm; install it and retry."
                                      :git "git was not found on PATH. Loading TypeSpec needs git to fetch sources; install it and retry.")
                                    {:cloazure.descriptor/command exe} e)))
        output (future (slurp (process/stdout process) :encoding "UTF-8"))
        exit (deref (process/exit-ref process) (.toMillis TimeUnit/MINUTES timeout-minutes) ::timeout)]
    (when (= ::timeout exit)
      (.destroyForcibly process)
      (fail! anomaly/interrupted :timeout (str exe " timed out") {:cloazure.descriptor/command (into [exe] args)}))
    (let [out @output]
      (when-not (zero? exit)
        (fail! anomaly/fault :command-failed
               (str (str/join " " (into [exe] args)) " failed (exit " exit ")")
               {:cloazure.descriptor/command (into [exe] args)
                :cloazure.descriptor/output out}))
      out)))

(def ^:private min-node-major
  "The pinned @typespec/compiler's engines.node minimum (>=22.0.0)."
  22)

(defn- check-node!
  []
  (let [version (str/trim (exec! :node ["--version"] nil))
        major (some-> (re-find #"^v(\d+)\." version) second parse-long)]
    (when-not (and major (>= major min-node-major))
      (fail! anomaly/unsupported :node-version
             (str "Loading TypeSpec needs Node.js 22 or later; found " version ".")
             {:cloazure.descriptor/node-version version}))
    (exec! :npm ["--version"] nil)
    version))

(defn- git! [dir & args] (str/trim (exec! :git (into ["-c" "core.longpaths=true" "-C" (str dir)] args) nil)))

;; ---------------------------------------------------------------------------
;; Options

(def ^:private sha-pattern #"[0-9a-f]{40}|[0-9a-f]{64}")
(def ^:private ref-pattern #"[A-Za-z0-9][A-Za-z0-9._/-]*")
(def ^:private service-id-pattern #"[a-z0-9]+([.-][a-z0-9]+)*")

(def ^:private resource-provider-namespace-pattern
  "Same rule as the descriptor schema's service.resource-provider-namespace (ADR 0028)."
  #"[A-Za-z][A-Za-z0-9]*(?:\.[A-Za-z][A-Za-z0-9]*)+")

(defn sha?
  "True for a full lower-case commit SHA: 40 hex digits (SHA-1) or 64 (SHA-256)."
  [s]
  (boolean (and (string? s) (re-matches sha-pattern s))))

(defn- incorrect!
  [message data]
  (fail! anomaly/incorrect :invalid-options message data))

(defn- validate!
  [{:keys [source path spec api-version service-id resource-provider-namespace ref descriptors-repo cache-dir
           build-emitter?] :as opts}]
  (when-not (map? opts) (incorrect! "Expected an options map" {}))
  (when-not (= :typespec source) (incorrect! "Expected :source :typespec" {:cloazure.descriptor/value source}))
  (when (= (some? path) (some? spec)) (incorrect! "Expected exactly one of :path or :spec" {}))
  (when (and (some? path) (not (and (or (string? path) (instance? File path) (instance? Path path))
                                    (seq (str path)))))
    (incorrect! "Expected :path to be a file or directory path" {:cloazure.descriptor/value path}))
  (when (some? spec)
    (let [{:keys [repo commit directory additional-directories]} spec]
      (when-not (map? spec) (incorrect! "Expected :spec to be a map" {}))
      (when-not (sha? commit)
        (incorrect! "Expected :spec :commit to be a full lower-case commit SHA (40 or 64 hex digits)"
                    {:cloazure.descriptor/value commit}))
      (when (and (some? repo) (not (and (string? repo) (re-matches #"[\w.-]+/[\w.-]+" repo))))
        (incorrect! "Expected :spec :repo to be a GitHub owner/name" {:cloazure.descriptor/value repo}))
      (doseq [d (cons directory additional-directories)]
        (when-not (and (string? d) (seq d) (not (str/starts-with? d "/"))
                       (not-any? #{".." "."} (str/split d #"/")) (not (str/includes? d "\\")))
          (incorrect! "Expected :spec directories to be relative '/'-separated paths in the repository"
                      {:cloazure.descriptor/value d})))
      (when-not (or (nil? additional-directories) (sequential? additional-directories))
        (incorrect! "Expected :spec :additional-directories to be a sequence" {}))))
  (when (and (some? api-version) (not (and (string? api-version) (seq api-version) (not= "all" api-version))))
    (incorrect! "Expected :api-version to be a single api-version string" {:cloazure.descriptor/value api-version}))
  (when (and (some? service-id) (not (and (string? service-id) (re-matches service-id-pattern service-id))))
    (incorrect! "Expected :service-id to be dotted lower-case, e.g. keyvault.secrets"
                {:cloazure.descriptor/value service-id}))
  (when (and (some? resource-provider-namespace)
             (not (and (string? resource-provider-namespace)
                       (re-matches resource-provider-namespace-pattern resource-provider-namespace))))
    (incorrect! "Expected :resource-provider-namespace to be two or more dot-separated segments of letters and digits, e.g. Microsoft.KeyVault"
                {:cloazure.descriptor/value resource-provider-namespace}))
  (when (and (some? ref) (not (and (string? ref) (re-matches ref-pattern ref)
                                   (not-any? #{"." ".."} (str/split ref #"/")))))
    (incorrect! "Expected :ref to be a cloazure-descriptors tag, branch or full commit SHA"
                {:cloazure.descriptor/value ref}))
  (when (and (some? build-emitter?) (not (boolean? build-emitter?)))
    (incorrect! "Expected :build-emitter? to be a boolean" {:cloazure.descriptor/value build-emitter?}))
  (when (and (some? descriptors-repo) (not (and (string? descriptors-repo) (re-matches #"[\w.-]+/[\w.-]+" descriptors-repo))))
    (incorrect! "Expected :descriptors-repo to be a GitHub owner/name" {:cloazure.descriptor/value descriptors-repo}))
  (when (and (some? cache-dir) (not (seq (str cache-dir))))
    (incorrect! "Expected :cache-dir to be a directory path" {}))
  opts)

(defn- derive-service-id
  [name]
  (let [id (-> (util/lower-case (str name)) (str/replace #"[^a-z0-9.]+" "-")
               (str/replace #"^[.-]+|[.-]+$" ""))]
    (if (re-matches service-id-pattern id) id "local")))

;; ---------------------------------------------------------------------------
;; Sources

(defn- entrypoint
  "client.tsp, else main.tsp, in a spec directory."
  [dir]
  (let [client (io/file dir "client.tsp")
        main (io/file dir "main.tsp")]
    (cond (.isFile client) client
          (.isFile main) main
          :else (fail! anomaly/not-found :no-entrypoint
                       (str "No client.tsp or main.tsp in " dir)
                       {:cloazure.descriptor/path (str dir)}))))

(defn- descriptors-checkout
  "The nearest ancestor of dir that is a cloazure-descriptors checkout: one
  with manifest.edn and package-lock.json."
  [^File dir]
  (loop [d (.getCanonicalFile dir)]
    (when d
      (if (and (.isFile (io/file d "manifest.edn")) (.isFile (io/file d "package-lock.json")))
        d
        (recur (.getParentFile d))))))

(defn- slash-path [^Path p] (str/replace (str p) File/separatorChar \/))

(def ^:private checkout-skip #{"node_modules" ".git" ".toolchain" ".tsp-output" "descriptors"})

(def ^:private no-commit
  "spec-commit of a source without one; the schema requires 40 hex digits."
  (.repeat "0" 40))

(defn- in-place-source
  "A :path inside a cloazure-descriptors checkout compiles in place with that
  checkout's own root toolchain."
  [^File root ^File entry opts]
  (let [rel (slash-path (.relativize (.toPath root) (.toPath entry)))
        manifest (edn/read-string (slurp (io/file root "manifest.edn") :encoding "UTF-8"))
        [_ id] (re-matches #"([^/]+)/client\.tsp" rel)
        service (some #(when (= id (:id %)) %) (:services manifest))
        files (->> (relative-files root checkout-skip)
                   (filter #(or (str/ends-with? % ".tsp") (= % "tspconfig.yaml"))))
        hash (content-hash root files)
        emitter (edn/read-string (slurp (io/file root "toolchain" "emitter.edn") :encoding "UTF-8"))]
    {:kind :checkout
     :root root
     :entry entry
     :config (io/file root "tspconfig.yaml")
     :toolchain-key (subs (sha256-hex (Files/readAllBytes (path root "package-lock.json"))
                                      (:repo emitter) (:commit emitter) (:directory emitter))
                          0 16)
     :key (sha256-hex "checkout" hash rel)
     :service-id (or (:service-id opts) (:id service) (derive-service-id (.getName (.getParentFile entry))))
     :resource-provider-namespace (:resource-provider-namespace service)
     :provenance (if service
                   {"spec-repo" (get-in service [:spec :repo])
                    "spec-commit" (get-in service [:spec :commit])
                    "spec-directory" (get-in service [:spec :directory])
                    "overlay-path" rel
                    "overlay-git-blob" (git-blob-sha1 entry)}
                   {"spec-repo" "local"
                    "spec-commit" no-commit
                    "spec-directory" rel})
     :content-hash (str "sha256:" hash)}))

(defn- path-source
  [opts]
  (let [^File given (.getCanonicalFile (io/file (str (:path opts))))
        _ (when-not (.exists given)
            (fail! anomaly/not-found :not-found (str "TypeSpec path not found: " given)
                   {:cloazure.descriptor/path (str given)}))
        entry (if (.isDirectory given) (entrypoint given) given)
        dir (.getParentFile ^File entry)]
    (if-let [root (descriptors-checkout dir)]
      (in-place-source root entry opts)
      (let [skip #{"node_modules" ".git"}
            files (relative-files dir skip)
            hash (content-hash dir files)]
        {:kind :copy
         :dir dir
         :files files
         :hash hash
         :entry-name (.getName ^File entry)
         :key (sha256-hex "path" hash (.getName ^File entry))
         :service-id (or (:service-id opts) (derive-service-id (.getName dir)))
         ;; A local path has no commit: spec-commit is the all-zero SHA, as for
         ;; handwritten fixtures, and the content hash is reported separately.
         :provenance {"spec-repo" "local"
                      "spec-commit" no-commit
                      "spec-directory" (slash-path (.toPath dir))}
         :content-hash (str "sha256:" hash)}))))

(defn- spec-source
  [{:keys [spec] :as opts}]
  (let [{:keys [repo commit directory additional-directories]
         :or {repo default-spec-repo}} spec
        directories (vec (distinct (cons directory additional-directories)))]
    {:kind :spec
     :repo repo
     :commit commit
     :directory directory
     :directories directories
     :key (apply sha256-hex "spec" repo commit directories)
     :service-id (or (:service-id opts) (derive-service-id (last (str/split directory #"/"))))
     :provenance {"spec-repo" repo "spec-commit" commit "spec-directory" directory}}))

;; ---------------------------------------------------------------------------
;; Toolchain

(defn- http-get
  "GETs url and returns its body; sends GITHUB_TOKEN when auth? is set."
  ^bytes [url {:keys [auth? accept]}]
  (let [token (when auth? (System/getenv "GITHUB_TOKEN"))
        request (cond-> (HttpRequest/newBuilder (URI/create url))
                  true (.timeout (Duration/ofMinutes 5))
                  accept (.header "Accept" accept)
                  (seq token) (.header "Authorization" (str "Bearer " token))
                  true .build)
        ^java.net.http.HttpResponse response
        (try
          (.send (fetch/http-client) ^HttpRequest request (HttpResponse$BodyHandlers/ofByteArray))
          (catch IOException e
            (fail! anomaly/unavailable :fetch-failed (str "Could not fetch " url) {:cloazure.descriptor/url url} e)))
        status (.statusCode response)]
    (when-not (= 200 status)
      (fail! (if (= 404 status) anomaly/not-found (anomaly/status->category status)) :fetch-failed
             (str "Could not fetch " url " (HTTP " status ")"
                  (when (and auth? (empty? token) (#{403 429} status))
                    ". GitHub limits unauthenticated requests; set GITHUB_TOKEN and retry."))
             {:cloazure.descriptor/url url :status status}))
    ^bytes (.body response)))

(defn- fetch-bytes
  "GETs a file from a GitHub repository at ref; honors GITHUB_TOKEN."
  ^bytes [repo ref file]
  (http-get (str *base-url* "/" repo "/" ref "/" file) {:auth? true}))

(defn- github-api
  [& parts]
  (json/read-value (http-get (apply str *api-url* parts) {:auth? true :accept "application/vnd.github+json"})))

(def ^:private toolchain-files ["package.json" "package-lock.json" "toolchain/emitter.edn"])

(defn- repo-dir-name [repo] (str/replace repo "/" "_"))

(defn- ls-remote
  "Commit of a tag (peeled) or branch named ref in repo, and whether it is a
  tag; nil when there is neither. git's own protocol, not the GitHub API."
  [repo ref]
  (let [tag (str "refs/tags/" ref)
        branch (str "refs/heads/" ref)
        refs (->> (str/split-lines (exec! :git ["ls-remote" (str *github-url* "/" repo ".git")
                                                tag (str tag "^{}") branch] nil))
                  (keep #(let [[sha name] (str/split % #"\t")] (when name [name sha])))
                  (into {}))
        tagged (or (refs (str tag "^{}")) (refs tag))]
    (cond tagged {:commit tagged :tag? true}
          (refs branch) {:commit (refs branch) :tag? false})))

(defn- resolve-ref
  "Resolves a cloazure-descriptors tag or branch to its commit, so a moved tag
  or branch never serves stale toolchain files; a full SHA is used as is. The
  last resolution is kept so loading works offline when git can't reach
  GitHub."
  [cache-dir repo ref]
  (if (sha? ref)
    {:ref ref :commit ref :tag? false}
    (let [record (io/file cache-dir "toolchain" "refs" (repo-dir-name repo) "names"
                          (str (str/replace ref "/" "%2F") ".edn"))
          resolved (try
                     (or (ls-remote repo ref)
                         (fail! anomaly/not-found :ref-not-found
                                (str "No tag or branch " ref " in " repo)
                                {:cloazure.descriptor/ref ref}))
                     (catch clojure.lang.ExceptionInfo e
                       (if (and (= :command-failed (:cloazure.descriptor/reason (ex-data e))) (.isFile record))
                         (let [last-known (edn/read-string (slurp record :encoding "UTF-8"))]
                           (log/warn "Could not resolve" ref "in" repo "with git; using its last resolution"
                                     (:commit last-known))
                           last-known)
                         (throw e))))]
      (when-not (sha? (:commit resolved))
        (fail! anomaly/fault :invalid-ref (str "git resolved " ref " to " (pr-str (:commit resolved))) {}))
      (mkdirs! (.getParentFile record))
      (spit record (pr-str (select-keys resolved [:commit :tag?])) :encoding "UTF-8")
      (assoc resolved :ref ref))))

(defn- toolchain-pin
  "The toolchain files at a resolved ref, cached by commit under
  <cache>/toolchain/refs/<repo>/<commit>/; a commit's files never change."
  [cache-dir repo {:keys [ref commit] :as resolved}]
  (let [dir (io/file cache-dir "toolchain" "refs" (repo-dir-name repo) commit)]
    (when-not (every? #(.isFile (io/file dir %)) toolchain-files)
      (let [staged (io/file (str dir ".tmp-" (UUID/randomUUID)))]
        (doseq [f toolchain-files
                :let [bs (fetch-bytes repo commit f)
                      target (io/file staged f)]]
          (mkdirs! (.getParentFile target))
          (Files/write (.toPath target) ^bytes bs no-open-options))
        (mkdirs! (.getParentFile dir))
        (move-into! staged dir)))
    (let [lock (Files/readAllBytes (path dir "package-lock.json"))
          emitter (edn/read-string (slurp (io/file dir "toolchain" "emitter.edn") :encoding "UTF-8"))]
      (when-not (and (string? (:repo emitter)) (sha? (:commit emitter)) (string? (:directory emitter))
                     (or (nil? (:sha256 emitter)) (and (string? (:sha256 emitter))
                                                       (re-matches #"[0-9a-f]{64}" (:sha256 emitter)))))
        (fail! anomaly/fault :invalid-toolchain
               (str "Invalid toolchain/emitter.edn in " repo " at " ref) {:cloazure.descriptor/value emitter}))
      (assoc resolved
             :dir dir
             :repo repo
             :emitter emitter
             :key (subs (sha256-hex lock (:repo emitter) (:commit emitter) (:directory emitter)) 0 16)))))

(defn- copy-tree!
  [from to]
  (let [from (path from)]
    (with-open [s (Files/walk from no-visit-options)]
      (doseq [^Path p (iterator-seq (.iterator s))
              :let [target (.resolve (path to) (.toString (.relativize from p)))]]
        (if (Files/isDirectory p no-link-options)
          (Files/createDirectories target no-file-attrs)
          (Files/copy p target ^CopyOption/1 (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING])))))))

(defn- build-emitter!
  [{:keys [repo commit directory]} ^File src ^File stage ^File tgz]
  (let [emitter-dir (io/file src directory)]
    (mkdirs! src)
    (git! src "init" "--quiet")
    (git! src "remote" "add" "origin" (str "https://github.com/" repo ".git"))
    (git! src "sparse-checkout" "set" "--cone" directory)
    (git! src "fetch" "--quiet" "--depth" "1" "--filter=blob:none" "origin" commit)
    (git! src "checkout" "--quiet" "--force" "FETCH_HEAD")
    (exec! :npm ["ci" "--ignore-scripts"] {:dir emitter-dir})
    (exec! :npm ["run" "build"] {:dir emitter-dir})
    ;; Only what the emitter needs at run time goes into the tarball.
    (let [manifest (-> (json/read-value (io/file emitter-dir "package.json"))
                       (dissoc "devDependencies" "scripts")
                       (assoc "files" ["dist/src"]))]
      (mkdirs! stage)
      (json/write-value (io/file stage "package.json") manifest)
      (when (.isFile (io/file emitter-dir "README.md"))
        (io/copy (io/file emitter-dir "README.md") (io/file stage "README.md")))
      (copy-tree! (io/file emitter-dir "dist" "src") (io/file stage "dist" "src"))
      (let [out (json/read-value (exec! :npm ["pack" "--json" "--ignore-scripts"] {:dir stage}))
            ;; npm 10 prints an array; npm 11+ an object keyed by package name.
            packed (if (sequential? out) (first out) (first (vals out)))]
        (Files/move (path stage (get packed "filename")) (.toPath tgz)
                    (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))))

(defn- notes-sha256
  "The sha256 that release notes give for asset-name: 64 hex digits after
  'sha256' in the paragraph that names the asset."
  [notes asset-name]
  (some (fn [paragraph]
          (when (str/includes? paragraph asset-name)
            (second (re-find #"(?i)sha256\W{0,4}([0-9a-f]{64})" paragraph))))
        (str/split (str/replace (str notes) "\r\n" "\n") #"\n\s*\n")))

(defn- not-found? [e] (= anomaly/not-found (:cognitect.anomalies/category (ex-data e))))

(defn- releases
  "Every release of repo, newest first, paging through the GitHub API lazily."
  [repo]
  (letfn [(step [rs n]
            (lazy-seq
             (if-let [rs (seq rs)]
               (cons (first rs) (step (rest rs) n))
               (when n
                 (let [rs (github-api "/repos/" repo "/releases?per_page=100&page=" n)]
                   (step rs (when (= 100 (count rs)) (inc n))))))))]
    (step nil 1)))

(defn- find-release-asset
  "The newest release of repo that attaches asset-name, as {:tag :url :notes};
  nil when none does. Uses the GitHub API."
  [repo asset-name]
  (some (fn [release]
          (when-let [asset (some #(when (= asset-name (get % "name")) %) (get release "assets"))]
            {:tag (get release "tag_name")
             :url (get asset "browser_download_url")
             :notes (get release "body")}))
        (releases repo)))

(defn- download
  "Body of url, or nil on a 404. Release downloads redirect to signed storage
  URLs, so they get no token."
  ^bytes [url]
  (try (http-get url nil)
       (catch clojure.lang.ExceptionInfo e
         (when-not (not-found? e) (throw e)))))

(defn- release-tarball
  "Downloads the emitter tarball from a release as {:bytes :tag :url :notes},
  or nil when no release attaches it. A tag ref downloads only from
  <github>/<repo>/releases/download/<tag>/<asset>, without the GitHub API; the
  API finds the release only for a SHA ref."
  [{:keys [repo ref tag?]} asset-name]
  (if tag?
    (let [url (str *github-url* "/" repo "/releases/download/" ref "/" asset-name)]
      (when-let [bs (download url)]
        {:bytes bs :tag ref :url url}))
    (when-let [{:keys [url] :as asset} (find-release-asset repo asset-name)]
      (when-let [bs (download url)]
        (assoc asset :bytes bs)))))

(defn- release-page-notes
  "The notes of release tag as plain text, read from its web page
  <github>/<repo>/releases/tag/<tag> rather than the GitHub API."
  [repo tag]
  (some-> (download (str *github-url* "/" repo "/releases/tag/" tag))
          (String. StandardCharsets/UTF_8)
          (str/replace #"(?i)</p>|<br\s*/?>|</li>" "\n\n")
          (str/replace #"<[^>]*>" "")))

(defn- expected-sha256
  "The emitter tarball's sha256 pinned in toolchain/emitter.edn, else (for
  descriptors releases that predate the pin) the one in the release notes,
  with a warning. A tag's notes come from its release web page, not the API."
  [{:keys [repo] {:keys [sha256 commit]} :emitter} {:keys [tag notes]} asset-name]
  (if sha256
    {:sha256 sha256 :verified-against :emitter-edn}
    (let [notes (or notes (release-page-notes repo tag))
          from-notes (notes-sha256 notes asset-name)]
      (when-not from-notes
        (fail! anomaly/fault :emitter-unverified
               (str "toolchain/emitter.edn pins no :sha256 for emitter commit " commit
                    " and the notes of release " tag " give none either")
               {:cloazure.descriptor/tag tag}))
      (log/warn "toolchain/emitter.edn in" repo "pins no :sha256; verifying" asset-name
                "against the notes of release" tag "instead")
      {:sha256 from-notes :verified-against :release-notes})))

(defn- build-from-source!
  "Builds and packs the emitter from source into staged; returns its origin."
  [dir {:keys [commit sha256] :as emitter} ^File staged]
  (let [src (io/file dir (str "src-" commit))
        stage (io/file dir (str "stage-" commit))]
    (try
      (delete-tree! src)
      (delete-tree! stage)
      (build-emitter! emitter src stage staged)
      (let [actual (cache/sha256-hex (Files/readAllBytes (.toPath staged)))]
        ;; This packs like scripts/emitter.mjs but not byte for byte (package.json
        ;; formatting differs), so a differing hash is expected and only noted.
        (when (and sha256 (not= sha256 actual))
          (log/info "Emitter built from source has sha256" actual "; the release's is" sha256))
        {:source :build :repo (:repo emitter) :commit commit :sha256 actual})
      (finally
        (delete-tree! stage)
        (delete-tree! src)))))

(defn- emitter-tarball
  "The emitter tarball for the pinned commit in <cache>/toolchain/emitters/,
  with a .edn sidecar recording where it came from. Downloads the tarball a
  cloazure-descriptors release attaches for that commit and checks it against
  the sha256 pinned in toolchain/emitter.edn. Without such a release it fails,
  unless build? asks to build and pack it from source like cloazure-descriptors'
  scripts/emitter.mjs."
  ^File [cache-dir {{:keys [commit] :as emitter} :emitter :as pin} build?]
  (let [dir (io/file cache-dir "toolchain" "emitters")
        asset-name (str "cloazure-typespec-emitter-" commit ".tgz")
        tgz (io/file dir asset-name)
        origin (io/file dir (str "cloazure-typespec-emitter-" commit ".edn"))
        cached? #(and (.isFile tgz) (.isFile origin)
                      (let [{:keys [source sha256]} (edn/read-string (slurp origin :encoding "UTF-8"))]
                        (or (= :build source) (nil? (:sha256 emitter)) (= sha256 (:sha256 emitter)))))]
    (with-lock (io/file dir (str commit ".lock"))
      (fn []
        (when-not (cached?)
          (let [staged (io/file dir (str asset-name ".tmp-" (UUID/randomUUID)))]
            (try
              (let [source
                    (if-let [{body :bytes :keys [tag url] :as release} (release-tarball pin asset-name)]
                      (let [{:keys [sha256 verified-against]} (expected-sha256 pin release asset-name)
                            actual (cache/sha256-hex body)]
                        (when-not (= sha256 actual)
                          (fail! anomaly/fault :emitter-checksum-mismatch
                                 (str asset-name " from release " tag " has sha256 " actual "; "
                                      (if (= :emitter-edn verified-against)
                                        "toolchain/emitter.edn pins "
                                        "its release notes give ")
                                      sha256)
                                 {:cloazure.descriptor/url url :expected sha256 :actual actual}))
                        (Files/write (.toPath staged) ^bytes body no-open-options)
                        {:source :release :tag tag :url url :sha256 actual :verified-against verified-against})
                      (if build?
                        (build-from-source! dir emitter staged)
                        (fail! anomaly/not-found :no-emitter-release
                               (str "No release of " (:repo pin)
                                    (when (:tag? pin) (str " tagged " (:ref pin)))
                                    " attaches the emitter for commit " commit
                                    " (" asset-name "). Use a released :ref, or pass :build-emitter? true"
                                    " to build it from source.")
                               {:cloazure.descriptor/emitter emitter})))]
                (Files/move (.toPath staged) (.toPath tgz)
                            (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))
                (spit origin (pr-str source) :encoding "UTF-8"))
              (finally (Files/deleteIfExists (.toPath staged))))))))
    tgz))

(def ^:private tspconfig
  "Emitter-agnostic settings, like cloazure-descriptors' tspconfig.yaml. Passed
  with --config so a spec's own tspconfig.yaml is never read."
  "output-dir: \"{project-root}/.tsp-output\"\n")

(defn- ensure-toolchain!
  "Installs the pinned toolchain into <cache>/toolchain/<key>/ unless its
  marker already records it; returns that directory."
  ^File [cache-dir {:keys [dir emitter key] :as pin} build-emitter?]
  (let [root (io/file cache-dir "toolchain" key)
        marker (io/file root ".cloazure-toolchain.edn")]
    (when-not (.isFile marker)
      (with-lock (io/file cache-dir "toolchain" (str key ".lock"))
        (fn []
          (when-not (.isFile marker)
            ;; The tarball first: without a release for its commit this fails before npm ci.
            (let [tgz (emitter-tarball cache-dir pin build-emitter?)]
              (mkdirs! root)
              (doseq [f ["package.json" "package-lock.json"]]
                (io/copy (io/file dir f) (io/file root f)))
              (spit (io/file root "tspconfig.yaml") tspconfig :encoding "UTF-8")
              (exec! :npm ["ci" "--ignore-scripts"] {:dir root})
              ;; npm fails here when the emitter's peer ranges reject the pinned toolchain.
              (exec! :npm ["install" "--no-save" "--ignore-scripts" (str tgz)] {:dir root}))
            (spit marker (pr-str {:emitter emitter :key key}) :encoding "UTF-8")))))
    root))

;; ---------------------------------------------------------------------------
;; Spec sources

(defn- ensure-spec!
  "Sparse, blobless, depth-1 checkout of the spec directories at the commit
  into <toolchain>/specs/<sha>/, so imports walk up to <toolchain>/node_modules."
  ^File [^File toolchain {:keys [repo commit directories]}]
  (let [dir (io/file toolchain "specs" commit)
        remote (str "https://github.com/" repo ".git")]
    (with-lock (io/file toolchain "specs" (str commit ".lock"))
      (fn []
        (let [ready? #(and (.isDirectory (io/file dir ".git"))
                           (= remote (git! dir "remote" "get-url" "origin"))
                           (= commit (git! dir "rev-parse" "HEAD")))]
          (when-not (try (ready?) (catch clojure.lang.ExceptionInfo _ false))
            (delete-tree! dir)
            (mkdirs! dir)
            (git! dir "init" "--quiet")
            (git! dir "remote" "add" "origin" remote)
            (apply git! dir "sparse-checkout" "set" "--cone" directories)
            (git! dir "fetch" "--quiet" "--depth" "1" "--filter=blob:none" "origin" commit)
            (git! dir "checkout" "--quiet" "--force" "FETCH_HEAD"))
          (let [current (set (str/split-lines (git! dir "sparse-checkout" "list")))
                missing (remove current directories)]
            (when (seq missing)
              (apply git! dir "sparse-checkout" "add" missing)))
          (doseq [d directories]
            (when-not (.isDirectory (io/file dir d))
              (fail! anomaly/not-found :not-found (str d " does not exist in " repo " at " commit)
                     {:cloazure.descriptor/spec {:repo repo :commit commit :directory d}}))))))
    dir))

(defn- ensure-path-copy!
  "Copies a local spec directory into <toolchain>/specs/path-<hash>/ so a
  node_modules in the user's checkout is never used."
  ^File [^File toolchain {:keys [dir files hash]}]
  (let [target (io/file toolchain "specs" (str "path-" (subs hash 0 32)))]
    (when-not (.isDirectory target)
      (let [staged (io/file toolchain "specs" (str ".tmp-" (UUID/randomUUID)))]
        (doseq [rel files
                :let [to (io/file staged rel)]]
          (mkdirs! (.getParentFile to))
          (io/copy (io/file dir rel) to))
        (move-into! staged target)))
    target))

;; ---------------------------------------------------------------------------
;; Compile

(defn- tsp-cli
  ^File [^File node-root]
  (let [pkg (io/file node-root "node_modules" "@typespec" "compiler")
        bin (get (json/read-value (io/file pkg "package.json")) "bin")]
    (io/file pkg (if (string? bin) bin (get bin "tsp")))))

(defn- compile!
  "Runs tsp compile into a fresh directory; returns the emitted descriptor file."
  ^File [{:keys [^File node-root ^File cwd ^File entry ^File config ^File out service-id api-version
                 resource-provider-namespace provenance]}]
  (let [opt (fn [k v] ["--option" (str emitter-name "." k "=" v)])
        args (concat [(str (tsp-cli node-root)) "compile" (str entry)
                      "--config" (str config)
                      "--emit" emitter-name]
                     (opt "emitter-output-dir" (str out))
                     (opt "service-id" service-id)
                     (when api-version (opt "api-version" api-version))
                     (when resource-provider-namespace
                       (opt "resource-provider-namespace" resource-provider-namespace))
                     (mapcat (fn [[k v]] (opt k v)) (sort provenance)))
        result (try
                 (exec! :node args {:dir cwd})
                 (catch clojure.lang.ExceptionInfo e
                   (if (= :command-failed (:cloazure.descriptor/reason (ex-data e)))
                     (fail! anomaly/incorrect :compile-failed
                            (str "tsp compile failed for " entry ":\n" (str/trim (:cloazure.descriptor/output (ex-data e) "")))
                            {:cloazure.descriptor/entrypoint (str entry)
                             :cloazure.descriptor/output (:cloazure.descriptor/output (ex-data e))}
                            e)
                     (throw e))))
        emitted (filter File/.isFile (file-seq (io/file out service-id)))]
    (cond
      api-version (let [f (io/file out service-id (str api-version ".json"))]
                    (if (.isFile f) f
                        (fail! anomaly/fault :no-output (str "tsp compile emitted no descriptor for " api-version)
                               {:cloazure.descriptor/output result})))
      (= 1 (count emitted)) (first emitted)
      :else (fail! anomaly/fault :no-output "tsp compile did not emit exactly one descriptor"
                   {:cloazure.descriptor/output result}))))

(defn- cached-compile!
  "Compiles unless <cache>/typespec/<toolchain-key>/<source-key>/<api>.json exists.
  A resource provider namespace option is part of the source key."
  [cache-dir toolchain-key source-key compile-opts]
  (let [rp-namespace (:resource-provider-namespace compile-opts)
        source-key (if rp-namespace (sha256-hex source-key "resource-provider-namespace" rp-namespace) source-key)
        target (io/file cache-dir "typespec" toolchain-key (subs source-key 0 32)
                        (:service-id compile-opts)
                        (str (or (:api-version compile-opts) "_default") ".json"))]
    (when-not (.isFile target)
      (let [out (io/file cache-dir "typespec" (str ".tmp-" (UUID/randomUUID)))]
        (try
          (let [emitted (compile! (assoc compile-opts :out out))]
            (mkdirs! (.getParentFile target))
            (move-into! emitted target))
          (finally (delete-tree! out)))))
    target))

(defn- compile*
  "Compiles per load's options; returns {:file <descriptor JSON> :source <what
  load reports as :cloazure.descriptor/typespec>}."
  [opts]
  (validate! opts)
  (check-node!)
  (let [cache-dir (io/file (str (or (:cache-dir opts) (cache/default-dir))))
        source (if (:path opts) (path-source opts) (spec-source opts))
        compile-opts {:service-id (:service-id source)
                      :api-version (:api-version opts)
                      :resource-provider-namespace (or (:resource-provider-namespace opts)
                                                       (:resource-provider-namespace source))
                      :provenance (:provenance source)}
        local (cond-> {}
                (:content-hash source) (assoc :content-hash (:content-hash source)))]
    (if (= :checkout (:kind source))
      (let [root ^File (:root source)]
        (when-not (and (directory? (io/file root "node_modules" "@typespec" "compiler"))
                       (directory? (io/file root "node_modules" "@cloazure" "typespec-emitter")))
          (fail! anomaly/incorrect :toolchain-missing
                 (str root " is a cloazure-descriptors checkout without its toolchain installed. Run `npm ci`"
                      " and then `npm run generate` there to install the pinned toolchain and emitter.")
                 {:cloazure.descriptor/path (str root)}))
        {:file (cached-compile! cache-dir (str "checkout-" (:toolchain-key source)) (:key source)
                                (assoc compile-opts :node-root root :cwd root
                                       :entry (:entry source) :config (:config source)))
         :source (assoc local :checkout (str root))})
      (let [repo (or (:descriptors-repo opts) default-descriptors-repo)
            pin (toolchain-pin cache-dir repo (resolve-ref cache-dir repo (or (:ref opts) default-ref)))
            toolchain (ensure-toolchain! cache-dir pin (:build-emitter? opts))
            entry (case (:kind source)
                    :spec (entrypoint (io/file (ensure-spec! toolchain source) (:directory source)))
                    :copy (io/file (ensure-path-copy! toolchain source) (:entry-name source)))]
        {:file (cached-compile! cache-dir (:key pin) (:key source)
                                (assoc compile-opts :node-root toolchain :cwd toolchain :entry entry
                                       :config (io/file toolchain "tspconfig.yaml")))
         :source (assoc local
                        :descriptors-repo repo
                        :ref (:ref pin)
                        :descriptors-commit (:commit pin)
                        :emitter (select-keys (:emitter pin) [:repo :commit :sha256]))}))))

(defn compile-file
  "Compiles TypeSpec per load's options and returns the cached descriptor JSON
  file."
  ^File [opts]
  (:file (compile* opts)))

(defn load-descriptor
  "Compiles TypeSpec into a descriptor and loads it (architecture §6.3).

  Options:
    :source       :typespec (required)
    :path         a .tsp entrypoint, or a directory with client.tsp or main.tsp.
                  Inside a cloazure-descriptors checkout (an ancestor has
                  manifest.edn and package-lock.json) it compiles in place with
                  that checkout's own `npm ci` install; an overlay <id>/client.tsp
                  takes its service id and provenance from manifest.edn. Any
                  other directory is copied into the cache first and compiled
                  with the pinned toolchain; relative imports that leave it fail.
    :spec         {:repo \"Azure/azure-rest-api-specs\" :commit <full SHA>
                   :directory \"specification/...\" :additional-directories [...]}
                  sparse-cloned at the commit; compiles client.tsp, else main.tsp.
    :api-version  the version to emit; defaults to the latest declared.
    :service-id   descriptor service id; defaults to the overlay id or the
                  lower-cased spec directory name.
    :resource-provider-namespace  the Azure resource provider namespace,
                  e.g. \"Microsoft.KeyVault\", recorded in the descriptor's
                  service (ADR 0028). Defaults to the overlay's manifest entry.
                  A data-plane spec needs it from this option, the manifest
                  entry or a clojure-scoped @clientOption in the TypeSpec; an
                  ARM spec takes it from @armProviderNamespace. Setting more
                  than one source fails compilation.
    :ref          cloazure-descriptors tag, branch or full SHA (40 or 64 hex)
                  whose toolchain to use; defaults to default-ref. Tags and
                  branches are resolved to their commit with git ls-remote on
                  every load, so one that moves is never served stale.
    :descriptors-repo  defaults to default-descriptors-repo.
    :build-emitter?    when no cloazure-descriptors release attaches the
                  emitter tarball for the pinned commit, build it from source
                  instead of failing. Needs the emitter's devDependencies.
    :cache-dir    defaults to ~/.cloazure/cache.

  The entrypoint is compiled as-is: no cloazure-descriptors overlay is looked up,
  so names can differ from released descriptors. A local :path outside a
  checkout has no commit; its provenance spec-repo is \"local\" and its
  spec-commit is all zeros.

  The returned descriptor also has :cloazure.descriptor/typespec, which the
  descriptor JSON can't hold: :ref, the resolved :descriptors-commit and
  :descriptors-repo, the :emitter pin, :content-hash (\"sha256:<hex>\") for a
  :path, and :checkout for an in-place compile.

  Results are cached by (spec SHA or content hash, toolchain key, api-version).
  Throws ex-info with a Cognitect anomaly category: unsupported when Node.js,
  npm or git is missing, incorrect for bad options or TypeSpec errors,
  not-found when no release attaches the emitter (see :build-emitter?), and
  fault when a downloaded emitter's sha256 does not match its pin."
  [opts]
  (let [{:keys [file source]} (compile* opts)]
    (assoc (load/from-file file) :cloazure.descriptor/typespec source)))

(defn ^:deprecated load
  "Use `load-descriptor` instead."
  [opts]
  (load-descriptor opts))
