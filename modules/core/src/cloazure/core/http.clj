(ns cloazure.core.http
  "Common operations on HTTP URLs and normalized wire headers."
  (:require [clojure.string :as str])
  (:import (java.math BigDecimal RoundingMode)
           (java.net URI URISyntaxException)
           (java.nio.charset Charset StandardCharsets)
           (java.time ZonedDateTime)
           (java.time.format DateTimeFormatter DateTimeParseException)))

(set! *warn-on-reflection* true)

(defn http-url?
  "True for a valid HTTP(S) URL string with a host."
  [url]
  (and (string? url)
       (try
         (let [uri (URI. ^String url)]
           (boolean (and (re-matches #"(?i)https?" (or (.getScheme uri) "")) (.getHost uri))))
         (catch URISyntaxException _ false))))

(defn charset
  "The Content-Type charset of the wire headers, defaulting to UTF-8."
  ^Charset [headers]
  (or (when-let [[_ name] (some->> (get headers "content-type")
                                   (re-find #"(?i);\s*charset\s*=\s*\"?([^\s;\"]+)"))]
        ;; IllegalArgumentException covers the illegal and unsupported
        ;; charset exceptions, which Babashka does not expose by name.
        (try (Charset/forName name)
             (catch IllegalArgumentException _ nil)))
      StandardCharsets/UTF_8))

(defn- parse-ms [value]
  (when (and (string? value) (re-matches #"\s*\d+(\.\d+)?\s*" value))
    (try
      (.longValueExact (.setScale (BigDecimal. (str/trim value)) 0 RoundingMode/CEILING))
      (catch ArithmeticException _ nil))))

(defn- parse-retry-after [value now-ms]
  (when (string? value)
    (let [value (str/trim value)]
      (if (re-matches #"\d+" value)
        (when-let [seconds (parse-long value)]
          (when (<= seconds (quot Long/MAX_VALUE 1000))
            (* 1000 seconds)))
        (try
          (let [at (.toEpochMilli (.toInstant (ZonedDateTime/parse value DateTimeFormatter/RFC_1123_DATE_TIME)))]
            (max 0 (- at now-ms)))
          (catch DateTimeParseException _ nil))))))

(defn retry-after-ms
  "The first valid response delay: retry-after-ms, x-ms-retry-after-ms
   (rounded up to a millisecond), then retry-after (seconds or HTTP date).
   Returns nil when none is usable."
  ([response] (retry-after-ms response (System/currentTimeMillis)))
  ([response now-ms]
   (let [headers (:headers response)]
     (or (parse-ms (get headers "retry-after-ms"))
         (parse-ms (get headers "x-ms-retry-after-ms"))
         (parse-retry-after (get headers "retry-after") now-ms)))))
