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

(defspec seconds-round-trip trials
  (prop/for-all [d gen-duration]
                (let [wire (scalar/encode-seconds d)]
                  (and (= d (scalar/decode-seconds wire))
                       (= d (scalar/decode-seconds (scalar/wire-string wire)))
                       (= d (scalar/decode-seconds (json/decode (json/encode wire) {:bigdecimals? true})))))))

(defspec milliseconds-round-trip trials
  (prop/for-all [d gen-duration]
                (let [wire (scalar/encode-milliseconds d)]
                  (and (= d (scalar/decode-milliseconds wire))
                       (= d (scalar/decode-milliseconds (scalar/wire-string wire)))
                       (= d (scalar/decode-milliseconds (json/decode (json/encode wire) {:bigdecimals? true})))))))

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
  (testing "Seconds and milliseconds are whole Longs or exact BigDecimals"
    (is (= 2 (scalar/encode-seconds (Duration/ofSeconds 2))))
    (is (instance? Long (scalar/encode-seconds (Duration/ofSeconds 2))))
    (is (= 1.5M (scalar/encode-seconds (Duration/ofMillis 1500))))
    (is (= 1500 (scalar/encode-milliseconds (Duration/ofMillis 1500))))
    (is (= 0.0015M (scalar/encode-milliseconds (Duration/ofNanos 1500))))
    (is (= "0.0000015" (scalar/wire-string (scalar/encode-seconds (Duration/ofNanos 1500))))))
  (testing "Seconds and milliseconds decode any number or numeric string"
    (doseq [v [1.5 1.5M "1.5"]]
      (is (= (Duration/ofMillis 1500) (scalar/decode-seconds v)) (pr-str v)))
    (doseq [v [1500 1500.0 (biginteger 1500) "1500"]]
      (is (= (Duration/ofMillis 1500) (scalar/decode-milliseconds v)) (pr-str v))))
  (is (= :cognitect.anomalies/fault (anomaly scalar/decode-seconds "PT1S")))
  (is (= :cognitect.anomalies/incorrect (anomaly scalar/encode-seconds 1.5))))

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
  (is (= scalar/decode-seconds (:decode (scalar/codec :duration :seconds))))
  (is (= scalar/encode-date (:encode (scalar/codec "date"))))
  (is (nil? (scalar/codec "bytes" "binary"))))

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

(def ^:private fixture-scalars
  "[request key, wire name, kind, encoding] for every scalar encoding in the
   echo-types example."
  [[:created-at "createdAt" "datetime" "rfc3339"]
   [:http-date "httpDate" "datetime" "rfc7231"]
   [:epoch "epoch" "datetime" "unix-timestamp"]
   [:base64 "base64" "bytes" "base64"]
   [:base64url "base64url" "bytes" "base64url"]
   [:iso-duration "isoDuration" "duration" "iso8601"]
   [:seconds "seconds" "duration" "seconds"]
   [:milliseconds "milliseconds" "duration" "milliseconds"]
   [:date "date" "date" nil]
   [:time "time" "time" nil]])

(deftest codec-edge-case-fixtures
  (let [examples (read-examples "spec/descriptor/fixtures/codec-edge-cases.examples.edn")
        types (example examples "All scalar encodings, string-key islands, enums and naming")
        request (get-in types [:request :parameters])
        wire-request (json/decode (get-in types [:wire-request :body]) {:bigdecimals? true})
        wire-response (json/decode (get-in types [:wire-response :body]) {:bigdecimals? true})]
    (doseq [[k wire-name kind encoding] fixture-scalars
            :let [{:keys [encode decode]} (scalar/codec kind encoding)]]
      (testing (str kind " " encoding)
        (is (= (get wire-request wire-name) (encode (get request k))) "encodes the request value")
        (is (same? (get-in types [:result k]) (decode (get wire-response wire-name)))
            "decodes the response value")))
    (testing "Padded base64url responses decode"
      (let [padded (example examples "Base64url encodes unpadded and accepts a padded response")]
        (is (= "{\"base64url\":\"-_8\"}"
               (json/encode-string {"base64url" (scalar/encode-base64url (get-in padded [:request :parameters :base64url]))})))
        (is (same? (get-in padded [:result :base64url])
                   (scalar/decode-base64url (get (json/decode (get-in padded [:wire-response :body])) "base64url"))))))
    (testing "Unix timestamps in queries"
      (let [search (example examples "Array styles, temporal and boolean queries, and header names")]
        (is (= (get-in search [:wire-request :query "at"])
               (scalar/wire-string (scalar/encode-unix-timestamp (get-in search [:request :at])))))))))
