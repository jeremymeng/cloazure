(ns cloazure.appconfig.fixture
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.descriptor.load :as load]
            [cloazure.identity :as identity])
  (:import (java.nio.charset StandardCharsets)
           (java.util Base64 UUID)
           (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

(defn descriptor
  "The pinned App Configuration golden descriptor used by the pilot."
  []
  (load/from-file (io/file "emitter" "test" "goldens" "descriptors" "appconfig" "2026-04-01.json")))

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
      (throw (ex-info "The Azure CLI principal must have an object ID to deploy the store" {})))
    oid))

(defn- deleted-store-id [subscription store]
  (not-empty (az-cli "appconfig" "list-deleted" "--subscription" subscription
                     "--query" (str "[?name=='" store "'].configurationStoreId | [0]")
                     "--output" "tsv")))

(defn- await-deleted-state [lookup present?]
  (loop [remaining 30]
    (let [id (lookup)]
      (cond
        (= present? (some? id)) id
        (zero? remaining) (throw (ex-info "Timed out waiting for the store cleanup" {}))
        :else (do (Thread/sleep 2000) (recur (dec remaining)))))))

(defn- cleanup! [subscription group store location deployed?]
  (let [group-exists? (= "true" (az-cli "group" "exists" "--subscription" subscription "--name" group))
        lookup #(deleted-store-id subscription store)]
    (when group-exists?
      (az-cli "group" "delete" "--subscription" subscription "--name" group "--yes" "--output" "none"))
    (when-let [id (if deployed? (await-deleted-state lookup true) (lookup))]
      (let [expected (str "/subscriptions/" subscription "/resourceGroups/" group
                          "/providers/Microsoft.AppConfiguration/configurationStores/" store)]
        (when-not (.equalsIgnoreCase ^String expected id)
          (throw (ex-info "Refusing to purge a store not owned by the pilot resource group" {}))))
      (az-cli "appconfig" "purge" "--subscription" subscription "--name" store
              "--location" location "--yes" "--output" "none")
      (await-deleted-state lookup false))))

(defn- await-data-access!
  "Waits for the data-plane role assignment to propagate, outside any recording."
  [endpoint credential]
  (let [client (az/client {:descriptor (descriptor) :endpoint endpoint :credential credential
                           :pipeline {:logging false} :opts {:timeout-ms 30000}})
        deadline (+ (System/currentTimeMillis) (* 15 60 1000))]
    (loop [delay-ms 1000]
      (let [{:keys [status]} (az/invoke client {:op :get-key-values
                                                :request {:key "__rbac_readiness_probe__"}
                                                :opts {:throw? false}})]
        (cond
          (= 200 status) nil
          (and (= 403 status) (< (System/currentTimeMillis) deadline))
          (do (Thread/sleep delay-ms) (recur (min 30000 (* 2 delay-ms))))
          :else (throw (ex-info "App Configuration data-plane access was not granted" {:status status})))))))

(defn with-store
  "Deploys an isolated Entra ID-only App Configuration store, waits for its
   data-plane role assignment, calls f with its endpoint and credential, then
   deletes the test group and purges only the store it owned."
  [f]
  (let [subscription (subscription)
        tenant (System/getenv "AZURE_TENANT_ID")
        location (or (System/getenv "CLOAZURE_TEST_LOCATION") "westus2")
        _ (when-not (re-matches #"[a-z0-9]+" location)
            (throw (ex-info "CLOAZURE_TEST_LOCATION must be an Azure region name" {})))
        id (str/replace (str (UUID/randomUUID)) "-" "")
        group (str "cloazure-test-appconfig-" (subs id 0 16))
        store (str "cloazureac" (subs id 0 14))
        endpoint (str "https://" store ".azconfig.io")
        credential (identity/azure-cli-credential
                    (if tenant
                      {:tenant-id tenant :process-timeout-ms 30000}
                      {:subscription subscription :process-timeout-ms 30000}))
        principal (principal-id credential)
        deployed? (volatile! false)
        failed (volatile! nil)]
    (when-not (= "false" (az-cli "group" "exists" "--subscription" subscription "--name" group))
      (throw (ex-info "Refusing to use an existing resource group for the pilot" {})))
    (try
      (az-cli "group" "create" "--subscription" subscription "--name" group "--location" location
              "--tags" "purpose=cloazure-live-test" "--output" "none")
      (let [url (az-cli "deployment" "group" "create" "--subscription" subscription
                        "--resource-group" group "--name" "cloazure-appconfig"
                        "--template-file" (str (io/file "services" "appconfig" "test-resources.bicep"))
                        "--parameters" (str "testPrincipalId=" principal) (str "storeName=" store)
                        "--query" "properties.outputs.endpoint.value" "--output" "tsv")]
        (vreset! deployed? true)
        (when-not (= endpoint (str/replace url #"/$" ""))
          (throw (ex-info "Bicep returned an unexpected App Configuration endpoint" {})))
        (await-data-access! endpoint credential)
        (f {:endpoint endpoint :store store :credential credential}))
      (catch Throwable error
        (vreset! failed error)
        (throw error))
      (finally
        (try
          (cleanup! subscription group store location @deployed?)
          (println "App Configuration pilot cleanup verified for" group)
          (catch Throwable error
            (let [cleanup-error (ex-info (str "App Configuration cleanup failed for " group) {} error)]
              (if-let [^Throwable original @failed]
                (.addSuppressed original cleanup-error)
                (throw cleanup-error)))))))))
