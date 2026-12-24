(ns cloazure.dev.live-gate
  "Pre-release live gate (docs/adr/0038-release-versioning.md): runs live
  tests against Azure for the current commit and verifies that no cloazure
  test resources are left behind.

  By default the gate runs the `representative` selection: one focused ^:live
  scenario per service in that list (including a Storage Blob staged-block
  round trip), each in its own JVM, concurrently. With
  --full it runs every ^:live test, partitioned by `full-partition` into one
  JVM per service (module tests in two), also concurrently; a ^:live
  namespace missing from the partition, or in it twice, stops the gate. Every
  worker must run exactly its expected number of tests.

    clojure -M:live-gate                         representative, module sources
    clojure -M:live-gate --jars 0.1.0-alpha.1    representative, module jars
                                                 built and installed first
    clojure -M:live-gate --full [--jars <v>]     every ^:live test
    clojure -M:live-gate --focus <ns>            one JVM with these kaocha
                                                 arguments, after the gate's
                                                 options (focused runs)

  Options: --parallel N (at most N workers at once; 1 runs them serially),
  --allow-dirty (run with uncommitted changes), --allow-existing (cloazure
  resources that already exist are reported but don't fail the gate). Uses
  the az CLI login; the suites need no other secrets. Subscription and tenant
  IDs are not printed and are redacted from test output.

  Exits 0 when the tests pass and cleanup is verified, 1 when tests fail, run
  no tests or leave resources behind, 2 when az isn't signed in and 3 when
  the gate can't start."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io BufferedReader InputStreamReader)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent Semaphore TimeUnit)
           (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

(def group
  "Clojars group of the cloazure modules."
  "io.github.jeremymeng")

(def representative
  "The default gate selection: one focused ^:live scenario per service, each
  covering a different slice of the runtime. Every fixture provisions its own
  randomly named resource group, so the workers share no Azure resources."
  [{:service "arm-resources"
    :covers "management plane, paging and LRO"
    :test 'cloazure.arm-resources.pilot-test/arm-resources-lifecycle}
   {:service "keyvault-secrets"
    :covers "Entra ID data plane"
    :test 'cloazure.keyvault-secrets.pilot-test/key-vault-secret-lifecycle}
   {:service "contentsafety"
    :covers "API-key auth and key rotation"
    :test 'cloazure.contentsafety.pilot-test/analyze-text-with-a-rotated-api-key}
   {:service "storage-blob"
    :covers "Entra ID data plane, XML block-list commit and binary download"
    :test 'cloazure.storage-blob.pilot-test/blob-block-round-trip}])

(def full-partition
  "--full workers: every namespace with ^:live tests, each in exactly one
  worker (one per service; module tests in two). Workers provision their own
  randomly named resources, and the App Configuration tests stay in one worker
  so the Free-tier limit of one store per subscription can't bite."
  [{:label "keyvault-secrets" :namespaces '[cloazure.keyvault-secrets.pilot-test
                                            cloazure.keyvault-secrets.guide-test]}
   {:label "keyvault-keys" :namespaces '[cloazure.keyvault-keys.pilot-test
                                         cloazure.keyvault-keys.guide-test]}
   {:label "keyvault-certificates" :namespaces '[cloazure.keyvault-certificates.pilot-test
                                                 cloazure.keyvault-certificates.guide-test]}
   {:label "appconfig" :namespaces '[cloazure.appconfig.pilot-test
                                     cloazure.appconfig.guide-test]}
   {:label "storage-queue" :namespaces '[cloazure.storage-queue.pilot-test
                                         cloazure.storage-queue.guide-test]}
   {:label "storage-fileshare" :namespaces '[cloazure.storage-fileshare.pilot-test
                                             cloazure.storage-fileshare.guide-test]}
   {:label "storage-blob" :namespaces '[cloazure.storage-blob.pilot-test
                                        cloazure.storage-blob.guide-test]}
   {:label "storage-datalake" :namespaces '[cloazure.storage-datalake.pilot-test
                                            cloazure.storage-datalake.guide-test]}
   {:label "arm-resources" :namespaces '[cloazure.arm-resources.pilot-test
                                         cloazure.arm-resources.guide-test]}
   {:label "loadtesting" :namespaces '[cloazure.loadtesting.pilot-test
                                       cloazure.loadtesting.guide-test]}
   {:label "monitor-query-metrics" :namespaces '[cloazure.monitor-query-metrics.pilot-test
                                                 cloazure.monitor-query-metrics.guide-test]}
   {:label "monitor-query-logs" :namespaces '[cloazure.monitor-query-logs.pilot-test
                                              cloazure.monitor-query-logs.guide-test]}
   {:label "document-intelligence" :namespaces '[cloazure.document-intelligence.pilot-test
                                                 cloazure.document-intelligence.guide-test]}
   {:label "contentsafety" :namespaces '[cloazure.contentsafety.pilot-test]}
   {:label "client" :namespaces '[cloazure.client-live-test]}
   {:label "modules" :namespaces '[cloazure.core.policies.bearer-token-live-test
                                   cloazure.http.jdk-test
                                   cloazure.identity.cli-live-test
                                   cloazure.identity.default-live-test
                                   cloazure.identity.managed-identity-test
                                   cloazure.identity.java-live-test
                                   cloazure.otel-live-test]}])

(def live-test-roots
  "Directories holding the ^:live test namespaces (tools/test has none)."
  ["modules" "services"])

(defn source-live-tests
  "Counts the ^:live deftests (including pending ones, which kaocha counts as
  tests) in the source of one namespace; returns [ns-symbol count], or nil
  when it has none. A ^:live namespace counts all its deftests. Kaocha
  doesn't count skipped tests, so conditional live tests must use
  :kaocha/pending rather than :kaocha/skip."
  [source]
  (when-let [[_ ns-meta ns-name] (re-find #"\(ns\s+(\^:live\s+)?([^\s()]+)" source)]
    (let [n (count (re-seq (if ns-meta
                             #"\(deftest\s"
                             #"\(deftest\s+\^(?::live\b|\{[^}]*:live\s+true\b)")
                           source))]
      (when (pos? n) [(symbol ns-name) n]))))

(defn live-tests
  "Namespace symbol -> ^:live deftest count, from the test sources under
  live-test-roots."
  []
  (into (sorted-map)
        (comp (filter #(re-find #"[/\\]test[/\\].*\.clj$" (str %)))
              (keep #(source-live-tests (slurp %))))
        (mapcat #(file-seq (io/file %)) live-test-roots)))

(defn partition-problems
  "Problems with a worker partition against the live test counts: ^:live
  namespaces in no worker or in more than one, and listed namespaces without
  ^:live tests."
  [partition live]
  (let [assigned (frequencies (mapcat :namespaces partition))]
    (concat
     (for [n (keys live) :when (not (assigned n))] (str n " is in no --full worker"))
     (for [[n k] assigned :when (< 1 k)] (str n " is in " k " --full workers"))
     (for [n (keys assigned) :when (not (live n))] (str n " has no ^:live tests")))))

(def leftover-queries
  "Kind of leftover -> az arguments listing it. Every live fixture names its
  resource groups, subscription deployments and soft-deletable accounts with
  a cloazure prefix."
  {:resource-groups ["group" "list"]
   :subscription-deployments ["deployment" "sub" "list"]
   :deleted-key-vaults ["keyvault" "list-deleted" "--resource-type" "vault"]
   :deleted-app-configuration-stores ["appconfig" "list-deleted"]
   :deleted-cognitive-services-accounts ["cognitiveservices" "account" "list-deleted"]
   :deleted-log-analytics-workspaces ["monitor" "log-analytics" "workspace" "list-deleted-workspaces"]})

(defn parse-args
  "Parses command-line arguments. The first argument that isn't a gate
  option, and everything after it, goes to kaocha; a leading -- is dropped
  (PowerShell strips it from function arguments anyway)."
  [args]
  (loop [[arg & more :as remaining] args
         opts {:kaocha-args []}]
    (case arg
      nil opts
      "--" (assoc opts :kaocha-args (vec more))
      "--jars" (if (and (first more) (not (str/starts-with? (first more) "--")))
                 (recur (rest more) (assoc opts :jars (first more)))
                 (throw (ex-info "--jars needs a version" {})))
      "--allow-dirty" (recur more (assoc opts :allow-dirty true))
      "--allow-existing" (recur more (assoc opts :allow-existing true))
      "--full" (recur more (assoc opts :full true))
      "--parallel" (if-let [n (some-> (first more) parse-long)]
                     (if (pos? n)
                       (recur (rest more) (assoc opts :parallel n))
                       (throw (ex-info "--parallel needs a positive number" {})))
                     (throw (ex-info "--parallel needs a positive number" {})))
      (assoc opts :kaocha-args (vec remaining)))))

(defn workers
  "The kaocha runs for the parsed options, one JVM each: the representative
  selection by default, the full-partition (every ^:live test, one worker per
  service) with --full, or one run of the given kaocha arguments. :tests is
  the exact test count a worker must run, from live (namespace -> ^:live
  deftest count); custom runs need at least one test."
  [{:keys [full kaocha-args]} live]
  (cond
    (seq kaocha-args) [{:label "custom" :kaocha-args kaocha-args}]
    full (mapv (fn [{:keys [label namespaces]}]
                 {:label label
                  :kaocha-args (vec (mapcat (fn [n] ["--focus" (str n)]) namespaces))
                  :tests (reduce + (map #(get live % 0) namespaces))})
               full-partition)
    :else (mapv (fn [{:keys [service test]}]
                  {:label service :kaocha-args ["--focus" (str test)] :tests 1})
                representative)))

(defn kaocha-summary
  "Parses the last kaocha summary line in output, such as
  \"1 tests, 16 assertions, 1 errors, 0 failures.\", else nil."
  [output]
  (when-let [[_ tests assertions errors failures]
             (last (re-seq #"(?m)^(\d+) tests?, (\d+) assertions?(?:, (\d+) errors?)?(?:, \d+ pending)?, (\d+) failures?\."
                           (str output)))]
    {:tests (parse-long tests)
     :assertions (parse-long assertions)
     :errors (if errors (parse-long errors) 0)
     :failures (parse-long failures)}))

(defn worker-problem
  "Returns why a finished worker fails the gate, else nil. A run whose test
  count differs from the selection (a misspelled or untagged test is skipped
  and kaocha still exits 0) fails, as does a run with no assertions."
  [{:keys [tests]} {:keys [exit output]}]
  (let [summary (kaocha-summary output)]
    (cond
      (nil? summary) (str "no kaocha summary (exit " exit ")")
      (not (zero? exit)) (format "kaocha exit %d: %d errors, %d failures"
                                 exit (:errors summary) (:failures summary))
      (pos? (+ (:errors summary) (:failures summary))) "errors or failures reported"
      (and tests (not= tests (:tests summary)))
      (format "ran %d tests, expected exactly %d" (:tests summary) tests)
      (zero? (:tests summary)) "ran no tests"
      (zero? (:assertions summary)) "made no assertions")))

(defn redact
  "Replaces every occurrence of the non-blank secrets in s, ignoring case."
  [s secrets]
  (reduce (fn [s ^String secret]
            (if (str/blank? secret)
              s
              (str/replace s (re-pattern (str "(?i)" (Pattern/quote secret))) "<redacted>")))
          s
          secrets))

(defn login-problem
  "Returns advice when az output shows a missing or expired sign-in, else nil."
  [output]
  (when (re-find #"(?i)AADSTS(70043|700082|50173|50076|50078|530003)|az login|refresh token|not logged in"
                 (str output))
    (str "The az CLI sign-in is missing or expired"
         (when-let [code (re-find #"AADSTS\d+" (str output))] (str " (" code ")"))
         ". Run `az login` and re-run the gate.")))

(defn new-leftovers
  "Leftovers in after that were not in before, by kind; kinds with none are
  omitted."
  [before after]
  (into (sorted-map)
        (keep (fn [[kind names]]
                (when-let [fresh (seq (remove (set (get before kind)) names))]
                  [kind (vec fresh)])))
        after))

(defn jars-alias
  "Alias whose :extra-deps replace every module's :local/root with the
  installed jar at version."
  [modules version]
  {:extra-deps (into (sorted-map)
                     (map (fn [m] [(symbol group (str "cloazure-" m)) {:mvn/version version}]))
                     modules)})

(defn- run-process
  [command]
  (let [process (.start (ProcessBuilder. ^java.util.List (vec command)))
        out (future (slurp (.getInputStream process) :encoding "UTF-8"))
        err (future (slurp (.getErrorStream process) :encoding "UTF-8"))]
    (.close (.getOutputStream process))
    (when-not (.waitFor process 10 TimeUnit/MINUTES)
      (.destroyForcibly process)
      (throw (ex-info (str (str/join " " command) " timed out") {})))
    {:exit (.exitValue process) :out (str/trim @out) :err (str/trim @err)}))

(def ^:private print-lock (Object.))

(defn- run-worker
  "Returns a future that waits for a permit from slots, runs a worker JVM and
  returns {:exit :output :minutes}. Its merged output is printed line by line
  with a [label] prefix and with the secrets redacted. A worker is never
  stopped early, so its fixture cleanup always finishes."
  [command {:keys [label]} env secrets ^Semaphore slots]
  (future
    (.acquire slots)
    (try
      (let [pb (doto (ProcessBuilder. ^java.util.List (vec command))
                 (.redirectErrorStream true))
            _ (doseq [[k v] env] (.put (.environment pb) k v))
            started (System/nanoTime)
            process (.start pb)
            _ (.close (.getOutputStream process))
            reader (BufferedReader. (InputStreamReader. (.getInputStream process) StandardCharsets/UTF_8))
            lines (volatile! [])
            read-error (try
                         (loop []
                           (when-let [line (.readLine reader)]
                             (let [line (redact line secrets)]
                               (locking print-lock (println (str "[" label "] " line)))
                               (vswap! lines conj line)
                               (recur))))
                         (catch java.io.IOException e e))]
        {:exit (.waitFor process)
         :output (cond-> (str/join "\n" @lines)
                   read-error (str "\nlive gate: lost worker output: " (ex-message read-error)))
         :minutes (/ (- (System/nanoTime) started) 6e10)})
      (catch java.io.IOException e
        {:exit -1 :output (str "live gate: could not start the worker: " (ex-message e)) :minutes 0.0})
      (finally (.release slots)))))

(defn- windows? []
  (str/starts-with? (System/getProperty "os.name") "Windows"))

(defn- az [& args]
  (run-process (into (if (windows?) ["cmd.exe" "/c" "az"] ["az"])
                     (concat args ["--only-show-errors"]))))

(defn- az! [& args]
  (let [{:keys [exit out err]} (apply az args)]
    (when-not (zero? exit)
      (throw (ex-info (str "az " (str/join " " (take 2 args)) " failed: " err)
                      {:login-problem (login-problem err)})))
    out))

(defn- git! [& args]
  (let [{:keys [exit out err]} (run-process (into ["git"] args))]
    (when-not (zero? exit)
      (throw (ex-info (str "git " (first args) " failed: " err) {})))
    out))

(defn leftovers
  "Lists the cloazure test resources left in the signed-in subscription."
  []
  (into (sorted-map)
        (map (fn [[kind args]]
               [kind (->> (apply az! (concat args ["--query" "[?starts_with(name, 'cloazure')].name"
                                                   "--output" "tsv"]))
                          str/split-lines
                          (map str/trim)
                          (remove str/blank?)
                          sort
                          vec)]))
        leftover-queries))

(defn- account []
  (let [[subscription tenant] (str/split (az! "account" "show" "--query" "[id, tenantId]"
                                              "--output" "tsv")
                                         #"\s+")]
    ;; account show reads the local cache; a token request proves the sign-in.
    (az! "account" "get-access-token" "--resource" "https://management.azure.com/"
         "--query" "expiresOn" "--output" "tsv")
    {:subscription subscription :tenant tenant}))

(defn- print-leftovers [title found]
  (println title)
  (doseq [[kind names] found :when (seq names)]
    (println " " (name kind) ":" (str/join ", " names))))

(defn- test-command
  "java command running kaocha's ^:live tier, on the sources or on the
  installed jars at version. Each worker appends its kaocha arguments."
  [version]
  (let [create-basis (requiring-resolve 'clojure.tools.build.api/create-basis)
        java-command (requiring-resolve 'clojure.tools.build.api/java-command)
        modules (when version @(requiring-resolve 'build/module-order))
        basis (create-basis (cond-> {:project "deps.edn" :aliases [:test]}
                              version (assoc :extra {:aliases {:cloazure/jars (jars-alias modules version)}}
                                             :aliases [:test :cloazure/jars])))
        roots (map str (:classpath-roots basis))]
    (when version
      (when-let [sources (seq (filter #(re-find #"modules[/\\][^/\\]+[/\\]src" %) roots))]
        (throw (ex-info (str "Jar mode still has module sources on the classpath: " (vec sources)) {})))
      (doseq [m modules
              :let [jar (str "cloazure-" m "-" version ".jar")]]
        (when-not (some #(str/ends-with? % jar) roots)
          (throw (ex-info (str "Jar mode classpath lacks " jar) {})))))
    (:command-args (java-command {:basis basis
                                  :main 'clojure.main
                                  :main-args ["-m" "kaocha.runner" "--no-color" "--focus-meta" ":live"]}))))

(defn- ensure-bicep!
  "Concurrent fixtures would race to install the Bicep CLI on first use."
  []
  (when-not (zero? (:exit (az "bicep" "version")))
    (az! "bicep" "install")))

(defn- print-results [workers results]
  (doseq [[{:keys [label]} {:keys [minutes problem summary]}] (map vector workers results)]
    (println (format "  %-18s %-6s %5.1f min  %s"
                     label (if problem "FAILED" "passed") minutes
                     (or problem (format "%d tests, %d assertions" (:tests summary) (:assertions summary)))))))

(defn run-gate
  "Runs the gate and returns the process exit code."
  [{:keys [jars allow-dirty allow-existing full kaocha-args parallel] :as opts}]
  (let [commit (git! "rev-parse" "HEAD")
        dirty (git! "status" "--porcelain")
        live (live-tests)
        workers (workers opts live)
        parallel (min (count workers) (or parallel (count workers)))
        selection (cond (seq kaocha-args) "custom" full "full" :else "representative")
        problems (when (and full (empty? kaocha-args)) (seq (partition-problems full-partition live)))]
    (println "Live gate for commit" commit (if jars (str "against jars " jars) "against sources")
             (str "(" selection ": " (str/join ", " (map :label workers)) "; up to " parallel " at once)"))
    (cond
      problems
      (do (println "The --full partition (full-partition in cloazure.dev.live-gate) doesn't match the ^:live tests:")
          (doseq [p problems] (println " " p))
          3)

      (and (seq dirty) (not allow-dirty))
      (do (println "The worktree has uncommitted changes; commit them or pass --allow-dirty:\n" dirty)
          3)

      :else
      (let [{:keys [subscription tenant]} (account)
            _ (println "Signed in to az (subscription and tenant IDs are not printed).")
            before (leftovers)]
        (if (and (some seq (vals before)) (not allow-existing))
          (do (print-leftovers "cloazure resources already exist; clean them up or pass --allow-existing:" before)
              3)
          (let [_ (when (some seq (vals before)) (print-leftovers "Pre-existing cloazure resources (ignored):" before))
                _ (when jars ((requiring-resolve 'build/install-all) {:version jars}))
                _ (when (< 1 parallel) (ensure-bicep!))
                command (test-command jars)
                env-subscription (System/getenv "AZURE_SUBSCRIPTION_ID")
                env-tenant (System/getenv "AZURE_TENANT_ID")
                env (cond-> {"CLOAZURE_TEST_MODE" "live"}
                      (str/blank? env-subscription) (assoc "AZURE_SUBSCRIPTION_ID" subscription)
                      (str/blank? env-tenant) (assoc "AZURE_TENANT_ID" tenant))
                secrets [subscription tenant env-subscription env-tenant]
                slots (Semaphore. parallel true)
                started (System/nanoTime)
                runs (mapv #(run-worker (into command (:kaocha-args %)) % env secrets slots) workers)
                results (mapv (fn [worker run]
                                (let [{:keys [output] :as result} @run]
                                  (assoc result
                                         :summary (kaocha-summary output)
                                         :problem (worker-problem worker result))))
                              workers runs)
                minutes (/ (- (System/nanoTime) started) 6e10)
                fresh (new-leftovers before (leftovers))
                passed? (and (not-any? :problem results) (empty? fresh))]
            (println)
            (println (format "Live gate: commit %s, %s, %s selection, %d worker(s), up to %d at once, %.1f min"
                             commit (if jars (str "jars " jars) "sources") selection (count workers) parallel minutes))
            (print-results workers results)
            (if (seq fresh)
              (print-leftovers "FAILED: cleanup left cloazure resources behind:" fresh)
              (println "Cleanup verified: no cloazure resource groups, subscription deployments or soft-deleted accounts left."))
            (if passed?
              (do (println "PASSED") 0)
              (do (println "FAILED") 1))))))))

(defn -main
  "Runs the live gate; see the namespace docstring."
  [& args]
  (let [code (try
               (run-gate (parse-args args))
               (catch clojure.lang.ExceptionInfo e
                 (if-let [advice (:login-problem (ex-data e))]
                   (do (println advice) 2)
                   (do (println (ex-message e)) 3))))]
    (shutdown-agents)
    (System/exit code)))
