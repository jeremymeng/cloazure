(ns cloazure.identity.azd
  "Azure Developer CLI TokenCredential (ADR 0011)."
  (:require [clojure.pprint :as pprint]
            [cloazure.core.credential :as credential]
            [cloazure.identity.cli :as cli]))

(set! *warn-on-reflection* true)

(deftype ^:private AzureDeveloperCliCredential [options]
  Object
  (toString [_] "#<AzureDeveloperCliCredential>")
  credential/NamedCredential
  (credential-name [_] "AzureDeveloperCliCredential")
  credential/TokenCredential
  (get-token [_ request] (cli/acquire-token "azd" options request)))

(defmethod print-method AzureDeveloperCliCredential [credential ^java.io.Writer writer]
  (.write writer (str credential)))

(defmethod pprint/simple-dispatch AzureDeveloperCliCredential [credential] (print (str credential)))

(defn azure-developer-cli-credential
  "Uses azd auth login; never prompts or caches tokens.
   Options: :tenant-id, :process-timeout-ms (10000),
   :additionally-allowed-tenants (explicit IDs or [\"*\"]), :process-runner.
   The built-in runner also accepts :executor, as in azure-cli-credential.
   get-token accepts one or more scopes and optional claims. azd supports no
   subscription selector. Direct cancellation follows azure-cli-credential."
  ([] (azure-developer-cli-credential {}))
  ([options] (AzureDeveloperCliCredential. (cli/developer-cli-options options))))
