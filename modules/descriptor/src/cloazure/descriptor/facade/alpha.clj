(ns cloazure.descriptor.facade.alpha
  "Experimental, opt-in source generation for static facades over the dynamic
   client. Following the .alpha convention (clojure.spec.alpha,
   tools.deps.alpha), this namespace, its options and its output format may
   change or be removed; a stable version would get a new namespace."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.descriptor.cache :as cache]
            [cloazure.descriptor.impl.anomaly :as descriptor-anomaly]
            [cloazure.descriptor.load :as load]
            [cloazure.descriptor.resolve :as resolve])
  (:import (java.nio.charset StandardCharsets)
           (java.util Arrays Locale)))

(set! *warn-on-reflection* true)

(def format-version
  "Output format version recorded in each generated header, so generated
   source shows which format it uses. Version 2 adds request and result
   shapes to docstrings. While this namespace is alpha the format may change;
   this version identifies it, but isn't a stability promise (ADR 0040)."
  2)

(defn- request-keys
  [descriptor {:keys [name client]}]
  (let [params (concat (vals (get-in descriptor [:cloazure/index :operation-params name :by-name]))
                       (get-in descriptor [:clients client :endpoint :params]))
        counts (frequencies (map :name params))]
    (reduce (fn [keys {:keys [name required client-param in] :as param}]
              (if (or (contains? param :constant) (< 1 (get counts name)))
                keys
                (-> keys
                    (update (if (and required (not client-param) (not= :endpoint in)
                                     (not (contains? param :default)))
                              :required :optional)
                            conj name)
                    (assoc-in [:params name] param))))
            {:required (sorted-set) :optional (sorted-set) :params {}}
            params)))

;; Shapes -----------------------------------------------------------------------

(def ^:private max-depth
  "Model nesting rendered under a top-level request key; deeper models, and
   models already on the path, appear by name only."
  2)

(def ^:private max-section-lines 20)

(def ^:private max-enum-values 6)

(def ^:private scalar-labels
  {:string "string" :boolean "boolean" :int32 "int32" :int64 "int64" :safeint "safeint"
   :uint64 "uint64" :integer "integer" :float32 "float32" :float64 "float64"
   :decimal "decimal" :datetime "date-time" :date "date" :time "time"
   :duration "duration" :unknown "any JSON" :bytes "bytes"})

(defn- definition
  [descriptor type-name]
  (get-in descriptor [:types type-name]))

(defn- enum-label
  [type-name {:keys [values extensible]}]
  (let [shown (map (comp pr-str :value) (take max-enum-values values))]
    (str (name type-name) " enum, " (if extensible "known values " "one of ")
         (str/join ", " (cond-> (vec shown) (< max-enum-values (count values)) (conj "..."))))))

(defn- type-label
  [descriptor {:keys [kind] :as type-ref}]
  (or (scalar-labels kind)
      (case kind
        :array (str "seq of " (type-label descriptor (:items type-ref)))
        :dict (str "map of " (type-label descriptor (:values type-ref)))
        :nullable (str (type-label descriptor (:type type-ref)) " or nil")
        :constant (pr-str (:value type-ref))
        :union (str/join " or " (distinct (map #(type-label descriptor %) (:variants type-ref))))
        :ref (let [type-def (definition descriptor (:name type-ref))]
               (if (= :enum (:kind type-def))
                 (enum-label (:name type-ref) type-def)
                 (name (:name type-ref))))
        (name kind))))

(defn- nested-model
  "The model a type holds, looking through arrays, maps and nil, or nil."
  [descriptor {:keys [kind] :as type-ref}]
  (case kind
    :ref (let [type-def (definition descriptor (:name type-ref))]
           (when (= :model (:kind type-def)) type-def))
    :array (nested-model descriptor (:items type-ref))
    :dict (nested-model descriptor (:values type-ref))
    :nullable (nested-model descriptor (:type type-ref))
    nil))

(defn- property-lines
  "[depth text] lines for a model's properties in the client's :kebab keys.
   Request shapes omit read-only properties, which the codec drops, and mark
   the properties a caller must supply."
  [descriptor model mode depth limit path]
  (for [{:keys [name type required read-only]} (:properties model)
        :when (not (and (= :request mode) read-only))
        :let [nested (nested-model descriptor type)
              required? (and (= :request mode) required (not= :constant (:kind type)))]
        line (cons [depth (str name " " (type-label descriptor type) (when required? ", required"))]
                   (when (and nested (< depth limit) (not (contains? path (:name nested))))
                     (property-lines descriptor nested mode (inc depth) limit (conj path (:name nested)))))]
    line))

(defn- section
  "Indents and caps a section's lines."
  [header lines]
  (let [rendered (map (fn [[depth text]] (str (apply str (repeat (* 2 (inc depth)) " ")) text)) lines)]
    (str "\n\n  " header
         (apply str (map #(str "\n  " %) (take max-section-lines rendered)))
         (when (< max-section-lines (count rendered))
           "\n    ..."))))

(defn- request-section
  [descriptor {:keys [required optional params]}]
  (let [lines (for [k (concat required optional)
                    :let [{:keys [type]} (get params k)
                          model (nested-model descriptor type)]
                    :when model
                    line (cons [0 (str k " " (type-label descriptor type))]
                               (property-lines descriptor model :request 1 max-depth #{(:name model)}))]
                line)]
    (when (seq lines)
      (section "Request shapes (:kebab keys):" lines))))

(defn- model-section
  "A header naming type-ref's label, then its model's top-level keys."
  [descriptor header type-ref]
  (let [model (nested-model descriptor type-ref)]
    (section (str header (type-label descriptor type-ref))
             (when model (property-lines descriptor model :response 0 0 #{(:name model)})))))

(defn- result-type
  "The single decoded body type of an operation's responses, the statuses of
   its bodiless responses, and whether bodies have several types."
  [{:keys [responses]}]
  (let [types (distinct (keep :type responses))]
    {:type (when (= 1 (count types)) (first types))
     :several? (< 1 (count types))
     :bodiless (vec (mapcat :status (remove :type responses)))}))

(defn- item-type
  "The item type at the paging :item-path of a page body type, or nil."
  [descriptor page-type item-path]
  (let [field (reduce (fn [type-ref wire]
                        (if-let [model (when (#{:ref :nullable} (:kind type-ref))
                                         (nested-model descriptor type-ref))]
                          (or (:type (some #(when (= wire (:wire %)) %) (:properties model)))
                              (reduced nil))
                          (reduced nil)))
                      page-type item-path)]
    (when (= :array (:kind field)) (:items field))))

(defn- result-section
  [descriptor operation kind]
  (let [{:keys [type several? bodiless]} (result-type operation)
        items (when type (item-type descriptor type (get-in operation [:paging :item-path])))]
    (case kind
      :invoke (cond
                type (str (model-section descriptor "Result (:kebab keys): " type)
                          (when (seq bodiless)
                            (str "\n  nil for status " (str/join ", " bodiless) ", which has no body.")))
                several? "\n\n  Result: one of several response body types."
                :else "\n\n  Result: nil; the response has no body.")
      :items (if items
               (model-section descriptor "Each item (:kebab keys): " items)
               "\n\n  Each item: a decoded page item.")
      :pages (str "\n\n  Each page: {:items [item ...], :continuation string or nil, :body "
                  (if type (type-label descriptor type) "decoded page") "}"
                  (when items
                    (subs (model-section descriptor "Item (:kebab keys): " items) 1))))))

(defn- docstring
  [descriptor op {:keys [docs http deprecated] :as operation} kind]
  (let [{:keys [required optional] :as request} (request-keys descriptor operation)]
    (str (or (not-empty docs) (str "Invokes " op "."))
         "\n\n  " (.toUpperCase (name (:method http)) Locale/ROOT) " " (:path http)
         (when deprecated "\n\n  Deprecated by the service.")
         "\n\n  Required request keys: " (pr-str (vec required))
         "\n  Optional request keys: " (pr-str (vec optional))
         "\n  Keys use the client's default :kebab style."
         (request-section descriptor request)
         (result-section descriptor operation kind)
         "\n\n  For full parameter details, and schemas with cloazure.malli, see"
         "\n  (cloazure.client/doc client " op ").")))

(defn- source-string
  [text]
  (str "\"" (str/join "\n" (for [line (str/split text #"\n" -1)
                                 :let [escaped (pr-str line)]]
                             (subs escaped 1 (dec (count escaped)))))
       "\""))

(defn- wrapper-source
  [descriptor op operation kind]
  (let [operation-name (name op)
        input (str "{:op " op " :request ")
        call (str "(az/" (name kind) " client " input)]
    (str "\n(clojure.core/defn ^{:cloazure.client/op " op " :cloazure.client/wrapper " kind
         (when (:deprecated operation) " :deprecated true")
         "} " operation-name "\n"
         "  " (source-string (docstring descriptor op operation kind)) "\n"
         "  ([client]\n"
         "   " call "{}}))\n"
         "  ([client request]\n"
         "   " call "request}))\n"
         "  ([client request opts]\n"
         "   " call "request :opts opts})))\n")))

(defn- namespace-source
  [descriptor namespace kind operations provenance]
  (str ";; Generated by cloazure.descriptor.facade.alpha; do not edit.\n"
       ";; " (pr-str provenance) "\n"
       "(ns " namespace "\n"
       "  (:refer-clojure :only [])\n"
       "  (:require [cloazure.client :as az]))\n"
       (apply str (map (fn [[op operation]] (wrapper-source descriptor op operation kind))
                       operations))))

(defn- sources
  [descriptor namespace resolution]
  (let [provenance (into (sorted-map :format-version format-version)
                         (select-keys resolution [:service :api-version :descriptors-repo :commit :sha256]))
        operations (sort-by key (:operations descriptor))
        paged (filter (fn [[_ {:keys [kind]}]] (#{:paging :lro-paging} kind)) operations)]
    (cond-> [[namespace (namespace-source descriptor namespace :invoke operations provenance)]]
      (seq paged) (into (for [kind [:items :pages]
                              :let [sibling (str namespace "." (name kind))]]
                          [sibling (namespace-source descriptor sibling kind paged provenance)])))))

(defn- validate!
  [{:keys [namespace source-root ref]}]
  (when-not (and (or (symbol? namespace) (string? namespace))
                 (re-matches #"[a-z][a-z0-9-]*(?:\.[a-z][a-z0-9-]*)*" (str namespace))
                 (string? source-root) (not (str/blank? source-root))
                 (string? ref) (not (str/blank? ref)))
    (descriptor-anomaly/fail! anomaly/incorrect :invalid-config
                              "Facade generation requires :namespace, :source-root, and a pinned :ref"
                              {:cloazure.descriptor/namespace namespace
                               :cloazure.descriptor/source-root source-root
                               :cloazure.descriptor/ref ref})))

(defn generate
  "Writes static :invoke wrappers, plus .items and .pages for declared paging,
   into a project's own source tree. Requires :service, :api-version, a pinned
   :ref (release tag or commit), :namespace (e.g. myapp.keyvault.v7-6) and
   :source-root. Accepts the resolver's :descriptors-repo, :mirror-url and
   :cache-dir options. Returns the resolved identity and the generated files."
  [{:keys [namespace source-root] :as args}]
  (validate! args)
  (let [{:keys [file service api-version] :as resolution} (resolve/fetch-file args)
        descriptor (load/from-file file)
        actual ((juxt :id :api-version) (:service descriptor))
        _ (when-not (= [service api-version] actual)
            (descriptor-anomaly/fail! anomaly/incorrect :descriptor-mismatch
                                      (str file " holds " (str/join " " actual) ", not " service " " api-version)
                                      {:cloazure.descriptor/service service
                                       :cloazure.descriptor/api-version api-version}))
        files (mapv (fn [[ns-name ^String source]]
                      (let [parts (str/split (str/replace ns-name "-" "_") #"\.")
                            target (apply io/file source-root
                                          (conj (pop parts) (str (peek parts) ".clj")))
                            bytes (.getBytes source StandardCharsets/UTF_8)
                            existing (cache/read-bytes target)
                            unchanged? (and existing (Arrays/equals ^bytes existing bytes))]
                        (when-not unchanged?
                          (cache/write! target bytes))
                        {:namespace (symbol ns-name) :file (str target)
                         :status (if unchanged? :unchanged :written)}))
                    (sources descriptor (str namespace) resolution))]
    (assoc (select-keys resolution [:service :api-version :descriptors-repo :ref :commit :sha256])
           :files files)))
