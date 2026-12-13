(ns cloazure.arm-resources.recording-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.arm-resources.fixture :as fixture]
            [cloazure.arm-resources.sanitizers :as sanitizers]
            [cloazure.core.serde.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
(def ^:private credential-headers
  #{"authorization" "proxy-authorization" "supplementaryauthorization"
    "cookie" "set-cookie" "x-api-key" "api-key" "ocp-apim-subscription-key"})

(deftest ^:recorded recording-is-sanitized
  (let [file (io/file fixture/recording-file)
        _ (when-not (.isFile file)
            (throw (ex-info "ARM Resources sanitizer check requires a recording from Azure" {})))
        recording (slurp file :encoding "UTF-8")
        entries (get (json/decode recording) "Entries")
        headers (fn [section names]
                  (for [entry entries
                        [header values] (get entry section)
                        :when (names (str/lower-case header))
                        value (if (string? values) [values] values)]
                    value))
        locations (headers "ResponseHeaders" #{"location"})
        delays (headers "ResponseHeaders" #{"retry-after"})
        continuation #(re-seq (re-pattern sanitizers/continuation-pattern) %)
        request-uris (map #(get % "RequestUri") entries)
        polls (filter #(str/includes? (str/lower-case %) "/operationresults/") request-uris)]
    (is (pos? (count entries)))
    (is (false? (boolean (re-find #"(?i)cloazure-test-arm-[a-f0-9]{16}-" recording)))
        "Pilot resource names are redacted")
    (is (true? (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording)))
        "GUIDs, including subscription and principal IDs, are redacted")
    (is (false? (boolean (re-find #"(?i)\bBearer\s+(?!Sanitized\b)[a-z0-9_.-]+|\beyJ[\w-]+\.[\w-]+\.[\w-]+" recording)))
        "No bearer tokens or JWTs are recorded")
    (is (false? (boolean (re-find #"(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}" recording)))
        "No user principal names are recorded")
    (is (true? (every? #{"Sanitized"} (mapcat #(headers % credential-headers) ["RequestHeaders" "ResponseHeaders"])))
        "Credential headers are redacted")
    (is (true? (and (seq locations) (every? #{sanitizers/polling-url} locations)))
        "Location keeps only the synthetic ARM polling URL")
    (is (true? (and (seq polls) (every? #{sanitizers/polling-url} polls)))
        "Poll requests match Location and omit the original host, token and signature")
    (is (true? (every? #{"0"} delays)) "Playback does not wait through real service poll delays")
    (is (true? (boolean (some (comp seq continuation) request-uris))) "The second resources page has a recorded cursor")
    (is (true? (every? #(= "Sanitized" (second %)) (continuation recording))) "Opaque skip tokens are redacted")))
