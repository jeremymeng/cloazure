(ns cloazure.document-intelligence.fixture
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

(def ^:private service-descriptor
  (delay (descriptor/load-descriptor {:service "documentintelligence" :api-version "2024-11-30"})))

(defn descriptor
  "Returns the released Document Intelligence descriptor used in all test tiers."
  []
  @service-descriptor)

(defn sample-pdf
  "Returns the committed, single-page synthetic document as bytes."
  []
  (java.nio.file.Files/readAllBytes
   (.toPath (io/file "services" "document-intelligence" "fixtures" "sample.pdf"))))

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
        (let [codes (->> (concat (re-seq #"AADSTS[0-9]+" @err)
                                 (map second (re-seq #"(?im)(?:\"code\"\s*:\s*\"|\bcode:\s*|\berror:\s*\()([a-z][a-z0-9]+)" @err)))
                         distinct
                         vec)]
          (throw (ex-info (str operation " failed") {:azure-codes codes}))))
      (finally
        (when (.isAlive process) (.destroyForcibly process))))))

(defn- subscription []
  (let [id (or (not-empty (System/getenv "AZURE_SUBSCRIPTION_ID"))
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

(defn- await-state [lookup present?]
  (loop [remaining 60]
    (let [id (lookup)]
      (cond
        (= present? (some? id)) id
        (zero? remaining) (throw (ex-info "Timed out waiting for Document Intelligence account cleanup" {}))
        :else (do (Thread/sleep 5000) (recur (dec remaining)))))))

(defn- cleanup! [subscription group account location group-exists? deployed?]
  (let [lookup #(not-empty
                 (az-cli "cognitiveservices" "account" "list-deleted" "--subscription" subscription
                         "--query" (str "[?name=='" account "'].id | [0]") "--output" "tsv"))]
    (when (group-exists?)
      (az-cli "group" "delete" "--subscription" subscription "--name" group "--yes" "--output" "none"))
    (when (group-exists?)
      (throw (ex-info "The test resource group still exists after deletion" {})))
    (when-let [id (if deployed? (await-state lookup true) (lookup))]
      (let [expected (str "/subscriptions/" subscription "/providers/Microsoft.CognitiveServices/locations/"
                          location "/resourceGroups/" group "/deletedAccounts/" account)]
        (when-not (.equalsIgnoreCase ^String expected id)
          (throw (ex-info "Refusing to purge an account not owned by the pilot resource group" {}))))
      (az-cli "cognitiveservices" "account" "purge" "--subscription" subscription
              "--location" location "--resource-group" group "--name" account "--output" "none")
      (await-state lookup false))))

(defn- await-data-access! [endpoint credential]
  (let [client (az/client {:descriptor (descriptor) :client :document-intelligence-client
                           :endpoint endpoint :credential credential
                           :pipeline {:logging false} :opts {:timeout-ms 30000}})
        result-id (str (UUID/randomUUID))
        deadline (+ (System/nanoTime) (.toNanos TimeUnit/MINUTES 10))]
    (loop [delay-ms 1000]
      (let [{:keys [status]} (az/invoke client {:op :get-analyze-result
                                                :request {:model-id "prebuilt-read" :result-id result-id}
                                                :opts {:throw? false :return :response}})]
        (cond
          (= 404 status) nil
          (and (#{401 403} status) (< (System/nanoTime) deadline))
          (do (Thread/sleep delay-ms) (recur (min 30000 (* 2 delay-ms))))
          :else (throw (ex-info "Document Intelligence data-plane access was not granted" {:status status})))))))

(defn with-account
  "Deploys an isolated Entra-only account, waits for RBAC, calls f with the
   endpoint and credential, then deletes the test group and purges the account."
  [f]
  (let [subscription (subscription)
        tenant (not-empty (System/getenv "AZURE_TENANT_ID"))
        location (or (not-empty (System/getenv "CLOAZURE_TEST_LOCATION")) "westus2")
        _ (when-not (re-matches #"[a-z0-9]+" location)
            (throw (ex-info "CLOAZURE_TEST_LOCATION must be an Azure region name" {})))
        nonce (subs (str/replace (str (UUID/randomUUID)) "-" "") 0 16)
        group (str "cloazure-test-document-intelligence-" nonce)
        account (str "cloazuredoc" nonce)
        endpoint (str "https://" account ".cognitiveservices.azure.com")
        credential (identity/azure-cli-credential
                    (if tenant
                      {:tenant-id tenant :process-timeout-ms 30000}
                      {:subscription subscription :process-timeout-ms 30000}))
        principal (principal-id credential)
        group-state #(az-cli "group" "exists" "--subscription" subscription "--name" group)
        deployed? (volatile! false)
        failure (volatile! nil)]
    (when-not (= "false" (group-state))
      (throw (ex-info "Refusing to use an existing resource group for the pilot" {})))
    (try
      (az-cli "group" "create" "--subscription" subscription "--name" group "--location" location
              "--tags" "purpose=cloazure-live-test" "--output" "none")
      (let [url (az-cli "deployment" "group" "create" "--subscription" subscription
                        "--resource-group" group "--name" "cloazure-document-intelligence"
                        "--template-file" (str (io/file "services" "document-intelligence" "test-resources.bicep"))
                        "--parameters" (str "accountName=" account) (str "testPrincipalId=" principal)
                        "--query" "properties.outputs.endpoint.value" "--output" "tsv")]
        (vreset! deployed? true)
        (when-not (= endpoint (str/replace url #"/$" ""))
          (throw (ex-info "Bicep returned an unexpected Document Intelligence endpoint" {})))
        (await-data-access! endpoint credential)
        (f {:endpoint endpoint :credential credential}))
      (catch Throwable error
        (vreset! failure error)
        (throw error))
      (finally
        (try
          (cleanup! subscription group account location #(= "true" (group-state)) @deployed?)
          (println "Document Intelligence cleanup verified for" group)
          (catch Throwable error
            (let [cleanup-error (ex-info (str "Document Intelligence cleanup failed for " group) {} error)]
              (if-let [^Throwable original @failure]
                (.addSuppressed original cleanup-error)
                (throw cleanup-error)))))))))
