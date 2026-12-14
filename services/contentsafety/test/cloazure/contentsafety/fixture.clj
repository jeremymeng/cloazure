(ns cloazure.contentsafety.fixture
  "Disposable Azure AI Content Safety account for the API-key live test.
   The account key is read in-process and never printed."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.descriptor.load :as load])
  (:import (java.util UUID)
           (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

(defn descriptor
  "The hand-written, test-only analyzeText descriptor (not a published
   cloazure-descriptors entry); see services/contentsafety/README.md."
  []
  (load/from-file (io/file "services" "contentsafety" "test-descriptor.json")))

(defn- az-cli [& args]
  (let [windows? (str/starts-with? (System/getProperty "os.name") "Windows")
        command (into (if windows? ["cmd.exe" "/c" "az"] ["az"])
                      (concat args ["--only-show-errors"]))
        operation (str "az " (str/join " " (take 3 args)))
        process (.start (ProcessBuilder. ^java.util.List command))
        out (future (slurp (.getInputStream process) :encoding "UTF-8"))
        err (future (slurp (.getErrorStream process) :encoding "UTF-8"))]
    (.close (.getOutputStream process))
    (try
      (when-not (.waitFor process 15 TimeUnit/MINUTES)
        (throw (ex-info (str operation " timed out") {})))
      (if (zero? (.exitValue process))
        (str/trim @out)
        ;; Report only error codes: stderr can echo resource IDs.
        (let [codes (->> (concat (re-seq #"AADSTS[0-9]+" @err)
                                 (map second (re-seq #"(?im)(?:\"code\"\s*:\s*\"|\bcode:\s*|\berror:\s*\()([a-z][a-z0-9]+)" @err)))
                         distinct
                         vec)]
          (throw (ex-info (str operation " failed" (when (seq codes) (str " (" (str/join ", " codes) ")")))
                          {:azure-codes codes}))))
      (finally
        (when (.isAlive process) (.destroyForcibly process))))))

(defn- subscription []
  (let [id (or (not-empty (System/getenv "AZURE_SUBSCRIPTION_ID"))
               (az-cli "account" "show" "--query" "id" "--output" "tsv"))]
    (when-not (re-matches guid id)
      (throw (ex-info "Sign in to the test subscription with az or set AZURE_SUBSCRIPTION_ID" {})))
    id))

(defn- deleted-account-id [subscription account]
  (not-empty (az-cli "cognitiveservices" "account" "list-deleted" "--subscription" subscription
                     "--query" (str "[?name=='" account "'].id | [0]") "--output" "tsv")))

(defn- await-state [lookup present?]
  (loop [remaining 60]
    (let [id (lookup)]
      (cond
        (= present? (some? id)) id
        (zero? remaining) (throw (ex-info "Timed out waiting for the account cleanup" {}))
        :else (do (Thread/sleep 5000) (recur (dec remaining)))))))

(defn- cleanup! [subscription group account location deployed?]
  (let [group-exists? #(= "true" (az-cli "group" "exists" "--subscription" subscription "--name" group))
        lookup #(deleted-account-id subscription account)]
    (when (group-exists?)
      (az-cli "group" "delete" "--subscription" subscription "--name" group "--yes" "--output" "none"))
    (when (group-exists?)
      (throw (ex-info "The test resource group still exists after deletion" {})))
    (when-let [^String id (if deployed? (await-state lookup true) (lookup))]
      (let [lower (str/lower-case id)]
        (when-not (and (str/includes? lower (str "/resourcegroups/" (str/lower-case group) "/"))
                       (str/ends-with? lower (str "/deletedaccounts/" (str/lower-case account))))
          (throw (ex-info "Refusing to purge an account not owned by the pilot resource group" {}))))
      (az-cli "cognitiveservices" "account" "purge" "--subscription" subscription
              "--location" location "--resource-group" group "--name" account "--output" "none")
      (await-state lookup false))))

(defn- await-key-access!
  "A new account's key can take minutes to reach the data plane. Waits outside
   any recording."
  [endpoint key]
  (let [client (az/client {:descriptor (descriptor) :endpoint endpoint :credential key
                           :pipeline {:logging false} :opts {:timeout-ms 30000}})
        deadline (+ (System/currentTimeMillis) (* 10 60 1000))]
    (loop [delay-ms 2000]
      (let [status (try (:status (az/invoke client {:op :analyze-text
                                                    :request {:body {:text "readiness probe"}}
                                                    :opts {:throw? false}}))
                        (catch Exception _ :unreachable))]
        (cond
          (= 200 status) nil
          (< (System/currentTimeMillis) deadline)
          (do (Thread/sleep delay-ms) (recur (min 30000 (* 2 delay-ms))))
          :else (throw (ex-info "The Content Safety key was not accepted in time"
                                {:status (when (integer? status) status)})))))))

(defn- account-key [subscription group account which]
  (let [key (az-cli "cognitiveservices" "account" "keys" "list" "--subscription" subscription
                    "--resource-group" group "--name" account "--query" which "--output" "tsv")]
    (when (str/blank? key)
      (throw (ex-info "The Content Safety account returned no key" {})))
    key))

(defn with-account
  "Deploys an isolated Content Safety account, calls f with
   {:endpoint :account :key1 :key2} (keys as strings, never printed), then
   deletes the test group and purges only the account it owned."
  [f]
  (let [subscription (subscription)
        location (or (not-empty (System/getenv "CLOAZURE_CONTENT_SAFETY_LOCATION")) "westus2")
        sku (or (not-empty (System/getenv "CLOAZURE_CONTENT_SAFETY_SKU")) "F0")
        _ (when-not (re-matches #"[a-z0-9]+" location)
            (throw (ex-info "CLOAZURE_CONTENT_SAFETY_LOCATION must be an Azure region name" {})))
        _ (when-not (#{"F0" "S0"} sku)
            (throw (ex-info "CLOAZURE_CONTENT_SAFETY_SKU must be F0 or S0" {})))
        id (str/replace (str (UUID/randomUUID)) "-" "")
        group (str "cloazure-test-contentsafety-" (subs id 0 16))
        account (str "cloazurecs" (subs id 0 14))
        endpoint (str "https://" account ".cognitiveservices.azure.com")
        deployed? (volatile! false)
        failed (volatile! nil)]
    (when-not (= "false" (az-cli "group" "exists" "--subscription" subscription "--name" group))
      (throw (ex-info "Refusing to use an existing resource group for the pilot" {})))
    (try
      (az-cli "group" "create" "--subscription" subscription "--name" group "--location" location
              "--tags" "purpose=cloazure-live-test" "--output" "none")
      (let [url (az-cli "deployment" "group" "create" "--subscription" subscription
                        "--resource-group" group "--name" "cloazure-contentsafety"
                        "--template-file" (str (io/file "services" "contentsafety" "test-resources.bicep"))
                        "--parameters" (str "accountName=" account) (str "skuName=" sku)
                        "--query" "properties.outputs.endpoint.value" "--output" "tsv")]
        (vreset! deployed? true)
        (when-not (= endpoint (str/replace url #"/$" ""))
          (throw (ex-info "Bicep returned an unexpected Content Safety endpoint" {})))
        (let [key1 (account-key subscription group account "key1")
              key2 (account-key subscription group account "key2")]
          (await-key-access! endpoint (credential/key-credential key1))
          (f {:endpoint endpoint :account account :key1 key1 :key2 key2})))
      (catch Throwable error
        (vreset! failed error)
        (throw error))
      (finally
        (try
          (cleanup! subscription group account location @deployed?)
          (println "Content Safety cleanup verified for" group)
          (catch Throwable error
            (let [cleanup-error (ex-info (str "Content Safety cleanup failed for " group) {} error)]
              (if-let [^Throwable original @failed]
                (.addSuppressed original cleanup-error)
                (throw cleanup-error)))))))))
