(ns cloazure.core.policies.user-agent
  "Azure SDK user-agent telemetry."
  (:require [cloazure.core.anomaly :as anomaly]
            [clojure.string :as str]))

(set! *warn-on-reflection* true)

(defn- component [value]
  (str/replace value #"[\r\n();]" "_"))

(defn user-agent-policy
  "Returns middleware setting user-agent to the architecture section 4.3 format.
   package and version are nonempty HTTP token strings. An existing user-agent
   is retained as a prefix, followed by this SDK's telemetry."
  [package version]
  (when-not (every? #(and (string? %) (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" %))
                    [package version])
    (throw (ex-info "Package and version must be nonempty HTTP tokens"
                    {:cognitect.anomalies/category anomaly/incorrect
                     :cognitect.anomalies/message "Package and version must be nonempty HTTP tokens"})))
  (let [agent (str "azsdk-clj-" package "/" version
                   " (Clojure " (clojure-version)
                   "; JVM " (component (System/getProperty "java.version"))
                   "; " (component (System/getProperty "os.name")) ")")]
    (fn [next]
      (fn [request]
        (let [existing (get-in request [:headers "user-agent"])]
          (next (assoc-in request [:headers "user-agent"]
                          (if (str/blank? existing) agent (str existing " " agent)))))))))
