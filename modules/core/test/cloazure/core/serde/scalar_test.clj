(ns cloazure.core.serde.scalar-test
  (:require [cloazure.core.serde.json :as json]
            [cloazure.core.serde.scalar :as scalar]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop])
  (:import (java.io PushbackReader)
           (java.time Duration Instant LocalDate LocalTime ZoneOffset)
           (java.time.format DateTimeFormatter)
           (java.time.temporal ChronoUnit)
           (java.util Arrays)))

(set! *warn-on-reflection* true)

(def ^:private trials 300)

(def ^:private gen-nanos
  (gen/one-of [(gen/return 0)
               (gen/fmap #(* 1000000 %) (gen/choose 0 999))
               (gen/choose 0 999999999)]))

(def ^:private gen-instant
  "Instants in years 0000 to 9999, the RFC 3339 range."
  (gen/let [seconds (gen/large-integer* {:min (.getEpochSecond (Instant/parse "0000-01-01T00:00:00Z"))
                                         :max (.getEpochSecond (Instant/parse "9999-12-31T23:59:59Z"))})
            nanos gen-nanos]
    (Instant/ofEpochSecond seconds nanos)))

(def ^:private gen-duration
  (gen/let [seconds (gen/large-integer* {:min -100000000000 :max 100000000000})
            nanos gen-nanos]
    (Duration/ofSeconds seconds nanos)))

(def ^:private gen-offset
  (gen/fmap #(ZoneOffset/ofTotalSeconds (* 60 %)) (gen/choose (* -18 60) (* 18 60))))

(defn- round-trips?
  [encode decode value]
  (= value (decode (encode value))))

(defn- anomaly
  [f & args]
  (try
    (apply f args)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:cognitect.anomalies/category (ex-data e)))))

;; Property tests: every codec round-trips ----------------------------------

(defspec rfc3339-round-trips trials
  (prop/for-all [instant gen-instant]
                (round-trips? scalar/encode-rfc3339 scalar/decode-rfc3339 instant)))

(defspec rfc3339-decodes-any-offset trials
  (prop/for-all [instant gen-instant
                 offset gen-offset]
                (let [s (.format DateTimeFormatter/ISO_OFFSET_DATE_TIME (.atOffset ^Instant instant ^ZoneOffset offset))]
                  (= instant (scalar/decode-rfc3339 s)))))

(defspec rfc7231-round-trips-to-the-second trials
  (prop/for-all [instant gen-instant]
                (= (.truncatedTo ^Instant instant ChronoUnit/SECONDS)
                   (scalar/decode-rfc7231 (scalar/encode-rfc7231 instant)))))

(defspec unix-timestamp-round-trips-to-the-second trials
  (prop/for-all [instant gen-instant]
                (let [expected (Instant/ofEpochSecond (.getEpochSecond ^Instant instant))
                      wire (scalar/encode-unix-timestamp instant)]
                  (and (instance? Long wire)
                       (= expected (scalar/decode-unix-timestamp wire))
                       (= expected (scalar/decode-unix-timestamp (scalar/wire-string wire)))))))

(defspec base64-round-trips trials
  (prop/for-all [bs gen/bytes]
                (Arrays/equals ^bytes bs ^bytes (scalar/decode-base64 (scalar/encode-base64 bs)))))

(defspec base64url-round-trips-padded-or-not trials
  (prop/for-all [bs gen/bytes]
                (let [s (scalar/encode-base64url bs)
                      padded (str s (apply str (repeat (mod (- (count s)) 4) "=")))]
                  (and (not (re-find #"[=+/]" s))
                       (Arrays/equals ^bytes bs ^bytes (scalar/decode-base64url s))
                       (Arrays/equals ^bytes bs ^bytes (scalar/decode-base64url padded))))))

(defspec iso8601-duration-round-trips trials
  (prop/for-all [d gen-duration]
                (let [s (scalar/encode-iso8601-duration d)]
                  (and (= d (scalar/decode-iso8601-duration s))
                       (= d (Duration/parse s))))))

(defspec seconds-float-round-trips trials
  (prop/for-all [d gen-duration]
                (let [wire (scalar/encode-seconds-float d)]
                  (and (= d (scalar/decode-seconds wire))
                       (= d (scalar/decode-seconds (scalar/wire-string wire)))
                       (= d (scalar/decode-seconds (json/decode (json/encode wire) {:bigdecimals? true})))))))

(defspec milliseconds-float-round-trips trials
  (prop/for-all [d gen-duration]
                (let [wire (scalar/encode-milliseconds-float d)]
                  (and (= d (scalar/decode-milliseconds wire))
                       (= d (scalar/decode-milliseconds (scalar/wire-string wire)))
                       (= d (scalar/decode-milliseconds (json/decode (json/encode wire) {:bigdecimals? true})))))))

(defn- truncated-to
  "d truncated toward zero to a multiple of unit."
  ^Duration [^Duration d ^Duration unit]
  (.multipliedBy unit (.dividedBy d unit)))

(defspec seconds-integer-round-trips-truncated trials
  (prop/for-all [d gen-duration]
                (let [wire (scalar/encode-seconds-integer d)
                      expected (truncated-to d (Duration/ofSeconds 1))]
                  (and (instance? Long wire)
                       (= expected (scalar/decode-seconds wire))
                       (= expected (scalar/decode-seconds (scalar/wire-string wire)))
                       (= expected (scalar/decode-seconds (json/decode (json/encode wire))))))))

(defspec milliseconds-integer-round-trips-truncated trials
  (prop/for-all [d gen-duration]
                (let [wire (scalar/encode-milliseconds-integer d)
                      expected (truncated-to d (Duration/ofMillis 1))]
                  (and (instance? Long wire)
                       (= expected (scalar/decode-milliseconds wire))
                       (= expected (scalar/decode-milliseconds (scalar/wire-string wire)))
                       (= expected (scalar/decode-milliseconds (json/decode (json/encode wire))))))))

(defspec date-round-trips trials
  (prop/for-all [instant gen-instant]
                (let [date (LocalDate/ofInstant instant ZoneOffset/UTC)]
                  (round-trips? scalar/encode-date scalar/decode-date date))))

(defspec time-round-trips trials
  (prop/for-all [instant gen-instant]
                (let [time (LocalTime/ofInstant instant ZoneOffset/UTC)]
                  (round-trips? scalar/encode-time scalar/decode-time time))))

;; Examples and cross-SDK edge cases ----------------------------------------

(deftest rfc3339
  (testing "Encodes UTC with Z and fractions in groups of three digits"
    (is (= "2024-01-02T03:04:05Z" (scalar/encode-rfc3339 (Instant/parse "2024-01-02T03:04:05Z"))))
    (is (= "2024-01-02T03:04:05.500Z" (scalar/encode-rfc3339 (Instant/parse "2024-01-02T03:04:05.5Z"))))
    (is (= "2024-01-02T03:04:05.000000001Z"
           (scalar/encode-rfc3339 (Instant/parse "2024-01-02T03:04:05.000000001Z")))))
  (testing "Decodes offsets, lowercase, a space separator and a missing offset as UTC"
    (doseq [s ["2024-01-02T03:04:05Z" "2024-01-02t03:04:05z" "2024-01-02 03:04:05Z"
               "2024-01-02T03:04:05" "2024-01-02T05:04:05+02:00" "2024-01-01T22:04:05-05:00"
               " 2024-01-02T03:04:05.000Z "]]
      (is (= (Instant/parse "2024-01-02T03:04:05Z") (scalar/decode-rfc3339 s)) s)))
  (testing "Truncates fraction digits beyond nanoseconds"
    (is (= (Instant/parse "2024-01-02T03:04:05.123456789Z")
           (scalar/decode-rfc3339 "2024-01-02T03:04:05.1234567891234Z"))))
  (testing "Errors"
    (is (= :cognitect.anomalies/fault (anomaly scalar/decode-rfc3339 "2024-01-02")))
    (is (= :cognitect.anomalies/fault (anomaly scalar/decode-rfc3339 "2024-13-02T03:04:05Z")))
    (is (= :cognitect.anomalies/fault (anomaly scalar/decode-rfc3339 42)))
    (is (= :cognitect.anomalies/incorrect (anomaly scalar/encode-rfc3339 "2024-01-02T03:04:05Z")))
    (is (= :cognitect.anomalies/incorrect
           (anomaly scalar/encode-rfc3339 (Instant/parse "+10000-01-01T00:00:00Z"))))))

(deftest rfc7231
  (testing "Encodes IMF-fixdate in GMT, dropping fractional seconds"
    (is (= "Tue, 02 Jan 2024 03:04:05 GMT" (scalar/encode-rfc7231 (Instant/parse "2024-01-02T03:04:05.9Z")))))
  (testing "Writes the proleptic year, so year 0000 round-trips (issue #93)"
    (doseq [[s wire] {"0000-05-26T15:11:20Z" "Fri, 26 May 0000 15:11:20 GMT"
                      "0000-01-01T00:00:00Z" "Sat, 01 Jan 0000 00:00:00 GMT"
                      "0001-05-26T15:11:20Z" "Sat, 26 May 0001 15:11:20 GMT"
                      "9999-12-31T23:59:59Z" "Fri, 31 Dec 9999 23:59:59 GMT"}]
      (is (= wire (scalar/encode-rfc7231 (Instant/parse s))) s)
      (is (= (Instant/parse s) (scalar/decode-rfc7231 wire)) s)))
  (testing "Decodes RFC 1123 variants"
    (doseq [s ["Tue, 02 Jan 2024 03:04:05 GMT" "02 Jan 2024 03:04:05 GMT" "Tue, 2 Jan 2024 03:04:05 GMT"
               "Tue, 02 Jan 2024 05:04:05 +0200"]]
      (is (= (Instant/parse "2024-01-02T03:04:05Z") (scalar/decode-rfc7231 s)) s)))
  (testing "Errors"
    (is (= :cognitect.anomalies/fault (anomaly scalar/decode-rfc7231 "Wed, 02 Jan 2024 03:04:05 GMT")))
    (is (= :cognitect.anomalies/fault (anomaly scalar/decode-rfc7231 "2024-01-02T03:04:05Z")))))

(deftest unix-timestamp
  (is (= 1704164645 (scalar/encode-unix-timestamp (Instant/parse "2024-01-02T03:04:05.999Z"))))
  (testing "Floors before the epoch"
    (is (= -1 (scalar/encode-unix-timestamp (Instant/parse "1969-12-31T23:59:59.5Z")))))
  (testing "Decodes numbers, numeric strings and fractional seconds"
    (is (= (Instant/parse "2024-01-02T03:04:05Z") (scalar/decode-unix-timestamp 1704164645)))
    (is (= (Instant/parse "2024-01-02T03:04:05Z") (scalar/decode-unix-timestamp "1704164645")))
    (is (= (Instant/parse "2024-01-02T03:04:05.5Z") (scalar/decode-unix-timestamp 1704164645.5))))
  (is (= :cognitect.anomalies/fault (anomaly scalar/decode-unix-timestamp "soon")))
  (is (= :cognitect.anomalies/fault (anomaly scalar/decode-unix-timestamp ##NaN))))

(deftest durations
  (testing "ISO 8601 uses a day component and trims fractions"
    (doseq [[s d] {"PT0S" Duration/ZERO
                   "PT1.5S" (Duration/ofMillis 1500)
                   "P1DT2H3M4.5S" (Duration/parse "PT26H3M4.5S")
                   "P2D" (Duration/ofDays 2)
                   "PT1M0.000000001S" (Duration/ofSeconds 60 1)
                   "-PT1S" (Duration/ofSeconds -1)
                   "-P1DT0.5S" (.negated (Duration/parse "PT24H0.5S"))}]
      (is (= s (scalar/encode-iso8601-duration d)))
      (is (= d (scalar/decode-iso8601-duration s)))))
  (testing "ISO 8601 decoding is case insensitive and rejects years, months and weeks"
    (is (= (Duration/ofMillis 1500) (scalar/decode-iso8601-duration "pt1.5s")))
    (doseq [s ["P1Y" "P1M" "P1W" "1.5"]]
      (is (= :cognitect.anomalies/fault (anomaly scalar/decode-iso8601-duration s)) s)))
  (testing "Float wire types write whole Longs or exact BigDecimals"
    (is (= 2 (scalar/encode-seconds-float (Duration/ofSeconds 2))))
    (is (instance? Long (scalar/encode-seconds-float (Duration/ofSeconds 2))))
    (is (= 1.5M (scalar/encode-seconds-float (Duration/ofMillis 1500))))
    (is (= 1500 (scalar/encode-milliseconds-float (Duration/ofMillis 1500))))
    (is (= 0.0015M (scalar/encode-milliseconds-float (Duration/ofNanos 1500))))
    (is (= "0.0000015" (scalar/wire-string (scalar/encode-seconds-float (Duration/ofNanos 1500))))))
  (testing "Integer wire types truncate toward zero (Spector encode/duration/lossy)"
    (is (= 36 (scalar/encode-seconds-integer (Duration/parse "PT36.25S"))))
    (is (= 36 (scalar/encode-seconds-integer (Duration/parse "PT36.999999999S"))))
    (is (= -36 (scalar/encode-seconds-integer (Duration/parse "-PT36.75S"))))
    (is (= 0 (scalar/encode-seconds-integer (Duration/ofMillis 500))))
    (is (= 36250 (scalar/encode-milliseconds-integer (Duration/ofNanos 36250250000))))
    (is (= -1 (scalar/encode-milliseconds-integer (Duration/ofNanos -1999999))))
    (is (instance? Long (scalar/encode-milliseconds-integer (Duration/ofMillis 1500))))
    (testing "beyond the Long range"
      (let [wire (scalar/encode-milliseconds-integer (Duration/ofSeconds Long/MAX_VALUE))]
        (is (= "9223372036854775807000" (scalar/wire-string wire)))
        (is (= "9223372036854775807000" (json/encode-string wire))))))
  (testing "Seconds and milliseconds decode any number or numeric string"
    (doseq [v [1.5 1.5M "1.5"]]
      (is (= (Duration/ofMillis 1500) (scalar/decode-seconds v)) (pr-str v)))
    (doseq [v [1500 1500.0 (biginteger 1500) "1500"]]
      (is (= (Duration/ofMillis 1500) (scalar/decode-milliseconds v)) (pr-str v))))
  (is (= :cognitect.anomalies/fault (anomaly scalar/decode-seconds "PT1S")))
  (is (= :cognitect.anomalies/incorrect (anomaly scalar/encode-seconds-float 1.5)))
  (is (= :cognitect.anomalies/incorrect (anomaly scalar/encode-milliseconds-integer 1500))))

(deftest bytes-encodings
  (let [bs (byte-array (map unchecked-byte [251 255]))]
    (is (= "+/8=" (scalar/encode-base64 bs)))
    (is (= "-_8" (scalar/encode-base64url bs)))
    (doseq [s ["+/8=" "+/8"]]
      (is (Arrays/equals bs ^bytes (scalar/decode-base64 s)) s))
    (doseq [s ["-_8" "-_8=" "+/8"]]
      (is (Arrays/equals bs ^bytes (scalar/decode-base64url s)) s))
    (is (= :cognitect.anomalies/fault (anomaly scalar/decode-base64 "-_8=")))
    (is (= :cognitect.anomalies/fault (anomaly scalar/decode-base64url "-_8==x")))
    (is (= :cognitect.anomalies/incorrect (anomaly scalar/encode-base64 "abc")))
    (is (= "" (scalar/encode-base64url (byte-array 0))))))

(deftest dates-and-times
  (is (= "2024-01-02" (scalar/encode-date (LocalDate/parse "2024-01-02"))))
  (is (= "03:04:00" (scalar/encode-time (LocalTime/parse "03:04"))))
  (is (= "03:04:05.5" (scalar/encode-time (LocalTime/parse "03:04:05.500"))))
  (is (= (LocalTime/parse "03:04:05") (scalar/decode-time "03:04:05")))
  (is (= :cognitect.anomalies/fault (anomaly scalar/decode-date "2024-02-30"))))

(deftest codec-lookup
  (is (= scalar/encode-rfc3339 (:encode (scalar/codec "datetime" "rfc3339"))))
  (is (= scalar/encode-seconds-integer (:encode (scalar/codec :duration :seconds :integer))))
  (is (= scalar/encode-milliseconds-float (:encode (scalar/codec "duration" "milliseconds" "float"))))
  (is (= scalar/decode-seconds (:decode (scalar/codec :duration :seconds :float))))
  (is (= scalar/encode-date (:encode (scalar/codec "date"))))
  (testing "TypeRef maps with keyword or string keys"
    (is (= scalar/encode-seconds-float
           (:encode (scalar/codec {:kind "duration" :encoding "seconds" :wire-type "float"}))))
    (is (= scalar/encode-unix-timestamp
           (:encode (scalar/codec {"kind" "datetime" "encoding" "unix-timestamp" "wire-type" "integer"}))))
    (is (= scalar/encode-base64 (:encode (scalar/codec {:kind "bytes" :encoding "base64"})))))
  (testing "No codec without a wire-type for numeric encodings, or for unsupported ones"
    (is (nil? (scalar/codec "duration" "seconds")))
    (is (nil? (scalar/codec {:kind "datetime" :encoding "unix-timestamp"})))
    (is (nil? (scalar/codec "datetime" "unix-timestamp" "float")))
    (is (nil? (scalar/codec "datetime" "rfc3339" "integer")))
    (is (nil? (scalar/codec "bytes" "binary")))))

;; Golden fixture: spec/descriptor/fixtures/codec-edge-cases.examples.edn ----

(defn- read-examples
  [path]
  (with-open [reader (PushbackReader. (io/reader path))]
    (edn/read {:readers {'cloazure/bytes #(byte-array (map unchecked-byte %))
                         'cloazure/instant #(Instant/parse %)
                         'cloazure/date #(LocalDate/parse %)
                         'cloazure/time #(LocalTime/parse %)
                         'cloazure/duration #(Duration/parse %)}}
              reader)))

(defn- example
  [examples name]
  (first (filter #(= name (:name %)) (:examples examples))))

(defn- same?
  [a b]
  (if (bytes? a) (Arrays/equals ^bytes a ^bytes b) (= a b)))

(defn- read-descriptor
  [path]
  (with-open [in (io/input-stream path)]
    (json/decode in)))

(defn- scalar-properties
  "{request key [wire name codec]} for every EdgeTypes property with a scalar
   codec, from its descriptor TypeRef (including wire-type)."
  [descriptor]
  (into {}
        (keep (fn [{:strs [name wire type]}]
                (when-let [c (scalar/codec type)]
                  [(keyword name) [wire c]])))
        (get-in descriptor ["types" "EdgeTypes" "properties"])))

(deftest codec-edge-case-fixtures
  (let [descriptor (read-descriptor "spec/descriptor/fixtures/codec-edge-cases.json")
        properties (scalar-properties descriptor)
        examples (read-examples "spec/descriptor/fixtures/codec-edge-cases.examples.edn")
        echo-types (filter #(= "echo-types" (:operation %)) (:examples examples))]
    (testing "Every numeric TypeRef carries a wire-type that selects a codec"
      (is (= #{:epoch :seconds :milliseconds :seconds-int :milliseconds-float}
             (set (keep (fn [{:strs [name type]}] (when (get type "wire-type") (keyword name)))
                        (get-in descriptor ["types" "EdgeTypes" "properties"])))))
      (is (every? properties [:epoch :seconds :milliseconds :seconds-int :milliseconds-float])))
    (is (= 6 (count echo-types)))
    (doseq [{:keys [name request wire-request wire-response result]} echo-types
            :let [request (:parameters request)
                  wire-request (json/decode (:body wire-request) {:bigdecimals? true})
                  wire-response (json/decode (:body wire-response) {:bigdecimals? true})]
            [k [wire-name {:keys [encode decode]}]] properties
            :when (contains? request k)]
      (testing (str name ": " wire-name)
        (is (= (get wire-request wire-name) (encode (get request k))) "encodes the request value")
        (is (same? (get result k) (decode (get wire-response wire-name)))
            "decodes the response value")))
    (testing "Unix timestamps in queries"
      (let [search (example examples "Array styles, temporal and boolean queries, and header names")
            at (first (filter #(= "at" (get % "name")) (get-in descriptor ["operations" "search" "params"])))]
        (is (= (get-in search [:wire-request :query "at"])
               (scalar/wire-string ((:encode (scalar/codec (get at "type"))) (get-in search [:request :at])))))))))