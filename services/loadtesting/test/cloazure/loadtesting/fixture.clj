(ns cloazure.loadtesting.fixture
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

(def descriptor-ref
  "cloazure-descriptors commit (jeremymeng/cloazure-descriptors#4) that publishes
   loadtesting 2026-04-01. Switch to a release tag once that PR is released."
  "7d54992b716a39f944fd87594270acae4d55c870314c2d1b4eac3c83e441b5de")

(def ^:private cached-descriptor
  (delay (descriptor/load {:service "loadtesting" :api-version "2026-04-01" :ref descriptor-ref})))

(defn descriptor
  "The Load Testing 2026-04-01 descriptor used by the pilot."
  []
  @cached-descriptor)

(def client-name
  "The descriptor's root client for test administration."
  :load-test-administration-client)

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
      (when-not (.waitFor process 20 TimeUnit/MINUTES)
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

(defn- required-env [name]
  (let [value (System/getenv name)]
    (when-not (and value (re-matches guid value))
      (throw (ex-info (str "Set " name " to the test " (if (= name "AZURE_TENANT_ID") "tenant" "subscription")) {})))
    value))

(defn- principal-id [credential]
  (let [{:keys [token]} (future/deref-unwrapped
                         (credential/get-token credential {:scopes ["https://management.azure.com/.default"]}))
        ^String payload (second (str/split token #"\."))
        claims (json/decode (String. (.decode (Base64/getUrlDecoder) payload) StandardCharsets/UTF_8))
        oid (get claims "oid")]
    (when-not (and (string? oid) (re-matches guid oid))
      (throw (ex-info "The Azure CLI principal must have an object ID to deploy the resource" {})))
    oid))

(defn- group-exists? [subscription group]
  (= "true" (az-cli "group" "exists" "--subscription" subscription "--name" group)))

(defn- deployment-exists? [subscription deployment]
  (not (str/blank? (az-cli "deployment" "sub" "list" "--subscription" subscription
                           "--query" (str "[?name=='" deployment "'].name | [0]") "--output" "tsv"))))

(defn- cleanup! [subscription group deployment]
  (when (group-exists? subscription group)
    (az-cli "group" "delete" "--subscription" subscription "--name" group "--yes" "--output" "none"))
  (when (deployment-exists? subscription deployment)
    (az-cli "deployment" "sub" "delete" "--subscription" subscription "--name" deployment))
  (when (group-exists? subscription group)
    (throw (ex-info "The test resource group still exists after deletion" {})))
  (when (deployment-exists? subscription deployment)
    (throw (ex-info "The subscription deployment record still exists after deletion" {}))))

(defn- await-data-access!
  "Waits for the data-plane role assignment to propagate, outside any recording.
   A missing test is a 404 once the principal is authorized and a 403 before."
  [endpoint credential]
  (let [client (az/client {:descriptor (descriptor) :client client-name
                           :endpoint endpoint :credential credential
                           :pipeline {:logging false} :opts {:timeout-ms 30000}})
        deadline (+ (System/currentTimeMillis) (* 15 60 1000))]
    (loop [delay-ms 1000]
      (let [{:keys [status]} (az/invoke client {:op :get-test
                                                :request {:test-id "rbac-readiness-probe"}
                                                :opts {:throw? false}})]
        (cond
          (= 404 status) nil
          (and (#{401 403} status) (< (System/currentTimeMillis) deadline))
          (do (Thread/sleep delay-ms) (recur (min 30000 (* 2 delay-ms))))
          :else (throw (ex-info "Load Testing data-plane access was not granted" {:status status})))))))

(defn with-resource
  "Deploys a new resource group and an isolated Azure Load Testing resource
   with a subscription-scope Bicep deployment, waits for its data-plane role
   assignment, calls f with its endpoint and credential, then deletes the group
   and the deployment record and verifies both are gone. The tenant and
   subscription come from AZURE_TENANT_ID and AZURE_SUBSCRIPTION_ID only."
  [f]
  (let [tenant (required-env "AZURE_TENANT_ID")
        subscription (required-env "AZURE_SUBSCRIPTION_ID")
        location (or (System/getenv "CLOAZURE_TEST_LOCATION") "westus2")
        _ (when-not (re-matches #"[a-z0-9]+" location)
            (throw (ex-info "CLOAZURE_TEST_LOCATION must be an Azure region name" {})))
        id (str/replace (str (UUID/randomUUID)) "-" "")
        group (str "cloazure-test-loadtesting-" (subs id 0 16))
        deployment group
        resource (str "cloazurelt" (subs id 0 14))
        credential (identity/azure-cli-credential {:tenant-id tenant :process-timeout-ms 30000})
        principal (principal-id credential)
        failed (volatile! nil)]
    (when (group-exists? subscription group)
      (throw (ex-info "Refusing to use an existing resource group for the pilot" {})))
    (try
      (let [host (az-cli "deployment" "sub" "create" "--subscription" subscription
                         "--location" location "--name" deployment
                         "--template-file" (str (io/file "services" "loadtesting" "test-resources.bicep"))
                         "--parameters" (str "groupName=" group) (str "testPrincipalId=" principal)
                         (str "resourceName=" resource) (str "location=" location)
                         "--query" "properties.outputs.dataPlaneUri.value" "--output" "tsv")
            endpoint (-> host (str/replace #"^https://" "") (str/replace #"/$" ""))]
        (when-not (re-matches #"(?i)[a-z0-9.-]+\.cnt-prod\.loadtesting\.azure\.com" endpoint)
          (throw (ex-info "Bicep returned an unexpected Load Testing data-plane host" {})))
        (await-data-access! endpoint credential)
        (f {:endpoint endpoint :credential credential}))
      (catch Throwable error
        (vreset! failed error)
        (throw error))
      (finally
        (try
          (cleanup! subscription group deployment)
          (println "Load Testing pilot cleanup verified for" group)
          (catch Throwable error
            (let [cleanup-error (ex-info (str "Load Testing cleanup failed for " group) {} error)]
              (if-let [^Throwable original @failed]
                (.addSuppressed original cleanup-error)
                (throw cleanup-error)))))))))
