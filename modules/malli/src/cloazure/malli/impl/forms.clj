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

  key-style is :kebab or :wire, as for the codec's :keys option."
  (:require [cloazure.core.anomaly :refer [incorrect!]]
            [cloazure.core.suggest :as suggest]))

(set! *warn-on-reflection* true)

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
   :keys key-style})

(defn- field-key
  [ctx {:keys [name wire]}]
  (if (= :wire (:keys ctx)) (keyword wire) name))

;; Types ------------------------------------------------------------------------

(declare type-form)

(defn- collect-forms
  [derive forms registry xs]
  (reduce (fn [[forms registry] x]
            (let [[form registry] (derive registry x)]
              [(conj forms form) registry]))
          [forms registry] xs))

(defn- member-form
  [ctx registry type-ref]
  (let [[form registry] (type-form ctx registry type-ref)]
    [(if (and (:merge-patch? ctx) (not (#{:nullable :unknown} (:kind type-ref))))
       [:maybe form]
       form)
     registry]))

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
  [ctx registry additional]
  (cond
    additional (let [[form registry] (member-form ctx registry additional)]
                 [[:map-of :cloazure/additional-key form] registry])
    (= :request (:mode ctx)) [[:map-of :cloazure/additional-key :cloazure/request-json] registry]
    :else [:cloazure/additional-properties registry]))

(defn- property-optional?
  [ctx {:keys [required read-only type]}]
  (if (= :request (:mode ctx))
    (or (not required) (boolean read-only) (= :constant (:kind type)))
    (not required)))

(defn- map-form
  "The :map form for a model. excluded holds the discriminator values that
   select a subtype, which the discriminator property must not take here."
  [ctx registry {:keys [properties discriminator additional-properties]} excluded]
  (let [derive (fn [registry {:keys [name type] :as property}]
                 (let [[form registry] (member-form ctx registry type)]
                   [(entry (field-key ctx property) (property-optional? ctx property)
                           (if (and (seq excluded) (= name (:property discriminator)))
                             [:and form [:not (into [:enum] excluded)]]
                             form))
                    registry]))
        [form registry] (collect-forms derive [:map] registry
                                       (remove #(and (= :round-trip (:mode ctx)) (:read-only %)) properties))
        [additional registry] (additional-form ctx registry additional-properties)]
    [(conj form [:malli.core/default additional]) registry]))

(defn- model-form
  [ctx registry type-name model]
  (let [discriminator (get-in model [:discriminator :property])
        property (some #(when (= discriminator (:name %)) %) (:properties model))
        subtypes (into (sorted-map) (remove (fn [[_ t]] (= t type-name))) (:subtypes model))]
    (if (and property (seq subtypes))
      (let [derive (fn [registry [value subtype]]
                     (let [[form registry] (type-form ctx registry {:kind :ref :name subtype})]
                       [[value form] registry]))
            [form registry] (collect-forms derive [:multi {:dispatch (field-key ctx property)}] registry subtypes)
            [base registry] (map-form ctx registry model (keys subtypes))]
        [(conj form [:malli.core/default base]) registry])
      (map-form ctx registry model nil))))

(defn- reference-form
  "Returns a :ref and a registry that includes the referenced definition.
    A pending entry prevents revisiting a model on a recursive path."
  [ctx registry type-name]
  (let [k (registry-key ctx type-name)]
    (if (contains? registry k)
      [[:ref k] registry]
      (let [definition (or (get-in ctx [:types type-name])
                           (incorrect! "Unknown type reference" {:cloazure.malli/type type-name}))
            [form registry] (case (:kind definition)
                              :model (model-form ctx (assoc registry k ::pending) type-name definition)
                              :enum [(enum-form definition) registry]
                              (incorrect! "Unsupported type definition" {:cloazure.malli/type type-name}))]
        [[:ref k] (assoc registry k form)]))))

(defn- or-form
  [forms]
  (let [forms (distinct forms)]
    (if (= 1 (count forms)) (first forms) (into [:or] forms))))

(defn- type-form
  [ctx registry {:keys [kind] :as type-ref}]
  (let [request? (= :request (:mode ctx))
        scalar (if (and request? (= :unknown kind)) :cloazure/request-json (get scalar-forms kind))]
    (if scalar
      [scalar registry]
      (case kind
        :bytes [(if (= :binary (:encoding type-ref)) :cloazure/binary :cloazure/bytes) registry]
        :array (let [[form registry] (type-form (dissoc ctx :merge-patch?) registry (:items type-ref))]
                 [[:sequential form] registry])
        ;; The encoder also takes unqualified keyword keys; decoded keys are strings.
        :dict (let [[form registry] (member-form ctx registry (:values type-ref))]
                [[:map-of (if request? :cloazure/request-key :string) form] registry])
        :ref (reference-form ctx registry (:name type-ref))
        :union (let [[forms registry] (collect-forms (partial type-form ctx) [] registry (:variants type-ref))]
                 [(or-form forms) registry])
        :constant [[:= (:value type-ref)] registry]
        :nullable (let [[form registry] (type-form ctx registry (:type type-ref))]
                    [[:maybe form] registry])
        (incorrect! (str "Unsupported TypeRef kind " (pr-str kind)) {:cloazure.malli/type-ref type-ref})))))

(defn- with-registry
  [[form registry]]
  (if (seq registry)
    [:schema {:registry registry} form]
    form))

;; Forms ------------------------------------------------------------------------

(defn type-schema-form
  "The form for a descriptor TypeRef."
  [descriptor type-ref mode key-style]
  (with-registry (type-form (context descriptor mode key-style) {} type-ref)))

(defn- operation!
  [descriptor op]
  (or (get-in descriptor [:operations op])
      (let [suggestions (suggest/suggestions op (keys (:operations descriptor)))]
        (incorrect! (str "Unknown operation " (pr-str op) (suggest/hint suggestions))
                    (merge {:cloazure.malli/op op} (suggest/data suggestions))))))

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
        derive (fn [registry [k {:keys [name required type client-param in] :as param}]]
                 (let [property (get spread-properties name)
                       [form registry] (cond
                                         (= :body-property in) (member-form ctx registry type)
                                         (= param body-param) (type-form ctx registry type)
                                         :else (type-form param-ctx registry type))]
                   [(entry k
                           (or (not required)
                               (and (contains? param :default)
                                    (not (and merge-patch? (= :body-property in))))
                               (boolean client-param) (= :endpoint in)
                               (and (= :body-property in) property (property-optional? ctx property)))
                           form)
                    registry]))
        [entries registry] (collect-forms derive [] {}
                                          (remove (fn [[k param]]
                                                    (or (contains? param :constant) (< 1 (long (counts k)))))
                                                  fields))]
    (with-registry
      (if (= :spread (:mode body))
        (let [[additional registry] (additional-form ctx registry (:additional-properties spread))]
          [(conj (into [:map] entries) [:malli.core/default additional]) registry])
        [(into [:map {:closed true}] entries) registry]))))

(defn result-form
  "The form for an operation's result: the decoded body of any of its
   declared responses (:nil for a response without a body)."
  [descriptor op mode key-style]
  (let [ctx (context descriptor mode key-style)
        derive (fn [registry {:keys [type]}] (if type (type-form ctx registry type) [:nil registry]))
        [forms registry] (collect-forms derive [] {} (:responses (operation! descriptor op)))]
    (with-registry [(or-form forms) registry])))
