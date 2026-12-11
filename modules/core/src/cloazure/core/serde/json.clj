(ns cloazure.core.serde.json
  "JSON wire codec on jsonista (architecture section 4.6, ADR 0008).

  JSON bytes <-> data with string keys. Keys are never converted here; mapping
  wire names to kebab-case keywords is the descriptor codec's job (W3.4).
  Writing produces compact UTF-8 JSON with object keys sorted, so equal data
  always produces the same bytes. Values must already be JSON-ready: strings,
  numbers, booleans, nil, maps and sequential collections; scalar encodings
  are in cloazure.core.serde.scalar.

  Reading accepts any wire body (ADR 0002) and closes streams. Floating-point
  numbers read as Double by default, or exactly as BigDecimal with
  {:bigdecimals? true}. Integers read as Long, or BigInteger when larger."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.serde.body :as body]
            [jsonista.core :as j])
  (:import (com.fasterxml.jackson.core JsonGenerator$Feature JsonParser
                                       JsonProcessingException)
           (com.fasterxml.jackson.databind ObjectMapper SerializationFeature)
           (java.io InputStream)))

(set! *warn-on-reflection* true)

(defn- configure
  ^ObjectMapper [^ObjectMapper mapper]
  (doto mapper
    (.configure SerializationFeature/ORDER_MAP_ENTRIES_BY_KEYS true)
    (.configure JsonGenerator$Feature/WRITE_BIGDECIMAL_AS_PLAIN true)))

(def ^:private ^ObjectMapper default-mapper
  (configure (j/object-mapper {})))

(def ^:private ^ObjectMapper bigdecimal-mapper
  (configure (j/object-mapper {:bigdecimals true})))

(defn encode
  "Data -> compact UTF-8 JSON bytes with sorted object keys."
  ^bytes [data]
  (j/write-value-as-bytes data default-mapper))

(defn encode-string
  "Data -> compact JSON string with sorted object keys."
  ^String [data]
  (j/write-value-as-string data default-mapper))

(defn- invalid-json
  [^Exception e]
  (ex-info "Invalid JSON body"
           {:cognitect.anomalies/category anomaly/fault
            :cognitect.anomalies/message (str "Invalid JSON body: " (.getOriginalMessage ^JsonProcessingException e))}
           e))

(defn decode
  "Reads a JSON wire body into data with string keys. Returns nil for a nil,
   empty or whitespace-only body. Throws ex-info with
   :cognitect.anomalies/fault for malformed JSON or trailing content.

   Options:
     :bigdecimals?  read floating-point numbers as BigDecimal (default false)"
  ([body]
   (decode body nil))
  ([body {:keys [bigdecimals?]}]
   (when-let [^InputStream in (body/input-stream body)]
     (let [^ObjectMapper mapper (if bigdecimals? bigdecimal-mapper default-mapper)]
       (try
         (with-open [in in
                     ^JsonParser parser (.createParser mapper in)]
           (when (.nextToken parser)
             (let [value (.readValue mapper parser Object)]
               (when-let [token (.nextToken parser)]
                 (throw (ex-info "Invalid JSON body"
                                 {:cognitect.anomalies/category anomaly/fault
                                  :cognitect.anomalies/message
                                  (str "Invalid JSON body: trailing content " token)})))
               value)))
         (catch JsonProcessingException e
           (throw (invalid-json e))))))))
