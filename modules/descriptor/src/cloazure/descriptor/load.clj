(ns cloazure.descriptor.load
  "Reads and indexes descriptor v1 JSON. Does not resolve services or compile TypeSpec."
  (:require [clojure.java.io :as io]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.descriptor.impl.anomaly :as descriptor-anomaly]
            [cloazure.descriptor.index :as index]
            [jsonista.core :as json])
  (:import (com.fasterxml.jackson.core JsonParser$Feature JsonProcessingException)
           (com.fasterxml.jackson.databind DeserializationFeature)
           (java.io File IOException)
           (java.nio.file AccessDeniedException Files InvalidPathException
                          NoSuchFileException OpenOption Path)))

(set! *warn-on-reflection* true)

(def ^:private no-open-options (make-array OpenOption 0))

(def ^:private mapper
  (doto (json/object-mapper {:bigdecimals true})
    (.configure JsonParser$Feature/STRICT_DUPLICATE_DETECTION true)
    (.configure DeserializationFeature/FAIL_ON_TRAILING_TOKENS true)))

(defn- invalid!
  [reason message details]
  (descriptor-anomaly/fail! anomaly/incorrect reason message details))

(defn- token
  [value]
  (when (some? value)
    (when-not (and (string? value) (seq value))
      (invalid! :invalid-shape "Expected a non-empty descriptor name or token"
                {:cloazure.descriptor/value value}))
    (keyword nil value)))

(defn- fields
  [node & fields]
  (when (some? node)
    (when-not (map? node)
      (invalid! :invalid-shape "Expected a descriptor object" {}))
    (into {}
          (keep (fn [field]
                  (let [[k f] (if (vector? field) field [field identity])]
                    (when-let [entry (find node (name k))]
                      [k (f (val entry))]))))
          fields)))

(defn- items
  [f]
  (fn [xs]
    (when-not (vector? xs)
      (invalid! :invalid-shape "Expected a descriptor array" {}))
    (mapv f xs)))

(defn- entries
  [key-f value-f]
  (fn [m]
    (when-not (map? m)
      (invalid! :invalid-shape "Expected a descriptor name table" {}))
    (into {} (map (fn [[k v]] [(key-f k) (value-f v)])) m)))

(defn- type-ref
  [node]
  (apply fields node [:kind token]
         (case (get node "kind")
           "ref" [[:name token]]
           "array" [[:items type-ref]]
           "dict" [[:values type-ref]]
           "union" [[:variants (items type-ref)]]
           "nullable" [[:type type-ref]]
           "string" [[:format token]]
           "bytes" [[:encoding token]]
           ("datetime" "duration") [[:encoding token] [:wire-type token]]
           "constant" [:value]
           [])))

(defn- param
  [node]
  (fields node [:name token] :wire [:in token] :required [:type type-ref]
          :docs :default :constant :client-param :header-prefix
          [:style #(fields % [:collection token] :allow-reserved)]))

(defn- operation-param
  [node]
  (if (and (true? (get node "client-param"))
           (not-every? #(contains? node %) ["wire" "in" "required" "type" "style"]))
    (fields node [:name token] :client-param)
    (param node)))

(defn- client
  [node]
  (fields node [:name token] [:parent token] :docs
          [:endpoint #(fields % :template [:params (items param)])]
          [:params (items param)] [:operations (items token)]))

(defn- body
  [node]
  (case (get node "mode")
    "param" (fields node [:mode token] :content-types
                    [:param #(fields % [:name token] :required [:type type-ref])])
    "spread" (fields node [:mode token] :content-types [:type type-ref])
    (fields node [:mode token])))

(defn- paging
  [node]
  (fields node :item-path :next-link-path [:next-link-op token]
          [:next-link-reinject (items token)]
          [:continuation
           #(fields % [:request-param token]
                    [:response (fn [response]
                                 (case (get response "in")
                                   "header" (fields response [:in token] :header)
                                   "body" (fields response [:in token] :path)
                                   (fields response [:in token])))])]))

(defn- response
  [node]
  (fields node :status :content-types [:type type-ref]
          [:headers (items #(fields % [:name token] :wire [:type type-ref] :header-prefix))]))

(defn- operation
  [node]
  (fields node [:name token] :wire [:client token] [:kind token] :docs :deprecated
          [:http #(fields % [:method token] :path)]
          [:params (items operation-param)] [:body body] [:responses (items response)]
          [:error #(fields % [:type type-ref])] [:paging paging]
          [:lro #(fields % [:final-state-via token] [:final-type type-ref] :result-path
                         [:polling (fn [polling] (fields polling :default-interval-ms))])]))

(defn- type-definition
  [node]
  (case (get node "kind")
    "model" (fields node [:kind token] [:name token] :docs
                    [:xml #(fields % :name)]
                    [:properties (items #(fields % [:name token] :wire [:type type-ref]
                                                 :required :read-only :docs
                                                 [:xml (fn [xml] (fields xml :name :attribute :unwrapped :item-name))]))]
                    [:additional-properties type-ref] [:base token]
                    [:discriminator #(fields % [:property token])] :discriminator-value
                    [:subtypes (entries identity token)])
    "enum" (fields node [:kind token] [:name token] :docs [:value-type token] :extensible
                   [:values (items #(fields % [:name token] :value :docs))])
    (fields node [:kind token] [:name token])))

(defn- auth
  [node]
  (case (get node "type")
    "oauth2" (fields node [:type token] :scopes)
    "api-key" (fields node [:type token] [:in token] :name)
    (fields node [:type token])))

(defn- file-share-operation [node]
  (let [op (operation node)]
    ;; Released File Share descriptors use "/" for some operations whose
    ;; endpoint is already the full file URL. FileREST rejects that slash.
    (if (and (= :file (:client op)) (= "/" (get-in op [:http :path])))
      (assoc-in op [:http :path] "")
      op)))

(defn- optional-property [type property]
  (update type :properties
          (fn [props] (mapv #(if (= property (:name %)) (assoc % :required false) %) props))))

(defn- file-share-types [types]
  (let [directory-properties? #(and (= :properties (:name %))
                                    (= {:kind :ref :name :FileProperty} (:type %)))]
    (cond-> types
      ;; FileREST only echoes Prefix when supplied in the list request.
      (:ListFilesAndDirectoriesSegmentResponse types)
      (update :ListFilesAndDirectoriesSegmentResponse optional-property :prefix)

      ;; The released descriptor reuses FileProperty for directories,
      ;; but only file entries report Content-Length.
      (and (:FileProperty types) (some directory-properties? (get-in types [:DirectoryItem :properties])))
      (-> (assoc :DirectoryProperty (-> (:FileProperty types)
                                        (assoc :name :DirectoryProperty)
                                        (optional-property :content-length)))
          (update-in [:DirectoryItem :properties]
                     (fn [props]
                       (mapv #(if (directory-properties? %)
                                (assoc-in % [:type :name] :DirectoryProperty)
                                %)
                             props)))))))

(defn- data-lake-types [types]
  ;; DFS can send these PathItem values as JSON strings, not just scalars.
  (cond-> types
    (:PathItem types)
    (update-in [:PathItem :properties]
               (fn [props]
                 (mapv #(if (#{["isDirectory" :boolean] ["contentLength" :int64]}
                             [(:wire %) (get-in % [:type :kind])])
                          (assoc % :text-wire? true)
                          %)
                       props)))))

(defn- normalize
  [node]
  (let [version (get node "descriptor-version")]
    (when-not (and (number? version) (== 1 version))
      (invalid! :unsupported-version "Expected descriptor-version 1"
                {:cloazure.descriptor/path [:descriptor-version]
                 :cloazure.descriptor/value version})))
  (let [service-id (get-in node ["service" "id"])
        file-share? (= "storage.file-share" service-id)
        normalize-types (entries token type-definition)]
    (fields node :descriptor-version
            [:provenance #(fields % :spec-repo :spec-commit :spec-directory
                                  :typespec-compiler :tcgc :emitter
                                  [:overlay (fn [overlay] (fields overlay :path :git-blob))])]
            [:service #(fields % :id :title :api-version :api-versions :resource-provider-namespace :docs)]
            [:auth (items auth)] [:clients (entries token client)]
            [:operations (entries token (if file-share? file-share-operation operation))]
            [:types (case service-id
                      "storage.file-share" (comp file-share-types normalize-types)
                      "storage.datalake" (comp data-lake-types normalize-types)
                      normalize-types)])))

(defn- read-error
  [source category reason message cause]
  (descriptor-anomaly/exception category reason message {:cloazure.descriptor/source source} cause))

(defn- descriptor-view
  [{:keys [clients operations] :as descriptor}]
  (letfn [(navigable-client [client]
            (with-meta client
              {'clojure.core.protocols/nav
               (fn [_ k v]
                 (case k
                   :parent (if-let [parent (get clients v)] (navigable-client parent) v)
                   :operations (if (vector? v)
                                 (with-meta v
                                   {'clojure.core.protocols/nav (fn [_ _ op] (get operations op op))})
                                 v)
                   v))}))]
    (assoc (dissoc descriptor :cloazure/index) :clients (update-vals clients navigable-client))))

(defn- load-source
  [source read-json]
  (try
    (let [descriptor (normalize (read-json))]
      (with-meta (assoc descriptor :cloazure/index (index/build descriptor))
        {'clojure.core.protocols/datafy descriptor-view}))
    (catch JsonProcessingException e
      (throw (read-error source anomaly/incorrect :invalid-json
                         (str "Invalid descriptor JSON: " (.getOriginalMessage e)) e)))
    (catch NoSuchFileException e
      (throw (read-error source anomaly/not-found :not-found "Descriptor file not found" e)))
    (catch AccessDeniedException e
      (throw (read-error source anomaly/forbidden :read-failed "Descriptor file access denied" e)))
    (catch InvalidPathException e
      (throw (read-error source anomaly/incorrect :invalid-source "Invalid descriptor file path" e)))
    (catch IOException e
      (throw (read-error source anomaly/fault :read-failed "Could not read descriptor" e)))
    (catch clojure.lang.ExceptionInfo e
      (throw (ex-info (ex-message e)
                      (assoc (ex-data e)
                             :cloazure.descriptor/source source
                             :cognitect.anomalies/message (ex-message e))
                      e)))))

(defn from-string
  "Loads v1 JSON text and returns a normalized descriptor with :cloazure/index."
  [text]
  (load-source :string
               #(do
                  (when-not (string? text)
                    (invalid! :invalid-source "Expected descriptor JSON text" {}))
                  (json/read-value text mapper))))

(defn from-file
  "Loads a v1 JSON file from a path string, java.io.File or java.nio.file.Path."
  [file]
  (load-source {:file (str file)}
               #(let [^Path path (cond
                                   (instance? Path file) file
                                   (instance? File file) (.toPath ^File file)
                                   (string? file) (.toPath (io/file file))
                                   :else (invalid! :invalid-source "Expected a descriptor file path" {}))]
                  (with-open [in (Files/newInputStream path no-open-options)]
                    (json/read-value in mapper)))))

(defn from-resource
  "Loads v1 JSON from a named classpath resource, including resources in JARs."
  [resource-name]
  (load-source {:resource resource-name}
               #(do
                  (when-not (and (string? resource-name) (seq resource-name))
                    (invalid! :invalid-source "Expected a descriptor resource name" {}))
                  (if-let [resource (io/resource resource-name)]
                    (with-open [in (io/input-stream resource)]
                      (json/read-value in mapper))
                    (descriptor-anomaly/fail! anomaly/not-found :not-found "Descriptor resource not found")))))
