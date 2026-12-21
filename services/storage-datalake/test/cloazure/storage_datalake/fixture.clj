(ns cloazure.storage-datalake.fixture
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.descriptor :as descriptor]
            [cloazure.identity :as identity])
  (:import (java.nio.charset StandardCharsets)
           (java.util Base64 UUID)
           (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private datalake-descriptor
  (delay (descriptor/load-descriptor {:service "storage.datalake" :api-version "2026-06-06"})))

(defn descriptor
  "Returns the Data Lake Storage descriptor from the default release."
  []
  @datalake-descriptor)

(defn target
  "Binds an operation group to the account or resource URL."
  [client group path]
  (-> client
      (az/sub-client group)
      (az/with-defaults {:url (str (:endpoint client) path)})))

(defn- az-cli [& args]
  (let [windows? (str/starts-with? (System/getProperty "os.name") "Windows")
        command (into (if windows? ["cmd.exe" "/c" "az"] ["az"])
                      (concat args ["--only-show-errors"]))
        operation (str "az " (str/join " " (take 3 args)))
        builder (ProcessBuilder. ^java.util.List command)
        _ (.put (.environment builder) "PYTHONIOENCODING" "utf-8")
        process (.start builder)
        out (future (slurp (.getInputStream process) :encoding "UTF-8"))
        err (future (slurp (.getErrorStream process) :encoding "UTF-8"))]
    (.close (.getOutputStream process))
    (try
      (when-not (.waitFor process 10 TimeUnit/MINUTES)
        (throw (ex-info (str operation " timed out") {})))
      (if (zero? (.exitValue process))
        (str/trim @out)
        (let [codes (->> @err
                         (re-seq #"(?im)(?:\"code\"\s*:\s*\"|\bcode:\s*|\berror:\s*\()([a-z][a-z0-9]+)")
                         (map second)
                         distinct
                         vec)]
          (throw (ex-info (str operation " failed") {:azure-codes codes}))))
      (finally
        (when (.isAlive process) (.destroyForcibly process))))))

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

(defn- principal-id [credential]
  (let [{:keys [token]} (future/deref-unwrapped
                         (credential/get-token credential {:scopes ["https://management.azure.com/.default"]}))
        ^String payload (second (str/split token #"\."))
        oid (get (json/decode (String. (.decode (Base64/getUrlDecoder) payload) StandardCharsets/UTF_8)) "oid")]
    (when-not (and (string? oid) (re-matches guid oid))
      (throw (ex-info "The Azure CLI principal must have an object ID to deploy the account" {})))
    oid))

(defn- await-data-access! [endpoint credential]
  (let [client (az/client {:descriptor (descriptor) :endpoint endpoint :credential credential
                           :pipeline {:logging false} :opts {:timeout-ms 30000}})
        service (target client :service "")
        deadline (+ (System/currentTimeMillis) (* 15 60 1000))]
    (loop [delay-ms 1000]
      (let [{:keys [status headers]}
            (az/invoke service {:op :service-list-file-systems :request {:resource "account" :max-results 1}
                                :opts {:throw? false :return :response}})]
        (cond
          (= 200 status) nil
          (and (= 403 status) (< (System/currentTimeMillis) deadline))
          (do (Thread/sleep delay-ms) (recur (min 30000 (* 2 delay-ms))))
          :else (throw (ex-info "Data Lake Storage data-plane access was not ready"
                                {:status status :error-code (get headers "x-ms-error-code")})))))))

(defn with-account
  "Deploys an isolated Entra-only HNS account and verifies resource group cleanup."
  [f]
  (descriptor)
  (let [subscription (or (System/getenv "AZURE_SUBSCRIPTION_ID")
                         (az-cli "account" "show" "--query" "id" "--output" "tsv"))
        tenant (System/getenv "AZURE_TENANT_ID")
        location (or (System/getenv "CLOAZURE_TEST_LOCATION") "westus2")
        _ (when-not (and (re-matches guid subscription) (re-matches #"[a-z0-9]+" location))
            (throw (ex-info "Expected an Azure subscription UUID and region name" {})))
        id (str/replace (str (UUID/randomUUID)) "-" "")
        group (str "cloazure-test-storage-datalake-" (subs id 0 16))
        account (str "cloazured" (subs id 0 15))
        credential (identity/azure-cli-credential
                    (if tenant
                      {:tenant-id tenant :process-timeout-ms 30000}
                      {:subscription subscription :process-timeout-ms 30000}))
        principal (principal-id credential)
        group-exists? #(= "true" (az-cli "group" "exists" "--subscription" subscription "--name" group))
        failed (volatile! nil)]
    (when (group-exists?)
      (throw (ex-info "Refusing to use an existing resource group for the Data Lake Storage pilot" {})))
    (try
      (az-cli "group" "create" "--subscription" subscription "--name" group "--location" location
              "--tags" "purpose=cloazure-live-test" "--output" "none")
      (let [endpoint (az-cli "deployment" "group" "create" "--subscription" subscription
                             "--resource-group" group "--name" "cloazure-storage-datalake"
                             "--template-file" (str (io/file "services" "storage-datalake" "test-resources.bicep"))
                             "--parameters" (str "testPrincipalId=" principal) (str "accountName=" account)
                             "--query" "properties.outputs.endpoint.value" "--output" "tsv")]
        (when-not (= (str "https://" account ".dfs.core.windows.net/") endpoint)
          (throw (ex-info "Bicep returned an unexpected Data Lake Storage endpoint" {})))
        (let [endpoint (str/replace endpoint #"/$" "")]
          (await-data-access! endpoint credential)
          (f {:endpoint endpoint :account account :principal principal :credential credential})))
      (catch Throwable error
        (vreset! failed error)
        (throw error))
      (finally
        (try
          (when (group-exists?)
            (az-cli "group" "delete" "--subscription" subscription "--name" group "--yes" "--output" "none"))
          (when (group-exists?)
            (throw (ex-info "Data Lake Storage test resource group still exists" {})))
          (println "Data Lake Storage pilot cleanup verified for" group)
          (catch Throwable error
            (let [cleanup-error (ex-info (str "Data Lake Storage cleanup failed for " group) {} error)]
              (if-let [^Throwable original @failed]
                (.addSuppressed original cleanup-error)
                (throw cleanup-error)))))))))
