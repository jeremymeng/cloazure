(ns cloazure.arm-resources.fixture
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cloazure.descriptor.load :as load]
            [cloazure.identity :as identity])
  (:import (java.util UUID)
           (java.util.concurrent TimeUnit)))

(set! *warn-on-reflection* true)

(def location "Fixed Azure region for both the live and playback requests." "westus2")
(def tag "The tag used to scope ARM lists and identify groups owned by the run." "cloazurePilot")
(def recording-file "The test-proxy path for the shared lifecycle scenario."
  "services/arm-resources/recordings/resources-lifecycle.json")

(defn descriptor
  "Loads the pinned ARM Resources golden descriptor."
  []
  (load/from-file (io/file "emitter" "test" "goldens" "descriptors" "arm.resources" "2025-04-01.json")))

(defn groups
  "Returns the seed and CRUD group names for a real or redacted run nonce."
  [nonce]
  {:seed (str "cloazure-test-arm-" nonce "-seed")
   :crud (str "cloazure-test-arm-" nonce "-crud")})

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
        (let [auth-code (re-find #"AADSTS[0-9]+" @err)]
          (throw (ex-info (str operation " failed"
                               (when auth-code (str " (" auth-code "); sign in to the test subscription"))
                               (when-not auth-code "; check Azure CLI access to the test subscription"))
                          {}))))
      (finally
        (when (.isAlive process) (.destroyForcibly process))))))

(defn- subscription []
  (let [id (or (System/getenv "AZURE_SUBSCRIPTION_ID")
               (az-cli "account" "show" "--query" "id" "--output" "tsv"))]
    (when-not (re-matches #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}" id)
      (throw (ex-info "Sign in to the test subscription with az or set AZURE_SUBSCRIPTION_ID" {})))
    id))

(defn- group-exists? [sub group]
  (case (az-cli "group" "exists" "--subscription" sub "--name" group "--output" "tsv")
    "true" true
    "false" false
    (throw (ex-info "Azure CLI returned an unexpected resource group existence result" {}))))

(defn- delete-owned-group! [sub nonce group]
  (when (group-exists? sub group)
    (when-not (= nonce (az-cli "group" "show" "--subscription" sub "--name" group
                               "--query" (str "tags." tag) "--output" "tsv"))
      (throw (ex-info "Refusing to delete a resource group without this run's ownership tag" {})))
    (az-cli "group" "delete" "--subscription" sub "--name" group "--yes" "--output" "none")
    (when (group-exists? sub group)
      (throw (ex-info "Azure CLI reported deletion but the resource group still exists" {})))))

(defn with-resources
  "Deploys the seed group and its resources outside the recorded scenario,
   then cleans up both disposable groups, including on failure."
  [f]
  (let [sub (subscription)
        nonce (subs (str/replace (str (UUID/randomUUID)) "-" "") 0 16)
        {:keys [seed crud] :as names} (groups nonce)
        credential (identity/azure-cli-credential {:subscription sub :process-timeout-ms 30000})
        failed (volatile! nil)]
    (doseq [group [seed crud]]
      (when (group-exists? sub group)
        (throw (ex-info "Refusing to use an existing resource group for the ARM pilot" {:group group}))))
    (try
      (az-cli "group" "create" "--subscription" sub "--name" seed "--location" location
              "--tags" (str tag "=" nonce) "--output" "none")
      (az-cli "deployment" "group" "create" "--subscription" sub "--resource-group" seed
              "--name" "cloazure-arm-pilot"
              "--template-file" (str (io/file "services" "arm-resources" "test-resources.bicep"))
              "--output" "none")
      (f {:subscription sub :nonce nonce :groups names :credential credential})
      (catch Throwable error
        (vreset! failed error)
        (throw error))
      (finally
        (let [errors (into []
                           (keep (fn [group]
                                   (try (delete-owned-group! sub nonce group)
                                        nil
                                        (catch Exception e
                                          (ex-info "ARM pilot cleanup failed" {:group group} e)))))
                           [crud seed])]
          (when-let [^Throwable first-error (first errors)]
            (let [^Throwable error (or @failed first-error)]
              (doseq [^Throwable cleanup-error (if @failed errors (rest errors))]
                (.addSuppressed error cleanup-error))
              (when-not @failed (throw error)))))))))
