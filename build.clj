(ns build
  "tools.build tasks for the cloazure modules (docs/architecture.md §3,
  docs/adr/0038-release-versioning.md).

  Every module is built and published separately as
  io.github.jeremymeng/cloazure-<module>, and all modules share one version.

    clojure -T:build jar :module core
    clojure -T:build jar-all
    clojure -T:build install :module core
    clojure -T:build install-all
    clojure -T:build verify-poms
    clojure -T:build release-check :version '\"0.1.0-alpha.1\"'
    clojure -T:build deploy :module core
    clojure -T:build deploy-all :version '\"0.1.0-alpha.1\"'
    clojure -T:build clean

  Pass :version '\"0.1.0-alpha.1\"' to override the default version. deploy
  and deploy-all need CLOJARS_USERNAME and CLOJARS_PASSWORD in the
  environment."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.build.api :as b]
            [cloazure.dev.release :as release]))

(set! *warn-on-reflection* true)

(def group
  "Clojars group shared by every module."
  "io.github.jeremymeng")

(def default-version
  "Version used when :version is not given."
  "0.1.0-SNAPSHOT")

(def module-order
  "Module directory names under modules/, dependencies first."
  ["core" "http-jdk" "identity" "identity-java" "descriptor"
   "otel" "async" "malli" "client" "test"])

(def descriptions
  "Module directory name -> pom description."
  {"core" "Azure SDK for Clojure: request pipeline, policies, errors, credential protocol, paging/LRO engines and wire serde."
   "http-jdk" "Azure SDK for Clojure: java.net.http transport."
   "identity" "Azure SDK for Clojure: pure Clojure Microsoft Entra ID credentials."
   "identity-java" "Azure SDK for Clojure: bridge to Java azure-identity credentials."
   "descriptor" "Azure SDK for Clojure: service descriptor loading, resolution and model codec."
   "client" "Azure SDK for Clojure: generic data-driven ServiceClient."
   "malli" "Azure SDK for Clojure: Malli schemas and validation derived from service descriptors."
   "otel" "Azure SDK for Clojure: OpenTelemetry tracing policy."
   "async" "Azure SDK for Clojure: core.async adapter."
   "test" "Azure SDK for Clojure: test-proxy fixtures and recorded-test helpers."})

(defn- module-name
  [module]
  (let [m (when module (name module))]
    (when-not (contains? descriptions m)
      (throw (ex-info (str "Unknown :module " (pr-str module)
                           "; expected one of " (pr-str module-order))
                      {:module module})))
    m))

(defn- lib [m] (symbol group (str "cloazure-" m)))

(defn- module-dir [m] (str "modules/" m))

(defn- target-dir [m] (str "target/" m))

(defn- class-dir [m] (str (target-dir m) "/classes"))

(defn- jar-file [m version] (format "%s/cloazure-%s-%s.jar" (target-dir m) m version))

(defn- module-basis
  [m]
  (b/with-project-root (module-dir m) (b/create-basis {:project "deps.edn"})))

(defn- local->mvn
  [version deps]
  (into {}
        (map (fn [[dep coord]]
               [dep (if (:local/root coord)
                      (assoc (select-keys coord [:parents :dependents]) :mvn/version version)
                      coord)]))
        deps))

(defn- publishable-basis
  "Module basis whose sibling :local/root deps become Maven coordinates at
  version, so the pom points at the published artifacts."
  [m version]
  (-> (module-basis m)
      (update :deps #(local->mvn version %))
      (update :libs #(local->mvn version %))))

(defn- existing-dirs
  [m]
  (filterv #(.isDirectory (io/file %))
           [(str (module-dir m) "/src") (str (module-dir m) "/resources")]))

(defn- git-sha []
  (let [sha (b/git-process {:git-args "rev-parse HEAD"})]
    (when-not (and sha (re-matches #"[0-9a-f]{40}|[0-9a-f]{64}" sha))
      (throw (ex-info "Cannot read the git commit for the pom <scm><tag>" {:sha sha})))
    sha))

(defn- pom-file [m]
  (b/pom-path {:lib (lib m) :class-dir (class-dir m)}))

(defn- build-jar
  [m version]
  (let [cd (class-dir m)
        jf (jar-file m version)]
    (b/delete {:path (target-dir m)})
    (b/write-pom {:class-dir cd
                  :lib (lib m)
                  :version version
                  :basis (publishable-basis m version)
                  :src-dirs [(str (module-dir m) "/src")]
                  :scm {:url "https://github.com/jeremymeng/cloazure"
                        :connection "scm:git:https://github.com/jeremymeng/cloazure.git"
                        :developerConnection "scm:git:ssh://git@github.com/jeremymeng/cloazure.git"
                        :tag (git-sha)}
                  :pom-data [[:description (descriptions m)]
                             [:url "https://github.com/jeremymeng/cloazure"]
                             [:licenses
                              [:license
                               [:name "MIT License"]
                               [:url "https://opensource.org/license/mit"]]]]})
    (b/copy-dir {:src-dirs (existing-dirs m)
                 :target-dir cd
                 :ignores [".*~$" "^#.*#$" "^\\.#.*" "^.DS_Store$" "^\\.gitkeep$"]})
    (b/jar {:class-dir cd :jar-file jf})
    (println "Built" jf)
    {:module m :lib (lib m) :version version :jar-file jf :class-dir cd}))

(defn clean
  "Deletes target/."
  [_]
  (b/delete {:path "target"}))

(defn jar
  "Builds target/<module>/cloazure-<module>-<version>.jar with its pom.
  Options: :module (required), :version."
  [{:keys [module version] :or {version default-version}}]
  (build-jar (module-name module) (str version)))

(defn jar-all
  "Builds the jar for every module. Options: :version."
  [{:keys [version] :or {version default-version}}]
  (mapv #(build-jar % (str version)) module-order))

(defn install
  "Builds and installs a module into the local Maven repository.
  Options: :module (required), :version."
  [opts]
  (let [{:keys [module version jar-file class-dir lib]} (jar opts)]
    (b/install {:basis (publishable-basis module version)
                :lib lib
                :version version
                :jar-file jar-file
                :class-dir class-dir})
    (println "Installed" lib version)))

(defn install-all
  "Builds and installs every module into the local Maven repository, for
  example to run the live gate against the jars (cloazure.dev.live-gate).
  Options: :version."
  [{:keys [version] :or {version default-version}}]
  (run! #(install {:module % :version version}) module-order))

(defn verify-poms
  "Checks the poms under target/ that jar-all wrote for version: each module
  is at version, its cloazure dependencies are pinned to exactly version and
  <scm><tag> names the commit. Options: :version."
  [{:keys [version] :or {version default-version}}]
  (let [version (str version)
        problems (into []
                       (mapcat (fn [m]
                                 (let [f (io/file (pom-file m))]
                                   (if (.isFile f)
                                     (map #(str "cloazure-" m ": " %)
                                          (release/pom-problems (slurp f) group version))
                                     [(str "cloazure-" m ": no pom at " f "; run jar-all first")]))))
                       module-order)]
    (when (seq problems)
      (throw (ex-info (str "Module poms are not releasable:\n  " (str/join "\n  " problems))
                      {:problems problems})))
    (println "Verified" (count module-order) "module poms at" version)))

(defn release-check
  "Checks that version can be released: it is X.Y.Z[-alpha.N|-beta.N] and
  CHANGELOG.md has a dated, non-empty section for it, and README.md's install
  coordinates and cljdoc links name it. Writes that section to
  target/release-notes.md. Options: :version (required), :allow-unreleased
  (accept an Unreleased section and skip the README check, for dry runs)."
  [{:keys [version allow-unreleased]}]
  (let [version (release/check-version! (some-> version str))
        {:keys [body date]} (release/release-notes (slurp "CHANGELOG.md") version
                                                   {:allow-unreleased? allow-unreleased})
        problems (when-not allow-unreleased (release/readme-problems (slurp "README.md") version))
        out (io/file "target" "release-notes.md")]
    (when (seq problems)
      (throw (ex-info (str "README.md doesn't name the release version:\n  " (str/join "\n  " problems))
                      {:problems problems})))
    (io/make-parents out)
    (spit out (str body "\n"))
    (println "CHANGELOG.md has" version (if date (str "(" date ")") "(Unreleased, dry run)")
             "->" (str out))))

(defn- clean-worktree! []
  (let [status (b/git-process {:git-args "status --porcelain"})]
    (when-not (str/blank? status)
      (throw (ex-info (str "Refusing to release from a dirty worktree:\n" status) {})))))

(defn- deploy-module!
  [m version]
  (let [deploy! (requiring-resolve 'deps-deploy.deps-deploy/deploy)]
    (deploy! {:installer :remote
              :artifact (b/resolve-path (jar-file m version))
              :pom-file (b/resolve-path (pom-file m))})))

(defn- require-credentials! []
  (when-not (and (System/getenv "CLOJARS_USERNAME") (System/getenv "CLOJARS_PASSWORD"))
    (throw (ex-info "deploy needs CLOJARS_USERNAME and CLOJARS_PASSWORD" {}))))

(defn deploy
  "Builds a module and deploys it to Clojars. Options: :module (required),
  :version. Requires CLOJARS_USERNAME and CLOJARS_PASSWORD."
  [opts]
  (require-credentials!)
  (let [{:keys [module version]} (jar opts)]
    (deploy-module! module version)))

(defn deploy-all
  "Releases every module to Clojars at one version, dependencies first.
  Checks the version and CHANGELOG.md (release-check), builds every jar from
  a clean worktree unless :prebuilt is true, verifies the poms, then deploys
  each module that is not already on Clojars, so a failed release can be
  re-run. Options: :version (required), :prebuilt. Requires CLOJARS_USERNAME
  and CLOJARS_PASSWORD."
  [{:keys [version prebuilt]}]
  (require-credentials!)
  (let [version (release/check-version! (some-> version str))]
    (release-check {:version version})
    (when-not prebuilt
      (clean-worktree!)
      (jar-all {:version version}))
    (verify-poms {:version version})
    (doseq [m module-order
            :let [artifact (str "cloazure-" m)]]
      (if (release/published? group artifact version)
        (println "Skipping" (str group "/" artifact) version "(already on Clojars)")
        (do (println "Deploying" (str group "/" artifact) version)
            (deploy-module! m version))))
    (println "Released" (count module-order) "modules at" version)))
