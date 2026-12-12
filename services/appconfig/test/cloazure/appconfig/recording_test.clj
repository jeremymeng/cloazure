(ns cloazure.appconfig.recording-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
(def ^:private store-host #"(?i)([a-z0-9-]+)\.azconfig\.io")
(def ^:private operation-location
  #"https://sanitized-store\.azconfig\.io/operations\?snapshot=pilot-snapshot&api-version=[a-z0-9-]+")
(def ^:private auth-headers
  #{"authorization" "proxy-authorization" "cookie" "set-cookie" "x-api-key" "api-key"})

(defn- json-values
  "Values of key k anywhere in the request and response bodies."
  [entries k]
  (for [entry entries
        section ["RequestBody" "ResponseBody"]
        node (tree-seq coll? seq (get entry section))
        :when (and (map? node) (contains? node k))]
    (get node k)))

(deftest committed-recording-is-sanitized
  (let [recording (slurp (io/file "services" "appconfig" "recordings" "appconfig-lifecycle.json"))
        entries (get (json/decode recording) "Entries")
        header-values (fn [pred]
                        (for [entry entries
                              section ["RequestHeaders" "ResponseHeaders"]
                              [header values] (get entry section)
                              :when (pred (str/lower-case header))]
                          values))]
    (is (seq entries) "The pilot must commit a recording from Azure")
    (is (not (str/includes? recording "cloazure-pilot-synthetic-value")))
    (is (not (str/includes? recording "cloazureac")) "Store names must be sanitized")
    (is (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording))
        "GUIDs, including tenant and subscription IDs, must be sanitized")
    (is (every? (fn [[_ host]] (= "sanitized-store" host)) (re-seq store-host recording))
        "Store hosts must be sanitized")
    (is (not (boolean (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording))))
    (is (every? #{"Sanitized"} (flatten (header-values auth-headers)))
        "Recorded credential headers must be redacted")
    (is (every? #(re-matches operation-location %) (flatten (header-values #{"operation-location"})))
        "Operation-Location keeps only the synthetic snapshot monitor on the sanitized host")
    (is (seq (header-values #{"operation-location"})) "The snapshot LRO monitor must be recorded")
    (is (every? #{"Sanitized"} (json-values entries "value"))
        "Key-value values must be redacted")
    (is (every? #(re-matches #"pilot[a-z0-9/-]*" %) (json-values entries "name"))
        "Preserved names must be synthetic pilot keys, labels or snapshots")
    (is (every? #(re-matches #"pilot/[a-z0-9/*-]+" %) (json-values entries "key"))
        "Preserved keys and key filters must be synthetic")
    (is (every? #(or (nil? %) (re-matches #"[A-Za-z0-9_-]{1,64}" %)) (json-values entries "etag"))
        "Preserved etags must be opaque version tokens")))
