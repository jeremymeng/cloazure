(ns cloazure.client-live-test
  "Live Key Vault round-trip and get-secrets paging through the generic client
   with a W3.2 golden descriptor (plan W3.5, W3.4, W4.1 and W3.7 acceptance;
   every call runs with :validate :both).

   Uses the vault at KEYVAULT_URL when set. Otherwise it deploys
   services/keyvault-secrets/test-resources.bicep with the az CLI into a new
   resource group cloazure-test-kvsecrets-<id> in AZURE_SUBSCRIPTION_ID
   (location CLOAZURE_TEST_LOCATION, default westus2), and deletes the group
   and purges the vault afterwards, even when the test fails. Requests
   authenticate with the Azure CLI credential (AZURE_TENANT_ID honored).
   Subscription, tenant and principal ids are never printed."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.serde.json :as json]
            [cloazure.descriptor.load :as load]
            [cloazure.identity :as identity])
  (:import (clojure.lang ExceptionInfo)
           (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.time.temporal ChronoUnit)
           (java.util Base64 Locale UUID)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

(defn- redact
  [s]
  (str/replace (str s) guid "<redacted-id>"))

(defn- az-cli
  "Runs az with args and returns trimmed stdout. Failures report stderr with
   ids redacted."
  [& args]
  (let [windows? (str/starts-with? (.toLowerCase (System/getProperty "os.name") Locale/ROOT) "windows")
        command (into (if windows? ["cmd.exe" "/c" "az"] ["az"]) (concat args ["--only-show-errors"]))
        process (.start (ProcessBuilder. ^java.util.List command))
        out (future (slurp (.getInputStream process) :encoding "UTF-8"))
        err (future (slurp (.getErrorStream process) :encoding "UTF-8"))]
    (.close (.getOutputStream process))
    (if (zero? (.waitFor process))
      (str/trim @out)
      (throw (ex-info (str "az " (str/join " " (take 2 args)) " failed: " (redact (str/trim @err))) {})))))

(defn- signed-in-object-id
  "The oid claim of the CLI's ARM token, so no Graph permission is needed."
  []
  (let [token (az-cli "account" "get-access-token" "--resource" "https://management.azure.com/"
                      "--query" "accessToken" "-o" "tsv")
        payload (second (str/split token #"\."))]
    (get (json/decode (String. (.decode (Base64/getUrlDecoder) ^String payload) StandardCharsets/UTF_8)) "oid")))

(defn- with-vault
  "Calls f with a vault URL, provisioning and cleaning up a vault when
   KEYVAULT_URL is not set."
  [f]
  (if-let [url (System/getenv "KEYVAULT_URL")]
    (f url)
    (let [subscription (or (System/getenv "AZURE_SUBSCRIPTION_ID")
                           (throw (ex-info "Set KEYVAULT_URL or AZURE_SUBSCRIPTION_ID for the live Key Vault test" {})))
          location (or (System/getenv "CLOAZURE_TEST_LOCATION") "westus2")
          group (str "cloazure-test-kvsecrets-" (subs (str (UUID/randomUUID)) 0 8))
          vault-name (atom nil)
          created? (atom false)]
      (try
        (az-cli "group" "create" "--subscription" subscription "--name" group "--location" location
                "--tags" "purpose=cloazure-live-test" "owner=cloazure" "-o" "none")
        (reset! created? true)
        (let [outputs (json/decode
                       (az-cli "deployment" "group" "create" "--subscription" subscription
                               "--resource-group" group "--name" "cloazure-kvsecrets"
                               "--template-file" (str (io/file "services" "keyvault-secrets" "test-resources.bicep"))
                               "--parameters" (str "testPrincipalId=" (signed-in-object-id))
                               "--query" "properties.outputs" "-o" "json"))]
          (reset! vault-name (get-in outputs ["keyvaultName" "value"]))
          (f (get-in outputs ["keyvaultUrl" "value"])))
        (finally
          (when @created?
            (let [deleted (try
                            (az-cli "group" "delete" "--subscription" subscription "--name" group "--yes")
                            true
                            (catch Exception e
                              (println "WARNING: resource group cleanup failed:" (ex-message e))
                              false))]
              (when (and deleted @vault-name)
                (try
                  (az-cli "keyvault" "purge" "--subscription" subscription "--name" @vault-name
                          "--location" location)
                  (catch Exception e
                    (println "WARNING: vault purge failed:" (ex-message e)))))
              (println "Live Key Vault cleanup:" (if deleted "resource group deleted" "FAILED")
                       (when @vault-name "(vault purge attempted)")))))))))

(defn- kv-client
  [url]
  (az/client {:descriptor (load/from-file (io/file "emitter" "test" "goldens" "descriptors"
                                                   "keyvault.secrets" "7.6.json"))
              :endpoint url
              :credential (identity/azure-cli-credential
                           (if-let [tenant (System/getenv "AZURE_TENANT_ID")] {:tenant-id tenant} {}))
              :opts {:timeout-ms 120000
                     ;; W3.7 acceptance: every live call checks its request
                     ;; and decoded result against the derived Malli schemas.
                     ;; Failures on real responses are filed, not relaxed
                     ;; (get-secrets paging: issue #83).
                     :validate :both}}))

(deftest ^:live key-vault-set-and-get-secret
  (with-vault
    (fn [url]
      (let [client (kv-client url)
            secret-name (str "cloazure-live-" (subs (str (UUID/randomUUID)) 0 8))
            value (str (UUID/randomUUID))
            now (.truncatedTo (Instant/now) ChronoUnit/SECONDS)
            not-before (.minusSeconds now 3600)
            expires (.plusSeconds now 86400)
            tags {"Owner Name" "cloazure" "purpose" "live-test"}
            set-result (az/invoke client {:op :set-secret
                                          :request {:secret-name secret-name
                                                    :parameters {:value value
                                                                 :content-type "text/plain"
                                                                 :tags tags
                                                                 :secret-attributes {:enabled true
                                                                                     :not-before not-before
                                                                                     :expires expires}}}})]
        (try
          (testing "set-secret decodes the bundle"
            (is (= value (:value set-result)))
            (is (= 200 (get-in (meta set-result) [:cloazure/response :status]))))
          (testing "get-secret (async) round-trips tags, content-type and unix-timestamp attributes"
            (let [got (.get ^CompletableFuture
                       (az/invoke-async client {:op :get-secret :request {:secret-name secret-name}})
                            60 TimeUnit/SECONDS)
                  attributes (:attributes got)]
              (is (= value (:value got)))
              (is (= "text/plain" (:content-type got)))
              (is (= tags (:tags got)))
              (is (= true (:enabled attributes)))
              (is (= not-before (:not-before attributes)))
              (is (= expires (:expires attributes)))
              (is (instance? Instant (:created attributes)))
              (is (str/starts-with? (:id got) (str (str/replace url #"/+$" "") "/secrets/" secret-name "/")))))
          (testing "an unknown secret is a not-found service error"
            (let [data (try (az/invoke client {:op :get-secret :request {:secret-name (str secret-name "-missing")}})
                            nil
                            (catch ExceptionInfo e (ex-data e)))]
              (is (= :cognitect.anomalies/not-found (:cognitect.anomalies/category data)))
              (is (= "SecretNotFound" (:error-code data)))
              (is (string? (:request-id data))))
            (let [r (az/invoke client {:op :get-secret :request {:secret-name (str secret-name "-missing")}
                                       :opts {:throw? false}})]
              (is (= 404 (:status r)))
              (is (= "SecretNotFound" (get-in r [:body :error :code])))))
          (finally
            (when (System/getenv "KEYVAULT_URL")
              (try (az/invoke client {:op :delete-secret :request {:secret-name secret-name}})
                   (catch Exception _ nil)))))))))

(deftest ^:live key-vault-get-secrets-paging
  (with-vault
    (fn [url]
      (let [client (kv-client url)
            prefix (str "cloazure-paging-" (subs (str (UUID/randomUUID)) 0 8) "-")
            names (mapv #(str prefix %) (range 3))]
        (try
          (doseq [n names]
            (az/invoke client {:op :set-secret :request {:secret-name n :parameters {:value "v"}}}))
          (let [invocation {:op :get-secrets :request {:maxresults 1}}
                pages (vec (az/pages client invocation))
                ids (into #{} (comp (mapcat :items) (map :id)) pages)]
            (testing "maxresults=1 splits the listing over several pages"
              (is (<= 3 (count pages)))
              (is (every? #(<= (count (:items %)) 1) pages))
              (is (every? :continuation (butlast pages)))
              (is (nil? (:continuation (peek pages)))))
            (testing "items cover every secret and decode"
              (is (every? (fn [n] (some #(str/ends-with? % (str "/secrets/" n)) ids)) names))
              (is (every? #(instance? Instant (get-in % [:attributes :created]))
                          (az/items client invocation))))
            (testing "page-async walks the same pages by continuation"
              (let [async-ids (loop [continuation nil, out []]
                                (let [page (.get ^CompletableFuture
                                            (az/page-async client (assoc invocation :continuation continuation))
                                                 60 TimeUnit/SECONDS)
                                      out (into out (map :id) (:items page))]
                                  (if-let [next (:continuation page)] (recur next out) out)))]
                (is (= ids (set async-ids))))))
          (finally
            (when (System/getenv "KEYVAULT_URL")
              (doseq [n names]
                (try (az/invoke client {:op :delete-secret :request {:secret-name n}})
                     (catch Exception _ nil))))))))))

(deftest ^:live arm-subscriptions-without-descriptor
  (let [client (az/client {:endpoint "https://management.azure.com"
                           :credential (identity/default-credential)
                           :scopes ["https://management.azure.com/.default"]
                           :api-version "2022-12-01"
                           :opts {:timeout-ms 120000}})
        r (az/request client {:method :get :path "/subscriptions" :opts {:return :response}})]
    (is (= 200 (:status r)))
    (is (vector? (get-in r [:body "value"])))
    (is (seq (get-in r [:body "value"])) "the signed-in account must see a subscription")))
