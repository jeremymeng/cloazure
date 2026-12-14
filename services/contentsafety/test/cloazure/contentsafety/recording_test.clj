(ns cloazure.contentsafety.recording-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
(def ^:private account-host #"(?i)([a-z0-9-]+)\.cognitiveservices\.azure\.com")
(def ^:private credential-headers
  #{"authorization" "proxy-authorization" "cookie" "set-cookie" "x-api-key" "api-key"
    "ocp-apim-subscription-key"})

(deftest committed-recording-is-sanitized
  (let [recording (slurp (io/file "services" "contentsafety" "recordings" "analyze-text-api-key.json"))
        entries (get (json/decode recording) "Entries")
        header-values (fn [section pred]
                        (for [entry entries
                              [header values] (get entry section)
                              :when (pred (str/lower-case header))]
                          values))
        request-keys (flatten (header-values "RequestHeaders" #{"ocp-apim-subscription-key"}))]
    (is (seq entries) "The test must commit a recording from Azure")
    (is (= (count entries) (count request-keys)) "Every recorded request carries the key header")
    (is (every? #{"Sanitized"} request-keys) "The API key must be redacted from every request")
    (is (every? #{"Sanitized"} (flatten (concat (header-values "RequestHeaders" credential-headers)
                                                (header-values "ResponseHeaders" credential-headers))))
        "Recorded credential headers must be redacted")
    (is (not (str/includes? recording "cloazurecs")) "Account names must be sanitized")
    (is (every? (fn [[_ host]] (= "sanitized-account" host)) (re-seq account-host recording))
        "Account hosts must be sanitized")
    (is (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording))
        "GUIDs, including tenant and subscription IDs, must be sanitized")
    (is (not (re-find #"\b[0-9a-f]{32}\b" recording))
        "No 32-hex-character string (the Cognitive Services key format) may be recorded")
    (is (not (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording)))
    (is (= [200 200 401 200 200] (mapv #(get % "StatusCode") entries))
        "The recording covers key1, an invalid rotated key and key2")))
