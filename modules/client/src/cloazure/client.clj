(ns cloazure.client
  "cloazure-client: a generic Azure ServiceClient (docs/architecture.md
  section 7, ADR 0021), in two layers.

  The base layer needs no descriptor. It is an HTTP client with the standard
  Azure pipeline (telemetry, request id, retry, optional redirects, bearer
  auth, logging) and raw requests:

    (def arm (client {:endpoint    \"https://management.azure.com\"
                      :credential  (identity/default-credential)
                      :scopes      [\"https://management.azure.com/.default\"]
                      :api-version \"2022-12-01\"}))
    (request arm {:method :get :path \"/subscriptions\"})  ; => {\"value\" [...]}
    (request-async arm {...})                             ; CompletableFuture

  The descriptor layer adds operations from a TypeSpec service descriptor
  (cloazure.descriptor.load), sent through the same pipeline and request
  path:

    (def kv (client {:descriptor (load/from-resource \"...\")
                     :endpoint   \"https://myvault.vault.azure.net\"
                     :credential (identity/default-credential)}))
    (ops kv)                                            ; => [:get-secret ...]
    (doc kv :get-secret)                                ; => docs as data
    (invoke kv {:op :get-secret :request {:secret-name \"foo\"}})
    (invoke-async kv {:op :get-secret :request {...}})  ; CompletableFuture
    (items kv {:op :get-secrets})                       ; lazy seq of items
    (pages kv {:op :get-secrets})                       ; lazy seq of pages
    @(begin arm {:op :resource-groups-delete :request {...}}) ; LRO result
    (sub-client kv :deleted-secrets)                    ; one operation group
    (defservice kv-ops kv)                              ; kv-ops/get-secret etc.

  Operations are encoded and decoded by cloazure.descriptor.codec. Error
  responses become ex-info from cloazure.core.errors. Paging uses
  cloazure.core.paging (ADR 0023) and LROs cloazure.core.lro (ADR 0024).
  defservice lives in cloazure.client.defservice (ADR 0026)."
  (:require [clojure.core.protocols :as data]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [cloazure.client.lro :as client-lro]
            [cloazure.client.paging :as client-paging]
            [cloazure.core.anomaly :as anomaly :refer [check-keys! fail! incorrect!]]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.errors :as errors]
            [cloazure.core.future :as future]
            [cloazure.core.http :as core-http]
            [cloazure.core.lro :as core-lro]
            [cloazure.core.paging :as core-paging]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.api-key :as api-key]
            [cloazure.core.policies.bearer-token :as bearer]
            [cloazure.core.policies.logging :as logging]
            [cloazure.core.policies.redirect :as redirect]
            [cloazure.core.policies.request-id :as request-id]
            [cloazure.core.policies.retry :as retry]
            [cloazure.core.policies.user-agent :as user-agent]
            [cloazure.core.serde.body :as body]
            [cloazure.core.serde.json :as json]
            [cloazure.core.util :as util]
            [cloazure.descriptor.codec :as codec]
            [cloazure.http.jdk :as http])
  (:import (clojure.lang ExceptionInfo ILookup IObj)
           (java.io InputStream Writer)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

;; Options ---------------------------------------------------------------------

(def ^:private client-keys
  #{:descriptor :client :endpoint :params :api-version :credential :scopes :tenant-id
    :api-key-header :insecure-allow-credential-with-http? :pipeline :opts})

(def ^:private descriptor-keys
  #{:descriptor :client :endpoint :params})

(def ^:private pipeline-keys
  #{:retry :logging :redirect :tracing :policies :transport})

(def ^:private opt-keys
  #{:return :throw? :keys :validate :timeout-ms :try-timeout-ms :cancel :headers})

(defn- wire-name
  [k what]
  (cond
    (string? k) k
    (simple-keyword? k) (name k)
    :else (incorrect! (str what " names must be strings or unqualified keywords"))))

(defn- wire-headers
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

(defn- call-opts
  "Client :opts with per-call opts merged over them (headers merged too)."
  [client opts]
  (let [opts (check-opts! opts)]
    (assoc (merge (:opts client) opts)
           :headers (merge (get-in client [:opts :headers]) (:headers opts)))))

;; Client ----------------------------------------------------------------------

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
  "True if x was returned by `client`."
  [x]
  (instance? Client x))

(defn- check-client!
  [c]
  (when-not (client? c)
    (incorrect! "Expected a client from cloazure.client/client")))

(defn- check-descriptor-client!
  [c]
  (check-client! c)
  (when-not (:descriptor c)
    (incorrect! "This client has no descriptor; use request, or create it with :descriptor or with-descriptor")))

(def ^:private default-transport
  (delay (http/http-client)))

(def ^:private version
  (delay (util/module-version "cloazure-client")))

(def ^:private http-token #"[!#$%&'*+.^_`|~0-9A-Za-z-]+")

(defn- user-agent-entry
  [descriptor]
  (let [id (get-in descriptor [:service :id])
        package (if (and (string? id) (re-matches http-token id)) id "client")
        ver (if (re-matches http-token @version) @version "dev")]
    {:name :user-agent :policy (user-agent/user-agent-policy package ver)}))

(defn- unsupported-key-location!
  []
  (fail! anomaly/unsupported "Only header API-key authentication is supported" nil))

(defn- auth-entry
  [descriptor {:keys [credential scopes tenant-id api-key-header insecure-allow-credential-with-http?] :as options}]
  (let [{keys-auth :api-key oauth :oauth2 :as schemes} (group-by :type (:auth descriptor))
        header-auth (filter #(= :header (:in %)) keys-auth)
        anonymous? (or (empty? schemes) (contains? schemes :none))
        key? (credential/key-credential? credential)
        policy-options {:insecure-allow-credential-with-http? insecure-allow-credential-with-http?}]
    (anomaly/check-options! options
                            [[:tenant-id string? ":tenant-id must be a string"]
                             [:insecure-allow-credential-with-http? boolean?
                              ":insecure-allow-credential-with-http? must be a boolean"]])
    (when (and (some? api-key-header) (not key?))
      (incorrect! ":api-key-header requires an API-key :credential"))
    (cond
      key?
      (do
        (when-not (seq keys-auth)
          (incorrect! "An API-key :credential needs an API-key descriptor"))
        (when-not (seq header-auth)
          (unsupported-key-location!))
        (when (or (some? scopes) (some? tenant-id))
          (incorrect! ":scopes and :tenant-id are only for a token :credential"))
        (when (and (nil? api-key-header) (> (count header-auth) 1))
          (incorrect! "The descriptor declares multiple API-key headers; pass :api-key-header"))
        {:name :auth
         :policy (api-key/api-key-policy credential
                                         (assoc policy-options :header (if (nil? api-key-header)
                                                                         (:name (first header-auth))
                                                                         api-key-header)))})

      (credential/token-credential? credential)
      (let [scopes (or scopes (:scopes (first oauth)))]
        (when (and (seq keys-auth) (empty? oauth) (not anonymous?))
          (incorrect! "This service needs an API-key :credential, not a token credential"))
        (when-not (and (sequential? scopes) (seq scopes))
          (incorrect! (if descriptor
                        "The descriptor declares no oauth2 scopes; pass :scopes"
                        "A :credential needs :scopes, e.g. [\"https://management.azure.com/.default\"]")))
        {:name :auth
         :policy (bearer/bearer-token-policy credential (assoc policy-options :scopes (vec scopes) :tenant-id tenant-id))})

      (some? credential)
      (incorrect! ":credential must be a TokenCredential or a KeyCredential")

      anonymous? nil

      (and (seq oauth) (seq header-auth))
      (incorrect! "This service needs a token or API-key :credential")

      (seq oauth)
      (incorrect! "This service needs a :credential (for example cloazure.identity/default-credential)")

      (seq header-auth)
      (incorrect! "This service needs an API-key :credential (cloazure.core.credential/key-credential)")

      (seq keys-auth) (unsupported-key-location!)

      :else (fail! anomaly/unsupported "Unsupported descriptor authentication scheme" nil))))

(defn- assemble-pipeline
  [descriptor pipeline-opts auth]
  (check-keys! pipeline-opts pipeline-keys ":pipeline")
  (let [{retry-opts :retry logging-opts :logging redirect? :redirect tracing :tracing
         :keys [policies transport]} pipeline-opts]
    (doseq [[k v] [[:retry retry-opts] [:logging logging-opts]]]
      (when-not (or (nil? v) (false? v) (map? v))
        (incorrect! (str ":pipeline " k " must be an options map or false"))))
    (when-not (or (nil? redirect?) (boolean? redirect?))
      (incorrect! ":pipeline :redirect must be a boolean"))
    (when-not (or (nil? tracing) (false? tracing)
                  (and (map? tracing) (every? #{:operation :attempt} (keys tracing))
                       (every? ifn? (vals tracing))))
      (incorrect! (str ":pipeline :tracing must be false or a map of :operation and :attempt "
                       "policies, e.g. from cloazure.otel/tracing")))
    (when-not (or (nil? policies) (sequential? policies))
      (incorrect! ":pipeline :policies must be a vector of {:name :position :policy} entries"))
    (let [{operation-policy :operation attempt-policy :attempt} (when (map? tracing) tracing)
          sdk (cond-> {:user-agent (user-agent-entry descriptor)
                       :request-id {:name :request-id :policy (request-id/request-id-policy)}}
                (not (false? retry-opts))
                (assoc :retry {:name :retry :policy (retry/retry-policy (or retry-opts {}))})
                redirect? (assoc :redirect {:name :redirect :policy (redirect/redirect-policy)})
                auth (assoc :auth auth)
                attempt-policy (assoc :tracing {:name :tracing :policy attempt-policy})
                (not (false? logging-opts))
                (assoc :logging {:name :logging :policy (logging/logging-policy (or logging-opts {}))}))
          ;; The operation span wraps retries, so it leads the per-call slot,
          ;; after request-id has set x-ms-client-request-id.
          entries (pipeline/assemble sdk (cond->> (vec policies)
                                           operation-policy
                                           (into [{:name :tracing-operation :position :per-call
                                                   :policy operation-policy}])))]
      {:entries entries
       :send (pipeline/build-pipeline entries (or transport @default-transport))})))

;; Descriptor binding ------------------------------------------------------------

(defn- root-client
  [descriptor requested]
  (let [{:keys [roots]} (get-in descriptor [:cloazure/index :client-tree])]
    (cond
      requested (if (contains? (:clients descriptor) requested)
                  requested
                  (incorrect! (str "Unknown client " (pr-str requested))
                              {:cloazure.client/clients (vec (sort (keys (:clients descriptor))))}))
      (= 1 (count roots)) (first roots)
      :else (incorrect! "The descriptor has several root clients; pass :client"
                        {:cloazure.client/clients roots}))))

(defn- client-subtree
  "Names of a client and its descendants, the client first."
  [descriptor client-name]
  (let [children (get-in descriptor [:cloazure/index :client-tree :children])]
    (loop [todo [client-name] out []]
      (if-let [c (first todo)]
        (recur (into (subvec todo 1) (get children c)) (conj out c))
        out))))

(defn- endpoint-params
  [descriptor client-name]
  (get-in descriptor [:clients client-name :endpoint :params]))

(defn- client-param-values
  "Client parameter bindings keyed by parameter name, from :endpoint and
   :params (which also accepts endpoint parameters). :endpoint may be a
   string when the endpoint template has exactly one parameter."
  [descriptor client-name scope existing endpoint params]
  (let [ep-params (endpoint-params descriptor client-name)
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
        known-endpoint (into #{} (comp (mapcat #(endpoint-params descriptor %)) (map :name)) scope)
        known-params (into #{} (comp (mapcat #(get-in descriptor [:clients % :params])) (map :name)) scope)]
    (doseq [k (keys endpoint)]
      (when-not (contains? known-endpoint k)
        (incorrect! (str "Unknown endpoint parameter " (pr-str k))
                    {:cloazure.client/endpoint-params (vec (sort known-endpoint))})))
    (doseq [k (keys params)]
      (when-not (or (contains? known-params k) (contains? known-endpoint k))
        (incorrect! (str "Unknown client parameter " (pr-str k))
                    {:cloazure.client/client-params (vec (sort (into known-params known-endpoint)))})))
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
  (let [client-name (root-client descriptor (:client options))
        subtree (client-subtree descriptor client-name)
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
  "Creates a client. Options:

     :endpoint     base URL string for `request` paths. With a descriptor,
                   endpoint parameter values keyed by parameter name, or a
                   string when the endpoint template has one parameter.
     :api-version  added as the api-version query parameter of `request`s
                   that don't set it, and the default for a descriptor's
                   :api-version client parameter
     :credential   a TokenCredential or a key-credential from
                   cloazure.core.credential; its type selects the scheme
                   when a descriptor supports both. No implicit default.
     :api-key-header overrides a descriptor's API-key header name
     :insecure-allow-credential-with-http? allow clear-text credentials on HTTP
                   (false by default; use only with trusted endpoints)
     :scopes       token scopes; required with a token credential unless the
                   descriptor declares oauth2 scopes
     :tenant-id    tenant passed to the credential
     :pipeline     {:retry     retry-policy options, or false to disable
                    :logging   logging-policy options, or false to disable
                    :redirect  true to follow redirects (off by default)
                    :tracing   {:operation policy :attempt policy}, e.g.
                               from cloazure.otel/tracing (off by default).
                               :attempt fills the :tracing slot; :operation
                               leads the :per-call slot as :tracing-operation
                    :policies  user {:name :position :policy} entries
                    :transport an HttpClient or send function; defaults to a
                               shared cloazure.http.jdk client}
     :opts         default per-call options (see `request` and `invoke`)

   Descriptor layer (optional):
     :descriptor   a descriptor from cloazure.descriptor.load; enables `ops`,
                   `doc`, `invoke` and `invoke-async`. A credential is then
                   required when the descriptor declares auth but not :none.
     :client       the descriptor client (keyword); defaults to the only root
     :params       client parameters keyed by name, e.g. :subscription-id
                   (endpoint parameters are accepted here too). Each request
                   may override any client parameter; unset ones fall back to
                   the descriptor default.

   The pipeline is assembled once (cloazure.core.pipeline/assemble) and
   available via read-only :pipeline lookup. A client is not a map; use
   `with-descriptor`, `with-defaults` or `sub-client` to derive one.
   The caller owns an explicitly supplied transport; clients never close it.
   Invalid options throw an incorrect anomaly."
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
          {:keys [entries send]} (assemble-pipeline descriptor pipeline-opts (auth-entry descriptor options))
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
  "Returns client with a descriptor bound, keeping its pipeline (including
   its auth policy and scopes). options are :descriptor (required),
   :client, :endpoint and :params, as for `client`. Without :endpoint, the
   client's base URL fills the descriptor's single endpoint parameter."
  [client options]
  (check-client! client)
  (check-keys! options descriptor-keys "with-descriptor option")
  (let [options (cond-> options
                  (and (not (contains? options :endpoint)) (:endpoint client))
                  (assoc :endpoint (:endpoint client)))]
    (bind-descriptor client options)))

(defn with-defaults
  "Returns a descriptor client with `params` merged over its current client
   parameter bindings, including endpoint parameters. An explicit nil
   clears a binding (a required endpoint parameter still needs a value or a
   descriptor default). Per-request parameters take precedence. The
   original client, operation scope, pipeline and call options are unchanged."
  [client params]
  (check-descriptor-client! client)
  (let [{:keys [descriptor client-name client-params endpoint]} client
        ancestors (rest (take-while some? (iterate #(get-in descriptor [:clients % :parent]) client-name)))
        scope (concat (client-subtree descriptor client-name) ancestors)
        {:keys [values]} (client-param-values descriptor client-name scope client-params nil params)]
    (with-client-fields client
      :client-params values
      :endpoint (or (expanded-endpoint descriptor client-name values) endpoint))))

(defn sub-client
  "Narrows a descriptor client to one of its sub-clients (a TCGC operation
   group, descriptor spec section 3): `ops`, `doc`, `example`, `invoke` and paging then
   see only that sub-client's operations and its own sub-clients'. The
   result shares the pipeline, client parameters and :opts. client-name is
   a keyword (or string) naming the client itself or a descendant; anything
   else throws an incorrect anomaly listing the candidates.

     (ops (sub-client kv :deleted-secrets))  ; => [:get-deleted-secret]"
  [client client-name]
  (check-descriptor-client! client)
  (let [{:keys [descriptor client-params]} client
        subtree (client-subtree descriptor (:client-name client))
        requested (if (string? client-name) (keyword client-name) client-name)]
    (when-not (some #{requested} subtree)
      (incorrect! (str "Unknown sub-client " (pr-str client-name) " of " (pr-str (:client-name client)))
                  {:cloazure.client/sub-clients (vec (sort (rest subtree)))}))
    (with-client-fields client
      :client-name requested
      :operations (into #{} (mapcat #(get-in descriptor [:clients % :operations]))
                        (client-subtree descriptor requested))
      :endpoint (or (expanded-endpoint descriptor requested client-params) (:endpoint client)))))

(declare doc ops)

(defn- client-data [client]
  (let [{:keys [endpoint api-version descriptor client-name client-params]} client
        service (:service descriptor)]
    {:service (:id service)
     :endpoint (safe-endpoint endpoint)
     :api-version (or (:api-version client-params) api-version (:api-version service))
     :operations (if descriptor
                   (with-meta (ops client)
                     {'clojure.core.protocols/nav (fn [_ _ op] (doc client op))})
                   [])
     :sub-clients (if descriptor
                    (with-meta (vec (sort (rest (client-subtree descriptor client-name))))
                      {'clojure.core.protocols/nav (fn [_ _ k] (sub-client client k))})
                    [])}))

(defmacro defservice
  "Interns one function var per operation of a descriptor client into the
   namespace ns-sym (created when missing), so that

     (defservice kv-ops kv)
     (kv-ops/get-secret {:secret-name \"foo\"})

   is (invoke kv {:op :get-secret :request {:secret-name \"foo\"}}). See
   cloazure.client.defservice/defservice for details."
  [ns-sym client-expr]
  (require 'cloazure.client.defservice)
  `(cloazure.client.defservice/intern-ops! '~ns-sym ~client-expr))

;; The request path --------------------------------------------------------------

(defn- join-url
  "Joins a base URL and path with exactly one slash between them."
  [^String endpoint ^String path]
  (let [slash-end? (str/ends-with? endpoint "/")
        slash-start? (str/starts-with? path "/")]
    (cond
      (= "" path) endpoint
      (and slash-end? slash-start?) (str endpoint (subs path 1))
      (or slash-end? slash-start?) (str endpoint path)
      :else (str endpoint "/" path))))

(defn- operation-ctx
  "The [:cloazure/ctx :operation] identity of descriptor operation op, read by
   tracing policies (ADR 0027). It carries the descriptor's
   :resource-provider-namespace, when it has one (ADR 0028)."
  [client op]
  (let [{:keys [descriptor]} client
        rp-namespace (get-in descriptor [:service :resource-provider-namespace])]
    (cond-> {:service (get-in descriptor [:service :id])
             :client (get-in descriptor [:operations op :client])
             :op op}
      rp-namespace (assoc :resource-provider-namespace rp-namespace))))

(defn- with-ctx
  ([wire opts] (with-ctx wire opts nil))
  ([wire opts operation]
   (let [ctx (cond-> (into {} (remove (comp nil? val)) (select-keys opts [:cancel :timeout-ms :try-timeout-ms]))
               operation (assoc :operation operation))]
     (cond-> (update wire :headers merge (:headers opts))
       (seq ctx) (assoc :cloazure/ctx ctx)))))

(defn- send-async
  "The single request path: sends a wire request through the client's
   pipeline and completes the returned future with (handle response).
   Cancelling the returned future cancels the pipeline call."
  ([client wire opts handle] (send-async client wire opts nil handle))
  ([^Client client wire opts operation handle]
   (let [^CompletableFuture source ((.-send client) (with-ctx wire opts operation))
         result (CompletableFuture.)]
     (.whenComplete result
                    (fn [_ _]
                      (when (.isCancelled result)
                        (.cancel source true))))
     (.whenComplete source
                    (fn [response error]
                      (cond
                        error (.completeExceptionally result (future/unwrap error))
                        (.isDone result) (body/discard! response)
                        :else (try
                                (.complete result (handle response))
                                (catch Throwable t
                                  (body/discard! response)
                                  (.completeExceptionally result t))))))
     result)))

(defn- return-mode
  [opts]
  (let [throw? (get opts :throw? true)]
    [throw? (get opts :return (if throw? :body :response))]))

(defn- error-response
  "The :throw? false result for an error status: the response with its body
   decoded by decode-error (a fn of the body bytes and the ex-data, returning
   nil to fall back to the generic decoding), and the ex-data that would have
   been thrown under :cloazure/error."
  [response decode-error]
  (let [bytes (body/->bytes (:body response))
        data (ex-data (errors/response->ex-info (assoc response :body bytes)))
        safe-bytes (get-in data [:cloazure/response :body])]
    {:status (:status response)
     :headers (:headers response)
     :body (or (decode-error safe-bytes data) (:body data))
     :cloazure/error (dissoc data :cloazure/response)}))

(defn- handle
  "Common response handling. success? decides the status; decode turns a
   successful response into a result; decode-error is as in error-response."
  [opts response success? decode decode-error]
  (let [[throw? return] (return-mode opts)]
    (cond
      (not (success? (:status response)))
      (cond
        throw? (throw (errors/response->ex-info response))
        (= :raw return) response
        :else (error-response response decode-error))

      (= :raw return) response

      :else
      (let [result (decode response)]
        (if (= :response return)
          {:status (:status response) :headers (:headers response) :body result}
          result)))))

;; Raw requests -------------------------------------------------------------------

(def ^:private request-keys
  #{:method :path :url :query :headers :body :opts})

(defn- media-type
  [headers]
  (some-> (get headers "content-type") (str/split #";" 2) first str/trim util/lower-case))

(defn- json-media?
  [media]
  (boolean (and media (or (= "application/json" media) (= "text/json" media)
                          (and (str/starts-with? media "application/") (str/ends-with? media "+json"))))))

(defn- decode-raw-body
  "JSON bodies decode with string keys, text/* and XML bodies to a String,
   anything else to a byte array. An empty body is nil."
  [{:keys [headers] :as response}]
  (let [media (media-type headers)
        bytes (body/->bytes (:body response))]
    (when (and bytes (pos? (alength ^bytes bytes)))
      (cond
        (json-media? media) (json/decode bytes)
        (and media (or (str/starts-with? media "text/") (str/ends-with? media "xml")))
        (String. ^bytes bytes (core-http/charset headers))
        :else bytes))))

(defn- with-response-meta
  [result response]
  (if (and (instance? IObj result) (coll? result))
    (vary-meta result assoc :cloazure/response (select-keys response [:status :headers]))
    result))

(defn- query-value
  [v]
  (cond
    (string? v) v
    (or (number? v) (boolean? v) (keyword? v)) (if (keyword? v) (name v) (str v))
    (sequential? v) (mapv query-value v)
    :else (incorrect! ":query values must be strings, numbers, booleans or vectors of them")))

(defn- json-data
  "Converts keyword map keys to strings, recursively, so JSON object keys
   sort consistently; values are left to the JSON encoder."
  [x]
  (cond
    (map? x) (persistent! (reduce-kv (fn [m k v]
                                       (assoc! m (if (keyword? k) (subs (str k) 1) k) (json-data v)))
                                     (transient {}) x))
    (sequential? x) (mapv json-data x)
    :else x))

(defn- raw-wire-request
  [client {:keys [method path url query headers body]}]
  (let [method (or method :get)
        _ (when-not (simple-keyword? method)
            (incorrect! ":method must be an unqualified keyword such as :get"))
        base (:endpoint client)
        url (cond
              url (if (core-http/http-url? url) url (incorrect! ":url must be an absolute http(s) URL"))
              base (join-url base (or path ""))
              :else (incorrect! "This client has no :endpoint; pass an absolute :url"))
        _ (when-not (or (nil? query) (map? query))
            (incorrect! ":query must be a map"))
        query (into {} (map (fn [[k v]] [(wire-name k "Query") (query-value v)])) query)
        query (cond-> query
                (and (:api-version client) (not (contains? query "api-version")))
                (assoc "api-version" (:api-version client)))
        headers (wire-headers headers)
        json? (or (map? body) (vector? body))]
    (when-not (or (nil? body) json? (bytes? body) (string? body) (instance? InputStream body) (fn? body))
      (incorrect! ":body must be a map or vector (sent as JSON), bytes, a String, an InputStream or a function"))
    (cond-> {:method (keyword (util/lower-case (name method))) :url url :query query :headers headers}
      json? (assoc :body (json/encode-string (json-data body)))
      (and json? (not (contains? headers "content-type"))) (assoc-in [:headers "content-type"] "application/json")
      (and (some? body) (not json?)) (assoc :body body))))

(defn request-async
  "Sends a raw HTTP request through the client's pipeline and returns a
   CompletableFuture of its result. req is

     {:method  :get (default), :post, ...
      :path    resolved against the client's :endpoint (sent as given, so
               percent-encode path segments yourself), or
      :url     an absolute URL instead
      :query   {\"name\" \"value\" | [\"v1\" \"v2\"]}; numbers and booleans
               become strings. The client's :api-version is added unless set.
      :headers {\"name\" \"value\"}; names are lower-cased
      :body    a map or vector is sent as JSON (content-type
               application/json unless set); bytes, a String, an
               InputStream or a function returning one is sent as-is
      :opts    per-call options, as for `invoke-async` (:keys and :validate
               don't apply)}

   A status below 400 is success. With :return :body (the default) the
   result is the decoded body: JSON with string keys (a map or vector result
   has :cloazure/response {:status :headers} metadata), a String for text
   and XML, a byte array otherwise, or nil when empty. :response and :raw
   work as for operations. A status of 400 or more fails with the
   cloazure.core.errors service error, or with :throw? false returns
   {:status :headers :body :cloazure/error}."
  [client req]
  (try
    (check-client! client)
    (check-keys! req request-keys "request")
    (let [opts (call-opts client (:opts req))]
      (send-async client (raw-wire-request client req) opts
                  (fn [response]
                    (handle opts response #(< % 400)
                            #(cond-> (decode-raw-body %)
                               (= :body (second (return-mode opts))) (with-response-meta %))
                            (constantly nil)))))
    (catch Exception error
      (future/failed error))))

(defn request
  "Sends a raw HTTP request and waits for its result. See `request-async`."
  [client req]
  (future/deref-unwrapped (request-async client req)))

;; Operations and docs ------------------------------------------------------------

(defn ops
  "The descriptor client's operation names (its own and its sub-clients'),
   sorted."
  [client]
  (check-descriptor-client! client)
  (vec (sort (:operations client))))

(defn- operation!
  [client op]
  (let [op (if (string? op) (keyword op) op)]
    (if (and (keyword? op) (contains? (:operations client) op))
      op
      (incorrect! (str "Unknown operation " (pr-str op)) {:cloazure.client/ops (ops client)}))))

(defn- param-doc
  [param]
  (-> (select-keys param [:name :wire :in :required :type :docs :default :client-param :style])
      (update :client-param boolean)))

(defn- malli-schemas
  "{:request form :result form} from cloazure.malli's schema provider, or nil
   when cloazure.malli is not on the classpath."
  [client op]
  (when-let [provider (try (requiring-resolve 'cloazure.malli/operation-schemas) (catch Exception _ nil))]
    (let [form (requiring-resolve 'malli.core/form)]
      (update-vals (provider (:descriptor client) op {:keys (get-in client [:opts :keys] :kebab)}) form))))

(defn doc
  "Describes an operation as data: its docs, HTTP method and path, request
   parameters (excluding constants, including client parameters and the body
   parameter), responses and error type. Parameter :name is the request map
   key. With cloazure.malli on the classpath, :malli holds
   {:request form :result form}: the Malli forms of the request map and the
   decoded result, keyed in the client's default :keys style (ADR 0025)."
  [client op]
  (check-descriptor-client! client)
  (let [op (operation! client op)
        {:keys [descriptor]} client
        operation (get-in descriptor [:operations op])
        by-name (get-in descriptor [:cloazure/index :operation-params op :by-name])
        body-param (when (= :param (get-in operation [:body :mode])) (get-in operation [:body :param]))
        params (concat (map #(get by-name (:name %)) (:params operation))
                       (endpoint-params descriptor (:client operation)))
        schemas (malli-schemas client op)]
    (cond-> {:op op
             :client (:client operation)
             :kind (:kind operation)
             :deprecated (boolean (:deprecated operation))
             :http (:http operation)
             :params (into [] (comp (remove #(contains? % :constant)) (map param-doc)) params)
             :responses (:responses operation)
             :error (get-in operation [:error :type])}
      (:docs operation) (assoc :docs (:docs operation))
      body-param (update :params conj (assoc (param-doc body-param) :in :body))
      (:body operation) (assoc :body (dissoc (:body operation) :param))
      schemas (assoc :malli schemas))))

(defn example
  "Generates a synthetic request map for an operation in the client's scope
   and default :keys style. Requires cloazure.malli and org.clojure/test.check.
   Options: :seed (signed long, default 42) and :size (0 to 100, default 6).
   Some optional fields may appear; bound parameters and descriptor defaults
   are left to the client. No HTTP request is sent. Replace the sample values
   before invoking the operation."
  ([client op]
   (example client op {}))
  ([client op opts]
   (check-descriptor-client! client)
   (let [op (operation! client op)
         provider (try (requiring-resolve 'cloazure.malli/request-example)
                       (catch java.io.FileNotFoundException _ nil))]
     (when-not provider
       (incorrect! "example needs io.github.jeremymeng/cloazure-malli on the classpath"))
     (provider (:descriptor client) op (:client-params client)
               (get-in client [:opts :keys] :kebab) opts))))

(defn- validate!
  [opts direction descriptor op value & [client-params]]
  (let [mode (:validate opts)]
    (when (or (= :both mode) (= direction mode))
      (if-let [f (try (requiring-resolve 'cloazure.malli/validate!) (catch Exception _ nil))]
        (f descriptor op direction value {:keys (get opts :keys :kebab) :client-params client-params})
        (fail! anomaly/unsupported ":validate needs cloazure.malli (io.github.jeremymeng/cloazure-malli) on the classpath" nil)))))

(defn- declared-status?
  [operation status]
  (boolean (some #(some #{status} (:status %)) (:responses operation))))

(defn- typed-error
  "Decodes an error body with the operation's error type; the generic Azure
   error shape (no error type) becomes {:error <kebab-cased error>}."
  [descriptor operation content-type key-style]
  (fn [bytes data]
    (let [error-type (get-in operation [:error :type])]
      (or (when (and error-type (map? (:body data)))
            (try (codec/decode-body descriptor error-type bytes content-type {:keys key-style})
                 (catch ExceptionInfo _ nil)))
          (when (:error data) {:error (:error data)})))))

(defn- check-invocation!
  [invocation]
  (check-keys! invocation #{:op :request :opts} "invocation")
  (when-not (contains? invocation :op)
    (incorrect! "The invocation map needs :op"))
  (when-not (or (nil? (:request invocation)) (map? (:request invocation)))
    (incorrect! ":request must be a map")))

(defn invoke-async
  "Invokes a descriptor operation asynchronously and returns a
   CompletableFuture of its result. invocation is {:op kw, :request map,
   :opts map}; :opts merge over the client's :opts (with :headers merged):

     :return         :body (default) the decoded result; a map result carries
                     :cloazure/headers and :cloazure/response metadata
                     (descriptor spec section 10). :response gives
                     {:status :headers :body <decoded>}. :raw gives the wire
                     response with its unread InputStream body.
     :throw?         true (default) fails on any status the operation doesn't
                     declare, with cloazure.core.errors/response->ex-info.
                     false returns {:status :headers :body :cloazure/error}
                     instead (body decoded by the operation's error type) and
                     implies :return :response.
     :keys           :kebab (default) or :wire key style for the request and
                     result.
     :validate       nil, :request, :response or :both; needs cloazure.malli.
     :timeout-ms, :try-timeout-ms, :cancel
                     copied into :cloazure/ctx.
     :headers        extra wire headers; they replace encoded headers of the
                     same name.

   The request goes through the same path as `request-async`. Invalid
   invocations and encoding failures fail the future with an incorrect
   anomaly. Cancelling the returned future cancels the call: the pipeline's
   cancel token aborts retries, token fetches and the HTTP request, and the
   future fails with CancellationException."
  [client invocation]
  (try
    (check-descriptor-client! client)
    (check-invocation! invocation)
    (let [{:keys [descriptor client-params]} client
          op (operation! client (:op invocation))
          operation (get-in descriptor [:operations op])
          opts (call-opts client (:opts invocation))
          key-style (get opts :keys :kebab)
          request (or (:request invocation) {})
          _ (validate! opts :request descriptor op request client-params)
          {:keys [method endpoint path query headers] :as encoded}
          (codec/encode-request descriptor op client-params request {:keys key-style})
          wire (cond-> {:method method :url (join-url endpoint path) :query query :headers headers}
                 (contains? encoded :body) (assoc :body (:body encoded)))]
      (send-async client wire opts (operation-ctx client op)
                  (fn [response]
                    (handle opts response #(declared-status? operation %)
                            (fn [response]
                              (let [result (codec/decode-response descriptor op response {:keys key-style})]
                                (validate! opts :response descriptor op result)
                                result))
                            (typed-error descriptor operation
                                         (get-in response [:headers "content-type"]) key-style)))))
    (catch Exception error
      (future/failed error))))

(defn invoke-fn
  "An invocation function for cloazure.async/invoke-chan (ADR 0017):
   (fn [request] -> CompletableFuture<result>). request is an invocation map
   plus optional :cloazure/ctx. Its non-nil :cancel token overrides :opts
   :cancel; other context entries are not forwarded. Without a context token,
   invocation/client :opts apply unchanged.

     (async/invoke-chan (az/invoke-fn kv)
                       {:op :get-secret :request {:secret-name \"a\"}
                        :cloazure/ctx {:cancel token}})"
  [client]
  (check-descriptor-client! client)
  (fn [request]
    (let [cancel (get-in request [:cloazure/ctx :cancel])]
      (invoke-async client (cond-> (dissoc request :cloazure/ctx)
                             cancel (assoc-in [:opts :cancel] cancel))))))

(defn invoke
  "Invokes a descriptor operation and waits for its result. Takes the same
   invocation map as `invoke-async` and throws its ex-info failures
   directly: an undeclared status throws the service error from
   cloazure.core.errors/response->ex-info, whose ex-data carries the
   Cognitect anomaly category, :status, :error-code and :request-id."
  [client invocation]
  (future/deref-unwrapped (invoke-async client invocation)))

;; Long-running operations ----------------------------------------------------------

(defn- encode-wire
  "The wire request for operation op and a request map."
  [client op request key-style]
  (let [{:keys [method endpoint path query headers] :as encoded}
        (codec/encode-request (:descriptor client) op (:client-params client) request {:keys key-style})]
    (cond-> {:method method :url (join-url endpoint path) :query query :headers headers}
      (contains? encoded :body) (assoc :body (:body encoded)))))

(defn- lro-opts
  [client opts]
  (when (some #(contains? opts %) [:return :throw?])
    (incorrect! "LROs return decoded results and throw service errors; :return and :throw? don't apply"))
  (dissoc (call-opts client opts) :return :throw?))

(defn- poll-sender
  "Sends polls through the pipeline with the call's context options but not
   its :headers, which belong to the initial request. Polls carry the LRO's
   operation identity, if any."
  [^Client client opts operation]
  (let [opts (dissoc opts :headers)]
    #((.-send client) (with-ctx % opts operation))))

(defn- raw-result
  [{:keys [response]}]
  (when response
    (with-response-meta (decode-raw-body response) response)))

(defn- check-poll!
  [poll]
  (check-keys! poll #{:op :request :pending-statuses} ":poll")
  (when-not (contains? poll :op)
    (incorrect! ":poll needs :op, the operation that polls"))
  (when-not (or (nil? (:request poll)) (map? (:request poll)))
    (incorrect! ":poll :request must be a map"))
  (when-not (or (nil? (:pending-statuses poll))
                (and (coll? (:pending-statuses poll)) (every? pos-int? (:pending-statuses poll))))
    (incorrect! ":poll :pending-statuses must be a collection of HTTP statuses")))

(defn- operation-lro
  "{:spec :wire :success? :finish} for beginning a descriptor operation."
  [client invocation opts]
  (check-descriptor-client! client)
  (check-keys! invocation #{:op :request :opts :poll} "LRO invocation")
  (when-not (or (nil? (:request invocation)) (map? (:request invocation)))
    (incorrect! ":request must be a map"))
  (let [{:keys [descriptor client-params]} client
        op (operation! client (:op invocation))
        key-style (get opts :keys :kebab)
        request (or (:request invocation) {})
        _ (validate! opts :request descriptor op request client-params)
        poll (:poll invocation)
        poll-op (when poll (check-poll! poll) (operation! client (:op poll)))
        spec (cond-> (assoc (client-lro/operation-spec descriptor op (some? poll))
                            :context (cond-> {:service (get-in descriptor [:service :id]) :op op}
                                       poll-op (assoc :poll-op poll-op)))
               poll (assoc :poll {:request (encode-wire client poll-op (or (:request poll) {}) key-style)
                                  :pending-statuses (set (or (:pending-statuses poll) [404]))
                                  :success-statuses (client-lro/declared-statuses descriptor poll-op)}))]
    {:spec spec
     :operation (operation-ctx client op)
     :wire (encode-wire client op request key-style)
     :success? #(declared-status? (get-in descriptor [:operations op]) %)
     :finish #(client-lro/decode-result descriptor % key-style)}))

(defn- request-lro
  [client invocation]
  (check-keys! invocation (conj request-keys :lro) "LRO request")
  (let [lro (:lro invocation)]
    (check-keys! lro #{:final-state-via} ":lro")
    {:spec (core-lro/check-spec! {:final-state-via (:final-state-via lro) :context {:raw true}})
     :wire (raw-wire-request client invocation)
     :success? #(< % 400)
     :finish raw-result}))

(defn- resume
  [client {:keys [resume-token op] :as invocation} opts]
  (check-keys! invocation #{:resume-token :op :opts} "LRO resume invocation")
  (let [state (core-lro/from-token resume-token)
        context (:context state)]
    (if (:raw context)
      (core-lro/poller (poll-sender client opts nil) state raw-result)
      (let [{:keys [descriptor]} client
            _ (check-descriptor-client! client)
            _ (when-not (= (:service context) (get-in descriptor [:service :id]))
                (incorrect! "The resume token belongs to another service"
                            {:cloazure.client/service (:service context)}))
            token-op (operation! client (:op context))]
        (when (:poll-op context) (operation! client (:poll-op context)))
        (when (and (some? op) (not= token-op (operation! client op)))
          (incorrect! (str "The resume token is for operation " (name token-op))))
        (core-lro/poller (poll-sender client opts (operation-ctx client token-op)) state
                         #(client-lro/decode-result descriptor % (get opts :keys :kebab)))))))

(defn- start-poller-async
  [client opts {:keys [spec wire success? finish operation]}]
  (let [send-fn (poll-sender client opts operation)]
    (send-async client wire opts operation
                (fn [response]
                  (if (success? (:status response))
                    (core-lro/poller send-fn (core-lro/start spec wire response) finish)
                    (throw (errors/response->ex-info response)))))))

(defn begin-async
  "Starts a long-running operation (LRO) and returns a CompletableFuture of
   its poller, once the service accepted it. invocation is one of:

     {:op :request :opts}   an operation with lro metadata (descriptor spec
                            section 7). Its final result decodes as the
                            operation's LRO final-type at its result-path.
     {:op :request :opts :poll {:op :request :pending-statuses}}
                            client-side polling for an operation that isn't
                            an LRO: after the initial request succeeds, the
                            :poll operation is sent until its status is not
                            pending (default #{404}); its decoded response is
                            the result. For example Key Vault's delete-secret
                            polled with get-deleted-secret.
     a raw `request` map    with an optional :lro {:final-state-via kw}; the
                            result is decoded as for `request`.
     {:resume-token s :opts}
                            resumes an operation from `resume-token`, on any
                            client for the same service (an optional :op must
                            match the token's).

   The polling strategy comes from the initial response's headers:
   Operation-Location, then Azure-AsyncOperation, then Location, then the
   resource's provisioningState for PUT and PATCH. Polls are GETs through the
   client pipeline with the :opts context options (:timeout-ms applies to
   each request) and without the initial request's :headers.

   :opts are as for invoke-async except :return and :throw?, which LROs
   reject. The initial request fails with the service error on an undeclared
   status. Use the poller with `wait`, `poll!`, `poll-async`, `status`,
   `done?`, `result` and `resume-token`."
  [client invocation]
  (try
    (check-client! client)
    (when-not (map? invocation)
      (incorrect! "The LRO invocation must be a map"))
    (let [opts (lro-opts client (:opts invocation))]
      (if (contains? invocation :resume-token)
        (future/completed (resume client invocation opts))
        (start-poller-async client opts (if (contains? invocation :op)
                                          (operation-lro client invocation opts)
                                          (request-lro client invocation)))))
    (catch Exception error
      (future/failed error))))

(defn begin
  "Starts a long-running operation and returns its poller once the service
   accepted it. Deref the poller for its result, or use `wait` for an async
   result with polling options. See `begin-async`."
  [client invocation]
  (future/deref-unwrapped (begin-async client invocation)))

(defn wait
  "Polls an LRO poller until the operation is done and returns a
   CompletableFuture of its decoded result. Options:

     :interval-ms  delay between polls when the service sends no Retry-After
                   (retry-after-ms, x-ms-retry-after-ms or retry-after); by
                   default the descriptor's polling interval (1000 ms)
     :timeout-ms   stop waiting after this long (unavailable anomaly)
     :cancel       a cloazure.core.cancel token that stops waiting

   A failed or canceled operation fails the future with a fault anomaly
   whose ex-data has :cloazure.lro/status and the service error details.
   Cancelling the future, the token or a timeout stops polling and cancels
   the in-flight request; the operation itself continues on the service, and
   the poller can wait again or be resumed from its token."
  ([poller] (wait poller nil))
  ([poller opts]
   (try
     (check-keys! opts #{:interval-ms :timeout-ms :cancel} "wait option")
     (let [{:keys [interval-ms timeout-ms cancel]} opts]
       (when-not (or (nil? interval-ms) (nat-int? interval-ms))
         (incorrect! ":interval-ms must be a non-negative integer"))
       (when-not (or (nil? timeout-ms) (pos-int? timeout-ms))
         (incorrect! ":timeout-ms must be a positive integer"))
       (when-not (or (nil? cancel) (cancel/token? cancel))
         (incorrect! ":cancel must be a cloazure.core.cancel token")))
     (core-lro/wait-async poller opts)
     (catch Exception error
       (future/failed error)))))

(defn poll-async
  "Polls an LRO poller once and returns a CompletableFuture of its status
   (see `status`). A done operation does not poll again."
  [poller]
  (core-lro/poll-async poller))

(defn poll!
  "Polls an LRO poller once and returns its status. See `poll-async`."
  [poller]
  (future/deref-unwrapped (poll-async poller)))

(defn status
  "An LRO poller's status: :in-progress, :succeeded, :failed or :canceled."
  [poller]
  (core-lro/status poller))

(defn done?
  "True once an LRO poller's operation has finished, successfully or not."
  [poller]
  (core-lro/done? poller))

(defn result
  "The decoded result of a done LRO poller. Throws the failure of a failed
   or canceled operation, and an incorrect anomaly while it is running."
  [poller]
  (core-lro/result poller))

(defn resume-token
  "An LRO poller's resume token: an EDN string of its polling state (URLs
   and statuses, no credentials or bodies) that `begin` accepts as
   :resume-token, in this or another process."
  [poller]
  (core-lro/resume-token poller))

;; Paging ---------------------------------------------------------------------------

(defn- paging-opts
  [client opts]
  (when (some #(contains? opts %) [:return :throw?])
    (incorrect! "Paging returns decoded pages and throws service errors; :return and :throw? don't apply"))
  (dissoc (call-opts client opts) :return :throw?))

(defn- check-continuation!
  [invocation]
  (when-not (or (nil? (:continuation invocation)) (string? (:continuation invocation)))
    (incorrect! ":continuation must be a string from a page's :continuation")))

(defn- operation-page-source
  [^Client client invocation]
  (check-descriptor-client! client)
  (check-keys! invocation #{:op :request :opts :continuation} "paging invocation")
  (when-not (or (nil? (:request invocation)) (map? (:request invocation)))
    (incorrect! ":request must be a map"))
  (let [{:keys [descriptor client-params]} client
        op (operation! client (:op invocation))
        opts (paging-opts client (:opts invocation))
        key-style (get opts :keys :kebab)
        request (or (:request invocation) {})
        _ (validate! opts :request descriptor op request client-params)
        wire-request #(encode-wire client %1 %2 key-style)
        {:keys [paging next-op]} (client-paging/operation-paging descriptor op request key-style wire-request)
        first-request (wire-request op request)
        page-op #(if (and % next-op) next-op op)
        operation (operation-ctx client op)
        declared? #(declared-status? (get-in descriptor [:operations op]) %)
        lro (when (= :lro-paging (get-in descriptor [:operations op :kind]))
              (get-in descriptor [:operations op :lro]))
        initial-lro (when lro
                      {:spec (assoc (client-lro/operation-spec descriptor op false)
                                    :context {:service (get-in descriptor [:service :id]) :op op})
                       :wire first-request :operation operation :success? declared? :finish identity})
        typed-page (fn [page data]
                     (client-paging/decode-typed-page descriptor (:final-type lro) (:item-path paging)
                                                      data page key-style))
        page-opts (if lro
                    {:success? (fn [status _] (<= 200 status 299))
                     :decode (fn [page _] (typed-page page (client-lro/final-data (get-in page [:response :body]) nil)))}
                    {:success? (fn [status continuation]
                                 (declared-status? (get-in descriptor [:operations (page-op continuation)]) status))
                     :decode (fn [page continuation]
                               (let [op (page-op continuation)
                                     result (client-paging/decode-page descriptor op (:item-path paging) page key-style)]
                                 (validate! opts :response descriptor op (:body result))
                                 result))})]
    (fn [continuation cancel-token]
      (let [opts (cond-> opts cancel-token (assoc :cancel cancel-token))]
        (if (and lro (nil? continuation))
          (future/then (start-poller-async client opts initial-lro)
                       (fn [poller]
                         (future/then (core-lro/wait-async poller (select-keys opts [:cancel]))
                                      (fn [{:keys [response]}]
                                        (let [page (core-paging/read-page paging nil response (:result-path lro))]
                                          (typed-page page (client-lro/final-data (:body (:response page))
                                                                                  (:result-path lro))))))))
          (core-paging/page-async #((.-send client) (with-ctx % opts operation))
                                  paging first-request continuation page-opts))))))

(defn- request-page-source
  [^Client client invocation]
  (check-keys! invocation (conj request-keys :paging :continuation) "paging request")
  (let [opts (paging-opts client (:opts invocation))
        paging (core-paging/check-paging! (or (:paging invocation)
                                              {:item-path ["value"] :next-link-path ["nextLink"]}))
        first-request (raw-wire-request client invocation)]
    (fn [continuation cancel-token]
      (let [opts (cond-> opts cancel-token (assoc :cancel cancel-token))]
        (core-paging/page-async #((.-send client) (with-ctx % opts))
                                paging first-request continuation
                                {:decode (fn [page _] (client-paging/raw-page page))})))))

(defn- page-source
  "Prepares an invocation or throws if it is invalid. The returned function
   fetches a continuation with an optional per-page cancel token."
  [client invocation]
  (check-client! client)
  (when-not (map? invocation)
    (incorrect! "The paging invocation must be a map"))
  (check-continuation! invocation)
  (let [source (if (contains? invocation :op)
                 (operation-page-source client invocation)
                 (request-page-source client invocation))]
    (fn fetch
      ([continuation] (fetch continuation nil))
      ([continuation cancel-token]
       (try
         (check-continuation! {:continuation continuation})
         (when (and (some? cancel-token) (not (cancel/token? cancel-token)))
           (incorrect! ":cancel must be a cloazure.core.cancel token"))
         (source continuation cancel-token)
         (catch Exception error
           (future/failed error)))))))

(defn page-async
  "Fetches one page and returns a CompletableFuture of it. A page is

     {:items        [decoded items]
      :continuation the next page's continuation (a string), or nil on the
                    last page
      :body         the decoded page response}

   with :cloazure/response {:status :headers} metadata.

   invocation is an `invoke` map for a paging operation ({:op :request
   :opts}), or a raw `request` map with an optional :paging spec in
   cloazure.core.paging form (default {:item-path [\"value\"]
   :next-link-path [\"nextLink\"]}), whose pages hold wire JSON. Either may
   carry :continuation to fetch the page at that position instead of the
   first. Next links are fetched with GET and the first request's headers;
   reinjected query parameters take the first request's values, replacing
   any in the link. For an lro-paging operation the first page is the LRO's
   final result (begin, wait, then the page at the LRO result-path); later
   pages are next-link GETs decoded as the LRO final-type.

   :opts are as for invoke-async except :return and :throw?, which paging
   rejects: any undeclared status fails with the service error. Cancelling
   the returned future cancels the request."
  [client invocation]
  (try
    ((page-source client invocation) (:continuation invocation))
    (catch Exception error
      (future/failed error))))

(defn pages
  "A lazy, unchunked seq of pages (see `page-async`), starting at the
   invocation's :continuation (the first page by default). Each page is
   fetched only when the seq is realized that far, so later pages are never
   fetched ahead. Invalid invocations throw right away; request failures
   throw when the failing page is realized."
  [client invocation]
  (core-paging/lazy-pages (page-source client invocation) (:continuation invocation)))

(defn items
  "A lazy seq of decoded items across pages. The next page is fetched only
   after the current page's items are consumed. See `pages`."
  [client invocation]
  (core-paging/lazy-items (pages client invocation)))

(defn pages-reducible
  "Like `pages`, but also supports transduce, into and reduce with an
   initial value. Each traversal fetches pages afresh; reduced stops
   before the next page is fetched."
  [client invocation]
  (core-paging/pages-reducible (page-source client invocation) (:continuation invocation)))

(defn items-reducible
  "Like `items`, but also supports transduce, into and reduce with an
   initial value. Each traversal fetches pages afresh; reduced stops
   as soon as the reducing function has enough items."
  [client invocation]
  (core-paging/items-reducible (pages-reducible client invocation)))

(defn page-fn
  "A page supplier for cloazure.async/items-chan (ADR 0017):
   (fn [request] -> CompletableFuture<page>) that fetches the page at the
   request's :continuation, with its [:cloazure/ctx :cancel] token as the
   :cancel option.

     (async/items-chan (az/page-fn kv {:op :get-secrets}) {})"
  [client invocation]
  (let [source (page-source client invocation)]
    (fn [request]
      (source (:continuation request) (get-in request [:cloazure/ctx :cancel])))))
