(ns cloazure.monitor-query-metrics.recording-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]
            [cloazure.monitor-query-metrics.pilot-test :as pilot]))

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
    (is (true? (every? #(str/starts-with? % "https://sanitizedregion.metrics.monitor.azure.com/subscriptions/")
                       (map #(get % "RequestUri") entries)))
        "Every request goes to the sanitized regional endpoint")
    (is (not (str/includes? recording "cloazuremq")) "The account name is sanitized")
    (is (true? (every? #{"cloazure-test-monitor-metrics-sanitized"}
                       (re-seq #"(?i)cloazure-test-monitor-metrics-[a-z0-9-]+" recording)))
        "The resource group name is sanitized")
    (is (true? (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording)))
        "All GUIDs, including the subscription ID, are sanitized")
    (is (true? (not (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording)))
        "No bearer token is present")
    (is (true? (every? #{"Sanitized"} (headers credential-headers)))
        "All credential headers are sanitized")))
