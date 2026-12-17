(ns cloazure.keyvault-secrets.pilot-test
  (:require [clojure.core.async :as async]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.async :as async-adapter]
            [cloazure.client :as az]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.descriptor.load :as load]
            [cloazure.keyvault-secrets.fixture :as fixture]
            [cloazure.keyvault-secrets.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.time Instant)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(def ^:private recording-file "services/keyvault-secrets/recordings/secret-lifecycle.json")
(def ^:private test-value "cloazure-pilot-synthetic-secret")
(def ^:private playback-endpoint "https://sanitized-vault.vault.azure.net")
(def ^:dynamic ^:private *playback?* false)

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- run-scenario [scenario client expected-value]
  (try
    (scenario client expected-value)
    (catch Exception e
      ;; Client anomalies can include the original request headers and backup body.
      (let [{:keys [status error-code]} (ex-data e)
            ^Throwable safe-error
            (ex-info "Key Vault pilot request or scenario failed"
                     (cond-> {:type (.getSimpleName (class e))}
                       (integer? status) (assoc :status status)
                       (and (string? error-code) (re-matches #"[A-Za-z][A-Za-z0-9_]{0,48}" error-code))
                       (assoc :error-code error-code)))]
        (.setStackTrace safe-error (.getStackTrace e))
        (throw safe-error)))))

(defn- run-case [mode {:keys [endpoint vault credential]} scenario]
  (let [options (assoc sanitizers/recording-options
                       :mode mode :recording-file recording-file
                       :secrets (cond-> [test-value] vault (conj vault)))]
    (ct/with-proxy [proxy {:mode mode}]
      (ct/with-recording [session proxy options]
        (let [client (az/client
                      {:descriptor (load/from-file (io/file "emitter" "test" "goldens" "descriptors"
                                                            "keyvault.secrets" "7.6.json"))
                       :endpoint endpoint :credential credential
                       :opts {:timeout-ms 30000 :validate :both}
                       :pipeline {:logging false :policies [(ct/policy-entry session)]}})
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (run-scenario scenario client (if (= mode :playback) "Sanitized" test-value))
          (when (and (= mode :record) (not= before (counters)))
            (throw (ex-info "Discarding the Key Vault recording because assertions failed" {}))))))))

(defn- run-lifecycle [scenario]
  (if *playback?*
    (run-case :playback {:endpoint playback-endpoint :credential (playback-credential)} scenario)
    (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
      (when (= :playback mode)
        (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
      (fixture/with-vault #(run-case mode % scenario)))))

(defn- secret-name-from-id [id]
  (second (re-find #"/secrets/([^/]+)" id)))

(defn- version-from-id [id]
  (last (str/split id #"/")))

(defn- paged-items [client invocation]
  (let [pages (vec (az/pages client (assoc-in invocation [:request :maxresults] 1)))]
    (is (<= 2 (count pages)) "maxresults=1 must produce multiple pages")
    (is (every? #(<= (count (:items %)) 1) pages))
    (is (every? :continuation (butlast pages)))
    (is (nil? (:continuation (peek pages))))
    (into [] (mapcat :items) pages)))

(defn- take-within
  "Takes one value from a core.async channel, rethrowing an exception value."
  [channel]
  (let [[value port] (async/alts!! [channel (async/timeout 120000)] :priority true)]
    (when-not (= channel port)
      (throw (ex-info "core.async channel timed out" {})))
    (if (instance? Throwable value) (throw value) value)))

(defn- wait-for-poller [poller]
  (let [result (az/wait poller {:interval-ms (if *playback?* 0 2000) :timeout-ms 120000})]
    (is (= :succeeded (az/status poller)))
    result))

(defn- await-not-found! [client invocation]
  (loop [remaining 30]
    (let [{:keys [status]} (az/invoke client (assoc invocation :opts {:throw? false}))]
      (cond
        (= 404 status) nil
        (and (= 200 status) (pos? remaining)) (do (when-not *playback?* (Thread/sleep 1000))
                                                  (recur (dec remaining)))
        :else (throw (ex-info "Purged secret did not become unavailable" {:status status}))))))

(defn- restore-when-available! [client invocation]
  ;; A purged secret can return 404 before Key Vault releases its name for restore.
  (loop [remaining 60]
    (let [{:keys [status body] :cloazure/keys [error]}
          (az/invoke client (assoc invocation :opts {:throw? false}))]
      (cond
        (= 200 status) body
        (and (= 409 status) (= "Conflict" (:error-code error)) (pos? remaining))
        (do (when-not *playback?* (Thread/sleep 2000))
            (recur (dec remaining)))
        :else (throw (ex-info "Key Vault did not restore the backup"
                              {:status status :error-code (:error-code error)}))))))

(defn- key-vault-secret-lifecycle-scenario
  [client expected-value]
  (let [primary {:secret-name "pilot-primary"}
        secondary {:secret-name "pilot-secondary"}
        parameters {:value test-value :content-type "text/plain"
                    :tags {"Owner Name" "cloazure"}
                    :secret-attributes {:enabled true :not-before (Instant/parse "2024-01-01T00:00:00Z")}}
        first-version (az/invoke client {:op :set-secret :request (assoc primary :parameters parameters)})
        latest (az/invoke client {:op :set-secret :request (assoc primary :parameters parameters)})
        current-version (assoc primary :secret-version (version-from-id (:id latest)))]
    (testing "create two versions; get by version and update the latest version's metadata"
      (is (not= (:id first-version) (:id latest)))
      (let [original (az/invoke client {:op :get-secret
                                        :request (assoc primary :secret-version
                                                        (version-from-id (:id first-version)))})
            tags {"Owner Name" "cloazure" "Stage" "updated"}
            updated (az/invoke client {:op :update-secret
                                       :request (assoc current-version :parameters
                                                       {:content-type "application/json" :tags tags})})
            current (az/invoke client {:op :get-secret :request primary})]
        (is (= expected-value (:value original) (:value current)))
        (is (= "text/plain" (:content-type original)))
        (is (= (:id latest) (:id updated) (:id current)))
        (is (= tags (:tags updated) (:tags current)))
        (is (= "application/json" (:content-type current)))
        (is (= (get-in parameters [:secret-attributes :not-before])
               (get-in current [:attributes :not-before])))))
    (az/invoke client {:op :set-secret :request (assoc secondary :parameters parameters)})
    (testing "core.async: items-chan over page-fn crosses a page boundary; invoke-chan over invoke-fn"
      (let [token (cancel/token)
            pages (atom 0)
            supply (az/page-fn client {:op :get-secrets :request {:maxresults 1}})
            items (async-adapter/items-chan
                   (fn [request]
                     (.thenApply ^CompletableFuture (supply request)
                                 (fn [page] (swap! pages inc) page)))
                   {:cloazure/ctx {:cancel token}})]
        (try
          (let [names (loop [names #{}]
                        (if-some [item (take-within items)]
                          (recur (conj names (secret-name-from-id (:id item))))
                          names))]
            (is (= #{"pilot-primary" "pilot-secondary"} names))
            (is (<= 2 @pages) "maxresults=1 must stream at least two real pages"))
          (let [out (async-adapter/invoke-chan (az/invoke-fn client)
                                               {:op :get-secret :request primary
                                                :cloazure/ctx {:cancel token}})]
            (is (= expected-value (:value (take-within out))))
            (is (nil? (take-within out)) "the result channel closes after one value"))
          (finally (cancel/cancel! token)))))
    (testing "list all secrets and all versions across page boundaries"
      (is (= #{"pilot-primary" "pilot-secondary"}
             (into #{} (map (comp secret-name-from-id :id))
                   (paged-items client {:op :get-secrets}))))
      (is (= #{(:id first-version) (:id latest)}
             (into #{} (map :id)
                   (paged-items client {:op :get-secret-versions :request primary})))))
    (let [backup (:value (az/invoke client {:op :backup-secret :request primary}))]
      (testing "backup yields a nonempty binary bundle"
        (is (and (bytes? backup) (pos? (alength ^bytes backup)))))
      (testing "delete and wait until the secrets are visible in soft-deleted storage"
        (doseq [secret [primary secondary]]
          (let [deleted (wait-for-poller
                         (az/begin client {:op :delete-secret :request secret
                                           :poll {:op :get-deleted-secret :request secret}}))]
            (is (str/ends-with? (:recovery-id deleted) (str "/deletedsecrets/" (:secret-name secret))))
            (is (instance? Instant (:deleted-date deleted)))))
        (is (= #{"pilot-primary" "pilot-secondary"}
               (into #{} (map (comp secret-name-from-id :id))
                     (az/items client {:op :get-deleted-secrets})))))
      (testing "recover one secret and read its original value after the recovery completes"
        (let [recovered (wait-for-poller
                         (az/begin client {:op :recover-deleted-secret :request secondary
                                           :poll {:op :get-secret :request secondary}}))]
          (is (= "pilot-secondary" (secret-name-from-id (:id recovered))))
          (is (= expected-value (:value recovered)))))
      (testing "purge the other secret, then restore its backed-up versions"
        (is (nil? (az/invoke client {:op :purge-deleted-secret :request primary})))
        (await-not-found! client {:op :get-deleted-secret :request primary})
        (let [restored (restore-when-available! client {:op :restore-secret
                                                        :request {:parameters {:secret-bundle-backup backup}}})
              current (az/invoke client {:op :get-secret :request primary})]
          (is (= "pilot-primary" (secret-name-from-id (:id restored))))
          (is (= expected-value (:value current)))
          (is (= "updated" (get-in current [:tags "Stage"])))
          (is (= #{(:id first-version) (:id latest)}
                 (into #{} (map :id)
                       (paged-items client {:op :get-secret-versions :request primary})))))))))

(deftest ^:live key-vault-secret-lifecycle
  (run-lifecycle key-vault-secret-lifecycle-scenario))

(deftest ^:recorded key-vault-secret-lifecycle-playback
  (binding [*playback?* true]
    (run-lifecycle key-vault-secret-lifecycle-scenario)))
