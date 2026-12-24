(ns cloazure.document-intelligence.pilot-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.document-intelligence.fixture :as fixture]
            [cloazure.test :as ct])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def ^:private recording-file "services/document-intelligence/recordings/read-sample.json")
(def ^:private playback-endpoint "https://sanitized-document.cognitiveservices.azure.com")
(def ^:private poll-path
  "/documentintelligence/documentModels/prebuilt-read/analyzeResults/00000000-0000-0000-0000-000000000000")
(def ^:private poll-link
  (re-pattern (str "https://sanitized-document\\.cognitiveservices\\.azure\\.com"
                   "(?::443)?" poll-path "\\?api-version=2024-11-30")))
(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
(def ^:private credential-headers
  #{"authorization" "proxy-authorization" "cookie" "set-cookie" "ocp-apim-subscription-key" "api-key" "x-api-key"})

(def ^:private recording-options
  {:sanitizers [(ct/general-regex-sanitizer
                 {:regex "(?i)[a-z0-9-]+(?=\\.cognitiveservices\\.azure\\.com)" :value "sanitized-document"})
                (ct/header-regex-sanitizer
                 {:key "Operation-Location" :regex (ct/allow-only-regex (str poll-link))})]
   ;; ADR 0020: the central rule would erase the recorded poll URL.
   :remove-sanitizers ["AZSDK2030"]})

(defn- read-sample [client]
  (let [poller (az/begin client {:op :analyze-document-from-stream
                                 :request {:model-id "prebuilt-read"
                                           :content-type "application/pdf"
                                           :pages "1"
                                           :locale "en-US"
                                           :string-index-type "unicodeCodePoint"
                                           :input (fixture/sample-pdf)}})
        {:keys [content model-id pages string-index-type]} (az/wait poller {:timeout-ms 120000})]
    (is (= :succeeded (az/status poller)))
    (is (= "prebuilt-read" model-id))
    (is (= "unicodeCodePoint" string-index-type))
    (is (= [1] (mapv :page-number pages)))
    (is (and (string? content) (str/includes? content "Cloazure document sample")))))

(defn- run-case [mode {:keys [endpoint credential]}]
  (when (= :record mode)
    (io/make-parents recording-file))
  (ct/with-proxy [proxy {:mode mode}]
    (ct/with-recording [session proxy (assoc recording-options :mode mode :recording-file recording-file)]
      (let [client (az/client {:descriptor (fixture/descriptor)
                               :client :document-intelligence-client
                               :endpoint endpoint :credential credential
                               :opts {:timeout-ms 30000 :validate :request}
                               :pipeline {:logging false :policies [(ct/policy-entry session)]}})
            counters #(select-keys @t/*report-counters* [:fail :error])
            before (counters)]
        (try
          (read-sample client)
          (catch clojure.lang.ExceptionInfo error
            (let [^Throwable safe-error (ex-info "Document Intelligence analysis failed"
                                                 (select-keys (ex-data error) [:status :error-code
                                                                               :cognitect.anomalies/category
                                                                               :cloazure.lro/status]))]
              (.setStackTrace safe-error (.getStackTrace error))
              (throw safe-error))))
        (when (and (= :record mode) (not= before (counters)))
          (throw (ex-info "Discarding the Document Intelligence recording because assertions failed" {})))))))

(deftest ^:live document-intelligence-read
  (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
    (when (= :playback mode)
      (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
    (fixture/with-account #(run-case mode %))))

(defn- recording-is-sanitized? []
  (let [file (io/file recording-file)
        recording (slurp file)
        entries (get (json/decode recording) "Entries")
        requests (map #(get % "RequestUri") entries)
        header-values (fn [sections names]
                        (for [entry entries
                              section sections
                              [header values] (get entry section)
                              :when (names (str/lower-case header))
                              value (if (sequential? values) values [values])]
                          value))
        links (header-values ["ResponseHeaders"] #{"operation-location"})
        credential-values (header-values ["RequestHeaders" "ResponseHeaders"] credential-headers)]
    (boolean
     (and (< (.length file) (* 64 1024))
          (seq links)
          (every? #(re-matches poll-link %) links)
          (some #(re-matches poll-link %) requests)
          (every? #(str/starts-with? % playback-endpoint) requests)
          (not (re-find #"(?i)cloazuredoc[0-9a-f]{16}|Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording))
          (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording))
          (every? #{"Sanitized"} credential-values)))))

(deftest ^:recorded document-intelligence-playback
  (let [credential (reify credential/TokenCredential
                     (get-token [_ _]
                       (future/completed {:token "cloazure-playback-only"
                                          :expires-on (.plusSeconds (Instant/now) 3600)})))]
    (when (is (recording-is-sanitized?) "The recording must be small, sanitized and retain the poll URL")
      (run-case :playback {:endpoint playback-endpoint :credential credential}))))
