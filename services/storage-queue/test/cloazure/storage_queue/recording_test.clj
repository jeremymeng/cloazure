(ns cloazure.storage-queue.recording-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]
            [cloazure.storage-queue.pilot-test :as pilot]))

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
(def ^:private queue-host #"(?i)([a-z0-9]+)\.queue\.core\.windows\.net")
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
                    value))
        query-receipts (for [entry entries
                             [_ receipt] (re-seq #"(?i)[?&]popreceipt=([^&#]+)" (get entry "RequestUri"))]
                         receipt)]
    (is (seq entries) "The pilot must commit its live Azure recording")
    (is (true? (= #{"sanitizedqueue"} (into #{} (map second) (re-seq queue-host recording))))
        "All Queue hosts use the sanitized account")
    (is (not (str/includes? recording "cloazureq")))
    (is (true? (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording)))
        "All GUIDs are sanitized")
    (is (true? (not (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording)))
        "No bearer token is present")
    (is (true? (every? #{"Sanitized"} (headers credential-headers)))
        "All credential headers are sanitized")
    (is (true? (= #{"sanitized-receipt"} (set query-receipts))) "Query receipts are sanitized")
    (is (true? (= #{"sanitized-receipt"} (set (headers #{"x-ms-popreceipt"}))))
        "Header receipts are sanitized")
    (is (true? (= #{"sanitized-receipt"} (set (re-seq #"(?<=<PopReceipt>)[^<]+" recording))))
        "XML receipts are sanitized")))
