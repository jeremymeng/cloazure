(ns cloazure.loadtesting.recording-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]
            [cloazure.loadtesting.sanitizers :as sanitizers]))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
(def ^:private data-plane-host #"(?i)[a-z0-9.-]+\.cnt-prod\.loadtesting\.azure\.com")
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
  (let [recording (slurp (io/file "services" "loadtesting" "recordings" "loadtesting-merge-patch.json"))
        entries (get (json/decode recording) "Entries")
        header-values (fn [pred]
                        (for [entry entries
                              section ["RequestHeaders" "ResponseHeaders"]
                              [header values] (get entry section)
                              :when (pred (str/lower-case header))]
                          values))]
    (is (seq entries) "The pilot must commit a recording from Azure")
    (is (not (str/includes? recording "cloazurelt")) "Resource names must be sanitized")
    (is (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording))
        "GUIDs, including tenant and subscription IDs, must be sanitized")
    (is (every? #{sanitizers/playback-host} (re-seq data-plane-host recording))
        "Data-plane hosts must be sanitized")
    (is (not (str/includes? recording "@")) "Principal names and e-mail addresses must be sanitized")
    (is (not (boolean (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording))))
    (is (every? #{"Sanitized"} (flatten (header-values auth-headers)))
        "Recorded credential headers must be redacted")
    (is (every? #{"Sanitized"} (concat (json-values entries "createdBy") (json-values entries "lastModifiedBy")))
        "Principal fields must be redacted")
    (is (some #{{"REMOVE" nil}} (json-values entries "environmentVariables"))
        "The recording must contain the merge-patch request with an explicit null")))
