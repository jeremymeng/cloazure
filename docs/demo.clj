;; cloazure REPL demo: the three pilot services through one generic client.
;;
;; Covers Key Vault Secrets, App Configuration (Microsoft Entra ID only) and
;; ARM Resources: loading descriptors, authentication, sync and async
;; operations, request examples, paging, long-running operations (LROs),
;; errors as data, sub-clients, client defaults and the descriptor-free base layer.
;;
;; Every section runs against real Azure. It deploys its own disposable
;; resource group with the pilot's live-test fixture (services/<svc>/test)
;; and deletes it in `finally`, purging soft-deleted vaults and stores. It
;; never touches existing resources. Requirements are those of the pilots'
;; live tests: JDK 17+, the Clojure CLI, and the Azure CLI with Bicep, signed
;; in (`az login`) to a test subscription (or AZURE_SUBSCRIPTION_ID) where
;; you can create resource groups and role assignments.
;;
;; From the repository root:
;;
;;   clojure -M:dev -i docs/demo.clj -e "(cloazure.demo/run-all)"
;;
;; or, in a REPL started with `clojure -M:dev`:
;;
;;   (load-file "docs/demo.clj")
;;   (cloazure.demo/run-key-vault)           ; or run-app-configuration,
;;                                            ; run-arm-resources, run-all
;;
;; The (comment ...) block at the end explores a client interactively.
;; Output shows demo details and synthetic example values, never subscription
;; or tenant IDs, tokens or secret values.

(ns cloazure.demo
  ;; Loaded with load-file, so the namespace needn't match the file path.
  {:clj-kondo/config '{:linters {:namespace-name-mismatch {:level :off}
                                 :unresolved-namespace {:exclude [kv-ops]}}}}
  (:require [clojure.core.async :as a]
            [clojure.java.io :as io]
            [clojure.repl :refer [doc]]
            [clojure.string :as str]
            [cloazure.async :as ca]
            [cloazure.client :as az]
            [cloazure.core.future :as future]
            [cloazure.descriptor.load :as load]
            [cloazure.identity :as id]
            ;; Loaded for :validate, az/doc schema forms and az/example.
            [cloazure.malli])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

;; Setup ----------------------------------------------------------------------

;; The pilots pin golden descriptors from the emitter's tests. Applications
;; would load released descriptors from cloazure-descriptors instead.
(defn descriptor
  "Loads the pinned golden descriptor for service at api-version."
  [service api-version]
  (load/from-file (io/file "emitter" "test" "goldens" "descriptors" service (str api-version ".json"))))

(defn- fixture
  "Loads a pilot's live-test fixture (not on the :dev classpath) and returns
   the function that provisions and cleans up its disposable resources."
  [service file sym]
  (load-file (str (io/file "services" service "test" "cloazure" file "fixture.clj")))
  @(resolve sym))

;; Authentication: DefaultAzureCredential order (workload identity, managed
;; identity, Azure CLI, Azure Developer CLI). On a dev box this resolves to
;; the Azure CLI sign-in, the principal the fixtures grant data access to.
;; Token scopes come from each descriptor's auth section.
(defonce ^{:doc "The demo's credential, created on first use."} credential
  (delay (id/default-credential)))

(defn- show [label value]
  (println (str "  " label ":") (pr-str value)))

(defn- section [title]
  (println)
  (println (str "== " title " " (apply str (repeat (max 0 (- 70 (count title))) "=")))))

(defn- safely
  "Runs f, replacing failures with an ex-info carrying only the status and
   error code: client anomalies can hold request headers and bodies."
  [f]
  (try
    (f)
    (catch Exception e
      (let [^Throwable e (loop [^Throwable e e]
                           (if (and (nil? (ex-data e)) (.getCause e)) (recur (.getCause e)) e))
            {:keys [status error-code] :cognitect.anomalies/keys [category]} (ex-data e)
            ^Throwable safe (ex-info (str "Demo step failed: " (.getSimpleName (class e)))
                                     (cond-> {}
                                       (keyword? category) (assoc :category category)
                                       (integer? status) (assoc :status status)
                                       (and (string? error-code) (re-matches #"[A-Za-z][A-Za-z0-9_]{0,48}" error-code))
                                       (assoc :error-code error-code)))]
        (.setStackTrace safe (.getStackTrace e))
        (throw safe)))))

(defn- wait! [poller]
  (future/deref-unwrapped (az/wait poller {:interval-ms 1000 :timeout-ms 600000})))

;; Key Vault Secrets ----------------------------------------------------------

(defn- secret-name [id] (second (re-find #"/secrets/([^/]+)" id)))

(defn key-vault-demo
  "Walks through Key Vault Secrets 7.6 against the vault at endpoint."
  [endpoint]
  (section "Key Vault Secrets: the generic descriptor client")
  (let [kv (az/client {:descriptor (descriptor "keyvault.secrets" "7.6")
                       :endpoint endpoint
                       :credential @credential
                       :opts {:validate :both :timeout-ms 30000}})
        set-doc (az/doc kv :set-secret)]
    (show "operations" (az/ops kv))
    (show "set-secret http" (:http set-doc))
    (show "set-secret params" (mapv :name (:params set-doc)))
    (show "set-secret has Malli forms" (some? (get-in set-doc [:malli :request])))

    (section "Key Vault Secrets: invoke (sync) and invoke-async")
    (let [demo {:secret-name "demo-greeting"}
          v1 (az/invoke kv {:op :set-secret
                            :request (assoc demo :parameters {:value "hello" :content-type "text/plain"
                                                              :tags {"source" "cloazure-demo"}})})
          v2 (future/deref-unwrapped
              (az/invoke-async kv {:op :set-secret
                                   :request (assoc demo :parameters {:value "hello again"})}))
          current (az/invoke kv {:op :get-secret :request demo})
          response (az/invoke kv {:op :get-secret :request demo :opts {:return :response}})]
      (show "versions created" (count (distinct [(:id v1) (:id v2)])))
      (show "first version tags" (:tags v1))
      (show "current value is the second version" (= (:id v2) (:id current)))
      (show "created is an Instant" (instance? Instant (get-in current [:attributes :created])))
      (show ":return :response status" (:status response))
      (az/invoke kv {:op :set-secret :request {:secret-name "demo-farewell" :parameters {:value "bye"}}})

      (section "Key Vault Secrets: errors as data")
      (let [{:keys [status] :cloazure/keys [error]}
            (az/invoke kv {:op :get-secret :request {:secret-name "demo-missing"} :opts {:throw? false}})]
        (show "missing secret status" status)
        (show "error code" (:error-code error))
        (show "anomaly category" (:cognitect.anomalies/category error)))

      (section "Key Vault Secrets: paging")
      (let [pages (vec (az/pages kv {:op :get-secrets :request {:maxresults 1}}))]
        (show "pages at maxresults=1" (count pages))
        (show "items per page" (mapv (comp count :items) pages))
        (show "secret names" (into (sorted-set) (map (comp secret-name :id)) (mapcat :items pages))))
      (show "versions of demo-greeting (lazy items)"
            (count (az/items kv {:op :get-secret-versions :request (assoc demo :maxresults 1)})))
      (let [ch (ca/items-chan (az/page-fn kv {:op :get-secrets}) {})]
        (show "secret names via core.async"
              (into (sorted-set) (map (comp secret-name :id)) (a/<!! (a/into [] ch)))))

      (section "Key Vault Secrets: long-running delete and recover")
      (let [poller (az/begin kv {:op :delete-secret :request demo
                                 :poll {:op :get-deleted-secret :request demo}})
            deleted (wait! poller)]
        (show "delete status" (az/status poller))
        (show "recovery id ends with" (last (str/split (:recovery-id deleted) #"/" -1))))
      (show "deleted secrets" (into (sorted-set) (map (comp secret-name :id))
                                    (az/items kv {:op :get-deleted-secrets})))
      (let [poller (az/begin kv {:op :recover-deleted-secret :request demo
                                 :poll {:op :get-secret :request demo}})
            recovered (wait! poller)]
        (show "recover status" (az/status poller))
        (show "recovered the current version" (= (:id v2) (:id recovered)))))))

(defn run-key-vault
  "Deploys a disposable vault, runs key-vault-demo, then deletes and purges it."
  []
  ((fixture "keyvault-secrets" "keyvault_secrets" 'cloazure.keyvault-secrets.fixture/with-vault)
   (fn [{:keys [endpoint]}] (safely #(key-vault-demo endpoint)))))

;; App Configuration ----------------------------------------------------------

(def ^:private kv-type "application/vnd.microsoft.appconfig.kv+json")
(def ^:private snapshot-type "application/vnd.microsoft.appconfig.snapshot+json")

(defn app-configuration-demo
  "Walks through App Configuration 2026-04-01 against the store at endpoint."
  [endpoint]
  (section "App Configuration: Entra ID only client")
  (let [ac (az/client {:descriptor (descriptor "appconfig" "2026-04-01")
                       :endpoint endpoint
                       :credential @credential
                       :opts {:validate :both :timeout-ms 30000}})
        put (fn [k label value & {:as request}]
              {:op :put-key-value
               :request (merge {:key k :label label :content-type kv-type :entity {:value value}} request)})]
    (show "operation count" (count (az/ops ac)))

    (section "App Configuration: conditional writes")
    (let [created (az/invoke ac (put "demo/color" "demo" "blue" :if-none-match "*"))
          updated (az/invoke ac (put "demo/color" "demo" "green" :if-match (str "\"" (:etag created) "\"")))
          stale (az/invoke ac (assoc-in (put "demo/color" "demo" "red" :if-match (str "\"" (:etag created) "\""))
                                        [:opts :throw?] false))]
      (show "created" (select-keys created [:key :label :value]))
      (show "updated with If-Match" (:value updated))
      (show "stale If-Match status" (:status stale)))
    (az/invoke ac (put "demo/size" "demo" "large"))

    (section "App Configuration: async fan-out and paging")
    (let [writes (into [] (mapcat (fn [batch]
                                    ;; Ten concurrent writes at a time, gathered with deref-unwrapped.
                                    (mapv future/deref-unwrapped
                                          (mapv #(az/invoke-async ac (put (format "demo/page/%03d" %) "demo-page" (str %)))
                                                batch))))
                       (partition-all 10 (range 101)))
          pages (vec (az/pages ac {:op :get-key-values :request {:key "demo/page/*" :label "demo-page"
                                                                 :select ["key"]}}))]
      (show "key-values written concurrently" (count writes))
      (show "service pages" (count pages))
      (show "items per page" (mapv (comp count :items) pages)))
    (show "labels" (into (sorted-set) (map :name) (az/items ac {:op :get-labels :request {:name "demo*"}})))

    (section "App Configuration: snapshot creation LRO")
    (let [poller (az/begin ac {:op :create-snapshot
                               :request {:name "demo-snapshot" :content-type snapshot-type
                                         :entity {:filters [{:key "demo/*" :label "demo"}]
                                                  :retention-period 3600}}})
          snapshot (wait! poller)]
      (show "create status" (az/status poller))
      (show "snapshot" (select-keys snapshot [:name :status :items-count]))
      (show "snapshot contents"
            (into (sorted-map) (map (juxt :key :value))
                  (az/items ac {:op :get-key-values :request {:snapshot "demo-snapshot"}}))))))

(defn run-app-configuration
  "Deploys a disposable store, runs app-configuration-demo, then deletes and
   purges it. Waiting for the data-plane role assignment can take minutes."
  []
  ((fixture "appconfig" "appconfig" 'cloazure.appconfig.fixture/with-store)
   (fn [{:keys [endpoint]}] (safely #(app-configuration-demo endpoint)))))

;; ARM Resources --------------------------------------------------------------

(defn arm-resources-demo
  "Walks through ARM Resources 2025-04-01. groups holds the fixture's seed
   group (with two managed identities) and the name for a group to create;
   both carry the fixture's tag with value nonce, so cleanup can find them."
  [{:keys [subscription nonce] {:keys [seed crud]} :groups}]
  (section "ARM Resources: client defaults and sub-clients")
  (let [tag (deref (resolve 'cloazure.arm-resources.fixture/tag))
        location (deref (resolve 'cloazure.arm-resources.fixture/location))
        arm (-> (az/client {:descriptor (descriptor "arm.resources" "2025-04-01")
                            :credential @credential
                            :opts {:validate :both :timeout-ms 30000}})
                ;; Bind the subscription once instead of passing it per request.
                (az/with-defaults {:subscription-id subscription}))
        groups (az/sub-client arm :resource-groups)
        resources (az/sub-client arm :resources)]
    (show "resource-groups operations" (az/ops groups))

    (section "ARM Resources: create, update and read a resource group")
    ;; Display only: replace the sample values before invoking the operation.
    (show "example request (not sent)" (az/example groups :resource-groups-create-or-update))
    (let [{:keys [status]} (az/invoke groups {:op :resource-groups-create-or-update
                                              :request {:resource-group-name crud
                                                        :parameters {:location location
                                                                     :tags {tag nonce "stage" "created"}}}
                                              :opts {:return :response}})
          _ (az/invoke groups {:op :resource-groups-update
                               :request {:resource-group-name crud
                                         :parameters {:tags {tag nonce "stage" "updated"}}}})
          current (az/invoke groups {:op :resource-groups-get :request {:resource-group-name crud}})]
      (show "create status" status)
      (show "group" (-> (select-keys current [:location :tags])
                        (update :tags dissoc tag)
                        (assoc :provisioning-state (get-in current [:properties :provisioning-state])))))
    (show "groups tagged for this run"
          (count (az/items groups {:op :resource-groups-list
                                   :request {:filter (str "tagName eq '" tag "' and tagValue eq '" nonce "'")}})))

    (section "ARM Resources: paging with $top=1")
    (let [pages (vec (az/pages resources {:op :resources-list-by-resource-group
                                          :request {:resource-group-name seed :top 1}}))]
      (show "pages" (count pages))
      (show "resources" (into (sorted-set) (comp (mapcat :items) (map :name)) pages)))

    (section "ARM Resources: the descriptor-free base layer")
    (let [raw (az/client {:endpoint "https://management.azure.com"
                          :credential @credential
                          :scopes ["https://management.azure.com/.default"]
                          :api-version "2025-04-01"})
          body (az/request raw {:path (str "/subscriptions/" subscription "/resourcegroups/" seed "/resources")})]
      (show "raw JSON keeps wire names" (into (sorted-set) (map #(get % "type")) (get body "value")))
      (show "raw response status" (:status (:cloazure/response (meta body)))))

    (section "ARM Resources: resource group deletion LRO (Location polling)")
    (let [poller (az/begin groups {:op :resource-groups-delete :request {:resource-group-name crud}})]
      (show "status after begin" (az/status poller))
      (wait! poller)
      (show "status after wait" (az/status poller))
      (show "check-existence after delete"
            (:status (az/invoke groups {:op :resource-groups-check-existence
                                        :request {:resource-group-name crud}
                                        :opts {:throw? false}}))))))

(defn run-arm-resources
  "Deploys a disposable seed group, runs arm-resources-demo, then deletes
   both groups owned by the run."
  []
  ((fixture "arm-resources" "arm_resources" 'cloazure.arm-resources.fixture/with-resources)
   (fn [context] (safely #(arm-resources-demo context)))))

(defn run-all
  "Runs the three pilot walkthroughs in turn."
  []
  (run-key-vault)
  (run-app-configuration)
  (run-arm-resources)
  (println)
  (println "Demo complete."))

(comment
  ;; Explore without deploying anything: descriptors and docs are local data.
  (def kv (az/client {:descriptor (descriptor "keyvault.secrets" "7.6")
                      :endpoint "https://<your-vault>.vault.azure.net"
                      :credential @credential}))
  (az/ops kv)
  (az/doc kv :get-secret)
  (az/ops (az/sub-client (az/client {:descriptor (descriptor "arm.resources" "2025-04-01")
                                     :credential @credential})
                         :resource-groups))

  ;; One function per operation, with docstrings and :malli/schema metadata.
  (az/defservice kv-ops kv)
  (doc kv-ops/get-secret)

  ;; Against a vault you own (needs the Key Vault Secrets User role or higher):
  (kv-ops/get-secret {:secret-name "my-secret"})
  (take 5 (az/items kv {:op :get-secrets}))

  ;; Or run a walkthrough on disposable resources.
  (run-key-vault)
  (run-app-configuration)
  (run-arm-resources))
