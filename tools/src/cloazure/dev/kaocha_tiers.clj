(ns cloazure.dev.kaocha-tiers
  "Kaocha plugin that selects tests by tier (docs/architecture.md §10).

  A test's tier comes from its var or namespace metadata: ^:integration,
  ^:live or ^:recorded, otherwise :unit. Without a tier in --focus-meta, a run
  selects the tiers listed under :cloazure.dev.kaocha-tiers/default in
  tests.edn (unit and recorded). Pass --focus-meta :unit, :recorded, :live or
  :integration to choose tiers explicitly.

  Kaocha ignores focus-meta keys that no test carries, which would run every
  test while a tier is still empty. This plugin takes tier keys out of
  kaocha's own filter and applies them itself, so an empty tier runs nothing."
  (:require [clojure.java.io :as io]
            [kaocha.plugin :as plugin]))

(set! *warn-on-reflection* true)

(def tiers
  "Test tiers, most specific first; :unit is the fallback."
  [:integration :live :recorded :unit])

(def ^:private tier? (set tiers))

(def ^:private fallback-tiers #{:unit :recorded})

(defn test-tier
  "Returns the tier of a test from its merged namespace and var metadata."
  [m]
  (or (some #(when (get m %) %) (butlast tiers)) :unit))

(defn- add-service-tests [suite]
  (if-let [root (::service-test-root suite)]
    (let [services (or (.listFiles (io/file root))
                       (throw (ex-info "Cannot read the service test root" {:root root})))]
      (update suite :kaocha/test-paths into
              (->> services
                   (map #(io/file % "test"))
                   (filter #(.isDirectory ^java.io.File %))
                   (map str)
                   sort)))
    suite))

(defn configure
  "Kaocha config hook: moves tier keys out of --focus-meta and the
  :kaocha.filter/focus-meta config into ::selected and adds opted-in suite
  paths for service pilots."
  [config]
  (let [cli-focus (get-in config [:kaocha/cli-options :focus-meta])
        focus (concat (:kaocha.filter/focus-meta config) cli-focus)
        chosen (seq (filter tier? focus))]
    (cond-> (assoc config ::selected (set (or chosen (::default config) fallback-tiers)))
      (:kaocha/tests config)
      (update :kaocha/tests #(mapv add-service-tests %))

      (contains? config :kaocha.filter/focus-meta)
      (update :kaocha.filter/focus-meta #(vec (remove tier? %)))

      cli-focus
      (update-in [:kaocha/cli-options :focus-meta] #(vec (remove tier? %))))))

(defn- select-tests
  [testable inherited selected]
  (let [m (merge inherited (:kaocha.testable/meta testable))]
    (if-let [children (:kaocha.test-plan/tests testable)]
      (assoc testable :kaocha.test-plan/tests (mapv #(select-tests % m selected) children))
      (cond-> testable
        (not (contains? selected (test-tier m))) (assoc :kaocha.testable/skip true)))))

(defn apply-tiers
  "Kaocha post-load hook: marks tests outside the selected tiers as skipped."
  [test-plan]
  (select-tests test-plan {} (or (::selected test-plan) fallback-tiers)))

(defmethod plugin/-register :cloazure.dev/kaocha-tiers
  [_ plugins]
  (conj plugins {:kaocha.plugin/id :cloazure.dev/kaocha-tiers
                 :kaocha.plugin/description "Select tests by tier metadata."
                 :kaocha.hooks/config configure
                 :kaocha.hooks/post-load apply-tiers}))
