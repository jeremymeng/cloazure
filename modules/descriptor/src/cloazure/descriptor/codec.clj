(ns cloazure.descriptor.codec
  "Descriptor-driven model codec (descriptor spec sections 8-10, ADR 0018).

  Maps request maps to wire parts and wire responses to result maps, using a
  descriptor loaded by cloazure.descriptor.load. Model keys are the kebab-case
  property names the emitter computed, or wire-name keywords with
  {:keys :wire}; the codec never converts case itself. Dictionary,
  additional-property and unknown keys stay strings. Scalar encodings come
  from cloazure.core.serde.scalar and JSON from cloazure.core.serde.json.

  Encoding failures throw ex-info with :cognitect.anomalies/incorrect;
  malformed wire data throws :cognitect.anomalies/fault. Both carry
  :cloazure.codec/reason and :cloazure.codec/path (keys from the request map,
  or wire names when decoding) but never the offending value, which may be a
  secret.

  The codec does not join the endpoint and path into a URL, apply pipeline
  policies or send anything; the client (W3.5) does."
  (:require [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.serde.body :as body]
            [cloazure.core.serde.form :as form]
            [cloazure.core.serde.json :as json]
            [cloazure.core.serde.scalar :as scalar]
            [cloazure.core.serde.xml :as xml]
            [cloazure.core.suggest :as suggest]
            [cloazure.core.util :as util]
            [cloazure.descriptor.xml :as descriptor-xml])
  (:import (clojure.lang BigInt ExceptionInfo IObj Ratio)
           (java.io InputStream)
           (java.math BigDecimal BigInteger)
           (java.nio.charset StandardCharsets)
           (java.util HexFormat)
           (javax.xml.stream XMLStreamException)))

(set! *warn-on-reflection* true)

;; Errors ----------------------------------------------------------------------

(defn- fail!
  ([category reason path message]
   (fail! category reason path message nil))
  ([category reason path message cause]
   (anomaly/fail! category (str message " at " (pr-str path))
                  {:cloazure.codec/reason reason :cloazure.codec/path path} cause)))

(defn- incorrect!
  [reason path message]
  (fail! anomaly/incorrect reason path message))

(defn- unknown!
  "Throws an incorrect anomaly for an unknown name, hinting close candidates."
  [reason path message unknown candidates]
  (let [suggestions (suggest/suggestions unknown candidates)]
    (anomaly/fail! anomaly/incorrect (str message " at " (pr-str path) (suggest/hint suggestions))
                   (merge {:cloazure.codec/reason reason :cloazure.codec/path path}
                          (suggest/data suggestions)))))

(defn- fault!
  [reason path message]
  (fail! anomaly/fault reason path message))

(defn- error-category
  [ctx]
  (if (= :encode (:direction ctx)) anomaly/incorrect anomaly/fault))

(defn- mismatch!
  [ctx path message]
  (fail! (error-category ctx) :type-mismatch path message))

(defn- scalar-call
  "Calls a cloazure.core.serde.scalar codec, re-raising its error with the
   codec path. The cause keeps the serde details."
  [ctx f value path]
  (try
    (f value)
    (catch ExceptionInfo e
      (fail! (error-category ctx) :invalid-value path (ex-message e) e))))

;; Context ---------------------------------------------------------------------

(defn- context
  [descriptor opts direction]
  (let [key-style (get opts :keys :kebab)]
    (when-not (#{:kebab :wire} key-style)
      (incorrect! :invalid-option [:keys] "Expected :keys to be :kebab or :wire"))
    (when-not (map? (:types descriptor))
      (incorrect! :invalid-descriptor [] "Expected a descriptor from cloazure.descriptor.load"))
    {:types (:types descriptor)
     :keys key-style
     :direction direction
     :tables (get-in descriptor [:cloazure/index :model-fields])}))

(defn- field-key
  "The request/result map key for a property, parameter or header."
  [ctx {:keys [name wire]}]
  (if (= :wire (:keys ctx)) (keyword wire) name))

(defn- type-definition
  [ctx path type-name]
  (or (get-in ctx [:types type-name])
      (fail! (error-category ctx) :unknown-reference path "Unknown type reference")))

(defn- nullable?
  [type-ref]
  (case (:kind type-ref)
    (:nullable :unknown) true
    :union (boolean (some nullable? (:variants type-ref)))
    false))

(defn- unwrap-nullable
  [type-ref]
  (if (= :nullable (:kind type-ref)) (recur (:type type-ref)) type-ref))

;; Numbers ---------------------------------------------------------------------

(def ^:private integer-ranges
  {:int32 [(BigInteger/valueOf Integer/MIN_VALUE) (BigInteger/valueOf Integer/MAX_VALUE)]
   :int64 [(BigInteger/valueOf Long/MIN_VALUE) (BigInteger/valueOf Long/MAX_VALUE)]
   :safeint [(BigInteger/valueOf -9007199254740991) (BigInteger/valueOf 9007199254740991)]
   :uint64 [BigInteger/ZERO (BigInteger. "18446744073709551615")]
   :integer nil})

(defn- exact-integer
  "A Clojure or Java integer as a BigInteger, or nil for anything else.
   Floating-point and decimal values are never coerced."
  ^BigInteger [value]
  (cond
    (int? value) (BigInteger/valueOf (long value))
    (instance? BigInt value) (.toBigInteger ^BigInt value)
    (instance? BigInteger value) value
    :else nil))

(defn- wire-integer
  "Long when the value fits, else BigInteger (which Jackson writes exactly)."
  [^BigInteger n]
  (if (< (.bitLength n) 64) (.longValue n) n))

(defn- clojure-integer
  "Long when the value fits, else clojure.lang.BigInt (descriptor spec section 8)."
  [^BigInteger n]
  (if (< (.bitLength n) 64) (.longValue n) (BigInt/fromBigInteger n)))

(defn- encode-integer
  [ctx kind value path]
  (let [n (exact-integer value)]
    (when-not n
      (mismatch! ctx path (str (name kind) " expects an integer (Long, Integer, BigInt or BigInteger)")))
    (when-let [[lo hi] (integer-ranges kind)]
      (when (or (neg? (.compareTo n ^BigInteger lo)) (pos? (.compareTo n ^BigInteger hi)))
        (incorrect! :out-of-range path (str "Value is outside the " (name kind) " range"))))
    (wire-integer n)))

(defn- parse-integer
  ^BigInteger [ctx value path]
  (try
    (or (exact-integer value)
        (cond
          (instance? BigDecimal value) (.toBigIntegerExact (.stripTrailingZeros ^BigDecimal value))
          (string? value) (BigInteger. (str/trim ^String value))
          :else (mismatch! ctx path "Expected an integer")))
    (catch ArithmeticException _
      (mismatch! ctx path "Expected an integer, not a fraction"))
    (catch NumberFormatException _
      (mismatch! ctx path "Expected an integer"))))

(defn- finite-double
  [value path]
  (let [d (double value)]
    (if (Double/isFinite d)
      d
      (incorrect! :out-of-range path "JSON numbers must be finite"))))

(defn- encode-float
  [ctx value path]
  (let [n (exact-integer value)]
    (cond
      n (wire-integer n)
      (instance? BigDecimal value) value
      (or (instance? Double value) (instance? Float value) (instance? Ratio value))
      (finite-double value path)
      :else (mismatch! ctx path "Expected a number"))))

(defn- decode-float
  [ctx value path]
  (cond
    (number? value) (double value)
    (string? value) (try
                      (Double/parseDouble (str/trim ^String value))
                      (catch NumberFormatException _
                        (mismatch! ctx path "Expected a number")))
    :else (mismatch! ctx path "Expected a number")))

(defn- encode-decimal
  [ctx value path]
  (let [n (exact-integer value)]
    (cond
      (instance? BigDecimal value) value
      n (BigDecimal. n)
      (or (instance? Double value) (instance? Float value))
      (BigDecimal/valueOf (double (finite-double value path)))
      :else (mismatch! ctx path "Expected a decimal (BigDecimal or integer)"))))

(defn- decode-decimal
  [ctx value path]
  (try
    (let [n (exact-integer value)]
      (cond
        (instance? BigDecimal value) value
        n (BigDecimal. n)
        (or (instance? Double value) (instance? Float value)) (BigDecimal/valueOf (double value))
        (string? value) (BigDecimal. (str/trim ^String value))
        :else (mismatch! ctx path "Expected a decimal")))
    (catch NumberFormatException _
      (mismatch! ctx path "Expected a decimal"))))

;; JSON data without a schema ---------------------------------------------------

(defn- string-key
  [ctx k path]
  (cond
    (string? k) k
    (and (keyword? k) (nil? (namespace k))) (name k)
    :else (mismatch! ctx (conj path k) "Dictionary and unknown keys must be strings or unqualified keywords")))

(defn- encode-unknown
  "Validates JSON-ready data. Unqualified keyword keys are written by name."
  [ctx value path]
  (let [n (exact-integer value)]
    (cond
      (or (nil? value) (string? value) (boolean? value)) value
      n (wire-integer n)
      (instance? BigDecimal value) value
      (or (instance? Double value) (instance? Float value)) (finite-double value path)
      (map? value) (persistent!
                    (reduce-kv (fn [m k v]
                                 (let [k' (string-key ctx k path)]
                                   (when (contains? m k')
                                     (incorrect! :ambiguous-key (conj path k) "Duplicate key after conversion to a string"))
                                   (assoc! m k' (encode-unknown ctx v (conj path k)))))
                               (transient {}) value))
      (sequential? value) (into [] (map-indexed #(encode-unknown ctx %2 (conj path %1))) value)
      :else (mismatch! ctx path "Expected JSON data (string, number, boolean, nil, map or sequential)"))))

(defn- decode-unknown
  "Plain JSON data: string keys, Long/BigInt integers and Double floats."
  [value]
  (cond
    (map? value) (persistent! (reduce-kv (fn [m k v] (assoc! m k (decode-unknown v))) (transient {}) value))
    (vector? value) (mapv decode-unknown value)
    (instance? BigInteger value) (clojure-integer value)
    (instance? BigDecimal value) (.doubleValue ^BigDecimal value)
    :else value))

;; TypeRefs ---------------------------------------------------------------------

(declare encode decode)

(defn- encode-member
  [ctx type-ref value path]
  (if (and (:merge-patch? ctx) (nil? value))
    nil
    (encode ctx type-ref value path)))

(defn- scalar-codec
  [ctx type-ref path]
  (or (scalar/codec type-ref)
      (fail! (error-category ctx) :unsupported-type path
             (str "No scalar codec for " (pr-str (select-keys type-ref [:kind :encoding :wire-type]))))))

(defn- constant=
  [a b]
  (if (and (number? a) (number? b)) (== a b) (= a b)))

(defn- discriminated-model
  "Follows a model's discriminator (repeatedly, for nested hierarchies) to the
   subtype named by the discriminator value read with value-of. Unknown values
   fall back to the declaring model (descriptor spec section 9)."
  [ctx model-name value-of]
  (loop [model-name model-name, seen #{}]
    (let [model (get-in ctx [:types model-name])
          by-name (get-in ctx [:tables model-name :by-name])
          property (get by-name (get-in model [:discriminator :property]))
          subtype (when property (get (:subtypes model) (value-of property)))]
      (if (and subtype (not= subtype model-name) (not (contains? seen subtype)))
        (recur subtype (conj seen model-name))
        model-name))))

(defn- encode-model
  [ctx model-name value path]
  (when-not (map? value)
    (mismatch! ctx path (str "Model " (name model-name) " expects a map")))
  (let [model-name (discriminated-model ctx model-name #(get value (field-key ctx %)))
        model (get-in ctx [:types model-name])
        {:keys [by-name by-wire by-wire-kw]} (get-in ctx [:tables model-name])
        by-key (if (= :wire (:keys ctx)) by-wire-kw by-name)
        additional (:additional-properties model)
        out (reduce-kv
             (fn [out k v]
               (let [path (conj path k)]
                 (cond
                   (keyword? k)
                   (let [{:keys [type wire read-only] :as property} (get by-key k)]
                     (cond
                       (nil? property) (unknown! :unknown-key path
                                                 (str "Unknown property of model " (name model-name))
                                                 k (keys by-key))
                       read-only out
                       (and (nil? v) (not (nullable? type))
                            (or (not (:merge-patch? ctx))
                                (and (:required property) (= :constant (:kind type))))) out
                       :else (assoc out wire (encode-member ctx type v path))))

                   (string? k)
                   (if (contains? by-wire k)
                     (incorrect! :ambiguous-key path
                                 "String key names a declared property; use its property key instead")
                     (assoc out k (if additional
                                    (encode-member ctx additional v path)
                                    (encode-unknown ctx v path))))

                   :else (incorrect! :unknown-key path "Model keys must be keywords or strings"))))
             {} value)]
    (reduce (fn [out {:keys [wire type required read-only]}]
              (if (and required (not read-only) (= :constant (:kind type)) (not (contains? out wire)))
                (assoc out wire (:value type))
                out))
            out (:properties model))))

(defn- decode-model
  [ctx model-name value path]
  (when-not (map? value)
    (mismatch! ctx path (str "Model " (name model-name) " expects a JSON object")))
  (let [model-name (discriminated-model ctx model-name #(get value (:wire %)))
        model (get-in ctx [:types model-name])
        by-wire (get-in ctx [:tables model-name :by-wire])
        additional (:additional-properties model)]
    (persistent!
     (reduce-kv (fn [out k v]
                  (let [path (conj path k)]
                    (if-let [property (get by-wire k)]
                      ;; null for an optional non-nullable property means
                      ;; absent, mirroring encode (ADR 0019 amendment, #83).
                      (if (and (nil? v) (not (:required property)) (not (nullable? (:type property))))
                        out
                        (let [ctx (cond-> ctx (:text-wire? property) (assoc :text? true))]
                          (assoc! out (field-key ctx property) (decode ctx (:type property) v path))))
                      (assoc! out k (if additional (decode ctx additional v path) (decode-unknown v))))))
                (transient {}) value))))

(defn- encode-enum
  [ctx {:keys [value-type] :as enum} value path]
  (case value-type
    :string (if (string? value)
              value
              (mismatch! ctx path (str "Enum " (name (:name enum)) " expects a string wire value")))
    :number (if (number? value)
              (encode-unknown ctx value path)
              (mismatch! ctx path (str "Enum " (name (:name enum)) " expects a numeric wire value")))
    (mismatch! ctx path "Unsupported enum value-type")))

(defn- decode-enum
  [ctx {:keys [value-type]} value path]
  (cond
    (and (= :number value-type) (string? value))
    (let [n (decode-decimal ctx value path)]
      (try (clojure-integer (.toBigIntegerExact (.stripTrailingZeros ^BigDecimal n)))
           (catch ArithmeticException _ (.doubleValue ^BigDecimal n))))
    (or (string? value) (number? value) (boolean? value)) (decode-unknown value)
    :else (mismatch! ctx path "Expected an enum value")))

(defn- variant-may-match?
  "False only when encode/decode of the variant would certainly fail with a
   codec error, so try-variants can skip it without building an exception.
   Kinds that need deeper inspection always return true."
  [ctx {:keys [kind] :as type-ref} value]
  (cond
    (nil? value) (nullable? type-ref)
    (and (:text? ctx) (string? value)) true
    :else (case kind
            :nullable (recur ctx (:type type-ref) value)
            :string (string? value)
            :boolean (boolean? value)
            (:int32 :int64 :safeint :uint64 :integer :float32 :float64 :decimal) (number? value)
            :array (sequential? value)
            :dict (map? value)
            true)))

(defn- try-variants
  "The first variant that encodes/decodes the value, as a 1-vector. Variants
   are tried in order; a codec error moves on to the next variant."
  [ctx f variants value path]
  (or (some (fn [variant]
              (when (variant-may-match? ctx variant value)
                (try
                  [(f ctx variant value path)]
                  (catch ExceptionInfo e
                    (when-not (:cloazure.codec/reason (ex-data e)) (throw e))
                    nil))))
            variants)
      (fail! (error-category ctx) :no-union-variant path "No union variant matches the value")))

(defn- encode
  "Clojure value -> JSON-ready wire value per TypeRef."
  [ctx {:keys [kind] :as type-ref} value path]
  (if (and (nil? value) (not (#{:union :unknown} kind)))
    (if (= :nullable kind)
      nil
      (incorrect! :null-value path "nil is only allowed for nullable types"))
    (case kind
      :nullable (encode ctx (:type type-ref) value path)
      :string (if (string? value) value (mismatch! ctx path "Expected a string"))
      :boolean (if (boolean? value) value (mismatch! ctx path "Expected a boolean"))
      (:int32 :int64 :safeint :uint64 :integer) (encode-integer ctx kind value path)
      (:float32 :float64) (encode-float ctx value path)
      :decimal (encode-decimal ctx value path)
      :bytes (if (= :binary (:encoding type-ref))
               (incorrect! :unsupported-type path "Binary bytes are only supported as a whole body")
               (scalar-call ctx (:encode (scalar-codec ctx type-ref path)) value path))
      (:datetime :duration :date :time)
      (scalar-call ctx (:encode (scalar-codec ctx type-ref path)) value path)
      :array (if (sequential? value)
               (let [ctx (dissoc ctx :merge-patch?)]
                 (into [] (map-indexed #(encode ctx (:items type-ref) %2 (conj path %1))) value))
               (mismatch! ctx path "Expected a sequential collection"))
      :dict (if (map? value)
              (persistent!
               (reduce-kv (fn [m k v]
                            (let [k' (string-key ctx k path)]
                              (when (contains? m k')
                                (incorrect! :ambiguous-key (conj path k) "Duplicate key after conversion to a string"))
                              (assoc! m k' (encode-member ctx (:values type-ref) v (conj path k)))))
                          (transient {}) value))
              (mismatch! ctx path "Expected a map"))
      :ref (let [definition (type-definition ctx path (:name type-ref))]
             (case (:kind definition)
               :model (encode-model ctx (:name type-ref) value path)
               :enum (encode-enum ctx definition value path)
               (mismatch! ctx path "Unsupported type definition")))
      :union (first (try-variants ctx encode (:variants type-ref) value path))
      :constant (if (constant= (:value type-ref) value)
                  (:value type-ref)
                  (incorrect! :constant-mismatch path "Value differs from the declared constant"))
      :unknown (encode-unknown ctx value path)
      (incorrect! :unsupported-type path (str "Unsupported TypeRef kind " (pr-str kind))))))

(defn- decode
  "JSON wire value -> Clojure value per TypeRef. JSON null decodes to nil for
   every type; decode-model drops it for optional non-nullable properties."
  [ctx {:keys [kind] :as type-ref} value path]
  (if (nil? value)
    nil
    (case kind
      :nullable (decode ctx (:type type-ref) value path)
      :string (if (string? value) value (mismatch! ctx path "Expected a string"))
      :boolean (cond
                 (boolean? value) value
                 (and (:text? ctx) (string? value) (= "true" (util/lower-case value))) true
                 (and (:text? ctx) (string? value) (= "false" (util/lower-case value))) false
                 :else (mismatch! ctx path "Expected a boolean"))
      (:int32 :int64 :safeint :uint64 :integer :float32 :float64 :decimal)
      (if (or (number? value) (and (:text? ctx) (string? value)))
        (case kind
          (:float32 :float64) (decode-float ctx value path)
          :decimal (decode-decimal ctx value path)
          (clojure-integer (parse-integer ctx value path)))
        (mismatch! ctx path "Expected a JSON number"))
      :bytes (if (= :binary (:encoding type-ref))
               (mismatch! ctx path "Binary bytes are only supported as a whole body")
               (scalar-call ctx (:decode (scalar-codec ctx type-ref path)) value path))
      (:datetime :duration :date :time)
      (scalar-call ctx (:decode (scalar-codec ctx type-ref path)) value path)
      :array (if (sequential? value)
               (into [] (map-indexed #(decode ctx (:items type-ref) %2 (conj path %1))) value)
               (mismatch! ctx path "Expected a JSON array"))
      :dict (if (map? value)
              (persistent!
               (reduce-kv (fn [m k v] (assoc! m k (decode ctx (:values type-ref) v (conj path k))))
                          (transient {}) value))
              (mismatch! ctx path "Expected a JSON object"))
      :ref (let [definition (type-definition ctx path (:name type-ref))]
             (case (:kind definition)
               :model (decode-model ctx (:name type-ref) value path)
               :enum (decode-enum ctx definition value path)
               (mismatch! ctx path "Unsupported type definition")))
      :union (first (try-variants ctx decode (:variants type-ref) value path))
      :constant (decode-unknown value)
      :unknown (decode-unknown value)
      (fault! :unsupported-type path (str "Unsupported TypeRef kind " (pr-str kind))))))

(defn encode-value
  "Encodes a Clojure value to JSON-ready wire data per a descriptor TypeRef
   (normalized, as cloazure.descriptor.load returns it). Model keys are
   property names, or wire-name keywords with {:keys :wire}; string keys in a
   model map are additional properties. Read-only properties are not sent;
   nil for a non-nullable property omits it."
  ([descriptor type-ref value]
   (encode-value descriptor type-ref value nil))
  ([descriptor type-ref value opts]
   (encode (context descriptor opts :encode) type-ref value [])))

(defn decode-value
  "Decodes JSON wire data (string keys, as cloazure.core.serde.json/decode
   reads it with {:bigdecimals? true}) to a Clojure value per a descriptor
   TypeRef. Undeclared model keys are kept with their wire string keys. JSON
   null for an optional property whose type is not nullable is dropped, as
   if absent."
  ([descriptor type-ref value]
   (decode-value descriptor type-ref value nil))
  ([descriptor type-ref value opts]
   (decode (context descriptor opts :decode) type-ref value [])))

;; Parameters -------------------------------------------------------------------

(def ^:private delimiters
  {:csv "," :ssv " " :tsv "\t" :pipes "|" :multi ","})

(defn- wire-string
  [wire path]
  (cond
    (string? wire) wire
    (boolean? wire) (str wire)
    (number? wire) (scalar/wire-string wire)
    :else (incorrect! :not-scalar path "Parameter values must encode to a string, number or boolean")))

(defn- param-string
  "An encoded scalar as a header, query or path string."
  [ctx type-ref value path]
  (wire-string (encode ctx type-ref value path) path))

(defn- param-strings
  "A parameter value as a vector of strings (array items) or a single string."
  [ctx type-ref value path]
  (let [type-ref (unwrap-nullable type-ref)]
    (if (= :array (:kind type-ref))
      (if (sequential? value)
        (into [] (map-indexed (fn [i item]
                                (when (nil? item)
                                  (incorrect! :null-value (conj path i) "Array parameters cannot contain nil"))
                                (param-string ctx (:items type-ref) item (conj path i))))
              value)
        (mismatch! ctx path "Expected a sequential collection"))
      (param-string ctx type-ref value path))))

(defn- unreserved?
  [c]
  (let [c (char c)]
    (or (<= (int \a) (int c) (int \z)) (<= (int \A) (int c) (int \Z)) (<= (int \0) (int c) (int \9))
        (#{\- \. \_ \~} c))))

(def ^:private reserved
  (set ":/?#[]@!$&'()*+,;="))

(defn- hex-digit?
  [b]
  (or (<= (int \0) b (int \9)) (<= (int \a) b (int \f)) (<= (int \A) b (int \F))))

(def ^:private ^HexFormat percent-hex (.withUpperCase (HexFormat/of)))

(defn- percent-encode
  "RFC 6570 expansion of one value: UTF-8, every byte outside the unreserved
   set percent-encoded. With allow-reserved ({+var}), reserved characters and
   existing percent-encoded triplets are kept."
  [^String s allow-reserved?]
  (let [bs (.getBytes s StandardCharsets/UTF_8)
        n (alength bs)
        sb (StringBuilder.)]
    (loop [i 0]
      (when (< i n)
        (let [b (bit-and 0xff (aget bs i))]
          (cond
            (and (< b 0x80) (unreserved? b)) (.append sb (char b))
            (and allow-reserved? (< b 0x80) (reserved (char b))) (.append sb (char b))
            (and allow-reserved? (= b (int \%)) (< (+ i 2) n)
                 (hex-digit? (bit-and 0xff (aget bs (inc i))))
                 (hex-digit? (bit-and 0xff (aget bs (+ i 2)))))
            (.append sb \%)
            :else (doto sb
                    (.append \%)
                    (.append (.toHighHexDigit percent-hex b))
                    (.append (.toLowHexDigit percent-hex b)))))
        (recur (inc i))))
    (str sb)))

(defn- path-string
  [ctx {:keys [type style]} value path]
  (let [strings (param-strings ctx type value path)
        allow-reserved? (true? (:allow-reserved style))]
    (if (vector? strings)
      (let [delimiter (get delimiters (get style :collection :csv) ",")]
        (str/join (if (= "," delimiter) "," (percent-encode delimiter false))
                  (map #(percent-encode % allow-reserved?) strings)))
      (percent-encode strings allow-reserved?))))

(defn- query-value
  [ctx {:keys [type style]} value path]
  (let [strings (param-strings ctx type value path)]
    (if (vector? strings)
      (let [collection (get style :collection :csv)]
        (if (= :multi collection)
          strings
          (str/join (get delimiters collection ",") strings)))
      strings)))

(defn- header-value
  [ctx {:keys [type]} value path]
  (let [strings (param-strings ctx type value path)]
    (if (vector? strings) (str/join "," strings) strings)))

(defn- add-header
  [headers name value path]
  (when (contains? headers name)
    (incorrect! :ambiguous-key path "More than one value for a case-insensitive HTTP header"))
  (assoc headers name value))

(defn- encode-headers
  [ctx headers {:keys [wire type header-prefix] :as param} value path]
  (if header-prefix
    (reduce-kv
     (fn [headers suffix v]
       (let [header (util/lower-case (str header-prefix suffix))
             path (conj path suffix)]
         (when-not (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" suffix)
           (incorrect! :invalid-header-name path "Header collection keys must be non-empty HTTP tokens"))
         (add-header headers header (wire-string v path) path)))
     headers (encode ctx type value path))
    (add-header headers (util/lower-case wire) (header-value ctx param value path) path)))

(defn- expand
  [template values]
  (str/replace template #"\{([^{}]+)\}" (fn [[_ wire]] (get values wire ""))))

;; Bodies -----------------------------------------------------------------------

(defn- media-type
  [content-type]
  (when content-type
    (util/lower-case (str/trim (first (str/split content-type #";" 2))))))

(defn merge-patch-media?
  "Whether a Content-Type header value selects JSON Merge Patch."
  [content-type]
  (= "application/merge-patch+json" (media-type content-type)))

(defn- json-media?
  [media]
  (or (nil? media)
      (= "application/json" media)
      (= "text/json" media)
      (and (str/starts-with? media "application/") (str/ends-with? media "+json"))))

(defn- binary-type?
  [type-ref]
  (let [type-ref (unwrap-nullable type-ref)]
    (and (= :bytes (:kind type-ref)) (= :binary (:encoding type-ref)))))

(defn- text-type?
  [type-ref]
  (= :string (:kind (unwrap-nullable type-ref))))

(defn- raw-body?
  [value]
  (or (bytes? value) (string? value) (instance? InputStream value) (fn? value)))

(defn- encode-xml-body
  [ctx type-ref wire path]
  (try
    (descriptor-xml/encode-wire (:types ctx) type-ref wire)
    (catch XMLStreamException _
      (incorrect! :invalid-xml path "Could not write the XML request body"))))

(defn- encode-body
  "Serializes an encoded request body for its media type."
  [ctx type-ref value content-type path]
  (let [media (media-type content-type)]
    (cond
      (binary-type? type-ref)
      (if (raw-body? value)
        value
        (mismatch! ctx path "Binary bodies must be a byte array, String, InputStream or (fn [] InputStream)"))

      (json-media? media) (json/encode-string (encode ctx type-ref value path))

      (and (xml/media? media) (descriptor-xml/model-tag (:types ctx) type-ref))
      (encode-xml-body ctx type-ref (encode ctx type-ref value path) path)

      (= "application/x-www-form-urlencoded" media)
      (let [wire (encode ctx type-ref value path)]
        (if (map? wire)
          (form/encode wire)
          (mismatch! ctx path "Form bodies must encode to a map")))

      (and (str/starts-with? media "text/") (text-type? type-ref))
      (encode ctx type-ref value path)

      :else (fail! anomaly/unsupported :unsupported-media-type path
                   (str "Unsupported request content type " content-type)))))

(defn ^:no-doc declared-response
  "Finds the response descriptor for an operation and HTTP status."
  [descriptor op status]
  (some #(when (some #{status} (:status %)) %)
        (get-in descriptor [:operations op :responses])))

(defn ^:no-doc response-content-type
  "Selects the response media type, using a sole declared XML type if omitted."
  [declared headers]
  (or (get headers "content-type")
      (let [types (:content-types declared)]
        (when (and (= 1 (count types)) (xml/media? (first types))) (first types)))))

(defn ^:no-doc xml-wire-body
  "Reads XML into the logical wire map also used by paging."
  [descriptor type-ref wire-body]
  (try
    (descriptor-xml/decode-wire (:types descriptor) type-ref (body/->bytes wire-body))
    (catch XMLStreamException _
      (fault! :invalid-xml [] "Could not read the XML response body"))))

(defn decode-body
  "Decodes a wire response body (any ADR 0002 body) per a descriptor TypeRef.
   A nil type returns nil and closes a stream body. Binary bytes return an
   InputStream (the caller closes it); text/* bodies of string type return the
   text; XML media types use XML metadata, and JSON is read with exact decimals. content-type is the
   response's content-type header, or nil."
  ([descriptor type-ref wire-body content-type]
   (decode-body descriptor type-ref wire-body content-type nil))
  ([descriptor type-ref wire-body content-type opts]
   (let [ctx (context descriptor opts :decode)
         media (media-type content-type)]
     (cond
       (nil? type-ref) (do (body/close! wire-body)
                           nil)
       (binary-type? type-ref) (body/input-stream wire-body)
       (and (xml/media? media) (descriptor-xml/model-tag (:types ctx) type-ref))
       (decode (assoc ctx :text? true) type-ref (xml-wire-body descriptor type-ref wire-body) [])
       (and media (not (json-media? media)) (text-type? type-ref))
       (when-let [bs (body/->bytes wire-body)]
         (String. ^bytes bs StandardCharsets/UTF_8))
       :else (decode ctx type-ref (json/decode wire-body {:bigdecimals? true}) [])))))

;; Requests ---------------------------------------------------------------------

(defn- operation!
  [descriptor op]
  (let [op-name (if (string? op) (keyword op) op)]
    (or (when (keyword? op-name) (get-in descriptor [:operations op-name]))
        (unknown! :unknown-operation [op] "Unknown operation" op (keys (:operations descriptor))))))

(defn- request-keys
  "Request map key -> parameter. In :wire mode, keys are wire-name keywords,
   except a whole-body parameter, which has no wire name. Keys that more than
   one parameter maps to are recorded as ambiguous."
  [ctx params body-param]
  (let [entries (cond-> (mapv (fn [param] [(field-key ctx param) param]) params)
                  body-param (conj [(:name body-param) (assoc body-param :in :body)]))]
    (reduce (fn [m [k param]]
              (if (contains? m k)
                (assoc m k ::ambiguous)
                (assoc m k param)))
            {} entries)))

(defn- param-source
  "Returns [value] for a parameter, or nil when it is absent. A nil value for a
   non-nullable parameter counts as absent, so the next source applies:
   request map, client parameters, then the declared default."
  [ctx request client-params k {:keys [type client-param name] :as param}]
  (let [usable (fn [entry] (when (and entry (or (some? (val entry)) (nullable? type) (:merge-patch? ctx)))
                             [(val entry)]))]
    (or (usable (find request k))
        (when client-param (usable (find client-params name)))
        (when-not (:merge-patch? ctx)
          (when-let [entry (find param :default)]
            [(decode (assoc ctx :direction :decode) type (val entry) [:default name])])))))

(defn- parameter-value
  [ctx request client-params k {:keys [name type] :as param}]
  (if (contains? param :constant)
    [(decode (assoc ctx :direction :decode) type (:constant param) [:constant name])]
    (param-source ctx request client-params k param)))

(defn- operation-params
  [descriptor {:keys [name client body]}]
  (into (vec (vals (dissoc (get-in descriptor [:cloazure/index :operation-params name :by-name])
                           (get-in body [:param :name]))))
        (get-in descriptor [:clients client :endpoint :params])))

(defn merge-patch-request?
  "Whether an operation's request selects JSON Merge Patch. Resolves just the
   content-type header, so request schemas can select a body schema before
   validating or encoding the rest of the request."
  [descriptor op client-params request opts]
  (let [{:keys [body] :as operation} (operation! descriptor op)]
    (when body
      (let [ctx (context descriptor opts :encode)
            param (last (filter #(and (= :header (:in %)) (= "content-type" (util/lower-case (:wire %))))
                                (operation-params descriptor operation)))
            header (when (and param (map? request))
                     (let [k (field-key ctx param)
                           [value] (parameter-value ctx request client-params k param)]
                       (when (some? value)
                         (try
                           (header-value ctx param value [k])
                           (catch ExceptionInfo e
                             ;; An invalid header still needs regular schema validation.
                             (when-not (= anomaly/incorrect (:cognitect.anomalies/category (ex-data e)))
                               (throw e))
                             "")))))]
        (merge-patch-media? (or header (first (:content-types body))))))))

(defn- encode-params
  [ctx params request client-params]
  (reduce
   (fn [parts {:keys [in wire type required] :as param}]
     (let [k (field-key ctx param)
           path [k]
           source (parameter-value ctx request client-params k param)
           [value :as source] (if (and (:merge-patch? ctx) required (= :constant (:kind type))
                                       (nil? (first source)))
                                [(:value type)]
                                source)]
       (cond
         (nil? source)
         (if required
           (incorrect! :missing-param path "Missing required parameter")
           parts)

         (and (nil? value) (not= :body-property in))
         (if (= :path in)
           (incorrect! :null-value path "Path parameters cannot be nil")
           parts)

         :else
         (case in
           :path (assoc-in parts [:path wire] (path-string ctx param value path))
           :endpoint (assoc-in parts [:endpoint wire] (param-string ctx type value path))
           :query (assoc-in parts [:query wire] (query-value ctx param value path))
           :header (update parts :headers #(encode-headers ctx % param value path))
           :body-property (assoc-in parts [:body-properties wire] (encode-member ctx type value path))
           (incorrect! :unsupported-location path (str "Unsupported parameter location " (pr-str in)))))))
   {:path {} :endpoint {} :query {} :headers {} :body-properties {}}
   params))

(defn- spread-body
  "Wire body map for a spread body: body-property values plus string keys from
   the request map, which are additional properties of the spread model."
  [ctx body-type properties request]
  (let [definition (when (= :ref (:kind body-type)) (get-in ctx [:types (:name body-type)]))
        declared (into #{} (map :wire) (:properties definition))
        additional (:additional-properties definition)]
    (reduce-kv (fn [out k v]
                 (if (string? k)
                   (if (or (contains? declared k) (contains? properties k))
                     (incorrect! :ambiguous-key [k] "String key names a declared property; use its parameter key instead")
                     (assoc out k (if additional (encode-member ctx additional v [k]) (encode-unknown ctx v [k]))))
                   out))
               properties request)))

(defn- spread-params
  [ctx body params]
  (if (:merge-patch? ctx)
    (let [properties (get-in ctx [:types (get-in body [:type :name]) :properties])
          read-only (into #{} (comp (filter :read-only) (map :name)) properties)]
      (remove #(contains? read-only (:name %)) params))
    params))

(defn encode-request
  "Encodes a request map for an operation into wire parts:

     {:method   :put
      :endpoint \"https://myvault.vault.azure.net\"   ; expanded endpoint template
      :path     \"/secrets/foo\"                       ; expanded, percent-encoded
      :query    {\"api-version\" \"7.5\"}              ; unencoded strings or vectors
      :headers  {\"content-type\" \"application/json\"} ; lower-case names
      :body     \"{...}\"}                             ; only when there is a body

   op is the operation name (keyword or string). client-params holds values
   bound on the client, keyed by parameter name; request keys may override
   them. Defaults apply to omitted parameters and constants are always sent.
   JSON bodies are compact strings with sorted keys; binary bodies pass
   through. The content-type header comes from a declared header parameter or
   else the first declared body content type. JSON Merge Patch preserves nil
   object members as null; omitted members stay omitted.

   Options: {:keys :kebab|:wire}."
  ([descriptor op client-params request]
   (encode-request descriptor op client-params request nil))
  ([descriptor op client-params request opts]
   (let [ctx (context descriptor opts :encode)
         {:keys [client http body] op-name :name :as operation} (operation! descriptor op)
         body-param (when (= :param (:mode body)) (:param body))
         params (operation-params descriptor operation)
         body-property? #(= :body-property (:in %))
         key->param (request-keys ctx params body-param)
         spread? (= :spread (:mode body))]
     (when-not (map? request)
       (incorrect! :invalid-request [] "Expected a request map"))
     (when-not (map? (or client-params {}))
       (incorrect! :invalid-request [:client-params] "Expected a client parameter map"))
     (doseq [k (keys request)]
       (let [param (get key->param k)]
         (cond
           (and (string? k) spread?) nil
           (nil? param) (unknown! :unknown-key [k] (str "Unknown parameter of operation " (name op-name))
                                  k (remove #(let [p (get key->param %)] (or (= ::ambiguous p) (contains? p :constant)))
                                            (keys key->param)))
           (= ::ambiguous param) (incorrect! :ambiguous-key [k] "More than one parameter has this wire name")
           (contains? param :constant) (incorrect! :constant-param [k] "Constant parameters cannot be set"))))
     (let [parts (encode-params ctx (remove body-property? params) request client-params)
           body-value (when body-param (param-source ctx request {} (:name body-param) body-param))
           _ (when (and body-param (:required body-param) (nil? body-value))
               (incorrect! :missing-param [(:name body-param)] "Missing required body parameter"))
           content-type (or (get-in parts [:headers "content-type"]) (first (:content-types body)))
           body-ctx (cond-> ctx (merge-patch-media? content-type) (assoc :merge-patch? true))
           properties (:body-properties (encode-params body-ctx (spread-params body-ctx body (filter body-property? params))
                                                       request client-params))
           wire-body (cond
                       spread? (let [wire (spread-body body-ctx (:type body) properties request)]
                                 (if (xml/media? content-type)
                                   (encode-xml-body ctx (:type body) wire [])
                                   (encode-body body-ctx {:kind :unknown} wire content-type [])))
                       body-value (encode-body body-ctx (:type body-param) (first body-value) content-type
                                               [(:name body-param)])
                       :else ::none)]
       (cond-> {:method (:method http)
                :endpoint (expand (get-in descriptor [:clients client :endpoint :template]) (:endpoint parts))
                :path (expand (:path http) (:path parts))
                :query (:query parts)
                :headers (:headers parts)}
         (not= ::none wire-body)
         (-> (assoc :body wire-body)
             (update :headers #(cond-> % (and content-type (not (contains? % "content-type")))
                                       (assoc "content-type" content-type)))))))))

;; Responses --------------------------------------------------------------------

(defn ^:no-doc decode-headers
  "Decodes declared header values from a normalized wire header map."
  [descriptor declared headers opts]
  (let [ctx (assoc (context descriptor opts :decode) :text? true)]
    (reduce (fn [out {:keys [wire type header-prefix] :as header}]
              (let [k (field-key ctx header)]
                (if header-prefix
                  (let [prefix (util/lower-case header-prefix)
                        entries (into {} (keep (fn [[name value]]
                                                 (when (and (str/starts-with? name prefix) (> (count name) (count prefix)))
                                                   [(subs name (count prefix)) value])))
                                      headers)]
                    (if (seq entries) (assoc out k (decode ctx type entries [k])) out))
                  (if-let [s (get headers (util/lower-case wire))]
                    (assoc out k (let [type-ref (unwrap-nullable type)]
                                   (if (= :array (:kind type-ref))
                                     (mapv #(decode ctx (:items type-ref) (str/trim %) [k])
                                           (str/split s #","))
                                     (decode ctx type-ref s [k]))))
                    out))))
            {} declared)))

(defn decode-response
  "Decodes a wire response {:status :headers :body} for an operation into its
   result (descriptor spec section 10), using the declared response whose
   status list contains :status. A result that supports metadata (such as
   a map or vector) carries :cloazure/headers
   (declared response headers, decoded and keyed by header name) and
   :cloazure/response ({:status :headers}) in its metadata. Other results
   carry none. A status the operation does not declare throws
   :cognitect.anomalies/incorrect; non-success handling is the client's job.

   Options: {:keys :kebab|:wire}."
  ([descriptor op response]
   (decode-response descriptor op response nil))
  ([descriptor op {:keys [status headers] :as response} opts]
   (let [ctx (context descriptor opts :decode)
         operation (operation! descriptor op)
         declared (or (declared-response descriptor (:name operation) status)
                      (incorrect! :undeclared-status [:status] "Status is not a declared response"))
         result (if-let [preparsed (find opts ::xml-wire)]
                  (decode (assoc ctx :text? true) (:type declared) (val preparsed) [])
                  (decode-body descriptor (:type declared) (:body response)
                               (response-content-type declared headers) opts))]
     (if (instance? IObj result)
       (vary-meta result assoc
                  :cloazure/headers (decode-headers descriptor (:headers declared) headers opts)
                  :cloazure/response (select-keys response [:status :headers]))
       result))))
