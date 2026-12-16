(ns cloazure.descriptor.typespec-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.process :as process]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.descriptor.typespec :as typespec]
            [jsonista.core :as json])
  (:import (clojure.lang ExceptionInfo)
           (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.io File)
           (java.net InetSocketAddress)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.security MessageDigest)))

(set! *warn-on-reflection* true)

(defn- temp-dir ^File []
  (.toFile (Files/createTempDirectory "cloazure-typespec-" (make-array FileAttribute 0))))

(defn- write! [^File root rel content]
  (let [f (io/file root rel)]
    (io/make-parents f)
    (spit f content :encoding "UTF-8")
    f))

(defn- failure [f]
  (try (f) nil (catch ExceptionInfo e (ex-data e))))

(def ^:private validate! #'typespec/validate!)

(def ^:private sha1 "99aa1b09f5ef59e56dedd40d56a1c76c756afcb5")
;; cloazure-descriptors' 2026.12.0 commit; that repo uses SHA-256 object ids.
(def ^:private sha256 "553f205dd9325faf68dfc48bbbb308412517c2380942f5d87b1e713ccb155cd3")

(defn- tag-commit
  "The commit a cloazure-descriptors tag points to, straight from git."
  [tag]
  (let [ref (str "refs/tags/" tag)
        refs (->> (process/exec "git" "ls-remote" (str "https://github.com/" typespec/default-descriptors-repo ".git")
                                ref (str ref "^{}"))
                  str/split-lines
                  (map #(vec (reverse (str/split % #"\t"))))
                  (into {}))]
    (or (refs (str ref "^{}")) (refs ref))))

(deftest unused-file-monitors-are-forgotten
  (let [dir (temp-dir)
        file (io/file dir "toolchain.lock")
        key (.getCanonicalPath file)]
    (try
      (is (thrown-with-msg? ExceptionInfo #"body failed"
                            (#'typespec/with-lock file #(throw (ex-info "body failed" {})))))
      (is (not (contains? @@#'typespec/jvm-locks key)))
      (is (= :ok (#'typespec/with-lock file (constantly :ok))))
      (is (not (contains? @@#'typespec/jvm-locks key)))
      (finally
        (Files/deleteIfExists (.toPath file))
        (Files/deleteIfExists (.toPath dir))))))

(deftest validates-options
  (let [spec {:commit sha1 :directory "specification/keyvault/data-plane/Secrets"}]
    (is (validate! {:source :typespec :spec spec :api-version "7.5" :ref sha256}))
    (is (validate! {:source :typespec :spec (assoc spec :commit sha256) :ref sha1}))
    (is (validate! {:source :typespec :path "x" :ref "2026.12.0" :service-id "keyvault.secrets"}))
    (is (validate! {:source :typespec :path "x" :ref "users/me/branch" :build-emitter? true}))
    (is (validate! {:source :typespec :path "x" :resource-provider-namespace "Dynatrace.Observability"}))
    (is (validate! {:source :typespec :path "x" :resource-provider-namespace "microsoft.insights"}))
    (doseq [[opts why] [[{:source :typespec} "neither :path nor :spec"]
                        [{:source :typespec :path "x" :spec spec} "both"]
                        [{:source :descriptors :path "x"} "wrong source"]
                        [{:source :typespec :spec (assoc spec :commit "99aa1b0")} "short commit"]
                        [{:source :typespec :spec (assoc spec :commit (str sha1 "00"))} "42 hex"]
                        [{:source :typespec :spec (assoc spec :directory "../x")} "parent dir"]
                        [{:source :typespec :path "x" :ref "../main"} "bad ref"]
                        [{:source :typespec :path "x" :ref "a/../b"} "parent segment in ref"]
                        [{:source :typespec :path "x" :build-emitter? "yes"} "non-boolean build-emitter?"]
                        [{:source :typespec :path "x" :api-version "all"} "all versions"]
                        [{:source :typespec :path "x" :service-id "KeyVault"} "bad service id"]
                        [{:source :typespec :path "x" :resource-provider-namespace "Microsoft.Key-Vault"}
                         "hyphen in resource provider namespace"]
                        [{:source :typespec :path "x" :resource-provider-namespace "KeyVault"}
                         "single-segment resource provider namespace"]]]
      (testing why
        (is (= {:category :cognitect.anomalies/incorrect :reason :invalid-options}
               (-> (failure #(validate! opts))
                   (select-keys [:cognitect.anomalies/category :cloazure.descriptor/reason])
                   (update-keys (comp keyword name))))))))
  (is (typespec/sha? sha1))
  (is (typespec/sha? sha256))
  (is (not (typespec/sha? (str/upper-case sha1)))))

(deftest git-blob-matches-git-with-lf-normalization
  (let [dir (temp-dir)]
    ;; `printf 'hello\n' | git hash-object --stdin`
    (is (= "ce013625030ba8dba906f756967f9e9ca394464a" (typespec/git-blob-sha1 (write! dir "lf.tsp" "hello\n"))))
    (is (= "ce013625030ba8dba906f756967f9e9ca394464a" (typespec/git-blob-sha1 (write! dir "crlf.tsp" "hello\r\n"))))))

(deftest missing-node-is-a-clear-error
  (with-bindings {#'typespec/*commands* {:node "cloazure-no-such-node" :npm "cloazure-no-such-npm" :git "git"}}
    (let [data (failure #(typespec/compile-file {:source :typespec :path "."}))]
      (is (= :cognitect.anomalies/unsupported (:cognitect.anomalies/category data)))
      (is (= :node-missing (:cloazure.descriptor/reason data)))
      (is (str/includes? (:cognitect.anomalies/message data) "Node.js")))))

(deftest path-content-hash-ignores-node-modules
  (let [dir (temp-dir)
        source #(#'typespec/path-source {:path (str dir)})]
    (write! dir "main.tsp" "namespace Demo;")
    (let [before (source)]
      (is (= :copy (:kind before)))
      (is (= "local" (get-in before [:provenance "spec-repo"])))
      (is (= (apply str (repeat 40 "0")) (get-in before [:provenance "spec-commit"])) "a path has no commit")
      (is (re-matches #"sha256:[0-9a-f]{64}" (:content-hash before)))
      (write! dir "node_modules/@typespec/compiler/package.json" "{}")
      (is (= (:key before) (:key (source))))
      (write! dir "models.tsp" "model M {}")
      (is (not= (:key before) (:key (source)))))))

(deftest path-in-descriptors-checkout-compiles-in-place
  (let [root (temp-dir)
        overlay (write! root "keyvault.secrets/client.tsp"
                        "import \"../.specs/specification/keyvault/data-plane/Secrets/client.tsp\";\r\n")]
    (write! root "manifest.edn"
            (pr-str {:services [{:id "keyvault.secrets" :source :typespec
                                 :spec {:repo "Azure/azure-rest-api-specs" :commit sha1
                                        :directory "specification/keyvault/data-plane/Secrets"}
                                 :resource-provider-namespace "Microsoft.KeyVault"
                                 :api-versions ["7.5"]}]}))
    (write! root "package-lock.json" "{}")
    (write! root "tspconfig.yaml" "")
    (write! root "toolchain/emitter.edn" (pr-str {:repo "jeremymeng/cloazure" :commit sha1 :directory "emitter"}))
    (let [source (#'typespec/path-source {:path (str (io/file root "keyvault.secrets"))})]
      (is (= :checkout (:kind source)))
      (is (= "keyvault.secrets" (:service-id source)))
      (is (= "Microsoft.KeyVault" (:resource-provider-namespace source)) "from the manifest entry")
      (is (= {"spec-repo" "Azure/azure-rest-api-specs"
              "spec-commit" sha1
              "spec-directory" "specification/keyvault/data-plane/Secrets"
              "overlay-path" "keyvault.secrets/client.tsp"
              "overlay-git-blob" (typespec/git-blob-sha1 overlay)}
             (:provenance source))))
    (testing "a clear error when the checkout's toolchain is not installed"
      (with-redefs-fn {#'typespec/check-node! (constantly "v22.0.0")}
        #(let [data (failure (fn [] (typespec/compile-file {:source :typespec :path (str overlay)})))]
           (is (= :toolchain-missing (:cloazure.descriptor/reason data)))
           (is (str/includes? (:cognitect.anomalies/message data) "npm ci")))))))

(deftest compile-passes-the-resource-provider-namespace-and-keys-the-cache-by-it
  (let [node-root (temp-dir)
        cache (temp-dir)
        calls (atom [])]
    (write! node-root "node_modules/@typespec/compiler/package.json" "{\"bin\":{\"tsp\":\"cmd/tsp.js\"}}")
    (with-redefs-fn {#'typespec/exec!
                     (fn [_ args _opts]
                       (let [option (fn [k] (some #(second (re-matches (re-pattern (str ".*\\." k "=(.*)")) %)) args))]
                         (swap! calls conj (option "resource-provider-namespace"))
                         (write! (io/file (option "emitter-output-dir")) "demo/1.json" "{}")
                         ""))}
      #(let [compile (fn [rp] (#'typespec/cached-compile!
                               cache "toolchain" (apply str (repeat 64 "a"))
                               {:node-root node-root :cwd node-root :entry (io/file node-root "main.tsp")
                                :config (io/file node-root "tspconfig.yaml") :service-id "demo"
                                :api-version "1" :resource-provider-namespace rp :provenance {}}))
             plain (compile nil)
             kv (compile "Microsoft.KeyVault")]
         (is (= [nil "Microsoft.KeyVault"] @calls) "the option is passed only when set")
         (is (not= plain kv) "a different namespace is a different cache entry")
         (is (= kv (compile "Microsoft.KeyVault")))
         (is (= 2 (count @calls)) "the second compile with the same namespace is cached")))))

(defn- with-server
  "Calls (f base-url hits) with a local HTTP server. (respond base-url path)
  returns a string body, or nil for a 404; hits records requested paths."
  [respond f]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        base (atom nil)
        hits (atom [])]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (let [^HttpExchange exchange exchange
                              uri (str (.getRequestURI exchange))
                              text (respond @base uri)
                              body (.getBytes (str text) "UTF-8")]
                          (swap! hits conj uri)
                          (.sendResponseHeaders exchange (if text 200 404) (if text (alength body) -1))
                          (with-open [out (.getResponseBody exchange)]
                            (when text (.write out body)))))))
    (.start server)
    (try
      (reset! base (str "http://127.0.0.1:" (.getPort (.getAddress server))))
      (f @base hits)
      (finally (.stop server 0)))))

(deftest toolchain-pin-is-fetched-once-per-ref
  (let [cache (temp-dir)
        lock (atom "{\"lockfileVersion\":3}")]
    (with-server
      (fn [_ uri]
        (cond
          (str/ends-with? uri "/package-lock.json") @lock
          (str/ends-with? uri "/emitter.edn") (pr-str {:repo "jeremymeng/cloazure" :commit sha1 :directory "emitter"})
          :else "{}"))
      (fn [base hits]
        (with-bindings {#'typespec/*base-url* base}
          (let [pin #(#'typespec/toolchain-pin cache "o/descriptors" {:ref %1 :commit %2 :tag? false})
                a (pin sha256 sha256)]
            (is (= (str "/o/descriptors/" sha256 "/package.json") (first @hits)))
            (is (= 3 (count @hits)))
            (is (str/ends-with? (second @hits) (str sha256 "/package-lock.json")))
            (is (= (:key a) (:key (pin "2026.12.0" sha256))))
            (is (= 3 (count @hits)) "a cached commit is not fetched again, whatever ref named it")
            (reset! lock "{\"lockfileVersion\":3,\"changed\":true}")
            (let [moved (pin "2026.12.0" (str/replace sha256 #"^553f" "0000"))]
              (is (str/includes? (last @hits) "/0000") "a ref that moved fetches the files at its new commit")
              (is (= "2026.12.0" (:ref moved)))
              (is (not= (:key a) (:key moved)) "the key hashes the lockfile"))))))))

(defn- git-in
  "Runs git in dir with a fixed identity, so commits and annotated tags work
  where no git user is configured, as on CI runners."
  [dir & args]
  (let [child (apply process/start {:err :stdout
                                    :env {"GIT_AUTHOR_NAME" "cloazure-test"
                                          "GIT_AUTHOR_EMAIL" "cloazure-test@example.invalid"
                                          "GIT_COMMITTER_NAME" "cloazure-test"
                                          "GIT_COMMITTER_EMAIL" "cloazure-test@example.invalid"}}
                     "git" "-C" (str dir) args)
        out (slurp (process/stdout child))]
    (assert (zero? @(process/exit-ref child)) out)
    (str/trim out)))

(deftest refs-resolve-to-commits-with-git
  (let [remotes (temp-dir)
        repo (io/file remotes "o" "descriptors.git")
        cache (temp-dir)
        commit! (fn [msg]
                  (git-in repo "commit" "--allow-empty" "-q" "-m" msg)
                  (git-in repo "rev-parse" "HEAD"))
        url (str/replace (.getPath remotes) "\\" "/")
        resolve-ref #(with-bindings {#'typespec/*github-url* (str/replace %1 #"/$" "")}
                       (#'typespec/resolve-ref cache "o/descriptors" %2))]
    (.mkdirs repo)
    (git-in repo "init" "-q" "-b" "main")
    (let [first-commit (commit! "one")]
      (git-in repo "tag" "2026.12.0")
      (git-in repo "tag" "-a" "-m" "annotated" "2026.12.1")
      (is (= {:ref "2026.12.0" :commit first-commit :tag? true} (resolve-ref url "2026.12.0")))
      (is (= first-commit (:commit (resolve-ref url "2026.12.1"))) "an annotated tag is peeled to its commit")
      (let [second-commit (commit! "two")]
        (is (= {:ref "main" :commit second-commit :tag? false} (resolve-ref url "main")))
        (git-in repo "tag" "-f" "2026.12.0")
        (is (= second-commit (:commit (resolve-ref url "2026.12.0"))) "a moved tag resolves to its new commit")
        (is (= {:ref sha256 :commit sha256 :tag? false} (resolve-ref "file:///nowhere" sha256))
            "a full SHA needs no lookup")
        (is (= :ref-not-found (:cloazure.descriptor/reason (failure #(resolve-ref url "2099.1.0")))))
        (testing "offline, the last resolution is used"
          (is (= second-commit (:commit (resolve-ref (str url "missing") "2026.12.0"))))
          (is (= :command-failed (:cloazure.descriptor/reason (failure #(resolve-ref (str url "missing") "main-2"))))))))))

(def ^:private tarball-name (str "cloazure-typespec-emitter-" sha1 ".tgz"))
(def ^:private tarball "not really a tarball")

(defn- sha256-of [^String s]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn- release-json
  "A GitHub release, shaped like cloazure-descriptors' 2026.12.0, whose notes
  give notes-sha256 for the emitter tarball."
  [base tag notes-sha256]
  (json/write-value-as-string
   {"tag_name" tag
    "body" (str "| Service | Spec |\n|---|---|\n\nToolchain:\n\n- Emitter: x\n\nAttached `" tarball-name
                "` is that emitter, packed; sha256 `" notes-sha256 "`.\n")
    "assets" [{"name" "index.json" "browser_download_url" (str base "/dl/index.json")}
              {"name" tarball-name "browser_download_url" (str base "/dl/" tarball-name)}]}))

(defn- pin
  [ref & {:keys [tag? sha256]}]
  {:repo "o/descriptors" :ref ref :tag? (boolean tag?)
   :emitter (cond-> {:repo "o/cloazure" :commit sha1 :directory "emitter"}
              sha256 (assoc :sha256 sha256))})

(defn- obtain-emitter [cache base pin & {:keys [build?]}]
  (with-bindings {#'typespec/*api-url* base #'typespec/*github-url* base}
    (#'typespec/emitter-tarball cache pin build?)))

(defn- origin [cache]
  (edn/read-string (slurp (io/file cache "toolchain" "emitters" (str/replace tarball-name ".tgz" ".edn")))))

(defn- cached-files [cache]
  (remove #(str/ends-with? (str %) ".lock") (.list (io/file cache "toolchain" "emitters"))))

(def ^:private direct (str "/o/descriptors/releases/download/2026.12.0/" tarball-name))
(def ^:private release-page "/o/descriptors/releases/tag/2026.12.0")

(defn- release-html
  "An excerpt of a release web page, shaped like cloazure-descriptors' 2026.12.0."
  [notes-sha256]
  (str "<div class=\"markdown-body\"><p>Toolchain:</p>\n<ul>\n<li>Emitter: x</li>\n</ul>\n"
       "<p>Attached <code>" tarball-name "</code> is that emitter, packed; sha256 <code>"
       notes-sha256 "</code>.</p></div>"))

(deftest emitter-tarball-comes-from-a-verified-release
  (testing "a tag ref downloads directly, without the API, and checks the emitter.edn pin"
    (let [cache (temp-dir)]
      (with-server
        (fn [_ uri] (when (= uri direct) tarball))
        (fn [base hits]
          (let [p (pin "2026.12.0" :tag? true :sha256 (sha256-of tarball))
                tgz (obtain-emitter cache base p)]
            (is (= tarball (slurp tgz)))
            (is (= {:source :release :tag "2026.12.0" :sha256 (sha256-of tarball) :verified-against :emitter-edn}
                   (select-keys (origin cache) [:source :tag :sha256 :verified-against])))
            (is (= [direct] @hits))
            (is (= tgz (obtain-emitter cache base p)))
            (is (= 1 (count @hits)) "a cached tarball is not fetched again"))))))
  (testing "a tarball that does not match the pin is rejected and not cached"
    (let [cache (temp-dir)]
      (with-server
        (fn [_ uri] (when (= uri direct) tarball))
        (fn [base _]
          (let [data (failure #(obtain-emitter cache base (pin "2026.12.0" :tag? true :sha256 (sha256-of "other"))))]
            (is (= :emitter-checksum-mismatch (:cloazure.descriptor/reason data)))
            (is (str/includes? (:cognitect.anomalies/message data) "toolchain/emitter.edn pins"))
            (is (empty? (cached-files cache))))))))
  (testing "without a pin, the release notes' sha256 is the temporary fallback, read from the web page"
    (let [cache (temp-dir)]
      (with-server
        (fn [_ uri]
          (condp = uri
            direct tarball
            release-page (release-html (sha256-of tarball))
            nil))
        (fn [base hits]
          (obtain-emitter cache base (pin "2026.12.0" :tag? true))
          (is (= :release-notes (:verified-against (origin cache))))
          (is (= [direct release-page] @hits) "no GitHub API call"))))
    (let [cache (temp-dir)]
      (with-server
        (fn [_ uri]
          (condp = uri
            direct tarball
            release-page (release-html (sha256-of "other"))
            nil))
        (fn [base _]
          (is (= :emitter-checksum-mismatch
                 (:cloazure.descriptor/reason (failure #(obtain-emitter cache base (pin "2026.12.0" :tag? true))))))))))
  (testing "a tag whose release lacks the tarball fails without searching releases through the API"
    (let [cache (temp-dir)]
      (with-server
        (fn [_ _] nil)
        (fn [base hits]
          (let [data (failure #(obtain-emitter cache base (pin "2026.12.0" :tag? true :sha256 (sha256-of tarball))))]
            (is (= :no-emitter-release (:cloazure.descriptor/reason data)))
            (is (str/includes? (:cognitect.anomalies/message data) "tagged 2026.12.0"))
            (is (= [direct] @hits)))))))
  (testing "a SHA ref finds the release through the API, paging through every release"
    (let [cache (temp-dir)
          others (json/write-value-as-string
                  (for [i (range 100)] {"tag_name" (str "2025.1." i) "assets" [] "body" ""}))]
      (with-server
        (fn [base uri]
          (condp = uri
            "/repos/o/descriptors/releases?per_page=100&page=1" others
            "/repos/o/descriptors/releases?per_page=100&page=2" (str "[" (release-json base "2026.12.0" "x") "]")
            (str "/dl/" tarball-name) tarball
            nil))
        (fn [base hits]
          (obtain-emitter cache base (pin sha256 :sha256 (sha256-of tarball)))
          (is (= ["/repos/o/descriptors/releases?per_page=100&page=1"
                  "/repos/o/descriptors/releases?per_page=100&page=2"
                  (str "/dl/" tarball-name)]
                 @hits))
          (is (= "2026.12.0" (:tag (origin cache))))))))
  (testing "without a release for the commit it fails, unless building from source is asked for"
    (let [cache (temp-dir)
          built (atom nil)]
      (with-server
        (fn [_ uri] (when (= uri "/repos/o/descriptors/releases?per_page=100&page=1") "[]"))
        (fn [base _]
          (let [data (failure #(obtain-emitter cache base (pin sha256)))]
            (is (= :no-emitter-release (:cloazure.descriptor/reason data)))
            (is (str/includes? (:cognitect.anomalies/message data) (str "No release of o/descriptors attaches the emitter for commit " sha1)))
            (is (empty? (cached-files cache))))
          (with-redefs-fn {#'typespec/build-emitter! (fn [emitter _src _stage tgz]
                                                       (reset! built emitter)
                                                       (spit tgz "built"))}
            #(let [tgz (obtain-emitter cache base (pin sha256) :build? true)]
               (is (= "o/cloazure" (:repo @built)))
               (is (= "built" (slurp tgz)))
               (is (= :build (:source (origin cache)))))))))))

(deftest ^:integration compiles-key-vault-secrets-from-a-pinned-sha
  (let [opts {:source :typespec
              :spec {:repo "Azure/azure-rest-api-specs"
                     :commit sha1
                     :directory "specification/keyvault/data-plane/Secrets"}
              :service-id "keyvault.secrets"
              :resource-provider-namespace "Microsoft.KeyVault"
              :api-version "7.5"}
        file (typespec/compile-file opts)
        descriptor (typespec/load-descriptor opts)
        published (#'typespec/fetch-bytes typespec/default-descriptors-repo typespec/default-ref
                                          "descriptors/keyvault.secrets/7.5.json")
        released ((requiring-resolve 'cloazure.descriptor.load/from-string) (String. ^bytes published "UTF-8"))
        emitter-pin (edn/read-string (String. ^bytes (#'typespec/fetch-bytes typespec/default-descriptors-repo
                                                                             typespec/default-ref
                                                                             "toolchain/emitter.edn")
                                              "UTF-8"))]
    (is (= "keyvault.secrets" (get-in descriptor [:service :id])))
    (is (= "7.5" (get-in descriptor [:service :api-version])))
    (is (= sha1 (get-in descriptor [:provenance :spec-commit])))
    (is (contains? (:operations descriptor) :get-secret))
    (testing "reports the toolchain the ref resolved to"
      (is (= {:descriptors-repo "jeremymeng/cloazure-descriptors" :ref typespec/default-ref
              :descriptors-commit (tag-commit typespec/default-ref)}
             (select-keys (:cloazure.descriptor/typespec descriptor) [:descriptors-repo :ref :descriptors-commit])))
      (is (= {:source :release
              :tag typespec/default-ref
              :verified-against :emitter-edn
              :sha256 (:sha256 emitter-pin)}
             (-> (io/file (System/getProperty "user.home") ".cloazure" "cache" "toolchain" "emitters"
                          (str "cloazure-typespec-emitter-"
                               (get-in descriptor [:cloazure.descriptor/typespec :emitter :commit]) ".edn"))
                 slurp edn/read-string (select-keys [:source :tag :verified-against :sha256])))
          "the release's emitter tarball, verified against the emitter.edn pin"))
    (testing "matches the released descriptor except for the overlay it did not use"
      (is (= (update released :provenance dissoc :overlay) (dissoc descriptor :cloazure.descriptor/typespec))))
    (testing "a second load is served from the cache"
      (let [modified (.lastModified ^File file)]
        (is (= file (typespec/compile-file opts)))
        (is (= modified (.lastModified ^File file)))))))

(deftest ^:integration compiles-a-local-path-with-the-pinned-toolchain
  (let [dir (temp-dir)]
    (write! dir "main.tsp"
            (str "import \"@typespec/http\";\n"
                 "using Http;\n"
                 "@service(#{title: \"Demo\"})\n"
                 "namespace Demo;\n"
                 "model Widget { name: string; }\n"
                 "@route(\"/widgets/{name}\") op getWidget(@path name: string): Widget;\n"))
    ;; A node_modules in the user's directory must not be used.
    (write! dir "node_modules/@typespec/compiler/package.json" "{\"name\":\"broken\"}")
    (let [descriptor (typespec/load-descriptor {:source :typespec :path (str dir) :service-id "demo"
                                                :resource-provider-namespace "Microsoft.Demo" :api-version "2026-01-01"})]
      (is (= "demo" (get-in descriptor [:service :id])))
      (is (= "local" (get-in descriptor [:provenance :spec-repo])))
      (is (= (apply str (repeat 40 "0")) (get-in descriptor [:provenance :spec-commit])))
      (is (re-matches #"sha256:[0-9a-f]{64}" (get-in descriptor [:cloazure.descriptor/typespec :content-hash])))
      (is (contains? (:operations descriptor) :get-widget)))))
