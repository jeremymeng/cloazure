(ns cloazure.malli.impl.forms
  "Derives Malli schema forms from a loaded descriptor (ADR 0025). Pure data:
  the forms reference the :cloazure/* value schemas that cloazure.malli
  registers, and descriptor types through a local :registry keyed by
  :<service-id>/<TypeName>.

  mode is one of
    :request     what the codec encodes: read-only properties and required
                 constant properties are optional (the codec drops or fills
                 them), and dictionary and unknown-data keys may also be
                 unqualified keywords.
    :response    what the codec decodes from a conforming service: required
                 properties are required, read-only ones included.
    :round-trip  values that encode and decode back unchanged: response
                 requiredness without read-only properties. Used by
                 generative tests.

  key-style is :kebab or :wire, as for the codec's :keys option.")

#?(:clj (set! *warn-on-reflection* true))

(def ^:private scalar-forms
  {:string :string
   :boolean :boolean
   :int32 :cloazure/int32
   :int64 :cloazure/int64
   :safeint :cloazure/safeint
   :uint64 :cloazure/uint64
   :integer :cloazure/integer
   :float32 :cloazure/float32
   :float64 :cloazure/float64
   :decimal :cloazure/decimal
   :datetime :cloazure/instant
   :date :cloazure/local-date
   :time :cloazure/local-time
   :duration :cloazure/duration
   :unknown :cloazure/json})

(defn- incorrect!
  [message data]
  (throw (ex-info message (merge {:cognitect.anomalies/category :cognitect.anomalies/incorrect
                                  :cognitect.anomalies/message message}
                                 data))))

(defn- context
  [descriptor mode key-style]
  (when-not (map? (:types descriptor))
    (incorrect! "Expected a descriptor from cloazure.descriptor.load" {}))
  (when-not (#{:request :response :round-trip} mode)
    (incorrect! "mode must be :request, :response or :round-trip" {:cloazure.malli/mode mode}))
  (when-not (#{:kebab :wire} key-style)
    (incorrect! ":keys must be :kebab or :wire" {:cloazure.malli/keys key-style}))
  {:types (:types descriptor)
   :service (or (get-in descriptor [:service :id]) "cloazure.type")
   :mode mode
   :keys key-style
   :registry (volatile! {})})

(defn- field-key
  [ctx {:keys [name wire]}]
  (if (= :wire (:keys ctx)) (keyword wire) name))

;; Types ------------------------------------------------------------------------

(declare type-form)

(defn- member-form
  [ctx type-ref]
  (let [form (type-form ctx type-ref)]
    (if (and (:merge-patch? ctx) (not (#{:nullable :unknown} (:kind type-ref))))
      [:maybe form]
      form)))

(defn- registry-key
  [ctx type-name]
  (keyword (cond-> (:service ctx) (:merge-patch? ctx) (str ".merge-patch")) (name type-name)))

(defn- enum-form
  [{:keys [value-type extensible values]}]
  (let [known (into [:enum] (map :value) values)
        open (if (= :number value-type) 'number? :string)]
    (cond
      (empty? values) open
      extensible [:or known open]
      :else known)))

(defn- entry
  [k optional? form]
  (if optional? [k {:optional true} form] [k form]))

(defn- additional-form
  [ctx additional]
  (cond
    additional [:map-of :cloazure/additional-key (member-form ctx additional)]
    (= :request (:mode ctx)) [:map-of :cloazure/additional-key :cloazure/request-json]
    :else :cloazure/additional-properties))

(defn- property-optional?
  [ctx {:keys [required read-only type]}]
  (if (= :request (:mode ctx))
    (or (not required) (boolean read-only) (= :constant (:kind type)))
    (not required)))

(defn- map-form
  "The :map form for a model. excluded holds the discriminator values that
   select a subtype, which the discriminator property must not take here."
  [ctx {:keys [properties discriminator additional-properties]} excluded]
  (let [discriminator (:property discriminator)]
    (-> [:map]
        (into (comp (remove #(and (= :round-trip (:mode ctx)) (:read-only %)))
                    (map (fn [{:keys [name type] :as property}]
                           (let [form (member-form ctx type)]
                             (entry (field-key ctx property) (property-optional? ctx property)
                                    (if (and (seq excluded) (= name discriminator))
                                      [:and form [:not (into [:enum] excluded)]]
                                      form))))))
              properties)
        (conj [:malli.core/default (additional-form ctx additional-properties)]))))

(defn- model-form
  [ctx type-name model]
  (let [discriminator (get-in model [:discriminator :property])
        property (some #(when (= discriminator (:name %)) %) (:properties model))
        subtypes (into (sorted-map) (remove (fn [[_ t]] (= t type-name))) (:subtypes model))]
    (if (and property (seq subtypes))
      (-> [:multi {:dispatch (field-key ctx property)}]
          (into (map (fn [[value subtype]] [value (type-form ctx {:kind :ref :name subtype})]))
                subtypes)
          (conj [:malli.core/default (map-form ctx model (keys subtypes))]))
      (map-form ctx model nil))))

(defn- define!
  "Adds type-name's schema to the local registry (once) and returns a :ref to
   it. Malli parses local registry entries eagerly, so every reference
   between them, recursive or not, must be a :ref."
  [ctx type-name]
  (let [k (registry-key ctx type-name)]
    (when-not (contains? @(:registry ctx) k)
      (let [definition (or (get-in ctx [:types type-name])
                           (incorrect! "Unknown type reference" {:cloazure.malli/type type-name}))]
        (vswap! (:registry ctx) assoc k ::pending)
        (let [form (case (:kind definition)
                     :model (model-form ctx type-name definition)
                     :enum (enum-form definition)
                     (incorrect! "Unsupported type definition" {:cloazure.malli/type type-name}))]
          (vswap! (:registry ctx) assoc k form))))
    [:ref k]))

(defn- type-form
  [ctx {:keys [kind] :as type-ref}]
  (let [request? (= :request (:mode ctx))]
    (or (when (and request? (= :unknown kind)) :cloazure/request-json)
        (get scalar-forms kind)
        (case kind
          :bytes (if (= :binary (:encoding type-ref)) :cloazure/binary :cloazure/bytes)
          :array [:sequential (type-form (dissoc ctx :merge-patch?) (:items type-ref))]
          ;; The encoder also takes unqualified keyword keys; decoded keys are strings.
          :dict [:map-of (if request? :cloazure/request-key :string) (member-form ctx (:values type-ref))]
          :ref (define! ctx (:name type-ref))
          :union (let [variants (distinct (map #(type-form ctx %) (:variants type-ref)))]
                   (if (= 1 (count variants)) (first variants) (into [:or] variants)))
          :constant [:= (:value type-ref)]
          :nullable [:maybe (type-form ctx (:type type-ref))]
          (incorrect! (str "Unsupported TypeRef kind " (pr-str kind)) {:cloazure.malli/type-ref type-ref})))))

(defn- with-registry
  [ctx form]
  (let [registry @(:registry ctx)]
    (if (seq registry)
      ;; Sorted for stable forms, but not a sorted map: malli looks up
      ;; non-keyword schema types in it too.
      [:schema {:registry (apply array-map (mapcat identity (sort-by key registry)))} form]
      form)))

;; Forms ------------------------------------------------------------------------

(defn type-schema-form
  "The form for a descriptor TypeRef."
  [descriptor type-ref mode key-style]
  (let [ctx (context descriptor mode key-style)
        form (type-form ctx type-ref)]
    (with-registry ctx form)))

(defn- operation!
  [descriptor op]
  (or (get-in descriptor [:operations op])
      (incorrect! (str "Unknown operation " (pr-str op)) {:cloazure.malli/op op})))

(defn request-fields
  "Pairs the request-map key with its resolved operation, endpoint or body parameter."
  [descriptor op key-style]
  (let [{:keys [client body params] op-name :name} (operation! descriptor op)
        by-name (get-in descriptor [:cloazure/index :operation-params op-name :by-name])
        body-param (when (= :param (:mode body)) (:param body))
        ctx {:keys key-style}]
    (concat (map (fn [{:keys [name]}]
                   (let [param (get by-name name)]
                     [(field-key ctx param) param]))
                 params)
            (map (fn [param] [(field-key ctx param) param])
                 (get-in descriptor [:clients client :endpoint :params]))
            (when body-param [[(:name body-param) body-param]]))))

(defn request-form
  "The request map form for an operation, keyed as the codec keys it: its
   non-constant parameters, its client's endpoint parameters and the body
   parameter. Client and endpoint parameters and parameters with a default
   are optional, since the client or the descriptor supplies them. Other
   keyword keys are rejected; a spread body also takes string keys, as
   additional properties of its model. Keys that name more than one
   parameter are left out, since the codec rejects them."
  [descriptor op mode key-style merge-patch?]
  (let [ctx (assoc (context descriptor mode key-style) :merge-patch? merge-patch?)
        {:keys [body]} (operation! descriptor op)
        body-param (:param body)
        spread (when (= :ref (get-in body [:type :kind]))
                 (get-in ctx [:types (get-in body [:type :name])]))
        spread-properties (when merge-patch? (into {} (map (juxt :name identity)) (:properties spread)))
        param-ctx (dissoc ctx :merge-patch?)
        fields (request-fields descriptor op key-style)
        counts (frequencies (map first fields))
        entries (into []
                      (comp (remove (fn [[k param]] (or (contains? param :constant) (< 1 (long (counts k))))))
                            (map (fn [[k {:keys [name required type client-param in] :as param}]]
                                   (let [property (get spread-properties name)]
                                     (entry k
                                            (or (not required)
                                                (and (contains? param :default)
                                                     (not (and merge-patch? (= :body-property in))))
                                                (boolean client-param) (= :endpoint in)
                                                (and (= :body-property in) property (property-optional? ctx property)))
                                            (cond
                                              (= :body-property in) (member-form ctx type)
                                              (= param body-param) (type-form ctx type)
                                              :else (type-form param-ctx type)))))))
                      fields)
        form (if (= :spread (:mode body))
               (-> (into [:map] entries)
                   (conj [:malli.core/default (additional-form ctx (:additional-properties spread))]))
               (into [:map {:closed true}] entries))]
    (with-registry ctx form)))

(defn result-form
  "The form for an operation's result: the decoded body of any of its
   declared responses (:nil for a response without a body)."
  [descriptor op mode key-style]
  (let [ctx (context descriptor mode key-style)
        forms (distinct (map (fn [{:keys [type]}] (if type (type-form ctx type) :nil))
                             (:responses (operation! descriptor op))))
        form (if (= 1 (count forms)) (first forms) (into [:or] forms))]
    (with-registry ctx form)))
