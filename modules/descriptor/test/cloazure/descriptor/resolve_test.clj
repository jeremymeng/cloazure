(ns cloazure.descriptor.resolve-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.descriptor :as descriptor]
            [cloazure.descriptor.cache :as cache]
            [cloazure.descriptor.facade.alpha :as facade]
            [cloazure.descriptor.fetch :as fetch]
            [cloazure.descriptor.prefetch :as prefetch]
            [cloazure.descriptor.resolve :as resolve]
            [cloazure.descriptor.typespec :as typespec]
            [jsonista.core :as json])
  (:import (clojure.lang ExceptionInfo)
           (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.io File)
           (java.net InetSocketAddress URL URLClassLoader)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(set! *warn-on-reflection* true)

(def ^:private repo "o/descriptors")
(def ^:private tag-commit (apply str (repeat 64 "a")))
(def ^:private main-commit (apply str (repeat 64 "b")))

(defn- temp-dir ^File []
  (.toFile (Files/createTempDirectory "cloazure-resolve-" (make-array FileAttribute 0))))

(defn- golden ^bytes [service api-version]
  (Files/readAllBytes (.toPath (io/file "emitter" "test" "goldens" "descriptors" service
                                        (str api-version ".json")))))

(def ^:private kv-7-5 (golden "keyvault.secrets" "7.5"))
(def ^:private appconfig (golden "appconfig" "2024-09-01"))

(defn- index-json
  [entries]
  (json/write-value-as-bytes
   {"index-version" 1
    "services" (reduce (fn [m [service api-version ^bytes bs]]
                         (assoc-in m [service "api-versions" api-version]
                                   {"path" (str "descriptors/" service "/" api-version ".json")
                                    "sha256" (cache/sha256-hex bs)}))
                       {} entries)}))

(defn- pkt [^String s]
  (str (format "%04x" (+ 4 (count (.getBytes s StandardCharsets/UTF_8)))) s))

(defn- advertisement
  [refs]
  (str (pkt "# service=git-upload-pack\n") "0000"
       (apply str (map-indexed (fn [i [ref-name sha]]
                                 (pkt (str sha " " ref-name (when (zero? i) "\u0000multi_ack object-format=sha256") "\n")))
                               refs))
       "0000"))

(defn- fixture-files
  "path -> bytes served by the fixture repository at both commits."
  [served-kv]
  (let [index (index-json [["keyvault.secrets" "7.5" kv-7-5] ["appconfig" "2024-09-01" appconfig]])]
    (into {}
          (for [commit [tag-commit main-commit]
                [rel bs] {"index.json" index
                          "descriptors/keyvault.secrets/7.5.json" served-kv
                          "descriptors/appconfig/2024-09-01.json" appconfig}]
            [(str commit "/" rel) bs]))))

(defn- with-server
  "Calls (f base requests) with a local server for the fixture repository:
  <base>/o/descriptors.git/info/refs advertises (refs), <base>/o/descriptors/
  and <base>/mirror/ serve (files). requests records [path authorization]."
  [{:keys [refs files]} f]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        requests (atom [])]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (let [^HttpExchange exchange exchange
                              uri (str (.getRequestURI exchange))
                              _ (swap! requests conj [uri (.getFirst (.getRequestHeaders exchange) "Authorization")])
                              ^bytes body (cond
                                            (= uri (str "/" repo ".git/info/refs?service=git-upload-pack"))
                                            (.getBytes ^String (advertisement (refs)) StandardCharsets/UTF_8)
                                            (str/starts-with? uri (str "/" repo "/"))
                                            (get (files) (subs uri (count (str "/" repo "/"))))
                                            (str/starts-with? uri "/mirror/")
                                            (get (files) (subs uri (count "/mirror/"))))]
                          (.sendResponseHeaders exchange (if body 200 404) (if body (alength body) -1))
                          (with-open [out (.getResponseBody exchange)]
                            (when body (.write out body)))))))
    (.start server)
    (try
      (let [base (str "http://127.0.0.1:" (.getPort (.getAddress server)))]
        (with-bindings {#'fetch/*raw-url* base
                        #'fetch/*git-url* base
                        #'fetch/*getenv* (constantly nil)
                        #'resolve/*getenv* (constantly nil)}
          (f base requests)))
      (finally (.stop server 0)))))

(defn- default-fixture
  []
  (let [refs (atom [["refs/heads/main" main-commit] ["refs/tags/2026.12.0" tag-commit]])
        files (atom (fixture-files kv-7-5))]
    {:refs #(deref refs) :files #(deref files) :refs-atom refs :files-atom files}))

(defn- failure [f]
  (try (f) nil (catch ExceptionInfo e (ex-data e))))

(defn- reason [f] ((juxt :cognitect.anomalies/category :cloazure.descriptor/reason) (failure f)))

(defn- paths [requests] (mapv first @requests))

(defn- with-classpath
  "Runs f with dir on the thread's context classpath."
  [^File dir f]
  (let [thread (Thread/currentThread)
        original (.getContextClassLoader thread)]
    (.setContextClassLoader thread (URLClassLoader. (into-array URL [(.toURL (.toURI dir))]) original))
    (try (f) (finally (.setContextClassLoader thread original)))))

(deftest fetches-verifies-and-then-serves-from-the-cache
  (let [cache-dir (temp-dir)
        opts {:service "keyvault.secrets" :api-version "7.5" :ref "2026.12.0"
              :descriptors-repo repo :cache-dir cache-dir}]
    (with-server (default-fixture)
      (fn [_ requests]
        (let [fetched (descriptor/load-descriptor opts)]
          (is (= "keyvault.secrets" (get-in fetched [:service :id])))
          (is (contains? (:operations fetched) :get-secret))
          (is (= {:from :fetch :descriptors-repo repo :ref "2026.12.0" :commit tag-commit
                  :sha256 (cache/sha256-hex kv-7-5)}
                 (dissoc (:cloazure.descriptor/resolution fetched) :file)))
          (is (= [(str "/" repo ".git/info/refs?service=git-upload-pack")
                  (str "/" repo "/" tag-commit "/index.json")
                  (str "/" repo "/" tag-commit "/descriptors/keyvault.secrets/7.5.json")]
                 (paths requests)))
          (reset! requests [])
          (let [cached (descriptor/load-descriptor opts)]
            (is (= :cache (get-in cached [:cloazure.descriptor/resolution :from])))
            (is (= (dissoc fetched :cloazure.descriptor/resolution) (dissoc cached :cloazure.descriptor/resolution)))
            (is (= [] @requests) "a tag is resolved once; its commit's files are cached")))))))

(deftest a-full-sha-needs-no-ref-resolution
  (with-server (default-fixture)
    (fn [_ requests]
      (is (= :fetch (get-in (descriptor/load-descriptor {:service "appconfig" :api-version "2024-09-01" :ref main-commit
                                                         :descriptors-repo repo :cache-dir (temp-dir)})
                            [:cloazure.descriptor/resolution :from])))
      (is (not-any? #(str/includes? % ".git/") (paths requests))))))

(deftest branches-are-resolved-on-every-load
  (let [cache-dir (temp-dir)
        {:keys [refs-atom] :as fixture} (default-fixture)
        opts {:service "keyvault.secrets" :api-version "7.5" :ref "main" :descriptors-repo repo :cache-dir cache-dir}]
    (with-server fixture
      (fn [_ _]
        (is (= main-commit (get-in (descriptor/load-descriptor opts) [:cloazure.descriptor/resolution :commit])))
        (reset! refs-atom [["refs/heads/main" tag-commit]])
        (is (= tag-commit (get-in (descriptor/load-descriptor opts) [:cloazure.descriptor/resolution :commit]))
            "a branch that moved resolves to its new commit")
        (testing "offline, the last resolution is used"
          (is (= tag-commit (get-in (descriptor/load-descriptor (assoc opts :fetch? false))
                                    [:cloazure.descriptor/resolution :commit]))))))))

(deftest offline-mode-turns-a-miss-into-an-error
  (with-server (default-fixture)
    (fn [_ requests]
      (let [cache-dir (temp-dir)
            opts {:service "keyvault.secrets" :api-version "7.5" :ref "2026.12.0"
                  :descriptors-repo repo :cache-dir cache-dir}]
        (testing ":fetch? false"
          (let [data (failure #(descriptor/load-descriptor (assoc opts :fetch? false)))]
            (is (= [:cognitect.anomalies/unavailable :offline]
                   ((juxt :cognitect.anomalies/category :cloazure.descriptor/reason) data)))
            (is (str/includes? (:cognitect.anomalies/message data) "prefetch"))))
        (testing "CLOAZURE_OFFLINE=1"
          (with-bindings {#'resolve/*getenv* {"CLOAZURE_OFFLINE" "1"}}
            (is (= [:cognitect.anomalies/unavailable :offline] (reason #(descriptor/load-descriptor opts))))
            (is (= [:cognitect.anomalies/unavailable :offline] (reason #(descriptor/load-descriptor (assoc opts :fetch? true))))
                "the environment variable wins over :fetch? true")))
        (is (= [] @requests) "offline mode makes no requests")
        (descriptor/load-descriptor opts)
        (reset! requests [])
        (testing "a warm cache works offline"
          (with-bindings {#'resolve/*getenv* {"CLOAZURE_OFFLINE" "true"}}
            (is (= :cache (get-in (descriptor/load-descriptor opts) [:cloazure.descriptor/resolution :from]))))
          (is (= [] @requests)))
        (testing "an api-version not yet cached is still a miss"
          (is (= [:cognitect.anomalies/unavailable :offline]
                 (reason #(descriptor/load-descriptor (assoc opts :fetch? false :service "appconfig" :api-version "2024-09-01"))))))))))

(deftest tampering-is-detected
  (let [tampered (byte-array (concat kv-7-5 [(byte 32)]))
        {:keys [files-atom] :as fixture} (default-fixture)
        cache-dir (temp-dir)
        opts {:service "keyvault.secrets" :api-version "7.5" :ref tag-commit :descriptors-repo repo :cache-dir cache-dir}
        cached-file (cache/commit-file cache-dir repo tag-commit "descriptors/keyvault.secrets/7.5.json")]
    (reset! files-atom (fixture-files tampered))
    (with-server fixture
      (fn [_ _]
        (testing "a fetched file that does not match index.json is rejected and not cached"
          (let [data (failure #(descriptor/load-descriptor opts))]
            (is (= [:cognitect.anomalies/fault :checksum-mismatch]
                   ((juxt :cognitect.anomalies/category :cloazure.descriptor/reason) data)))
            (is (= (cache/sha256-hex kv-7-5) (:cloazure.descriptor/expected-sha256 data)))
            (is (= (cache/sha256-hex tampered) (:cloazure.descriptor/actual-sha256 data))))
          (is (not (.exists cached-file))))
        (reset! files-atom (fixture-files kv-7-5))
        (descriptor/load-descriptor opts)
        (cache/write! cached-file tampered)
        (testing "a tampered cache file is an error offline"
          (is (= [:cognitect.anomalies/fault :checksum-mismatch] (reason #(descriptor/load-descriptor (assoc opts :fetch? false))))))
        (cache/write! cached-file tampered)
        (testing "and is fetched again online"
          (is (= :fetch (get-in (descriptor/load-descriptor opts) [:cloazure.descriptor/resolution :from])))
          (is (= (seq kv-7-5) (seq (cache/read-bytes cached-file)))))))))

(deftest mirrors-get-no-github-token
  (with-server (default-fixture)
    (fn [base requests]
      (with-bindings {#'fetch/*getenv* {"GITHUB_TOKEN" "t0k"}}
        (let [cache-dir (temp-dir)
              opts {:service "appconfig" :api-version "2024-09-01" :ref "2026.12.0"
                    :descriptors-repo repo :cache-dir cache-dir}]
          (descriptor/load-descriptor opts)
          (is (= [[(str "/" repo ".git/info/refs?service=git-upload-pack") "Basic eC1hY2Nlc3MtdG9rZW46dDBr"]
                  [(str "/" repo "/" tag-commit "/index.json") "Bearer t0k"]
                  [(str "/" repo "/" tag-commit "/descriptors/appconfig/2024-09-01.json") "Bearer t0k"]]
                 @requests))
          (reset! requests [])
          (let [mirrored (descriptor/load-descriptor (assoc opts :mirror-url (str base "/mirror/") :cache-dir (temp-dir)
                                                            :ref tag-commit))]
            (is (= :fetch (get-in mirrored [:cloazure.descriptor/resolution :from])))
            (is (= [[(str "/mirror/" tag-commit "/index.json") nil]
                    [(str "/mirror/" tag-commit "/descriptors/appconfig/2024-09-01.json") nil]]
                   @requests)))
          (testing "CLOAZURE_DESCRIPTORS_MIRROR"
            (reset! requests [])
            (with-bindings {#'resolve/*getenv* {"CLOAZURE_DESCRIPTORS_MIRROR" (str base "/mirror")}}
              (descriptor/load-descriptor (assoc opts :cache-dir (temp-dir) :ref tag-commit)))
            (is (every? #(str/starts-with? % "/mirror/") (paths requests)))))))))

(deftest lookup-failures-are-not-found
  (with-server (default-fixture)
    (fn [_ _]
      (let [opts {:service "keyvault.secrets" :api-version "7.5" :ref "2026.12.0"
                  :descriptors-repo repo :cache-dir (temp-dir)}]
        (is (= [:cognitect.anomalies/not-found :ref-not-found] (reason #(descriptor/load-descriptor (assoc opts :ref "2099.1.0")))))
        (let [data (failure #(descriptor/load-descriptor (assoc opts :service "storage.blob")))]
          (is (= :service-not-found (:cloazure.descriptor/reason data)))
          (is (= ["appconfig" "keyvault.secrets"] (:cloazure.descriptor/available data))))
        (let [data (failure #(descriptor/load-descriptor (assoc opts :api-version "7.4")))]
          (is (= :api-version-not-found (:cloazure.descriptor/reason data)))
          (is (= ["7.5"] (:cloazure.descriptor/available data))))))))

(deftest an-unsupported-index-version-fails-clearly
  (let [{:keys [files-atom] :as fixture} (default-fixture)]
    (swap! files-atom assoc (str tag-commit "/index.json")
           (json/write-value-as-bytes {"index-version" 2 "services" {}}))
    (with-server fixture
      (fn [_ _]
        (is (= [:cognitect.anomalies/unsupported :unsupported-index-version]
               (reason #(descriptor/load-descriptor {:service "appconfig" :api-version "2024-09-01" :ref tag-commit
                                                     :descriptors-repo repo :cache-dir (temp-dir)}))))))))

(deftest validates-options
  (doseq [[opts why] [[{:api-version "7.5"} "no service"]
                      [{:service "KeyVault" :api-version "7.5"} "bad service id"]
                      [{:service "keyvault.secrets"} "no api-version"]
                      [{:service "keyvault.secrets" :api-version "../7.5"} "path in api-version"]
                      [{:service "keyvault.secrets" :api-version "7.5" :ref "a/../b"} "bad ref"]
                      [{:service "keyvault.secrets" :api-version "7.5" :fetch? "no"} "non-boolean fetch?"]
                      [{:service "keyvault.secrets" :api-version "7.5" :mirror-url "ftp://x"} "bad mirror"]
                      [{:service "keyvault.secrets" :api-version "7.5" :source :descriptors} "unknown source"]]]
    (testing why
      (is (= [:cognitect.anomalies/incorrect :invalid-options] (reason #(descriptor/load-descriptor opts)))))))

(deftest parses-git-ref-advertisements
  (let [refs (fetch/parse-advertisement
              (.getBytes ^String (advertisement [["HEAD" main-commit] ["refs/heads/main" main-commit]
                                                 ["refs/tags/v1" tag-commit] ["refs/tags/v1^{}" main-commit]])
                         StandardCharsets/UTF_8))]
    (is (= {"HEAD" main-commit "refs/heads/main" main-commit "refs/tags/v1" tag-commit "refs/tags/v1^{}" main-commit}
           refs)))
  (with-server {:refs (constantly [["refs/heads/v1" main-commit] ["refs/tags/v1" tag-commit]
                                   ["refs/tags/v1^{}" main-commit]])
                :files (constantly {})}
    (fn [_ _]
      (is (= {:commit main-commit :tag? true} (fetch/ref-commit {:repo repo} "v1"))
          "an annotated tag is peeled, and a tag wins over a branch")
      (is (nil? (fetch/ref-commit {:repo repo} "v2"))))))

(deftest prefetch-bakes-descriptors-onto-the-classpath
  (let [project (temp-dir)
        resources (io/file project "resources")
        config (io/file project "cloazure.edn")
        cache-dir (temp-dir)]
    (spit config (pr-str {:ref "2026.12.0"
                          :descriptors-repo repo
                          :services {"keyvault.secrets" ["7.5"] 'appconfig ["2024-09-01"]}
                          :resources (str resources)}))
    (with-server (default-fixture)
      (fn [_ _]
        (let [run #(binding [*out* (java.io.StringWriter.)]
                     (prefetch/prefetch {:config (str config) :cache-dir (str cache-dir)}))
              first-run (run)
              kv-file (io/file resources "cloazure" "descriptors" "keyvault.secrets" "7.5.json")]
          (is (= [["appconfig" "2024-09-01" :written] ["keyvault.secrets" "7.5" :written]]
                 (mapv (juxt :service :api-version :status) first-run)))
          (is (= (seq kv-7-5) (seq (cache/read-bytes kv-file))))
          (is (= #{:unchanged} (set (map :status (run)))))
          (testing "the runtime then resolves them from the classpath, offline"
            (with-classpath resources
              #(let [loaded (descriptor/load-descriptor {:service "keyvault.secrets" :api-version "7.5" :fetch? false
                                                         :cache-dir (temp-dir)})]
                 (is (= {:from :classpath :resource "cloazure/descriptors/keyvault.secrets/7.5.json"}
                        (:cloazure.descriptor/resolution loaded)))
                 (is (= "7.5" (get-in loaded [:service :api-version])))))))))
    (testing "config errors"
      (is (= :invalid-config (:cloazure.descriptor/reason
                              (failure #(prefetch/prefetch {:config (str (io/file project "missing.edn"))})))))
      (spit config (pr-str {:services {"appconfig" "2024-09-01"}}))
      (is (= :invalid-config (:cloazure.descriptor/reason (failure #(prefetch/prefetch {:config (str config)}))))))))

(deftest a-misplaced-classpath-descriptor-is-rejected
  (let [resources (temp-dir)
        file (io/file resources "cloazure" "descriptors" "keyvault.secrets" "7.6.json")]
    (cache/write! file kv-7-5)
    (with-classpath resources
      #(is (= [:cognitect.anomalies/incorrect :descriptor-mismatch]
              (reason (fn [] (descriptor/load-descriptor {:service "keyvault.secrets" :api-version "7.6" :fetch? false
                                                          :cache-dir (temp-dir)}))))))))

(def ^:private facade-golden-root
  "Checked-in golden output, on the client test classpath so the client tests
   can require it."
  (io/file "modules" "client" "test"))

(def ^:private facade-golden-opts
  {:service "keyvault.secrets" :api-version "7.6" :ref "2026.12.0" :descriptors-repo repo
   :namespace 'cloazure.facade-fixture.keyvault.secrets.v7-6})

(defn- generate-facade
  "Generates the golden facade from the local Key Vault Secrets 7.6 golden
   descriptor, served by a fixture repository, then calls (f result opts)."
  [overrides f]
  (let [kv-7-6 (golden "keyvault.secrets" "7.6")
        files {(str tag-commit "/index.json") (index-json [["keyvault.secrets" "7.6" kv-7-6]])
               (str tag-commit "/descriptors/keyvault.secrets/7.6.json") kv-7-6}
        opts (merge facade-golden-opts {:cache-dir (temp-dir)} overrides)]
    (with-server {:refs (constantly [["refs/tags/2026.12.0" tag-commit]]) :files (constantly files)}
      (fn [_ _] (f (facade/generate opts) opts)))))

(defn regenerate-facade-golden!
  "Rewrites the golden facade after an intended change to the generator or
   to the 7.6 golden descriptor."
  []
  (generate-facade {:source-root (str facade-golden-root)} (fn [result _] result)))

(deftest facade-generation-matches-the-golden-and-is-byte-stable
  (let [root (temp-dir)]
    (try
      (generate-facade
       {:source-root (str root)}
       (fn [{:keys [commit sha256 files]} opts]
         (is (= [tag-commit (cache/sha256-hex (golden "keyvault.secrets" "7.6"))] [commit sha256]))
         (is (= '[cloazure.facade-fixture.keyvault.secrets.v7-6
                  cloazure.facade-fixture.keyvault.secrets.v7-6.items
                  cloazure.facade-fixture.keyvault.secrets.v7-6.pages]
                (mapv :namespace files)))
         (is (= [:written :written :written] (mapv :status files)))
         (doseq [{:keys [file]} files
                 :let [relative (str (.relativize (.toPath root) (.toPath (io/file file))))]]
           (is (= (seq (cache/read-bytes (io/file facade-golden-root relative)))
                  (seq (cache/read-bytes (io/file file))))
               (str relative " differs from the golden; if intended, run (regenerate-facade-golden!)")))
         (let [output (fn [entries] (mapv #(vec (cache/read-bytes (io/file (:file %)))) entries))
               expected (output files)
               cached (assoc opts :fetch? false)]
           (is (= [:unchanged :unchanged :unchanged] (mapv :status (:files (facade/generate cached)))))
           (doseq [{:keys [file]} files] (io/delete-file file))
           (is (= expected (output (:files (facade/generate cached))))))))
      (finally
        (doseq [file (reverse (file-seq root))]
          (io/delete-file file))))))

(deftest facade-docstrings-bound-their-shapes
  (let [string {:kind :string}
        ref (fn [type-name] {:kind :ref :name type-name})
        model (fn [type-name & properties]
                {:kind :model :name type-name
                 :properties (mapv (fn [[property-name type required]]
                                     {:name property-name :wire (name property-name) :type type :required required})
                                   properties)})
        operation (fn [op body-type]
                    {:name op :client :c :http {:method :post :path "/x"} :responses [{:status [204]}]
                     :body {:mode :param :param {:name :body :required true :type body-type}}})
        descriptor {:clients {:c {:endpoint {:params []}}}
                    :types {:Node (model :Node [:id string true] [:child (ref :Node)] [:color (ref :Color)] [:deep (ref :A)])
                            :Color {:kind :enum :name :Color :values (mapv #(hash-map :value (str "c" %)) (range 8))}
                            :A (model :A [:b (ref :B)])
                            :B (model :B [:c (ref :C)])
                            :C (model :C [:x string])
                            :Big (apply model :Big (for [i (range 25)] [(keyword (str "p" i)) string]))}
                    :cloazure/index {:operation-params
                                     (into {} (for [[op type-name] {:make :Node :big :Big}]
                                                [op {:by-name {:body {:name :body :required true :type (ref type-name)}}}]))}}
        doc (fn [op type-name] (#'facade/docstring descriptor op (operation op (ref type-name)) :invoke))]
    (is (str/includes? (doc :make :Node)
                       (str "  Request shapes (:kebab keys):\n"
                            "    :body Node\n"
                            "      :id string, required\n"
                            "      :child Node\n"
                            "      :color Color enum, one of \"c0\", \"c1\", \"c2\", \"c3\", \"c4\", \"c5\", ...\n"
                            "      :deep A\n"
                            "        :b B\n\n"
                            "  Result: nil; the response has no body.")))
    (let [lines (str/split-lines (doc :big :Big))
          shape (take-while (complement str/blank?) (rest (drop-while #(not= "  Request shapes (:kebab keys):" %) lines)))]
      (is (= 21 (count shape)))
      (is (= "    ..." (last shape))))))

(deftest ^:integration released-key-vault-facade-records-its-pin
  (let [root (temp-dir)]
    (try
      (let [{:keys [files]} (facade/generate {:service "keyvault.secrets" :api-version "7.6" :ref "2026.12.4"
                                              :namespace 'myapp.keyvault.secrets.v7-6
                                              :source-root (str root)})]
        (is (= 3 (count files)))
        (doseq [{:keys [file]} files]
          (is (= {:api-version "7.6" :commit "fc2b5d871a4a6276c944f8aad0673b0a8f4e77c3d1f3113ab88bc722182ceb99"
                  :descriptors-repo "jeremymeng/cloazure-descriptors" :format-version facade/format-version
                  :service "keyvault.secrets"
                  :sha256 "959c9640d8748911efddcdeefa7fc40f6023303d630b7935d6ba6e9de8fc5d48"}
                 (read-string (subs (second (str/split-lines (slurp file))) 3))))))
      (finally
        (doseq [file (reverse (file-seq root))]
          (io/delete-file file))))))

(deftest ^:integration resolves-the-default-release-from-github
  (let [cache-dir (temp-dir)
        loaded (descriptor/load-descriptor {:service "keyvault.secrets" :api-version "7.5" :cache-dir cache-dir})]
    (is (= {:from :fetch :descriptors-repo typespec/default-descriptors-repo :ref typespec/default-ref
            :commit "0cd0fad2b16e46df628aaa8b62ef4882d7dab33e9ef5a337144ae7e55d205019"}
           (select-keys (:cloazure.descriptor/resolution loaded) [:from :descriptors-repo :ref :commit])))
    (is (= :cache (get-in (descriptor/load-descriptor {:service "keyvault.secrets" :api-version "7.5" :cache-dir cache-dir
                                                       :fetch? false})
                          [:cloazure.descriptor/resolution :from])))))
