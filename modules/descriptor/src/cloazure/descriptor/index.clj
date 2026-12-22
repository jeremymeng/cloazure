(ns cloazure.descriptor.index
  "Semantic checks and lookup tables for normalized descriptor v1 data."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.util :as util]))

(set! *warn-on-reflection* true)

(defn- invalid!
  [reason path value message]
  (anomaly/incorrect! (str message " at " (pr-str path) ": " (pr-str value))
                      {:cloazure.descriptor/reason reason
                       :cloazure.descriptor/path path
                       :cloazure.descriptor/value value}))

(defn- reference!
  [table path value]
  (if-let [entry (find table value)]
    (val entry)
    (invalid! :unknown-reference path value "Unknown descriptor reference")))

(defn- unique-index
  [path key-fn value-fn entries]
  (reduce (fn [m entry]
            (let [k (key-fn entry)]
              (when (nil? k)
                (invalid! :invalid-shape path k "Missing descriptor name"))
              (when (contains? m k)
                (invalid! :collision path k "Duplicate descriptor name or wire binding"))
              (assoc m k (value-fn entry))))
          {} entries))

(defn- wire-values
  [path fields canonical]
  (doseq [{:keys [name wire]} fields]
    (when-not (and (string? wire) (seq wire))
      (invalid! :invalid-shape (conj path name :wire) wire "Expected a wire name")))
  (unique-index path (comp canonical :wire) :name fields))

(defn- wire-tables
  [path fields canonical]
  {:name->wire (into {} (map (juxt :name :wire)) fields)
   :wire->name (wire-values path fields canonical)})

(defn- check-placeholders!
  [path template bindings]
  (when-not (string? template)
    (invalid! :invalid-shape path template "Expected a template string"))
  (let [pattern #"\{([^{}]+)\}"
        placeholders (into #{} (map second) (re-seq pattern template))
        wires (set (keys bindings))]
    (when (re-find #"[{}]" (str/replace template pattern ""))
      (invalid! :placeholder path template "Malformed template placeholder"))
    (when-let [missing (seq (sort (set/difference placeholders wires)))]
      (invalid! :placeholder path (vec missing) "Template placeholders have no wire binding"))
    (when-let [unused (seq (sort (set/difference wires placeholders)))]
      (invalid! :placeholder path (vec unused) "Wire bindings have no template placeholder"))))

(defn- check-parent-graph!
  [section nodes parent-key]
  (doseq [[node entry] nodes
          :let [parent (get entry parent-key)]
          :when (some? parent)]
    (reference! nodes [section node parent-key] parent))
  (reduce (fn [checked start]
            (loop [node start, seen #{}]
              (cond
                (or (nil? node) (contains? checked node)) (into checked seen)
                (contains? seen node)
                (invalid! :cycle [section node parent-key] node "Descriptor parent cycle")
                :else (recur (get-in nodes [node parent-key]) (conj seen node)))))
          #{} (keys nodes))
  nil)

(defn- check-type-ref!
  [types path {:keys [kind name items values variants type]}]
  (case kind
    :ref (reference! types (conj path :name) name)
    :array (check-type-ref! types (conj path :items) items)
    :dict (check-type-ref! types (conj path :values) values)
    :nullable (check-type-ref! types (conj path :type) type)
    :union (doseq [[i variant] (map-indexed vector variants)]
             (check-type-ref! types (conj path :variants i) variant))
    nil))

(defn- check-field-types!
  [types path fields]
  (doseq [[i field] (map-indexed vector fields)]
    (check-type-ref! types (conj path i :type) (:type field))
    (when (contains? field :header-prefix)
      (let [{:keys [header-prefix in type]} field]
        (when-not (and (string? header-prefix)
                       (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" header-prefix)
                       (or (nil? in) (= :header in))
                       (= :dict (:kind type)))
          (invalid! :invalid-shape (conj path i :header-prefix) header-prefix
                    "Expected an HTTP token prefix on a dictionary header"))))))

(defn- model-index
  [types]
  (let [models (into {} (filter (fn [[_ type]] (= :model (:kind type)))) types)
        tables (into {}
                     (map (fn [[name {:keys [properties]}]]
                            (let [path [:types name :properties]]
                              (check-field-types! types path properties)
                              [name (assoc (wire-tables path properties identity)
                                           :by-name (unique-index path :name identity properties)
                                           :by-wire (into {} (map (juxt :wire identity)) properties)
                                           :by-wire-kw (into {} (map (juxt (comp keyword :wire) identity)) properties))])))
                     models)]
    (check-parent-graph! :types models :base)
    (doseq [[name {:keys [base discriminator subtypes additional-properties]}] models
            :let [path [:types name]
                  {:keys [name->wire wire->name]} (tables name)]]
      (check-type-ref! types (conj path :additional-properties) additional-properties)
      (when base
        ;; The emitter replaces an inherited declaration by wire, even if its client name changes.
        (let [base-wires (keys (get-in tables [base :wire->name]))
              missing (vec (sort (remove #(contains? wire->name %) base-wires)))]
          (when (seq missing)
            (invalid! :unflattened-model (conj path :properties) missing
                      "Missing inherited wire properties"))
          (when (and (get-in models [base :additional-properties]) (nil? additional-properties))
            (invalid! :unflattened-model (conj path :additional-properties) base
                      "Missing inherited additional-properties type"))))
      (when discriminator
        (reference! name->wire (conj path :discriminator :property) (:property discriminator)))
      (doseq [[wire subtype] subtypes
              :let [path (conj path :subtypes wire)
                    model (reference! models path subtype)]]
        (when-not (= wire (:discriminator-value model))
          (invalid! :inconsistent-reference path subtype "Subtype discriminator value does not match"))
        (when-not (some #{name} (take-while some? (rest (iterate #(get-in models [% :base]) subtype))))
          (invalid! :inconsistent-reference path subtype "Subtype does not inherit from the declaring model"))))
    (doseq [[name type] types :when (= :enum (:kind type))]
      (unique-index [:types name :values] :name identity (:values type)))
    tables))

(defn- client-tree
  [clients]
  (reduce (fn [tree name]
            (if-let [parent (get-in clients [name :parent])]
              (update-in tree [:children parent] conj name)
              (update tree :roots conj name)))
          {:roots [] :children (zipmap (keys clients) (repeat []))}
          (sort (keys clients))))

(defn- client-param-index
  [{:keys [clients operations types]}]
  (check-parent-graph! :clients clients :parent)
  (into {}
        (map (fn [[name {:keys [params endpoint] client-ops :operations}]]
               (let [path [:clients name]
                     ep-path (conj path :endpoint)
                     ep-params (:params endpoint)
                     bindings (wire-values (conj ep-path :params) ep-params identity)]
                 (unique-index (conj ep-path :params) :name identity ep-params)
                 (check-field-types! types (conj ep-path :params) ep-params)
                 (check-placeholders! (conj ep-path :template) (:template endpoint) bindings)
                 (check-field-types! types (conj path :params) params)
                 (unique-index (conj path :operations) identity identity client-ops)
                 (doseq [op client-ops]
                   (when-not (= name (:client (reference! operations (conj path :operations) op)))
                     (invalid! :inconsistent-reference (conj path :operations) op
                               "Operation is listed under a different client")))
                 [name (unique-index (conj path :params) :name identity params)])))
        clients))

(defn- resolve-param
  [clients client-params client path param]
  (if (and (:client-param param) (not (contains? param :wire)))
    (loop [owner client]
      (if-let [binding (get-in client-params [owner (:name param)])]
        binding
        (if-let [parent (get-in clients [owner :parent])]
          (recur parent)
          (invalid! :unknown-reference path (:name param) "Unknown client parameter"))))
    param))

(defn- operation-index
  [{:keys [clients operations types]} client-params]
  (into {}
        (map
         (fn [[name {:keys [client http params body responses error paging lro]}]]
           (let [path [:operations name]
                 owner (reference! clients (conj path :client) client)
                 params-path (conj path :params)
                 params (mapv (fn [i param] (resolve-param clients client-params client
                                                           (conj params-path i) param))
                              (range) params)
                 body-param (when (= :param (:mode body)) (:param body))
                 by-name (unique-index params-path :name identity (cond-> params body-param (conj body-param)))
                 reverse (into {}
                               (map (fn [[location fields]]
                                      [location (wire-values (conj params-path location) fields
                                                             (if (= :header location) util/lower-case identity))]))
                               (group-by :in params))]
             (when-not (some #{name} (:operations owner))
               (invalid! :inconsistent-reference (conj path :client) client
                         "Client does not list its operation"))
             (check-placeholders! (conj path :http :path) (:path http) (:path reverse))
             (check-field-types! types params-path params)
             (check-type-ref! types (conj path :body :param :type) (:type body-param))
             (check-type-ref! types (conj path :body :type) (:type body))
             (check-type-ref! types (conj path :error :type) (:type error))
             (check-type-ref! types (conj path :lro :final-type) (:final-type lro))
             (when-let [next-op (:next-link-op paging)]
               (reference! operations (conj path :paging :next-link-op) next-op))
             (let [http-params (cond-> by-name body-param (dissoc (:name body-param)))]
               (doseq [param (:next-link-reinject paging)]
                 (reference! http-params (conj path :paging :next-link-reinject) param))
               (when-let [param (get-in paging [:continuation :request-param])]
                 (reference! http-params (conj path :paging :continuation :request-param) param)))
             [name {:by-name by-name
                    :name->wire (into {} (map (juxt :name :wire)) params)
                    :wire->name reverse
                    :response-headers
                    (mapv (fn [i {:keys [type headers]}]
                            (let [path (conj path :responses i)
                                  headers-path (conj path :headers)]
                              (check-type-ref! types (conj path :type) type)
                              (check-field-types! types headers-path headers)
                              (unique-index headers-path :name identity headers)
                              (wire-tables headers-path headers util/lower-case)))
                          (range) responses)}])))
        operations))

(def ^:private resource-provider-namespace
  "Same rule as the schema's service.resource-provider-namespace (ADR 0028)."
  #"[A-Za-z][A-Za-z0-9]*(?:\.[A-Za-z][A-Za-z0-9]*)+")

(defn build
  "Checks a normalized descriptor's references and builds its derived indexes.

   The normalized :operations and :types maps are already indexed by name.
   The result adds :model-fields (name/wire tables and codec field lookups), :operation-params
   (resolved parameters, name/wire tables, and per-response header tables)
   and :client-tree (root names and children by parent name). Reverse
   operation lookups are scoped by :in; reverse header keys are lower-case.
   A whole-body parameter has a client name but no individual wire name."
  [{:keys [clients operations types service] :as descriptor}]
  (let [{:keys [api-version api-versions]} service]
    (when-not (and (string? api-version) (vector? api-versions) (some #{api-version} api-versions))
      (invalid! :api-version [:service :api-version] api-version "API version is not listed in api-versions")))
  (when-let [[_ rp-namespace] (find service :resource-provider-namespace)]
    (when-not (and (string? rp-namespace) (re-matches resource-provider-namespace rp-namespace))
      (invalid! :resource-provider-namespace [:service :resource-provider-namespace] rp-namespace
                "Malformed resource provider namespace")))
  (doseq [[section entries] [[:clients clients] [:operations operations] [:types types]]]
    (when-not (and (map? entries) (or (not= :clients section) (seq entries)))
      (invalid! :invalid-shape [section] nil "Expected a descriptor name table"))
    (doseq [[k entry] entries]
      (when-not (= k (:name entry))
        (invalid! :name-mismatch [section k :name] (:name entry) "Map key does not match declared name"))))
  {:model-fields (model-index types)
   :operation-params (operation-index descriptor (client-param-index descriptor))
   :client-tree (client-tree clients)})
