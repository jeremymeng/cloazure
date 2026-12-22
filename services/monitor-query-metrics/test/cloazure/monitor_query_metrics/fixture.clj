(ns cloazure.monitor-query-metrics.fixture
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

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

(def ^:private metrics-descriptor
  (delay (descriptor/load-descriptor {:service "monitor.query-metrics" :api-version "2024-02-01"})))

(defn descriptor
  "Returns the default release's Metrics Query descriptor for pilot and playback."
  []
  @metrics-descriptor)

(defn regional-endpoint
  "The Metrics Query endpoint for an Azure region name such as westus2."
  [location]
  (str "https://" location ".metrics.monitor.azure.com"))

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
      (when-not (.waitFor process 15 TimeUnit/MINUTES)
        (throw (ex-info (str operation " timed out") {})))
      (if (zero? (.exitValue process))
        (str/trim @out)
        (let [codes (->> (re-seq #"(?im)(?:\"code\"\s*:\s*\"|\bcode:\s*|\berror:\s*\()([a-z][a-z0-9]+)" @err)
                         (map second)
                         distinct
                         vec)]
          (throw (ex-info (str operation " failed") {:azure-codes codes}))))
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
      (throw (ex-info "The Azure CLI principal must have an object ID to deploy the account" {})))
    oid))

(defn- await-metrics-access!
  "Waits outside any recording until the new account's metrics can be
   queried: 403 until the reader role propagates, and 400 or 404 while the
   metrics backend doesn't know the resource yet."
  [{:keys [endpoint subscription-id resource-id credential]}]
  (let [client (az/client {:descriptor (descriptor) :endpoint endpoint :credential credential
                           :pipeline {:logging false} :opts {:timeout-ms 60000}})
        deadline (+ (System/currentTimeMillis) (* 20 60 1000))]
    (loop [delay-ms 5000]
      (let [{:keys [status]} (az/invoke client {:op :query-resources
                                                :request {:subscription-id subscription-id
                                                          :metric-namespace "Microsoft.Storage/storageAccounts"
                                                          :metric-names ["Transactions"]
                                                          :batch-request {:resourceids [resource-id]}}
                                                :opts {:throw? false :return :response}})]
        (cond
          (= 200 status) nil
          (and (or (#{400 401 403 404} status) (<= 500 status)) (< (System/currentTimeMillis) deadline))
          (do (Thread/sleep delay-ms) (recur (min 60000 (* 2 delay-ms))))
          :else (throw (ex-info "Metrics Query access to the account was not ready" {:status status})))))))

(defn with-account
  "Deploys an isolated Entra-only storage account with a Monitoring Reader
   assignment for the signed-in principal, waits until its metrics can be
   queried, calls f with {:endpoint :subscription-id :resource-id :group
   :account :credential}, then deletes the resource group and verifies it is
   gone."
  [f]
  (descriptor)
  (let [subscription (subscription)
        tenant (System/getenv "AZURE_TENANT_ID")
        location (or (System/getenv "CLOAZURE_TEST_LOCATION") "westus2")
        _ (when-not (re-matches #"[a-z0-9]+" location)
            (throw (ex-info "CLOAZURE_TEST_LOCATION must be an Azure region name" {})))
        id (str/replace (str (UUID/randomUUID)) "-" "")
        group (str "cloazure-test-monitor-metrics-" (subs id 0 16))
        account (str "cloazuremq" (subs id 0 14))
        credential (identity/azure-cli-credential
                    (if tenant
                      {:tenant-id tenant :process-timeout-ms 30000}
                      {:subscription subscription :process-timeout-ms 30000}))
        principal (principal-id credential)
        group-exists? #(= "true" (az-cli "group" "exists" "--subscription" subscription "--name" group))
        failed (volatile! nil)]
    (when (group-exists?)
      (throw (ex-info "Refusing to use an existing resource group for the Metrics Query pilot" {})))
    (try
      (az-cli "group" "create" "--subscription" subscription "--name" group "--location" location
              "--tags" "purpose=cloazure-live-test" "--output" "none")
      (let [outputs (json/decode
                     (az-cli "deployment" "group" "create" "--subscription" subscription
                             "--resource-group" group "--name" "cloazure-monitor-query-metrics"
                             "--template-file" (str (io/file "services" "monitor-query-metrics" "test-resources.bicep"))
                             "--parameters" (str "testPrincipalId=" principal) (str "accountName=" account)
                             "--query" "properties.outputs" "--output" "json"))
            resource-id (get-in outputs ["resourceId" "value"])
            region (get-in outputs ["location" "value"])]
        (when-not (and (= location region)
                       (= (str/lower-case (str "/subscriptions/" subscription "/resourceGroups/" group
                                               "/providers/Microsoft.Storage/storageAccounts/" account))
                          (str/lower-case (str resource-id))))
          (throw (ex-info "Bicep returned an unexpected storage account" {})))
        (let [resources {:endpoint (regional-endpoint location) :subscription-id subscription
                         :resource-id resource-id :group group :account account :credential credential}]
          (await-metrics-access! resources)
          (f resources)))
      (catch Throwable error
        (vreset! failed error)
        (throw error))
      (finally
        (try
          (when (group-exists?)
            (az-cli "group" "delete" "--subscription" subscription "--name" group "--yes" "--output" "none"))
          (when (group-exists?)
            (throw (ex-info "Metrics Query test resource group still exists" {})))
          (println "Metrics Query pilot cleanup verified for" group)
          (catch Throwable error
            (let [cleanup-error (ex-info (str "Metrics Query cleanup failed for " group) {} error)]
              (if-let [^Throwable original @failed]
                (.addSuppressed original cleanup-error)
                (throw cleanup-error)))))))))
