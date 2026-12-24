(ns cloazure.document-intelligence.contract-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.core.test-transport :as tt]
            [cloazure.descriptor.codec :as codec]
            [cloazure.document-intelligence.fixture :as fixture])
  (:import (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.util Base64)))

(set! *warn-on-reflection* true)

(def ^:private endpoint "https://synthetic-docs.cognitiveservices.azure.com")
(def ^:private model-path "/documentintelligence/documentModels/prebuilt-read")
(def ^:private analyze-options
  {:model-id "prebuilt-read" :pages "1-2,4" :locale "en-US"
   :features ["languages" "ocrHighResolution"] :output-content-format "text"
   :string-index-type "unicodeCodePoint"})
(def ^:private wire-query
  {"api-version" "2024-11-30" "pages" "1-2,4" "locale" "en-US"
   "features" "languages,ocrHighResolution" "outputContentFormat" "text"
   "stringIndexType" "unicodeCodePoint"})

(deftest analyze-request-encoding
  (let [descriptor (fixture/descriptor)
        pdf (fixture/sample-pdf)
        source "https://example.test/sample.pdf"
        encode #(codec/encode-request descriptor %1 {:endpoint endpoint} (merge analyze-options %2))]
    (testing "the URL and byte-array inputs serialize to different JSON fields"
      (doseq [[input expected] [[{:url-source source} {"urlSource" source}]
                                [{:base64-source pdf} {"base64Source" (.encodeToString (Base64/getEncoder) pdf)}]]]
        (let [{:keys [method path body headers query]} (encode :analyze-document {:analyze-request input})]
          (is (= [:post "/documentModels/prebuilt-read:analyze"] [method path]))
          (is (= "application/json" (get headers "content-type")))
          (is (= expected (json/decode body)))
          (is (= wire-query query)))))
    (testing "the stream operation keeps the same query and sends the PDF intact"
      (let [{:keys [body headers query]} (encode :analyze-document-from-stream
                                                 {:content-type "application/pdf" :input pdf})]
        (is (= "application/pdf" (get headers "content-type")))
        (is (identical? pdf body))
        (is (= wire-query query))))))

(defn- pages [page-count]
  (mapv (fn [n]
          {"pageNumber" n
           "spans" [{"offset" (* (dec n) 150) "length" 150}]
           "words" (mapv (fn [i]
                           {"content" "test" "confidence" 0.99
                            "polygon" [1.01 1.02 2.03 1.02 2.03 1.23 1.01 1.23]
                            "span" {"offset" (+ (* (dec n) 150) (* i 5)) "length" 4}})
                         (range 30))})
        (range 1 (inc page-count))))

(deftest operation-location-decodes-the-large-result-in-the-terminal-poll
  (let [descriptor (fixture/descriptor)
        content (str/join (repeat 600 (str (str/join " " (repeat 30 "test")) "\n")))
        result {"apiVersion" "2024-11-30" "modelId" "prebuilt-read" "content" content
                "stringIndexType" "unicodeCodePoint" "pages" (pages 600)}
        poll-url (str endpoint model-path "/analyzeResults/01234567-89ab-cdef-0123-456789abcdef?api-version=2024-11-30")
        ^bytes terminal (.getBytes ^String (json/encode-string {"status" "succeeded" "analyzeResult" result})
                                   StandardCharsets/UTF_8)
        scopes (atom nil)
        credential (reify credential/TokenCredential
                     (get-token [_ opts]
                       (reset! scopes (:scopes opts))
                       (future/completed {:token "synthetic-token"
                                          :expires-on (.plusSeconds (Instant/now) 3600)})))
        transport (tt/test-transport [{:status 202 :headers {"operation-location" poll-url}}
                                      {:status 200 :body "{\"status\":\"running\"}"}
                                      {:status 200 :body terminal}])
        client (az/client {:descriptor descriptor :client :document-intelligence-client
                           :endpoint endpoint :credential credential
                           :pipeline {:transport transport :retry false :logging false}})
        poller (az/begin client {:op :analyze-document
                                 :request {:model-id "prebuilt-read"
                                           :analyze-request {:base64-source (fixture/sample-pdf)}}})
        decoded (az/wait poller {:interval-ms 0 :timeout-ms 10000})]
    (doseq [op [:analyze-document :analyze-document-from-stream]]
      (is (= {:final-state-via :operation-location :result-path ["analyzeResult"]
              :final-type {:kind :ref :name :AnalyzeResult}}
             (select-keys (get-in descriptor [:operations op :lro]) [:final-state-via :result-path :final-type]))))
    (is (= ["https://cognitiveservices.azure.com/.default"] @scopes))
    (is (= [[:post (str endpoint model-path ":analyze")] [:get poll-url] [:get poll-url]]
           (mapv (juxt :method :url) @transport)))
    (is (< (* 2 1024 1024) (alength terminal)))
    (is (= :succeeded (az/status poller)))
    (is (= content (:content decoded)))
    (is (= (range 1 601) (map :page-number (:pages decoded))))
    (is (= {:offset 89995 :length 4} (get-in decoded [:pages 599 :words 29 :span])))
    (is (= "prebuilt-read" (:model-id decoded)))
    (is (not (contains? decoded :analyze-result)) "wait returns AnalyzeResult, not the status envelope")))
