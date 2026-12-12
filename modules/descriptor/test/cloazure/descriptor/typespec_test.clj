(ns cloazure.descriptor.typespec-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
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

(deftest validates-options
  (let [spec {:commit sha1 :directory "specification/keyvault/data-plane/Secrets"}]
    (is (validate! {:source :typespec :spec spec :api-version "7.5" :ref sha256}))
    (is (validate! {:source :typespec :spec (assoc spec :commit sha256) :ref sha1}))
    (is (validate! {:source :typespec :path "x" :ref "2026.12.0" :service-id "keyvault.secrets"}))
    (doseq [[opts why] [[{:source :typespec} "neither :path nor :spec"]
                        [{:source :typespec :path "x" :spec spec} "both"]
                        [{:source :descriptors :path "x"} "wrong source"]
                        [{:source :typespec :spec (assoc spec :commit "99aa1b0")} "short commit"]
                        [{:source :typespec :spec (assoc spec :commit (str sha1 "00"))} "42 hex"]
                        [{:source :typespec :spec (assoc spec :directory "../x")} "parent dir"]
                        [{:source :typespec :path "x" :ref "../main"} "bad ref"]
                        [{:source :typespec :path "x" :api-version "all"} "all versions"]
                        [{:source :typespec :path "x" :service-id "KeyVault"} "bad service id"]]]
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
      (is (re-matches #"[0-9a-f]{40}" (get-in before [:provenance "spec-commit"])))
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
                                 :api-versions ["7.5"]}]}))
    (write! root "package-lock.json" "{}")
    (write! root "tspconfig.yaml" "")
    (write! root "toolchain/emitter.edn" (pr-str {:repo "jeremymeng/cloazure" :commit sha1 :directory "emitter"}))
    (let [source (#'typespec/path-source {:path (str (io/file root "keyvault.secrets"))})]
      (is (= :checkout (:kind source)))
      (is (= "keyvault.secrets" (:service-id source)))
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
          (let [pin #(#'typespec/toolchain-pin cache "o/descriptors" %)
                a (pin sha256)]
            (is (= (str "/o/descriptors/" sha256 "/package.json") (first @hits)))
            (is (= 3 (count @hits)))
            (is (str/ends-with? (second @hits) (str sha256 "/package-lock.json")))
            (is (= (:key a) (:key (pin sha256))))
            (is (= 3 (count @hits)) "a cached ref is not fetched again")
            (reset! lock "{\"lockfileVersion\":3,\"changed\":true}")
            (is (not= (:key a) (:key (pin "2026.12.0"))) "the key hashes the lockfile")))))))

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

(defn- obtain-emitter [cache base ref]
  (with-bindings {#'typespec/*api-url* base}
    (#'typespec/emitter-tarball cache {:repo "o/descriptors" :ref ref
                                       :emitter {:repo "o/cloazure" :commit sha1 :directory "emitter"}})))

(defn- origin [cache]
  (edn/read-string (slurp (io/file cache "toolchain" "emitters" (str/replace tarball-name ".tgz" ".edn")))))

(deftest emitter-tarball-comes-from-a-verified-release
  (testing "the tagged release's asset is checked against its notes and cached with its origin"
    (let [cache (temp-dir)]
      (with-server
        (fn [base uri]
          (condp = uri
            "/repos/o/descriptors/releases/tags/2026.12.0" (release-json base "2026.12.0" (sha256-of tarball))
            (str "/dl/" tarball-name) tarball
            nil))
        (fn [base hits]
          (let [tgz (obtain-emitter cache base "2026.12.0")]
            (is (= tarball (slurp tgz)))
            (is (= {:source :release :tag "2026.12.0" :sha256 (sha256-of tarball)}
                   (select-keys (origin cache) [:source :tag :sha256])))
            (is (= ["/repos/o/descriptors/releases/tags/2026.12.0" (str "/dl/" tarball-name)] @hits))
            (is (= tgz (obtain-emitter cache base "2026.12.0")))
            (is (= 2 (count @hits)) "a cached tarball is not fetched again"))))))
  (testing "a tarball that does not match the notes is rejected and not cached"
    (let [cache (temp-dir)]
      (with-server
        (fn [base uri]
          (condp = uri
            "/repos/o/descriptors/releases?per_page=100"
            (str "[" (release-json base "2026.12.0" (apply str (repeat 64 "0"))) "]")
            (str "/dl/" tarball-name) tarball
            nil))
        (fn [base hits]
          (let [data (failure #(obtain-emitter cache base "2026.12.1"))]
            (is (= :emitter-checksum-mismatch (:cloazure.descriptor/reason data)))
            (is (= "/repos/o/descriptors/releases/tags/2026.12.1" (first @hits))
                "an untagged ref falls back to searching releases")
            (is (empty? (remove #(str/ends-with? (str %) ".lock")
                                (.list (io/file cache "toolchain" "emitters"))))))))))
  (testing "without a release asset for the commit, the emitter is built from source"
    (let [cache (temp-dir)
          built (atom nil)]
      (with-server
        (fn [_ uri] (when (= uri "/repos/o/descriptors/releases?per_page=100") "[]"))
        (fn [base hits]
          (with-redefs-fn {#'typespec/build-emitter! (fn [emitter _src _stage tgz]
                                                       (reset! built emitter)
                                                       (spit tgz "built"))}
            #(let [tgz (obtain-emitter cache base sha256)]
               (is (= ["/repos/o/descriptors/releases?per_page=100"] @hits) "a SHA ref has no tagged release")
               (is (= "o/cloazure" (:repo @built)))
               (is (= "built" (slurp tgz)))
               (is (= :build (:source (origin cache)))))))))))

(deftest ^:integration compiles-key-vault-secrets-from-a-pinned-sha
  (let [opts {:source :typespec
              :spec {:repo "Azure/azure-rest-api-specs"
                     :commit sha1
                     :directory "specification/keyvault/data-plane/Secrets"}
              :service-id "keyvault.secrets"
              :api-version "7.5"}
        file (typespec/compile-file opts)
        descriptor (typespec/load opts)
        published (#'typespec/fetch-bytes typespec/default-descriptors-repo typespec/default-ref
                                          "descriptors/keyvault.secrets/7.5.json")
        released ((requiring-resolve 'cloazure.descriptor.load/from-string) (String. ^bytes published "UTF-8"))]
    (is (= "keyvault.secrets" (get-in descriptor [:service :id])))
    (is (= "7.5" (get-in descriptor [:service :api-version])))
    (is (= sha1 (get-in descriptor [:provenance :spec-commit])))
    (is (contains? (:operations descriptor) :get-secret))
    (testing "matches the released descriptor except for the overlay it did not use"
      (is (= (update released :provenance dissoc :overlay) descriptor)))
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
    (let [descriptor (typespec/load {:source :typespec :path (str dir) :service-id "demo" :api-version "2026-01-01"})]
      (is (= "demo" (get-in descriptor [:service :id])))
      (is (= "local" (get-in descriptor [:provenance :spec-repo])))
      (is (contains? (:operations descriptor) :get-widget)))))
