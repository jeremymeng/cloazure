(ns cloazure.storage-datalake.recording-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]
            [cloazure.storage-datalake.pilot-test :as pilot]))

(def ^:private account-host #"(?i)([a-z0-9]+)\.(?:dfs|blob)\.core\.windows\.net")
(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
(def ^:private credential-headers
  #{"authorization" "proxy-authorization" "cookie" "set-cookie" "x-api-key" "api-key"})

(defn- header-values [entries section names]
  (for [entry entries
        [header values] (get entry section)
        :when (names (str/lower-case header))
        value (if (sequential? values) values [values])]
    value))

(deftest committed-recording-is-sanitized
  (let [recording (slurp pilot/recording-file)
        entries (get (json/decode recording) "Entries")
        credentials (mapcat #(header-values entries % credential-headers)
                            ["RequestHeaders" "ResponseHeaders"])
        names (for [entry entries
                    section ["filesystems" "paths"]
                    item (get-in entry ["ResponseBody" section])]
                (get item "name"))
        continuations (remove str/blank? (header-values entries "ResponseHeaders" #{"x-ms-continuation"}))
        queries (for [entry entries
                      [_ value] (re-seq #"(?i)[?&]continuation=([^&#]+)" (get entry "RequestUri"))]
                  value)]
    (is (seq entries))
    (is (true? (= #{"sanitizedlake"} (into #{} (map second) (re-seq account-host recording)))))
    (is (true? (not (str/includes? recording "cloazured"))))
    (is (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording)))
    (is (true? (not (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording))))
    (is (true? (= #{"Sanitized"} (set credentials))))
    (is (true? (= #{"pilot-alpha" "pilot-beta" "folder" "folder/renamed.bin"} (set names))))
    (is (true? (= #{"sanitized-continuation"} (set queries) (set continuations))))))
