(ns cloazure.identity.cli-live-test
  "Explicit live acceptance; never prints token data or account identifiers.
   Configure AZURE_TENANT_ID / AZURE_SUBSCRIPTION_ID in the environment.
   Enable azd only when installed and signed in: CLOAZURE_AZD_LIVE=true."
  (:require [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.identity.azd :as azd]
            [cloazure.identity.cli :as cli]
            [clojure.test :refer [deftest is]])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(defn- check-token [cred]
  (let [token (future/deref-unwrapped
               (credential/get-token cred {:scopes ["https://management.azure.com/.default"]}))]
    ;; Compare booleans so an assertion failure cannot print the token map.
    (is (true? (and (string? (:token token)) (pos? (count (:token token))))))
    (is (true? (and (instance? Instant (:expires-on token))
                    (.isAfter ^Instant (:expires-on token) (Instant/now)))))))

(deftest ^:live azure-cli-arm-token-with-tenant
  (check-token
   (cli/azure-cli-credential
    (cond-> {:process-timeout-ms 30000}
      (System/getenv "AZURE_TENANT_ID") (assoc :tenant-id (System/getenv "AZURE_TENANT_ID"))))))

(deftest ^:live azure-cli-arm-token-with-subscription
  (check-token
   (cli/azure-cli-credential
    (cond-> {:process-timeout-ms 30000}
      (System/getenv "AZURE_SUBSCRIPTION_ID") (assoc :subscription (System/getenv "AZURE_SUBSCRIPTION_ID"))))))

(deftest ^{:live true :kaocha/pending (not= "true" (System/getenv "CLOAZURE_AZD_LIVE"))}
  azure-developer-cli-arm-token
  (check-token
   (azd/azure-developer-cli-credential
    (cond-> {:process-timeout-ms 30000}
      (System/getenv "AZURE_TENANT_ID") (assoc :tenant-id (System/getenv "AZURE_TENANT_ID"))))))
