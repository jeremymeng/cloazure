(ns cloazure.storage-fileshare.recording-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]
            [cloazure.storage-fileshare.pilot-test :as pilot]))

(def ^:private file-host #"(?i)([a-z0-9]+)\.file\.core\.windows\.net")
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
                    value))
        markers (for [entry entries
                      [_ marker] (re-seq #"(?i)[?&]marker=([^&#]+)" (get entry "RequestUri"))]
                  marker)]
    (is (seq entries))
    (is (= #{"sanitizedfiles"} (into #{} (map second) (re-seq file-host recording))))
    (is (not (str/includes? recording "cloazuref")))
    (is (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording)))
    (is (not (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording)))
    (is (= #{"Sanitized"} (set (headers credential-headers))))
    (is (= #{"sanitized-permission-key"} (set (headers #{"x-ms-file-permission-key"}))))
    (is (= #{"0"} (set (headers #{"x-ms-file-id" "x-ms-file-parent-id"}))))
    (is (= #{"sanitized-marker"} (set markers)))
    (is (= #{"sanitized-marker"} (set (re-seq #"(?<=<NextMarker>)[^<]+" recording))))))
