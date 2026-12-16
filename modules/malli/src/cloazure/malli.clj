(ns cloazure.malli
  "cloazure-malli: Malli schemas derived from service descriptors, and the
  :validate hook of cloazure.client (architecture section 8, ADR 0025).

  Schemas describe the Clojure values of descriptor spec section 8 as the
  codec (cloazure.descriptor.codec) reads and writes them:

    (def d (cloazure.descriptor.load/from-resource \"...\"))
    (request-schema d :get-secret)       ; [:map {:closed true} [:secret-name :string] ...]
    (result-schema d :get-secret)        ; [:schema {:registry {...}} :keyvault.secrets/SecretBundle]
    (operation-schemas d :get-secret)    ; {:request <Schema> :result <Schema>}
    (validate! d :get-secret :request {:secret-name \"s\"} {:keys :kebab})

  The schema functions return malli.core Schema instances built with `registry`,
  so they validate, explain and generate (malli.generator, which needs
  org.clojure/test.check) without further options. Their m/form is plain
  data: descriptor types live in a local :registry keyed by
  :<service-id>/<TypeName>, and descriptor scalars are the :cloazure/* value
  schemas in `schemas`. Re-parse a form with {:registry registry}.

  Options: {:keys :kebab|:wire} picks the map key style, as for the codec.
  Request schemas follow what the codec encodes (read-only and required
  constant properties are optional); result schemas follow what it decodes
  from a conforming service (required properties are required). nil is
  only valid where the descriptor type is nullable or unknown."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.util :as util]
            [cloazure.descriptor.codec :as codec]
            [cloazure.malli.impl.forms :as forms]
            [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]
            [malli.registry :as mr]
            [malli.util :as mu])
  (:import (clojure.lang ExceptionInfo)
           (java.io FileNotFoundException InputStream)
           (java.lang.ref ReferenceQueue WeakReference)
           (java.math BigDecimal)
           (java.time Duration Instant LocalDate LocalTime)
           (java.util.concurrent ConcurrentHashMap)))

(set! *warn-on-reflection* true)

(defn- strument!
  [action service-ns]
  (let [schemas (into {}
                      (keep (fn [[sym v]]
                              (let [{op :cloazure.client/op schema :malli/schema} (meta v)]
                                (when (and op schema)
                                  [sym {:schema schema}]))))
                      (ns-publics service-ns))]
    (if (seq schemas)
      (into #{} ((requiring-resolve action) {:data {(ns-name service-ns) schemas}}))
      #{})))

(defn instrument!
  "Instruments generated defservice vars with :malli/schema in one existing
   namespace (a symbol or Namespace). Returns the affected Vars as a set.
   Pass a wrapper namespace separately to instrument it. For REPL and test
   use; this changes Var roots for all callers."
  [service-ns]
  (strument! 'malli.instrument/instrument! service-ns))

(defn unstrument!
  "Restores the original functions in one generated namespace (a symbol or
   Namespace). Returns the targeted Vars as a set. Pass wrapper namespaces
   separately, as with instrument!."
  [service-ns]
  (strument! 'malli.instrument/unstrument! service-ns))

;; Value schemas -----------------------------------------------------------------

(defn- finite-number?
  [x]
  (cond
    (integer? x) true
    (or (instance? Double x) (instance? Float x)) (Double/isFinite (double x))
    (or (decimal? x) (ratio? x)) true
    :else false))

(defn- decimal-value?
  [x]
  (and (finite-number? x) (not (ratio? x))))

(defn- binary-body?
  [x]
  (or (bytes? x) (string? x) (instance? InputStream x) (fn? x)))

(defn- json-value?
  "JSON data as the codec decodes it (descriptor spec section 8, unknown):
   nil, strings, booleans, finite numbers, sequential collections and maps
   with string keys."
  [x]
  (cond
    (or (nil? x) (string? x) (boolean? x)) true
    (number? x) (and (finite-number? x) (not (ratio? x)))
    (map? x) (every? (fn [[k v]] (and (string? k) (json-value? v))) x)
    (sequential? x) (every? json-value? x)
    :else false))

(defn- request-key?
  [k]
  (or (string? k) (simple-keyword? k)))

(defn- merge-patch-header?
  [value]
  (let [value (if (and (sequential? value) (nil? (next value))) (first value) value)]
    (and (string? value) (codec/merge-patch-media? value))))

(defn- request-json-value?
  "JSON data as the codec encodes it: map keys may also be unqualified
   keywords, written by name, as long as no two keys share a name."
  [x]
  (cond
    (map? x) (and (every? (fn [[k v]] (and (request-key? k) (request-json-value? v))) x)
                  (apply distinct? nil (map name (keys x))))
    (sequential? x) (every? request-json-value? x)
    :else (json-value? x)))

(defn- int-range
  [lo hi]
  [:and {:gen/schema [:int {:min lo :max hi}]} 'integer? [:>= lo] [:<= hi]])

(def ^:private finite-double
  [:double {:gen/NaN? false :gen/infinite? false}])

(def ^:private json-generator
  [:schema {:registry {::json [:or :nil :string :boolean :int finite-double
                               [:vector {:max 3} [:ref ::json]]
                               [:map-of {:max 3} :string [:ref ::json]]]}}
   ::json])

(def ^:private byte-generator
  [:vector {:max 16} [:int {:min -128 :max 127}]])

(defn- ->bytes
  [xs]
  (byte-array (map byte xs)))

(def schemas
  "The :cloazure/* value schemas, keyed by name. Descriptor kinds map to
   them as follows; their generators produce values that round-trip through
   every encoding of the kind:

     int32 int64 safeint  :cloazure/int32 ...  integer? in the kind's range
     uint64               :cloazure/uint64     integer? in 0..2^64-1 (Long or BigInt)
     integer              :cloazure/integer    integer? (Long or BigInt)
     float32 float64      :cloazure/float32 .. a finite number (decoded: Double)
     decimal              :cloazure/decimal    BigDecimal, an integer or a finite double
     bytes base64(url)    :cloazure/bytes      byte array
     bytes binary         :cloazure/binary     byte array, String, InputStream or
                                               (fn [] InputStream) (decoded: InputStream)
     datetime             :cloazure/instant    java.time.Instant
     date / time          :cloazure/local-date / :cloazure/local-time
     duration             :cloazure/duration   java.time.Duration
     unknown              :cloazure/json       JSON data with string keys
                          :cloazure/request-json  (requests) keys may also be
                                               unqualified keywords
     dict keys            :string; :cloazure/request-key in requests (a string
                                               or unqualified keyword)

   :cloazure/additional-key is a model's additional-property key (a string)
   and :cloazure/additional-properties the entries of a model without an
   additional-properties type."
  {:cloazure/int32 (int-range Integer/MIN_VALUE Integer/MAX_VALUE)
   :cloazure/int64 (int-range Long/MIN_VALUE Long/MAX_VALUE)
   :cloazure/safeint (int-range -9007199254740991 9007199254740991)
   :cloazure/uint64 [:and {:gen/schema [:or [:int {:min 0}]
                                        [:enum 9223372036854775808N 12345678901234567890N
                                         18446744073709551615N]]}
                     'integer? [:>= 0] [:<= 18446744073709551615N]]
   :cloazure/integer [:and {:gen/schema [:or :int
                                         [:enum -9223372036854775809N 9223372036854775808N
                                          -100000000000000000000000000000N
                                          100000000000000000000000000000N]]}
                      'integer?]
   :cloazure/float32 [:fn {:error/message "should be a finite number" :gen/schema finite-double}
                      finite-number?]
   :cloazure/float64 [:fn {:error/message "should be a finite number" :gen/schema finite-double}
                      finite-number?]
   :cloazure/decimal [:fn {:error/message "should be a BigDecimal, an integer or a finite double"
                           :gen/schema [:tuple [:int {:min -100000000 :max 100000000}]
                                        [:int {:min 0 :max 6}]]
                           :gen/fmap (fn [[unscaled scale]] (BigDecimal/valueOf (long unscaled) (int scale)))}
                      decimal-value?]
   :cloazure/bytes [:fn {:error/message "should be a byte array" :gen/schema byte-generator :gen/fmap ->bytes}
                    bytes?]
   :cloazure/binary [:fn {:error/message "should be a byte array, String, InputStream or stream function"
                          :gen/schema byte-generator :gen/fmap ->bytes}
                     binary-body?]
   :cloazure/instant [:fn {:error/message "should be a java.time.Instant"
                           :gen/schema [:int {:min -2208988800 :max 4102444800}]
                           :gen/fmap (fn [s] (Instant/ofEpochSecond (long s)))}
                      (fn [x] (instance? Instant x))]
   :cloazure/local-date [:fn {:error/message "should be a java.time.LocalDate"
                              :gen/schema [:int {:min -25567 :max 47482}]
                              :gen/fmap (fn [d] (LocalDate/ofEpochDay (long d)))}
                         (fn [x] (instance? LocalDate x))]
   :cloazure/local-time [:fn {:error/message "should be a java.time.LocalTime"
                              :gen/schema [:int {:min 0 :max 86399999999999}]
                              :gen/fmap (fn [n] (LocalTime/ofNanoOfDay (long n)))}
                         (fn [x] (instance? LocalTime x))]
   :cloazure/duration [:fn {:error/message "should be a java.time.Duration"
                            :gen/schema [:int {:min -1000000000 :max 1000000000}]
                            :gen/fmap (fn [s] (Duration/ofSeconds (long s)))}
                       (fn [x] (instance? Duration x))]
   :cloazure/json [:fn {:error/message "should be JSON data (string-keyed maps)" :gen/schema json-generator}
                   json-value?]
   :cloazure/request-json [:fn {:error/message "should be JSON data (string or unqualified keyword keys)"
                                :gen/schema json-generator}
                           request-json-value?]
   :cloazure/request-key [:fn {:error/message "should be a string or unqualified keyword" :gen/schema :string}
                          request-key?]
   :cloazure/merge-patch-content-type
   [:fn {:error/message "should select application/merge-patch+json"
         :gen/schema [:= "application/merge-patch+json"]}
    merge-patch-header?]
   :cloazure/additional-key [:string {:error/message "should be a declared property (additional properties take string keys)"
                                      :gen/fmap (fn [s] (str "extra-" s))}]
   :cloazure/additional-properties [:map-of :cloazure/additional-key :cloazure/json]})

(def registry
  "Malli's default schemas plus `schemas`. Pass {:registry registry} to
   malli.core functions to parse forms from this namespace."
  (mr/composite-registry (m/default-schemas) schemas))

(def ^:private options {:registry registry})

;; Schemas -------------------------------------------------------------------------

(defn- key-style
  [opts]
  (get opts :keys :kebab))

(defn- op-name
  [op]
  (if (string? op) (keyword op) op))

(def ^:private ^ConcurrentHashMap cache (ConcurrentHashMap.))
(def ^:private ^ReferenceQueue expired-descriptors (ReferenceQueue.))

(defn- descriptor-key
  [descriptor]
  (let [hash (System/identityHashCode descriptor)]
    (proxy [WeakReference] [descriptor expired-descriptors]
      (hashCode [] hash)
      (equals [other]
        (boolean
         (or (identical? this other)
             (and (instance? WeakReference other)
                  (when-let [descriptor (.get ^WeakReference this)]
                    (identical? descriptor (.get ^WeakReference other))))))))))

(defn- cached
  [descriptor k f]
  (when-not (map? (:types descriptor))
    (anomaly/incorrect! "Expected a descriptor from cloazure.descriptor.load"))
  (loop []
    (when-let [expired (.poll expired-descriptors)]
      (.remove cache expired)
      (recur)))
  (let [^ConcurrentHashMap entries (.computeIfAbsent cache (descriptor-key descriptor)
                                                     (fn [_] (ConcurrentHashMap.)))]
    ;; Compile outside computeIfAbsent: a compiled validator can request a schema.
    @(.computeIfAbsent entries k (fn [_] (delay (f))))))

(defn- schema
  [descriptor k form-fn]
  (cached descriptor k #(m/schema (form-fn) options)))

(defn type-schema
  "The schema for a descriptor TypeRef. opts: {:keys :kebab|:wire,
   :direction :response (default) or :request}."
  ([descriptor type-ref]
   (type-schema descriptor type-ref nil))
  ([descriptor type-ref opts]
   (let [direction (get opts :direction :response)]
     (when-not (#{:request :response} direction)
       (anomaly/incorrect! ":direction must be :request or :response"))
     (schema descriptor [:type type-ref direction (key-style opts)]
             #(forms/type-schema-form descriptor type-ref direction (key-style opts))))))

(defn- request-schema-for
  [descriptor op key-style merge-patch?]
  (schema descriptor [:request op key-style merge-patch?]
          #(forms/request-form descriptor op :request key-style merge-patch?)))

(defn request-schema
  "The schema for an operation's request map: a closed :map of its
   parameters, keyed as the codec keys them (see
   cloazure.malli.impl.forms/request-form). JSON Merge Patch allows nil
   object members, selected by the request header or descriptor default.
   opts: {:keys :kebab|:wire}."
  ([descriptor op]
   (request-schema descriptor op nil))
  ([descriptor op opts]
   (let [op (op-name op)
         style (key-style opts)
         default-patch? (boolean (codec/merge-patch-request? descriptor op {} {} {:keys style}))
         header-key (when (get-in descriptor [:operations op :body])
                      (some (fn [[k {:keys [in wire] :as param}]]
                              (when (and (= :header in) (= "content-type" (util/lower-case wire))
                                         (not (contains? param :constant)))
                                k))
                            (forms/request-fields descriptor op style)))]
     (if header-key
       (schema descriptor [:request op style :select-media]
               #(let [media :cloazure/merge-patch-content-type]
                  [:or
                   [:and (request-schema-for descriptor op style true)
                    [:map [header-key {:optional default-patch?}
                           (if default-patch? [:maybe media] media)]]]
                   [:and (request-schema-for descriptor op style false)
                    [:map [header-key {:optional (not default-patch?)}
                           (if default-patch? [:and [:not :nil] [:not media]] [:not media])]]]]))
       (request-schema-for descriptor op style default-patch?)))))

(defn result-schema
  "The schema for an operation's result: the decoded body of any declared
   response, :nil when a response has no body. Metadata such as
   :cloazure/headers is not part of it. opts: {:keys :kebab|:wire}."
  ([descriptor op]
   (result-schema descriptor op nil))
  ([descriptor op opts]
   (let [op (op-name op)]
     (schema descriptor [:result op (key-style opts)]
             #(forms/result-form descriptor op :response (key-style opts))))))

(defn operation-schemas
  "The schema provider for cloazure.client/doc and defservice:
   {:request <Schema> :result <Schema>} for an operation, as from
   `request-schema` and `result-schema`. opts: {:keys :kebab|:wire}."
  ([descriptor op]
   (operation-schemas descriptor op nil))
  ([descriptor op opts]
   {:request (request-schema descriptor op opts)
    :result (result-schema descriptor op opts)}))

(defn- example-error
  [category op message]
  (anomaly/exception category message {:cloazure.malli/op op}))

(defn- example-generator
  [op]
  ;; Check the dependency directly: a missing transitive require within
  ;; malli.generator would otherwise be wrapped in a compiler exception.
  (try
    (requiring-resolve 'clojure.test.check.generators/generate)
    (catch FileNotFoundException _
      (throw (example-error anomaly/incorrect op "example needs org.clojure/test.check on the classpath"))))
  (requiring-resolve 'malli.generator/generate))

(defn- supplied-request-keys
  [descriptor op client-params key-style merge-patch?]
  (into #{}
        (keep (fn [[k {:keys [name client-param in] :as param}]]
                (when (or (and (contains? param :default)
                               (not (and merge-patch? (= :body-property in))))
                          (and client-param (contains? client-params name)))
                  k)))
        (forms/request-fields descriptor op key-style)))

(defn- encodable?
  [descriptor op client-params schema-opts request]
  (try
    (codec/encode-request descriptor op client-params request schema-opts)
    true
    (catch ExceptionInfo e
      (if (= anomaly/incorrect (:cognitect.anomalies/category (ex-data e)))
        false
        (throw e)))))

(defn request-example
  "Optional provider for cloazure.client/example. Generates an encodable
   request from the operation's Malli request schema."
  [descriptor op client-params key-style opts]
  (when-not (map? opts)
    (throw (example-error anomaly/incorrect op "example options must be a map")))
  (let [{:keys [seed size] :or {seed 42 size 6}} opts]
    (when-not (and (int? seed) (int? size) (<= 0 size 100))
      (throw (example-error anomaly/incorrect op "example requires a signed long :seed and :size from 0 to 100")))
    (let [generate (example-generator op)
          schema-opts {:keys key-style}
          merge-patch? (boolean (codec/merge-patch-request? descriptor op client-params {} schema-opts))
          request (request-schema-for descriptor op key-style merge-patch?)
          supplied (supplied-request-keys descriptor op client-params key-style merge-patch?)
          generation-schema (reduce mu/dissoc (m/deref-all request) supplied)]
      ;; The request schema also accepts some combinations the codec cannot
      ;; encode (e.g. a content-type header incompatible with the body).
      (or (some (fn [attempt]
                  (let [sample (generate generation-schema {:seed (unchecked-add (long seed) (long attempt))
                                                            :size size})]
                    (when (and (m/validate (request-schema-for
                                            descriptor op key-style
                                            (boolean (codec/merge-patch-request? descriptor op client-params sample schema-opts)))
                                           sample)
                               (encodable? descriptor op client-params schema-opts sample))
                      sample)))
                (range 16))
          (throw (example-error anomaly/fault op (str "Could not generate an encodable request example for " op)))))))

;; Validation ------------------------------------------------------------------------

(defn- compiled
  [descriptor op direction value opts]
  (let [op (op-name op)
        merge-patch? (and (= :request direction)
                          (boolean (codec/merge-patch-request? descriptor op (:client-params opts) value opts)))]
    (cached descriptor [:compiled op direction (key-style opts) merge-patch?]
            #(let [s (case direction
                       :request (request-schema-for descriptor op (key-style opts) merge-patch?)
                       :response (result-schema descriptor op opts))]
               {:validator (m/validator s) :explainer (m/explainer s)}))))

(defn- error-summary
  "Errors as {:in path :message text}. Values are left out: they may be
   secrets (as with the codec's errors)."
  [explanation]
  (mapv (fn [error] {:in (:in error) :message (me/error-message error)})
        (:errors (me/with-spell-checking explanation))))

(defn validate!
  "Validates value against operation op's schema and returns it. direction
   is :request (the request map) or :response (the decoded result). opts:
   {:keys :kebab|:wire, :client-params ...}. Bound client parameters can
   supply the request Content-Type. This is the hook cloazure.client's
   :validate option resolves (ADR 0021 decision 10).

   An invalid request throws ex-info with :cognitect.anomalies/incorrect;
   an invalid result throws :cognitect.anomalies/fault, since it means the
   service, the descriptor or the codec disagree. ex-data carries
   :cloazure.malli/op, :cloazure.malli/direction, :cloazure.malli/service
   ({:id :api-version}) and :cloazure.malli/errors, a vector of {:in path
   :message text}, never the offending values."
  ([descriptor op direction value]
   (validate! descriptor op direction value nil))
  ([descriptor op direction value opts]
   (when-not (#{:request :response} direction)
     (anomaly/incorrect! "direction must be :request or :response"))
   (let [{:keys [validator explainer]} (compiled descriptor op direction value opts)]
     (if (validator value)
       value
       (let [errors (error-summary (explainer value))
             op (op-name op)
             message (str (if (= :request direction) "Request" "Response") " for " op
                          " does not match its schema: "
                          (str/join "; " (map (fn [{:keys [in message]}] (str (pr-str in) " " message))
                                              (take 5 errors)))
                          (when (< 5 (count errors)) (str "; and " (- (count errors) 5) " more")))]
         (anomaly/fail! (if (= :request direction) anomaly/incorrect anomaly/fault)
                        message
                        {:cloazure.malli/op op
                         :cloazure.malli/direction direction
                         :cloazure.malli/service (select-keys (:service descriptor) [:id :api-version])
                         :cloazure.malli/errors errors}))))))
