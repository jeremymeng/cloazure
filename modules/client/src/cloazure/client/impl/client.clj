(ns cloazure.client.impl.client
  (:require [clojure.core.protocols :as data]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [cloazure.client.impl.doc :as docs]
            [cloazure.client.impl.pipeline :as pipeline]
            [cloazure.core.anomaly :as anomaly :refer [check-keys! incorrect!]]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.http :as core-http]
            [cloazure.core.policies.logging :as logging]
            [cloazure.core.suggest :as suggest]
            [cloazure.core.util :as util])
  (:import (clojure.lang ILookup)
           (java.io Writer)))

(set! *warn-on-reflection* true)

(def ^:private client-keys
  #{:descriptor :client :endpoint :params :api-version :credential :scopes :tenant-id
    :api-key-header :insecure-allow-credential-with-http? :pipeline :opts})

(def ^:private descriptor-keys
  #{:descriptor :client :endpoint :params})

(def ^:private opt-keys
  #{:return :throw? :keys :validate :timeout-ms :try-timeout-ms :cancel :headers})

(defn wire-name
  "Normalizes a string or unqualified keyword used as an HTTP field name."
  [k what]
  (cond
    (string? k) k
    (simple-keyword? k) (name k)
    :else (incorrect! (str what " names must be strings or unqualified keywords"))))

(defn wire-headers
  "Validates and normalizes header names to lower-case wire strings."
  [headers]
  (when-not (or (nil? headers) (and (map? headers) (every? string? (vals headers))))
    (incorrect! ":headers must be a map of header names to strings"))
  (into {} (map (fn [[k v]] [(util/lower-case (wire-name k "Header")) v])) headers))

(defn- check-opts!
  "Validates an :opts map (architecture section 7) and returns it with
   :headers normalized to lower-case string names."
  [opts]
  (check-keys! opts opt-keys ":opts")
  (anomaly/check-options! opts [[:return #{:body :response :raw} ":return must be :body, :response or :raw"]
                                [:throw? boolean? ":throw? must be a boolean"]
                                [:keys #{:kebab :wire} ":keys must be :kebab or :wire"]
                                [:validate #{:request :response :both} ":validate must be nil, :request, :response or :both"]
                                [:timeout-ms pos-int? ":timeout-ms must be a positive integer"]
                                [:try-timeout-ms pos-int? ":try-timeout-ms must be a positive integer"]
                                [:cancel cancel/token? ":cancel must be a cloazure.core.cancel token"]])
  (cond-> opts
    (some? (:headers opts)) (update :headers wire-headers)))

(defn call-opts
  "Client :opts with per-call opts merged over them (headers merged too)."
  [client opts]
  (let [opts (check-opts! opts)]
    (assoc (merge (:opts client) opts)
           :headers (merge (get-in client [:opts :headers]) (:headers opts)))))

(declare client-data describe)

(deftype Client [view send]
  ILookup
  (valAt [_ k] (get view k))
  (valAt [_ k not-found] (get view k not-found))
  data/Datafiable
  (datafy [this] (client-data this))
  Object
  (toString [this] (describe this)))

(defn- safe-endpoint [endpoint]
  (when endpoint (logging/sanitized-url {:url endpoint} #{})))

(defn- describe
  [c]
  (str "#<cloazure.client.Client "
       (if-let [d (:descriptor c)]
         (str (get-in d [:service :id]) " " (get-in d [:service :api-version]) " " (:client-name c))
         (or (safe-endpoint (:endpoint c)) "(no endpoint)"))
       ">"))

(defmethod print-method Client [c ^Writer w] (.write w (str c)))

(defmethod pprint/simple-dispatch Client [c] (print (str c)))

(defn- with-client-fields [^Client client & fields]
  (Client. (apply assoc (.-view client) fields) (.-send client)))

(defn client?
  "Identifies a client handle rather than an arbitrary lookup value."
  [x]
  (instance? Client x))

(defn check-client!
  "Rejects values that did not come from the client implementation."
  [c]
  (when-not (client? c)
    (incorrect! "Expected a client from cloazure.client/client")))

(defn check-descriptor-client!
  "Requires a bound descriptor for operations that need one."
  [c]
  (check-client! c)
  (when-not (:descriptor c)
    (incorrect! "This client has no descriptor; use request, or create it with :descriptor or with-descriptor")))

(defn- client-param-values
  "Client parameter bindings keyed by parameter name, from :endpoint and
   :params (which also accepts endpoint parameters). :endpoint may be a
   string when the endpoint template has exactly one parameter."
  [descriptor client-name scope existing endpoint params]
  (let [ep-params (docs/endpoint-params descriptor client-name)
        endpoint (cond
                   (nil? endpoint) {}
                   (map? endpoint) endpoint
                   (string? endpoint)
                   (if (= 1 (count ep-params))
                     {(:name (first ep-params)) endpoint}
                     (incorrect! (str "The endpoint template has " (count ep-params)
                                      " parameters; pass :endpoint as a map keyed by parameter name")))
                   :else (incorrect! ":endpoint must be a string or a map"))
        _ (when-not (or (nil? params) (map? params))
            (incorrect! ":params must be a map keyed by client parameter name"))
        known-endpoint (into #{} (comp (mapcat #(docs/endpoint-params descriptor %)) (map :name)) scope)
        known-params (into #{} (comp (mapcat #(get-in descriptor [:clients % :params])) (map :name)) scope)]
    (doseq [k (keys endpoint)]
      (when-not (contains? known-endpoint k)
        (let [suggestions (suggest/suggestions k known-endpoint)]
          (incorrect! (str "Unknown endpoint parameter " (pr-str k) (suggest/hint suggestions))
                      (merge {:cloazure.client/endpoint-params (vec (sort known-endpoint))}
                             (suggest/data suggestions))))))
    (doseq [k (keys params)]
      (when-not (or (contains? known-params k) (contains? known-endpoint k))
        (let [known (vec (sort (into known-params known-endpoint)))
              suggestions (suggest/suggestions k known)]
          (incorrect! (str "Unknown client parameter " (pr-str k) (suggest/hint suggestions))
                      (merge {:cloazure.client/client-params known} (suggest/data suggestions))))))
    (let [values (merge existing endpoint params)]
      (doseq [{:keys [name required] :as param} ep-params]
        (when (and required (nil? (get values name)) (not (contains? param :default)))
          (incorrect! (str "Missing required endpoint parameter " name))))
      {:values (into {} (remove (comp nil? val)) values)
       :known-params known-params})))

(defn- expanded-endpoint
  "The client's endpoint template with its bound (or default) string
   parameters substituted raw, or nil when one is missing or not a string."
  [descriptor client-name values]
  (let [{:keys [template params]} (get-in descriptor [:clients client-name :endpoint])
        by-wire (into {} (map (juxt :wire identity)) params)
        missing (volatile! false)
        url (str/replace (str template) #"\{([^{}]+)\}"
                         (fn [[_ wire]]
                           (let [param (get by-wire wire)
                                 v (if (contains? values (:name param))
                                     (get values (:name param))
                                     (:default param))]
                             (if (string? v) v (do (vreset! missing true) "")))))]
    (when-not @missing url)))

(defn- bind-descriptor
  [base {:keys [descriptor endpoint params] :as options}]
  (when-not (and (map? descriptor) (map? (:cloazure/index descriptor)))
    (incorrect! ":descriptor must be a descriptor from cloazure.descriptor.load"))
  (let [client-name (docs/root-client descriptor (:client options))
        subtree (docs/client-subtree descriptor client-name)
        {:keys [values known-params]} (client-param-values descriptor client-name subtree nil endpoint params)
        values (cond-> values
                 (and (:api-version base) (contains? known-params :api-version)
                      (not (contains? values :api-version)))
                 (assoc :api-version (:api-version base)))]
    (with-client-fields base
      :descriptor descriptor
      :client-name client-name
      :operations (into #{} (mapcat #(get-in descriptor [:clients % :operations])) subtree)
      :client-params values
      :endpoint (or (expanded-endpoint descriptor client-name values) (:endpoint base)))))

(defn client
  "Builds a pipeline and optionally binds the requested descriptor client."
  [options]
  (check-keys! options client-keys "client option")
  (let [{:keys [descriptor endpoint api-version opts] pipeline-opts :pipeline} options]
    (when-not descriptor
      (when-let [k (some #(when (contains? options %) %) [:client :params])]
        (incorrect! (str k " needs a :descriptor")))
      (when-not (or (nil? endpoint) (core-http/http-url? endpoint))
        (incorrect! ":endpoint must be an absolute http(s) URL string")))
    (when-not (or (nil? api-version) (string? api-version))
      (incorrect! ":api-version must be a string"))
    (when (and descriptor (not (and (map? descriptor) (map? (:cloazure/index descriptor)))))
      (incorrect! ":descriptor must be a descriptor from cloazure.descriptor.load"))
    (let [opts (check-opts! opts)
          {:keys [entries send]} (pipeline/assemble-pipeline descriptor pipeline-opts (pipeline/auth-entry descriptor options))
          base (Client. {:endpoint (when (string? endpoint) endpoint)
                         :api-version api-version
                         :opts (or opts {})
                         :pipeline entries
                         :descriptor nil :client-name nil :operations nil :client-params nil}
                        send)]
      (if descriptor
        (bind-descriptor base (select-keys options descriptor-keys))
        base))))

(defn with-descriptor
  "Binds a descriptor without rebuilding the pipeline."
  [client options]
  (check-client! client)
  (check-keys! options descriptor-keys "with-descriptor option")
  (let [options (cond-> options
                  (and (not (contains? options :endpoint)) (:endpoint client))
                  (assoc :endpoint (:endpoint client)))]
    (bind-descriptor client options)))

(defn with-defaults
  "Rebinds parameters in the current client scope without changing it."
  [client params]
  (check-descriptor-client! client)
  (let [{:keys [descriptor client-name client-params endpoint]} client
        ancestors (rest (take-while some? (iterate #(get-in descriptor [:clients % :parent]) client-name)))
        scope (concat (docs/client-subtree descriptor client-name) ancestors)
        {:keys [values]} (client-param-values descriptor client-name scope client-params nil params)]
    (with-client-fields client
      :client-params values
      :endpoint (or (expanded-endpoint descriptor client-name values) endpoint))))

(defn sub-client
  "Derives a client with the selected subtree's operations and endpoint."
  [client client-name]
  (check-descriptor-client! client)
  (let [{:keys [descriptor client-params]} client
        subtree (docs/client-subtree descriptor (:client-name client))
        requested (if (string? client-name) (keyword client-name) client-name)]
    (when-not (some #{requested} subtree)
      (let [suggestions (suggest/suggestions requested (docs/sub-clients client))]
        (incorrect! (str "Unknown sub-client " (pr-str client-name) " of " (pr-str (:client-name client))
                         (suggest/hint suggestions))
                    (merge {:cloazure.client/sub-clients (docs/sub-clients client)} (suggest/data suggestions)))))
    (with-client-fields client
      :client-name requested
      :operations (into #{} (mapcat #(get-in descriptor [:clients % :operations]))
                        (docs/client-subtree descriptor requested))
      :endpoint (or (expanded-endpoint descriptor requested client-params) (:endpoint client)))))

(defn- client-data [client]
  (let [{:keys [endpoint api-version descriptor client-params]} client
        service (:service descriptor)]
    {:service (:id service)
     :endpoint (safe-endpoint endpoint)
     :api-version (or (:api-version client-params) api-version (:api-version service))
     :operations (if descriptor
                   (with-meta (docs/ops client)
                     {'clojure.core.protocols/nav (fn [_ _ op] (docs/doc client op))})
                   [])
     :sub-clients (if descriptor
                    (with-meta (docs/sub-clients client)
                      {'clojure.core.protocols/nav (fn [_ _ k] (sub-client client k))})
                    [])}))

(defn dispatch
  "Sends an already prepared wire request through the client's pipeline."
  [^Client client wire]
  ((.-send client) wire))
