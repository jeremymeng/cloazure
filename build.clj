(ns build
  "tools.build tasks for the cloazure modules (docs/architecture.md §3).

  Every module is built and published separately as
  io.github.jeremymeng/cloazure-<module>, and all modules share one version.

    clojure -T:build jar :module core
    clojure -T:build jar-all
    clojure -T:build install :module core
    clojure -T:build deploy :module core
    clojure -T:build clean

  Pass :version '\"0.1.0-alpha.1\"' to override the default version. deploy
  needs CLOJARS_USERNAME and CLOJARS_PASSWORD in the environment."
  (:require [clojure.java.io :as io]
            [clojure.tools.build.api :as b]))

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
                        :developerConnection "scm:git:ssh://git@github.com/jeremymeng/cloazure.git"}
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

(defn deploy
  "Builds a module and deploys it to Clojars. Options: :module (required),
  :version. Requires CLOJARS_USERNAME and CLOJARS_PASSWORD."
  [opts]
  (when-not (and (System/getenv "CLOJARS_USERNAME") (System/getenv "CLOJARS_PASSWORD"))
    (throw (ex-info "deploy needs CLOJARS_USERNAME and CLOJARS_PASSWORD" {})))
  (let [{:keys [jar-file class-dir lib]} (jar opts)
        deploy! (requiring-resolve 'deps-deploy.deps-deploy/deploy)]
    (deploy! {:installer :remote
              :artifact (b/resolve-path jar-file)
              :pom-file (b/pom-path {:lib lib :class-dir class-dir})})))
