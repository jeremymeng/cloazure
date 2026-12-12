(ns cloazure.identity.default
  "default-credential: the DefaultAzureCredential order from architecture
   section 5, minus credentials that aren't implemented yet (ADR 0018)."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.identity.azd :as azd]
            [cloazure.identity.chained :as chained]
            [cloazure.identity.cli :as cli]
            [cloazure.identity.managed-identity :as mi]
            [clojure.string :as str])
  (:import (java.util.concurrent CompletableFuture CompletionException ExecutionException)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(defn- unwrap [error]
  (loop [^Throwable error error]
    (if-let [cause (when (or (instance? CompletionException error)
                             (instance? ExecutionException error))
                     (.getCause error))]
      (recur cause)
      error)))

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

(defn- nonblank? [s]
  (and (string? s) (not (str/blank? s))))

(defn- failing [error]
  (reify credential/TokenCredential
    (get-token [_ _] (future/failed error))))

(def ^:private workload-identity-unsupported
  (str "Workload identity is configured (AZURE_FEDERATED_TOKEN_FILE is set) but"
       " default-credential does not support it yet, so it stops rather than"
       " fall back to managed identity, which could return a different identity."
       " Use an explicit credential, for example chained-credential, instead."))

(defn- workload-identity-slot
  "Placeholder for W2.4 (issue #23), which replaces it with the real
   workload-identity credential at the front of the chain. Until then a
   configured AZURE_FEDERATED_TOKEN_FILE stops the chain (unsupported, not
   credential-unavailable). On AKS, falling through to IMDS could otherwise
   silently authenticate as the node's managed identity."
  [env]
  (failing (if (nonblank? (get env "AZURE_FEDERATED_TOKEN_FILE"))
             (failure anomaly/unsupported workload-identity-unsupported)
             (chained/unavailable "Workload identity is not configured: AZURE_FEDERATED_TOKEN_FILE is not set"))))

(defn- continue-on
  "Wraps cred so failures matching continue? become credential-unavailable,
   keeping their message. Cancellation always stops the chain. Cancelling the
   returned future cancels the wrapped one (e.g. kills a CLI process)."
  [cred continue?]
  (reify credential/TokenCredential
    (get-token [_ request]
      (let [^CompletableFuture source (try (credential/get-token cred request)
                                           (catch Exception e (future/failed e)))
            result (CompletableFuture.)
            convert (fn [error]
                      (let [category (:cognitect.anomalies/category (ex-data error))]
                        (if (and (not (chained/credential-unavailable? error))
                                 (some? category)
                                 (not= anomaly/interrupted category)
                                 (continue? category))
                          (chained/unavailable (or (ex-message error) "Credential is unavailable"))
                          error)))]
        (.whenComplete source
                       (reify BiConsumer
                         (accept [_ value error]
                           (if error
                             (.completeExceptionally result (convert (unwrap error)))
                             (.complete result value)))))
        (.whenComplete result
                       (reify BiConsumer
                         (accept [_ _ _]
                           (when (.isCancelled result) (.cancel source true)))))
        result))))

(defn- managed-identity-entry [env {:keys [http-client managed-identity]}]
  (let [selectors (select-keys managed-identity [:client-id :object-id :resource-id])
        options (cond-> (merge (dissoc managed-identity :probe-imds? :environment :http-client)
                               {:environment env :probe-imds? true})
                  http-client (assoc :http-client http-client)
                  (and (empty? (filter (comp some? val) selectors))
                       (nonblank? (get env "AZURE_CLIENT_ID")))
                  (assoc :client-id (get env "AZURE_CLIENT_ID")))
        cred (try
               (mi/managed-identity options)
               (catch clojure.lang.ExceptionInfo error
                 (let [category (:cognitect.anomalies/category (ex-data error))]
                   (if (#{anomaly/unavailable anomaly/unsupported} category)
                     (failing (chained/unavailable (ex-message error)))
                     (throw error)))))]
    ;; Claims/tenant overrides and unverifiable Arc identities are unsupported
    ;; by managed identity; let developer credentials handle those requests.
    (continue-on cred #{anomaly/unsupported})))

(defn default-credential
  "Returns a TokenCredential trying, in order:
     workload-identity  (slot reserved for W2.4; see below)
     managed-identity   with a 1s no-retry IMDS probe
     azure-cli
     azure-developer-cli

   A credential that is unavailable (not configured, not installed, not
   signed in, no IMDS response or no assigned identity) moves on to the next.
   Any failure of the developer CLIs, except cancellation, also moves on.
   Other managed identity failures stop the chain, as does a set
   AZURE_FEDERATED_TOKEN_FILE while workload identity is unimplemented.
   The first credential to return a token is used exclusively afterwards.
   Failures are aggregated as in chained-credential. No tokens are cached.

   Options:
     :tenant-id, :additionally-allowed-tenants, :process-timeout-ms  for both CLIs
     :managed-identity  managed-identity options, e.g. {:client-id ...};
                        without a selector, AZURE_CLIENT_ID selects a
                        user-assigned identity
     :http-client       managed identity transport
     :environment       environment map; defaults to a System/getenv snapshot"
  ([] (default-credential {}))
  ([options]
   (when-not (map? options)
     (throw (failure anomaly/incorrect "Default credential options must be a map")))
   (let [{:keys [environment managed-identity]} options
         _ (when-not (and (or (nil? environment) (map? environment))
                          (or (nil? managed-identity) (map? managed-identity)))
             (throw (failure anomaly/incorrect ":environment and :managed-identity must be maps")))
         env (or environment (into {} (System/getenv)))
         cli-options (select-keys options [:tenant-id :additionally-allowed-tenants
                                           :process-timeout-ms :process-runner])
         developer? (constantly true)]
     (chained/chain "default-credential"
                    [["workload-identity" (workload-identity-slot env)]
                     ["managed-identity" (managed-identity-entry env options)]
                     ["azure-cli" (continue-on (cli/azure-cli-credential cli-options) developer?)]
                     ["azure-developer-cli" (continue-on (azd/azure-developer-cli-credential cli-options)
                                                         developer?)]]
                    {:sticky? true}))))
