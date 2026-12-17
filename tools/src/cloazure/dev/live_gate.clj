(ns cloazure.dev.live-gate
  "Pre-release live gate (docs/adr/0038-release-versioning.md): runs every
  ^:live suite against Azure for the current commit and verifies that no
  cloazure test resources are left behind.

    clojure -M:live-gate                         against the module sources
    clojure -M:live-gate --jars 0.1.0-alpha.1    against the module jars,
                                                 built and installed first
    clojure -M:live-gate --focus <ns>            extra kaocha arguments, after
                                                 the gate's options

  Options: --allow-dirty (run with uncommitted changes), --allow-existing
  (cloazure resources that already exist are reported but don't fail the
  gate). Uses the az CLI login; the suites need no other secrets.

  Exits 0 when the suites pass and cleanup is verified, 1 when tests fail or
  resources are left over, 2 when az isn't signed in and 3 when the gate
  can't start."
  (:require [clojure.string :as str])
  (:import (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(def group
  "Clojars group of the cloazure modules."
  "io.github.jeremymeng")

(def leftover-queries
  "Kind of leftover -> az arguments listing it. Every live fixture names its
  resource groups, subscription deployments and soft-deletable accounts with
  a cloazure prefix."
  {:resource-groups ["group" "list"]
   :subscription-deployments ["deployment" "sub" "list"]
   :deleted-key-vaults ["keyvault" "list-deleted" "--resource-type" "vault"]
   :deleted-app-configuration-stores ["appconfig" "list-deleted"]
   :deleted-cognitive-services-accounts ["cognitiveservices" "account" "list-deleted"]})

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
      (assoc opts :kaocha-args (vec remaining)))))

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
  [command {:keys [env inherit?]}]
  (let [pb (ProcessBuilder. ^java.util.List (vec command))]
    (doseq [[k v] env] (.put (.environment pb) k v))
    (when inherit? (.inheritIO pb))
    (let [process (.start pb)]
      (if inherit?
        {:exit (.waitFor process)}
        (let [out (future (slurp (.getInputStream process) :encoding "UTF-8"))
              err (future (slurp (.getErrorStream process) :encoding "UTF-8"))]
          (.close (.getOutputStream process))
          (when-not (.waitFor process 10 TimeUnit/MINUTES)
            (.destroyForcibly process)
            (throw (ex-info (str (str/join " " command) " timed out") {})))
          {:exit (.exitValue process) :out (str/trim @out) :err (str/trim @err)})))))

(defn- windows? []
  (str/starts-with? (System/getProperty "os.name") "Windows"))

(defn- az [& args]
  (run-process (into (if (windows?) ["cmd.exe" "/c" "az"] ["az"])
                     (concat args ["--only-show-errors"]))
               {}))

(defn- az! [& args]
  (let [{:keys [exit out err]} (apply az args)]
    (when-not (zero? exit)
      (throw (ex-info (str "az " (str/join " " (take 2 args)) " failed: " err)
                      {:login-problem (login-problem err)})))
    out))

(defn- git! [& args]
  (let [{:keys [exit out err]} (run-process (into ["git"] args) {})]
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
  installed jars at version."
  [version kaocha-args]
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
                                  :main-args (into ["-m" "kaocha.runner" "--focus-meta" ":live"]
                                                   kaocha-args)}))))

(defn run-gate
  "Runs the gate and returns the process exit code."
  [{:keys [jars allow-dirty allow-existing kaocha-args]}]
  (let [commit (git! "rev-parse" "HEAD")
        dirty (git! "status" "--porcelain")]
    (println "Live gate for commit" commit (if jars (str "against jars " jars) "against sources"))
    (if (and (seq dirty) (not allow-dirty))
      (do (println "The worktree has uncommitted changes; commit them or pass --allow-dirty:\n" dirty)
          3)
      (let [{:keys [subscription tenant]} (account)
            _ (println "Subscription" subscription "tenant" tenant)
            before (leftovers)]
        (if (and (some seq (vals before)) (not allow-existing))
          (do (print-leftovers "cloazure resources already exist; clean them up or pass --allow-existing:" before)
              3)
          (let [_ (when (some seq (vals before)) (print-leftovers "Pre-existing cloazure resources (ignored):" before))
                _ (when jars ((requiring-resolve 'build/install-all) {:version jars}))
                command (test-command jars kaocha-args)
                env (cond-> {"CLOAZURE_TEST_MODE" "live"}
                      (str/blank? (System/getenv "AZURE_SUBSCRIPTION_ID")) (assoc "AZURE_SUBSCRIPTION_ID" subscription)
                      (str/blank? (System/getenv "AZURE_TENANT_ID")) (assoc "AZURE_TENANT_ID" tenant))
                started (System/nanoTime)
                {:keys [exit]} (run-process command {:env env :inherit? true})
                minutes (/ (- (System/nanoTime) started) 6e10)
                fresh (new-leftovers before (leftovers))]
            (println)
            (println (format "Live gate: commit %s, %s, kaocha exit %d, %.1f min"
                             commit (if jars (str "jars " jars) "sources") exit minutes))
            (if (seq fresh)
              (print-leftovers "FAILED: cleanup left cloazure resources behind:" fresh)
              (println "Cleanup verified: no cloazure resource groups, subscription deployments or soft-deleted accounts left."))
            (if (and (zero? exit) (empty? fresh))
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
