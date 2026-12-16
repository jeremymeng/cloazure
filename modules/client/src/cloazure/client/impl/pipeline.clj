(ns cloazure.client.impl.pipeline
  (:require [cloazure.core.anomaly :as anomaly :refer [check-keys! fail! incorrect!]]
            [cloazure.core.credential :as credential]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.api-key :as api-key]
            [cloazure.core.policies.bearer-token :as bearer]
            [cloazure.core.policies.logging :as logging]
            [cloazure.core.policies.redirect :as redirect]
            [cloazure.core.policies.request-id :as request-id]
            [cloazure.core.policies.retry :as retry]
            [cloazure.core.policies.user-agent :as user-agent]
            [cloazure.core.util :as util]
            [cloazure.http.jdk :as http]))

(set! *warn-on-reflection* true)

(def ^:private pipeline-keys
  #{:retry :logging :redirect :tracing :policies :transport})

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

(defn auth-entry
  "Selects and configures the auth policy from the credential and descriptor."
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

(defn assemble-pipeline
  "Builds the client's wire sender and its read-only view of the policy entries."
  [descriptor pipeline-opts auth]
  (check-keys! pipeline-opts pipeline-keys ":pipeline")
  (let [{retry-opts :retry logging-opts :logging redirect? :redirect tracing :tracing
         :keys [policies transport]} pipeline-opts]
    (anomaly/check-options! pipeline-opts
                            [[:retry (some-fn false? map?) ":pipeline :retry must be an options map or false"]
                             [:logging (some-fn false? map?) ":pipeline :logging must be an options map or false"]
                             [:redirect boolean? ":pipeline :redirect must be a boolean"]
                             [:tracing #(or (false? %)
                                            (and (map? %) (every? #{:operation :attempt} (keys %))
                                                 (every? ifn? (vals %))))
                              (str ":pipeline :tracing must be false or a map of :operation and :attempt "
                                   "policies, e.g. from cloazure.otel/tracing")]
                             [:policies sequential? ":pipeline :policies must be a vector of {:name :position :policy} entries"]])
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
