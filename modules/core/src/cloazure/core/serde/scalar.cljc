(ns cloazure.core.serde.scalar
  "Scalar wire codecs for the descriptor TypeRef encodings (descriptor spec
  section 8, ADR 0008).

  Every encoding has an encode-* function from a Clojure value to its JSON wire
  value and a decode-* function back. String encodings produce strings; the
  unix-timestamp, seconds and milliseconds encodings produce numbers. Their
  decoders also accept numeric strings, as found in headers and query values;
  use wire-string to turn any encoded value into such a string.

  Encoders throw ex-info with :cognitect.anomalies/incorrect for unsupported
  values. Decoders throw ex-info with :cognitect.anomalies/fault for malformed
  wire values."
  #?(:clj (:require [cloazure.core.anomaly :as anomaly]
                    [clojure.string :as str]))
  #?(:clj (:import (java.math BigDecimal BigInteger RoundingMode)
                   (java.time Duration Instant LocalDate LocalDateTime LocalTime
                              OffsetDateTime ZoneOffset ZonedDateTime)
                   (java.time.format DateTimeFormatter)
                   (java.util Base64 Locale))))

#?(:clj (set! *warn-on-reflection* true))

#?(:clj
   (do
     (defn- incorrect
       [message value]
       (ex-info message {:cognitect.anomalies/category anomaly/incorrect
                         :cognitect.anomalies/message message
                         :cloazure.serde/value value}))

     (defn- fault
       ([message value]
        (fault message value nil))
       ([message value cause]
        (ex-info message {:cognitect.anomalies/category anomaly/fault
                          :cognitect.anomalies/message message
                          :cloazure.serde/value value}
                 cause)))

     (defn- decoding*
       [what value f]
       (try
         (f)
         (catch clojure.lang.ExceptionInfo e
           (throw e))
         (catch Exception e
           (throw (fault (str "Invalid " what " wire value") value e)))))

     (defn- invalid
       [what value]
       (throw (fault (str "Invalid " what " wire value") value)))

;; Datetimes -----------------------------------------------------------------

     (defn- ->instant
       ^Instant [value what]
       (if (instance? Instant value)
         value
         (throw (incorrect (str what " encoding expects a java.time.Instant") value))))

     (def ^:private ^Instant min-instant (Instant/parse "0000-01-01T00:00:00Z"))

     (def ^:private ^Instant max-instant (Instant/parse "9999-12-31T23:59:59.999999999Z"))

     (defn- four-digit-year
       ^Instant [^Instant instant what]
       (if (or (.isBefore instant min-instant) (.isAfter instant max-instant))
         (throw (incorrect (str what " encoding supports years 0000 to 9999") instant))
         instant))

     (def ^:private rfc3339-pattern
       #"(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2}:\d{2})(?:\.(\d+))?(Z|[+-]\d{2}:\d{2})?")

     (defn encode-rfc3339
       "Instant -> RFC 3339 string in UTC with a Z suffix. Fractional seconds are
   written in groups of three digits and omitted when zero
   (DateTimeFormatter/ISO_INSTANT)."
       [instant]
       (.format DateTimeFormatter/ISO_INSTANT
                (four-digit-year (->instant instant "rfc3339") "rfc3339")))

     (defn decode-rfc3339
       "RFC 3339 string -> Instant. Accepts any offset, lowercase t/z, a space
   separator and a missing offset (read as UTC). Fraction digits beyond
   nanoseconds are truncated."
       [s]
       (decoding* "rfc3339" s
                  (fn []
                    (if-let [[_ date time fraction offset]
                             (and (string? s)
                                  (re-matches rfc3339-pattern (str/upper-case (str/trim s))))]
                      (let [local (str date "T" time
                                       (when fraction
                                         (str "." (subs fraction 0 (min 9 (count fraction))))))]
                        (if offset
                          (.toInstant (OffsetDateTime/parse (str local offset)))
                          (.toInstant (LocalDateTime/parse local) ZoneOffset/UTC)))
                      (invalid "rfc3339" s)))))

     ;; uuuu is the proleptic year, as RFC_1123_DATE_TIME parses it. yyyy
     ;; (year-of-era) would write year 0000 as 0001.
     (def ^:private ^DateTimeFormatter imf-fixdate
       (DateTimeFormatter/ofPattern "EEE, dd MMM uuuu HH:mm:ss 'GMT'" Locale/US))

     (defn encode-rfc7231
       "Instant -> RFC 7231 IMF-fixdate string in GMT, such as
   \"Tue, 02 Jan 2024 03:04:05 GMT\". Fractional seconds are dropped."
       [instant]
       (.format imf-fixdate
                (.atZone (four-digit-year (->instant instant "rfc7231") "rfc7231")
                         ZoneOffset/UTC)))

     (defn decode-rfc7231
       "RFC 7231 IMF-fixdate (or RFC 1123) string -> Instant. Parsing is case
   insensitive, the day name is optional and numeric offsets are accepted
   (DateTimeFormatter/RFC_1123_DATE_TIME). The obsolete RFC 850 and asctime
   forms are not accepted."
       [s]
       (decoding* "rfc7231" s
                  (fn []
                    (if (string? s)
                      (Instant/from (ZonedDateTime/parse (str/trim s)
                                                         DateTimeFormatter/RFC_1123_DATE_TIME))
                      (invalid "rfc7231" s)))))

;; Numbers -------------------------------------------------------------------

     (defn- ->big-decimal
       "A JSON number, or a numeric string, as an exact BigDecimal."
       ^BigDecimal [value what]
       (cond
         (instance? BigDecimal value) value
         (or (instance? Long value) (instance? Integer value)
             (instance? Short value) (instance? Byte value)) (BigDecimal/valueOf (long value))
         (instance? BigInteger value) (BigDecimal. ^BigInteger value)
         (instance? clojure.lang.BigInt value) (BigDecimal. (.toBigInteger ^clojure.lang.BigInt value))
         (or (instance? Double value) (instance? Float value))
         (let [d (double value)]
           (if (Double/isFinite d)
             (BigDecimal/valueOf d)
             (invalid what value)))
         (string? value) (BigDecimal. (str/trim ^String value))
         :else (invalid what value)))

     (defn- normalize-number
       "Returns a Long when n is a whole number that fits, else a BigDecimal without
      trailing zeros."
       [^BigDecimal n]
       (let [n (.stripTrailingZeros n)]
         (cond
           (pos? (.scale n)) n
           (< (.bitLength (.toBigIntegerExact n)) 64) (.longValueExact n)
           :else (.setScale n 0))))

     (def ^:private ^BigInteger nanos-per-second (BigInteger/valueOf 1000000000))

     (defn- duration->nanos
       ^BigInteger [^Duration d]
       (.add (.multiply (BigInteger/valueOf (.getSeconds d)) nanos-per-second)
             (BigInteger/valueOf (.getNano d))))

     (defn- decimal->nanos
       "Converts an amount of a unit with the given number of decimal digits per
      second (0 for seconds, 3 for milliseconds) to nanoseconds, rounded
      half-even."
       ^BigInteger [^BigDecimal amount digits]
       (.toBigIntegerExact (.setScale (.movePointRight amount (int (- 9 (long digits))))
                                      0 RoundingMode/HALF_EVEN)))

     (defn- split-nanos
       "[seconds nano-adjustment] for a nanosecond count."
       [^BigInteger nanos]
       (let [[q r] (.divideAndRemainder nanos nanos-per-second)]
         [(.longValueExact ^BigInteger q) (.longValue ^BigInteger r)]))

     (defn encode-unix-timestamp
       "Instant -> whole seconds since the Unix epoch (a Long). Sub-second precision
   is dropped by flooring, as in every Azure SDK."
       [instant]
       (.getEpochSecond (->instant instant "unix-timestamp")))

     (defn decode-unix-timestamp
       "Seconds since the Unix epoch -> Instant. Accepts any JSON number or a
   numeric string; fractional seconds are kept to the nanosecond."
       [value]
       (decoding* "unix-timestamp" value
                  (fn []
                    (let [[seconds nanos] (split-nanos (decimal->nanos (->big-decimal value "unix-timestamp") 0))]
                      (Instant/ofEpochSecond seconds nanos)))))

;; Durations -----------------------------------------------------------------

     (defn- ->duration
       ^Duration [value what]
       (if (instance? Duration value)
         value
         (throw (incorrect (str what " encoding expects a java.time.Duration") value))))

     (defn encode-iso8601-duration
       "Duration -> ISO 8601 duration string with a day component for 24 hours or
   more, such as \"P1DT2H3M4.5S\", \"PT1.5S\" or \"-PT1S\". Fractional seconds
   keep nanosecond precision without trailing zeros. Zero is \"PT0S\"."
       [duration]
       (let [d (->duration duration "iso8601")]
         (if (.isZero d)
           "PT0S"
           (let [nanos (duration->nanos d)
                 [whole fraction] (split-nanos (.abs nanos))
                 days (quot whole 86400)
                 hours (quot (rem whole 86400) 3600)
                 minutes (quot (rem whole 3600) 60)
                 seconds (rem whole 60)
                 seconds-part (when (or (pos? seconds) (pos? fraction))
                                (str seconds
                                     (when (pos? fraction)
                                       (str "." (str/replace (format "%09d" fraction) #"0+$" "")))
                                     "S"))
                 time-part (str (when (pos? hours) (str hours "H"))
                                (when (pos? minutes) (str minutes "M"))
                                seconds-part)]
             (str (when (neg? (.signum nanos)) "-")
                  "P"
                  (when (pos? days) (str days "D"))
                  (when (seq time-part) (str "T" time-part)))))))

     (defn decode-iso8601-duration
       "ISO 8601 duration string -> Duration (Duration/parse): days, hours, minutes
   and fractional seconds, with optional signs, case insensitive. Years, months
   and weeks have no fixed length and are rejected."
       [s]
       (decoding* "iso8601 duration" s
                  (fn []
                    (if (string? s)
                      (Duration/parse (str/trim s))
                      (invalid "iso8601 duration" s)))))

     (defn- duration-amount
       "A duration as an exact BigDecimal amount of a unit with the given number
      of decimal digits per second (0 for seconds, 3 for milliseconds)."
       ^BigDecimal [duration what digits]
       (BigDecimal. (duration->nanos (->duration duration what)) (int (- 9 (long digits)))))

     (defn- truncate
       "Drops the fraction of n, rounding toward zero."
       ^BigDecimal [^BigDecimal n]
       (.setScale n 0 RoundingMode/DOWN))

     (defn encode-seconds-float
       "Duration -> number of seconds for a float wire type: a Long when whole,
   else an exact BigDecimal."
       [duration]
       (normalize-number (duration-amount duration "seconds" 0)))

     (defn encode-seconds-integer
       "Duration -> whole number of seconds for an integer wire type (a Long).
   Fractions are truncated toward zero, as the Java and Python SDKs do."
       [duration]
       (normalize-number (truncate (duration-amount duration "seconds" 0))))

     (defn- decode-duration-number
       [value what digits]
       (decoding* what value
                  (fn []
                    (let [[seconds nanos] (split-nanos (decimal->nanos (->big-decimal value what) digits))]
                      (Duration/ofSeconds seconds nanos)))))

     (defn decode-seconds
       "Number of seconds (any JSON number or a numeric string) -> Duration, rounded
   half-even to the nanosecond."
       [value]
       (decode-duration-number value "seconds duration" 0))

     (defn encode-milliseconds-float
       "Duration -> number of milliseconds for a float wire type: a Long when
   whole, else an exact BigDecimal."
       [duration]
       (normalize-number (duration-amount duration "milliseconds" 3)))

     (defn encode-milliseconds-integer
       "Duration -> whole number of milliseconds for an integer wire type (a Long,
   or a BigDecimal without fraction beyond the Long range). Fractions are
   truncated toward zero, as the Java and Python SDKs do."
       [duration]
       (normalize-number (truncate (duration-amount duration "milliseconds" 3))))

     (defn decode-milliseconds
       "Number of milliseconds (any JSON number or a numeric string) -> Duration,
   rounded half-even to the nanosecond."
       [value]
       (decode-duration-number value "milliseconds duration" 3))

;; Bytes ---------------------------------------------------------------------

     (defn- ->bytes
       ^bytes [value what]
       (if (bytes? value)
         value
         (throw (incorrect (str what " encoding expects a byte array") value))))

     (defn encode-base64
       "Byte array -> standard RFC 4648 base64 string with padding."
       [bs]
       (.encodeToString (Base64/getEncoder) (->bytes bs "base64")))

     (defn decode-base64
       "Standard base64 string -> byte array. Padding is optional; the URL-safe
   alphabet and whitespace are rejected."
       [s]
       (decoding* "base64" s
                  (fn []
                    (if (string? s)
                      (.decode (Base64/getDecoder) ^String s)
                      (invalid "base64" s)))))

     (defn encode-base64url
       "Byte array -> RFC 4648 URL-safe base64 string without padding (ADR 0003)."
       [bs]
       (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) (->bytes bs "base64url")))

     (defn decode-base64url
       "URL-safe base64 string -> byte array. Accepts padded and unpadded input
   (ADR 0003) and, like the .NET, Python and JS SDKs, standard-alphabet + and /."
       [s]
       (decoding* "base64url" s
                  (fn []
                    (if (string? s)
                      (.decode (Base64/getUrlDecoder)
                               (-> ^String s (.replace \+ \-) (.replace \/ \_)))
                      (invalid "base64url" s)))))

;; Plain dates and times -----------------------------------------------------

     (defn encode-date
       "LocalDate -> ISO 8601 date string, such as \"2024-01-02\"."
       [date]
       (if (instance? LocalDate date)
         (.format DateTimeFormatter/ISO_LOCAL_DATE ^LocalDate date)
         (throw (incorrect "date encoding expects a java.time.LocalDate" date))))

     (defn decode-date
       "ISO 8601 date string -> LocalDate."
       [s]
       (decoding* "date" s
                  (fn []
                    (if (string? s)
                      (LocalDate/parse (str/trim s))
                      (invalid "date" s)))))

     (defn encode-time
       "LocalTime -> ISO 8601 time string. Seconds are always written; fractional
   seconds only when non-zero, such as \"03:04:05\" or \"03:04:05.5\"."
       [time]
       (if (instance? LocalTime time)
         (.format DateTimeFormatter/ISO_LOCAL_TIME ^LocalTime time)
         (throw (incorrect "time encoding expects a java.time.LocalTime" time))))

     (defn decode-time
       "ISO 8601 time string -> LocalTime."
       [s]
       (decoding* "time" s
                  (fn []
                    (if (string? s)
                      (LocalTime/parse (str/trim s))
                      (invalid "time" s)))))

;; Lookup --------------------------------------------------------------------

     (def codecs
       "Codecs keyed by descriptor [kind encoding wire-type] tokens (strings).
   wire-type is set only for the numeric encodings (unix-timestamp, seconds,
   milliseconds), where the descriptor requires it; other keys use nil, and
   date and time also have no encoding token. bytes with encoding binary is a
   raw body, not a scalar codec. Decoders accept either number family."
       {["datetime" "rfc3339" nil] {:encode encode-rfc3339 :decode decode-rfc3339}
        ["datetime" "rfc7231" nil] {:encode encode-rfc7231 :decode decode-rfc7231}
        ["datetime" "unix-timestamp" "integer"] {:encode encode-unix-timestamp :decode decode-unix-timestamp}
        ["bytes" "base64" nil] {:encode encode-base64 :decode decode-base64}
        ["bytes" "base64url" nil] {:encode encode-base64url :decode decode-base64url}
        ["duration" "iso8601" nil] {:encode encode-iso8601-duration :decode decode-iso8601-duration}
        ["duration" "seconds" "integer"] {:encode encode-seconds-integer :decode decode-seconds}
        ["duration" "seconds" "float"] {:encode encode-seconds-float :decode decode-seconds}
        ["duration" "milliseconds" "integer"] {:encode encode-milliseconds-integer :decode decode-milliseconds}
        ["duration" "milliseconds" "float"] {:encode encode-milliseconds-float :decode decode-milliseconds}
        ["date" nil nil] {:encode encode-date :decode decode-date}
        ["time" nil nil] {:encode encode-time :decode decode-time}})

     (defn- type-ref-field
       [type-ref k]
       (if (contains? type-ref k) (get type-ref k) (get type-ref (name k))))

     (defn codec
       "Returns {:encode f :decode f} for a descriptor TypeRef, or nil when there
   is no scalar codec. Takes a TypeRef map (keyword or string keys) or its
   kind, encoding and wire-type (strings or keywords). A numeric encoding
   without a wire-type has no codec, rather than a guessed one."
       ([type-ref-or-kind]
        (if (map? type-ref-or-kind)
          (codec (type-ref-field type-ref-or-kind :kind)
                 (type-ref-field type-ref-or-kind :encoding)
                 (type-ref-field type-ref-or-kind :wire-type))
          (codec type-ref-or-kind nil nil)))
       ([kind encoding]
        (codec kind encoding nil))
       ([kind encoding wire-type]
        (get codecs [(some-> kind name) (some-> encoding name) (some-> wire-type name)])))

     (defn wire-string
       "Formats an encoded wire value for a header, query or path: strings as is,
   numbers without exponent notation."
       [value]
       (cond
         (string? value) value
         (instance? BigDecimal value) (.toPlainString ^BigDecimal value)
         (number? value) (str value)
         :else (throw (incorrect "Expected an encoded string or number" value))))))
