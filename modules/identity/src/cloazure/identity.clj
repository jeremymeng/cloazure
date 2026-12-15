(ns cloazure.identity
  "cloazure-identity: pure Clojure credentials implementing
   cloazure.core.credential/TokenCredential (docs/architecture.md section 5).
   Constructors return plain credentials that don't cache tokens; core's
   bearer-token policy caches them. See each implementation namespace for
   options and ADRs 0010, 0011 and 0018 for behavior."
  (:require [cloazure.identity.azd :as azd]
            [cloazure.identity.chained :as chained]
            [cloazure.identity.cli :as cli]
            [cloazure.identity.default :as default]
            [cloazure.identity.managed-identity :as mi]))

(set! *warn-on-reflection* true)

(defn default-credential
  "Workload identity (reserved), managed identity, Azure CLI, then Azure
   Developer CLI. See cloazure.identity.default/default-credential."
  ([] (default/default-credential))
  ([options] (default/default-credential options)))

(defn chained-credential
  "Tries credentials in order, continuing only on credential-unavailable.
   See cloazure.identity.chained/chained-credential."
  ([credentials] (chained/chained-credential credentials))
  ([credentials options] (chained/chained-credential credentials options)))

(defn azure-cli-credential
  "See cloazure.identity.cli/azure-cli-credential."
  ([] (cli/azure-cli-credential))
  ([options] (cli/azure-cli-credential options)))

(defn azure-developer-cli-credential
  "See cloazure.identity.azd/azure-developer-cli-credential."
  ([] (azd/azure-developer-cli-credential))
  ([options] (azd/azure-developer-cli-credential options)))

(defn managed-identity-credential
  "See cloazure.identity.managed-identity/managed-identity-credential."
  ([] (mi/managed-identity-credential))
  ([options] (mi/managed-identity-credential options)))

(defn credential-unavailable?
  "True if a credential failure should let a chain try the next credential."
  [error]
  (chained/credential-unavailable? error))
