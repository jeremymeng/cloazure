(ns cloazure.descriptor.prefetch
  "Bakes published descriptors into a project's resources/ so they resolve
  from the classpath at runtime (docs/architecture.md §6.2, ADR 0031).

  Add a tool alias to the project's deps.edn:

    :aliases {:cloazure {:deps {io.github.jeremymeng/cloazure-descriptor {:mvn/version \"...\"}}
                         :ns-default cloazure.descriptor.prefetch}}

  and a cloazure.edn next to it:

    {:ref \"2026.12.2\"                          ; optional; tag, branch or SHA
     :services {\"keyvault.secrets\" [\"7.5\" \"7.6\"]
                \"appconfig\" [\"2024-09-01\"]}
     :resources \"resources\"}                    ; optional

  then run `clojure -T:cloazure prefetch`. Each descriptor is written to
  <resources>/cloazure/descriptors/<service>/<api-version>.json after its
  sha256 is verified against index.json at the ref."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.descriptor.cache :as cache]
            [cloazure.descriptor.load :as load]
            [cloazure.descriptor.resolve :as resolve])
  (:import (java.io File)
           (java.util Arrays)))

(set! *warn-on-reflection* true)

(defn- incorrect!
  [message data]
  (throw (ex-info message (assoc data
                                 :cognitect.anomalies/category anomaly/incorrect
                                 :cognitect.anomalies/message message
                                 :cloazure.descriptor/reason :invalid-config))))

(defn- read-config
  [file]
  (let [f (io/file (str file))]
    (when-not (.isFile f)
      (incorrect! (str "No " f "; prefetch reads services and a ref from it")
                  {:cloazure.descriptor/config (str f)}))
    (let [config (try
                   (edn/read-string (slurp f :encoding "UTF-8"))
                   (catch RuntimeException e
                     (incorrect! (str "Invalid EDN in " f ": " (ex-message e))
                                 {:cloazure.descriptor/config (str f)})))]
      (when-not (map? config)
        (incorrect! (str f " must hold a map") {:cloazure.descriptor/config (str f)}))
      config)))

(defn- service-name
  [k]
  (if (or (string? k) (keyword? k) (symbol? k)) (name k) k))

(defn- requests
  "[service api-version] pairs from the config's :services map."
  [{:keys [services]} file]
  (when-not (and (map? services) (seq services))
    (incorrect! (str file " needs :services, a map of service id to api-versions, e.g. "
                     "{\"keyvault.secrets\" [\"7.5\"]}")
                {:cloazure.descriptor/value services}))
  (vec (for [[service versions] (sort-by (comp str key) services)
             :let [service (service-name service)
                   _ (when-not (and (sequential? versions) (seq versions) (every? string? versions))
                       (incorrect! (str "Expected the api-versions of " service " to be a non-empty vector of strings")
                                   {:cloazure.descriptor/service service
                                    :cloazure.descriptor/value versions}))]
             version (distinct versions)]
         [service version])))

(defn prefetch
  "Fetches the descriptors cloazure.edn lists into resources/ (see the
  namespace doc). Arguments, all optional, override cloazure.edn:

    :config     path of the config file; defaults to cloazure.edn
    :resources  output directory; defaults to the config's, else resources
    :ref :descriptors-repo :mirror-url :cache-dir  as in cloazure.descriptor/load

  CLOAZURE_OFFLINE=1 restricts it to the local cache. Returns a vector of
  {:service :api-version :file :status (:written or :unchanged) :commit}."
  [args]
  (let [args (or args {})
        config-file (str (or (:config args) "cloazure.edn"))
        config (merge (read-config config-file) (dissoc args :config))
        resources (io/file (str (or (:resources config) "resources")))
        opts (select-keys config [:ref :descriptors-repo :mirror-url :cache-dir])]
    (vec
     (for [[service api-version] (requests config config-file)]
       (let [{:keys [file ref commit]} (resolve/fetch-file (assoc opts :service service :api-version api-version))
             bs (cache/read-bytes file)
             ^File target (io/file resources (resolve/classpath-resource service api-version))
             existing (cache/read-bytes target)
             _ (load/from-file file)
             status (if (and existing (Arrays/equals ^bytes existing ^bytes bs))
                      :unchanged
                      (do (cache/write! target bs) :written))]
         (println (str (if (= :written status) "Wrote " "Up to date ") target
                       " (" service " " api-version " at " ref
                       (when (not= ref commit) (str " " (subs commit 0 12))) ")"))
         {:service service :api-version api-version :file (str target) :status status :commit commit})))))
