(ns cloazure.keyvault-secrets.fixture
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.identity :as identity])
  (:import (clojure.lang ExceptionInfo)
           (java.nio.charset StandardCharsets)
           (java.util Base64 UUID)
           (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

(defn- az-cli [& args]
  (let [windows? (str/starts-with? (System/getProperty "os.name") "Windows")
        command (into (if windows? ["cmd.exe" "/c" "az"] ["az"])
                      (concat args ["--only-show-errors"]))
        operation (str "az " (str/join " " (take 2 args)))
        process (.start (ProcessBuilder. ^java.util.List command))
        out (future (slurp (.getInputStream process) :encoding "UTF-8"))
        err (future (slurp (.getErrorStream process) :encoding "UTF-8"))]
    (.close (.getOutputStream process))
    (try
      (when-not (.waitFor process 10 TimeUnit/MINUTES)
        (throw (ex-info (str operation " timed out") {})))
      (if (zero? (.exitValue process))
        (str/trim @out)
        (let [codes (->> (re-seq #"(?im)(?:\"code\"\s*:\s*\"|\bcode:\s*|\berror:\s*\()([a-z][a-z0-9]+)" @err)
                         (map second)
                         distinct
                         vec)]
          (throw (ex-info (str operation " failed" (when (seq codes) (str " (" (str/join ", " codes) ")")))
                          {:azure-codes codes}))))
      (finally
        (when (.isAlive process) (.destroyForcibly process))))))

(defn- subscription []
  (let [id (or (System/getenv "AZURE_SUBSCRIPTION_ID")
               (az-cli "account" "show" "--query" "id" "--output" "tsv"))]
    (when-not (re-matches guid id)
      (throw (ex-info "Sign in to the test subscription with az or set AZURE_SUBSCRIPTION_ID" {})))
    id))

(defn- principal-id [credential]
  (let [{:keys [token]} (future/deref-unwrapped
                         (credential/get-token credential {:scopes ["https://management.azure.com/.default"]}))
        ^String payload (second (str/split token #"\."))
        claims (json/decode (String. (.decode (Base64/getUrlDecoder) payload) StandardCharsets/UTF_8))
        oid (get claims "oid")]
    (when-not (and (string? oid) (re-matches guid oid))
      (throw (ex-info "The Azure CLI principal must have an object ID to deploy the vault" {})))
    oid))

(defn- deleted-vault-id [subscription vault location]
  (try
    (az-cli "keyvault" "show-deleted" "--subscription" subscription "--name" vault
            "--location" location "--query" "properties.vaultId" "--output" "tsv")
    (catch ExceptionInfo e
      (when-not (some #{"DeletedVaultNotFound"} (:azure-codes (ex-data e)))
        (throw e)))))

(defn- await-deleted-state [lookup present?]
  (loop [remaining 15]
    (let [id (lookup)]
      (cond
        (= present? (some? id)) id
        (zero? remaining) (throw (ex-info "Timed out waiting for the vault cleanup" {}))
        :else (do (Thread/sleep 2000) (recur (dec remaining)))))))

(defn- cleanup! [subscription group vault location deployed?]
  (let [group-exists? (= "true" (az-cli "group" "exists" "--subscription" subscription "--name" group))
        lookup #(deleted-vault-id subscription vault location)]
    (when group-exists?
      (az-cli "group" "delete" "--subscription" subscription "--name" group "--yes" "--output" "none"))
    (when-let [id (if deployed? (await-deleted-state lookup true) (lookup))]
      (let [expected (str "/subscriptions/" subscription "/resourceGroups/" group
                          "/providers/Microsoft.KeyVault/vaults/" vault)]
        (when-not (.equalsIgnoreCase ^String expected id)
          (throw (ex-info "Refusing to purge a vault not owned by the pilot resource group" {}))))
      (az-cli "keyvault" "purge" "--subscription" subscription "--name" vault
              "--location" location "--output" "none")
      (await-deleted-state lookup false))))

(defn with-test-vault
  "Deploys an isolated Key Vault, calls f with its endpoint and credential,
   then deletes the test group and purges only the vault it owned."
  [service group-suffix f]
  (let [subscription (subscription)
        location (or (System/getenv "CLOAZURE_TEST_LOCATION") "westus2")
        _ (when-not (re-matches #"[a-z0-9]+" location)
            (throw (ex-info "CLOAZURE_TEST_LOCATION must be an Azure region name" {})))
        id (str/replace (str (UUID/randomUUID)) "-" "")
        group (str "cloazure-test-" group-suffix "-" (subs id 0 16))
        vault (str "cloazurekv" (subs id 0 14))
        endpoint (str "https://" vault ".vault.azure.net")
        credential (identity/azure-cli-credential {:subscription subscription :process-timeout-ms 30000})
        principal (principal-id credential)
        deployed? (volatile! false)
        failed (volatile! nil)]
    (when-not (= "false" (az-cli "group" "exists" "--subscription" subscription "--name" group))
      (throw (ex-info "Refusing to use an existing resource group for the pilot" {})))
    (try
      (az-cli "group" "create" "--subscription" subscription "--name" group "--location" location
              "--tags" "purpose=cloazure-live-test" "--output" "none")
      (let [url (az-cli "deployment" "group" "create" "--subscription" subscription
                        "--resource-group" group "--name" (str "cloazure-" group-suffix)
                        "--template-file" (str (io/file "services" service "test-resources.bicep"))
                        "--parameters" (str "testPrincipalId=" principal) (str "vaultName=" vault)
                        "--query" "properties.outputs.keyvaultUrl.value" "--output" "tsv")]
        (vreset! deployed? true)
        (when-not (= endpoint (str/replace url #"/$" ""))
          (throw (ex-info "Bicep returned an unexpected Key Vault endpoint" {})))
        (f {:endpoint endpoint :vault vault :credential credential
            :subscription subscription :group group}))
      (catch Throwable error
        (vreset! failed error)
        (throw error))
      (finally
        (try
          (cleanup! subscription group vault location @deployed?)
          (println "Key Vault pilot cleanup verified for" group)
          (catch Throwable error
            (let [cleanup-error (ex-info (str "Key Vault cleanup failed for " group) {} error)]
              (if-let [^Throwable original @failed]
                (.addSuppressed original cleanup-error)
                (throw cleanup-error)))))))))

(defn with-vault
  "Runs f with an isolated vault configured for the Secrets pilot."
  [f]
  (with-test-vault "keyvault-secrets" "kvsecrets" f))
