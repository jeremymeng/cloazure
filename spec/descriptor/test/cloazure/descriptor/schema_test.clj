(ns cloazure.descriptor.schema-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is run-tests testing]]
            [cloazure.core.protocols :as protocols])
  (:import (com.fasterxml.jackson.databind JsonNode ObjectMapper)
           (com.networknt.schema JsonSchema JsonSchemaFactory SpecVersion$VersionFlag)
           (java.io File PushbackReader)
           (java.time Duration Instant LocalDate LocalTime)
           (java.util Base64)))

(set! *warn-on-reflection* true)

(defn- json-tree ^JsonNode [file]
  (.readTree (ObjectMapper.) (io/file file)))

(defn- tree-data [^JsonNode node]
  (cond
    (.isObject node) (into {} (map (fn [^java.util.Map$Entry entry]
                                     [(.getKey entry) (tree-data (.getValue entry))])
                                   (iterator-seq (.fields node))))
    (.isArray node) (mapv tree-data node)
    (.isNull node) nil
    (.isTextual node) (.textValue node)
    (.isBoolean node) (.booleanValue node)
    :else (.numberValue node)))

(defn- load-schema ^JsonSchema []
  (.getSchema (JsonSchemaFactory/getInstance SpecVersion$VersionFlag/V202012)
              (json-tree "v1.schema.json")))

(defn- fixture-files []
  (sort-by #(.getName ^File %)
           (filter #(.endsWith (.getName ^File %) ".json")
                   (.listFiles (io/file "fixtures")))))

(defn- read-examples [file]
  (with-open [reader (PushbackReader. (io/reader file))]
    (let [options {:readers {'cloazure/bytes #(byte-array (map unchecked-byte %))
                             'cloazure/instant #(Instant/parse %)
                             'cloazure/date #(LocalDate/parse %)
                             'cloazure/time #(LocalTime/parse %)
                             'cloazure/duration #(Duration/parse %)}}
          examples (edn/read options reader)]
      (is (= ::eof (edn/read (assoc options :eof ::eof) reader))
          "companion contains exactly one EDN form")
      examples)))

(deftest valid-fixtures
  (let [schema (load-schema)]
    (is (= 7 (count (fixture-files))))
    (doseq [^File file (fixture-files)]
      (testing (.getName file)
        (let [errors (.validate schema (json-tree file))]
          (is (empty? errors) (str errors)))))))

(deftest invalid-mutations
  (let [schema (load-schema)
        mapper (ObjectMapper.)]
    (doseq [{:strs [name fixture path value remove]} (tree-data (json-tree "invalid-cases.json"))]
      (testing name
        (let [descriptor (tree-data (json-tree (io/file "fixtures" fixture)))
              mutated (if remove
                        (if (= 1 (count path))
                          (dissoc descriptor (first path))
                          (update-in descriptor (butlast path) dissoc (last path)))
                        (assoc-in descriptor path value))
              errors (.validate schema ^JsonNode (.valueToTree mapper mutated))]
          (is (seq errors) "invalid mutation unexpectedly passed"))))))

(defn- check-wire-body [body]
  (is (or (nil? body) (string? body) (bytes? body)))
  (when (and (string? body) (re-find #"^\s*[\{\[]" body))
    (is (some? (.readTree (ObjectMapper.) ^String body)) "JSON body parses")))

(deftest executable-examples
  (doseq [^File file (fixture-files)]
    (testing (.getName file)
      (let [descriptor (tree-data (json-tree file))
            companion (io/file "fixtures" (.replace (.getName file) ".json" ".examples.edn"))
            {:keys [examples] :as document} (read-examples companion)]
        (is (= (.getName file) (:descriptor document)))
        (is (vector? examples))
        (is (seq examples))
        (is (= (count examples) (count (set (map :name examples)))))
        (is (= (set (keys (get descriptor "operations"))) (set (map :operation examples)))
            "every operation has an HTTP exchange example")
        (doseq [{:keys [name operation client-params request wire-request wire-response result-meta] :as example} examples]
          (testing name
            (is (every? #(contains? example %)
                        [:name :operation :client-params :request :wire-request :wire-response :result]))
            (is (string? name))
            (is (map? client-params))
            (is (map? request))
            (is (protocols/valid-request? wire-request))
            (let [op (get-in descriptor ["operations" operation])]
              (is (some? op))
              (is (= (keyword (get-in op ["http" "method"])) (:method wire-request)))
              (is (some #{(:status wire-response)} (mapcat #(get % "status") (get op "responses")))))
            (is (map? (:headers wire-response)))
            (is (every? (fn [[k v]] (and (string? k) (= k (.toLowerCase ^String k java.util.Locale/ROOT)) (string? v)))
                        (:headers wire-response)))
            (check-wire-body (:body wire-request))
            (check-wire-body (:body wire-response))
            (when result-meta
              (is (= (select-keys wire-response [:status :headers]) (:cloazure/response result-meta)))
              (is (map? (:cloazure/headers result-meta))))))))))

(deftest base64url-golden-examples
  (let [examples (filter #(and (= "echo-types" (:operation %))
                               (get-in % [:request :parameters :base64url]))
                         (:examples (read-examples "fixtures/codec-edge-cases.examples.edn")))
        body-data #(tree-data (.readTree (ObjectMapper.) ^String %))
        encoder (.withoutPadding (Base64/getUrlEncoder))
        decoder (Base64/getUrlDecoder)]
    (is (= #{"-_8" "-_8="}
           (set (map #(get (body-data (get-in % [:wire-response :body])) "base64url") examples)))
        "goldens cover both unpadded and padded decode input")
    (doseq [{:keys [name request wire-request wire-response result]} examples]
      (testing name
        (is (= (.encodeToString encoder ^bytes (get-in request [:parameters :base64url]))
               (get (body-data (:body wire-request)) "base64url"))
            "base64url request golden uses canonical unpadded encoding")
        (is (= (seq (:base64url result))
               (seq (.decode decoder ^String (get (body-data (:body wire-response)) "base64url"))))
            "response golden decodes to the expected bytes")
        (when-let [value (get-in request [:parameters :base64])]
          (is (= (.encodeToString (Base64/getEncoder) ^bytes value)
                 (get (body-data (:body wire-request)) "base64"))
              "standard base64 retains padding"))))))

(deftest wide-integer-golden-examples
  (let [examples (filter #(and (= "echo-types" (:operation %))
                               (contains? (get-in % [:request :parameters]) :u64))
                         (:examples (read-examples "fixtures/codec-edge-cases.examples.edn")))
        body-data #(tree-data (.readTree (ObjectMapper.) ^String %))
        long-range? #(<= Long/MIN_VALUE % Long/MAX_VALUE)]
    (is (= #{Long clojure.lang.BigInt} (set (map (comp class :u64 :result) examples)))
        "goldens cover both sides of the Long boundary")
    (doseq [{:keys [name request wire-request wire-response result]} examples]
      (testing name
        (doseq [k [:u64 :big]]
          (let [v (get result k)]
            (is (= v (get-in request [:parameters k])))
            (is (== v (get (body-data (:body wire-request)) (clojure.core/name k))))
            (is (== v (get (body-data (:body wire-response)) (clojure.core/name k))))
            (is (instance? (if (long-range? v) Long clojure.lang.BigInt) v)
                "values within Long range are Long; larger ones are BigInt")))
        (is (<= 0 (:u64 result) 18446744073709551615N) "uint64 range is 0..2^64-1")))))

(defn -main
  "Runs the standalone descriptor contract tests; exits nonzero on failure."
  [& _]
  (let [{:keys [fail error]} (run-tests 'cloazure.descriptor.schema-test)]
    (shutdown-agents)
    (System/exit (if (zero? (+ fail error)) 0 1))))
