(ns cloazure.monitor-query-logs.recording-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]
            [cloazure.monitor-query-logs.pilot-test :as pilot]))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
(def ^:private credential-headers
  #{"authorization" "proxy-authorization" "cookie" "set-cookie" "x-api-key" "api-key"})

(deftest committed-recording-is-sanitized
  (let [recording (slurp pilot/recording-file)
        entries (get (json/decode recording) "Entries")
        headers (fn [names]
                  (for [entry entries
                        section ["RequestHeaders" "ResponseHeaders"]
                        [header values] (get entry section)
                        :when (names (str/lower-case header))
                        value (if (sequential? values) values [values])]
                    value))]
    (is (seq entries) "The pilot must commit its live Azure recording")
    (is (true? (every? #(re-find #"^https://[A-Za-z]+\.loganalytics\.io/v1/" %)
                       (map #(get % "RequestUri") entries)))
        "Every request goes to the Log Analytics endpoint under the v1 path segment")
    (is (not (str/includes? recording "cloazurelaw")) "The workspace name is sanitized")
    (is (true? (every? #{"cloazure-test-monitor-logs-sanitized"}
                       (re-seq #"(?i)cloazure-test-monitor-logs-[a-z0-9-]+" recording)))
        "The resource group name is sanitized")
    (is (true? (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording)))
        "All GUIDs, including the workspace and subscription IDs, are sanitized")
    (is (true? (not (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording)))
        "No bearer token is present")
    (is (true? (every? #{"Sanitized"} (headers credential-headers)))
        "All credential headers are sanitized")))
