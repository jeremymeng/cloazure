(ns cloazure.appconfig.pilot-test
  (:require [clojure.test :as t :refer [deftest is testing]]
            [cloazure.appconfig.fixture :as fixture]
            [cloazure.appconfig.sanitizers :as sanitizers]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.test :as ct])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def ^:private recording-file "services/appconfig/recordings/appconfig-lifecycle.json")
(def ^:private test-value "cloazure-pilot-synthetic-value")
(def ^:private playback-endpoint "https://sanitized-store.azconfig.io")
(def ^:dynamic ^:private *playback?* false)

(def ^:private kv-type "application/vnd.microsoft.appconfig.kv+json")
(def ^:private snapshot-type "application/vnd.microsoft.appconfig.snapshot+json")
(def ^:private merge-patch "application/merge-patch+json")
;; The service returns at most 100 key-values or keys per page.
(def ^:private paged-count 101)

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- run-scenario [scenario client expected-value]
  (try
    (scenario client expected-value)
    (catch Exception e
      ;; Client anomalies can include the original request headers and bodies.
      (let [{:keys [status error-code]} (ex-data e)
            ^Throwable safe-error
            (ex-info "App Configuration pilot request or scenario failed"
                     (cond-> {:type (.getSimpleName (class e))}
                       (integer? status) (assoc :status status)
                       (and (string? error-code) (re-matches #"[A-Za-z][A-Za-z0-9_]{0,48}" error-code))
                       (assoc :error-code error-code)))]
        (.setStackTrace safe-error (.getStackTrace e))
        (throw safe-error)))))

(defn- run-case [mode {:keys [endpoint store credential]} scenario]
  (ct/call-with-proxy
   {:mode mode}
   (fn [proxy]
     (ct/call-with-recording
      proxy
      (merge sanitizers/recording-options
             {:mode mode :recording-file recording-file
              :secrets (cond-> [test-value] store (conj store))})
      (fn [session]
        (let [client (az/client
                      {:descriptor (fixture/descriptor)
                       :endpoint endpoint :credential credential
                       :opts {:timeout-ms 30000 :validate :both}
                       :pipeline {:logging false :policies [(ct/policy-entry session)]}})
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (run-scenario scenario client (if (= mode :playback) "Sanitized" test-value))
          (when (and (= mode :record) (not= before (counters)))
            (throw (ex-info "Discarding the App Configuration recording because assertions failed" {})))))))))

(defn- run-lifecycle [scenario]
  (if *playback?*
    (run-case :playback {:endpoint playback-endpoint :credential (playback-credential)} scenario)
    (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
      (when (= :playback mode)
        (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
      (fixture/with-store #(run-case mode % scenario)))))

(defn- quoted [etag] (str "\"" etag "\""))

(defn- response [client invocation]
  (az/invoke client (assoc invocation :opts {:return :response})))

(defn- error-status [client invocation]
  (:status (az/invoke client (assoc invocation :opts {:throw? false}))))

(defn- head-etag
  "Sends a HEAD operation and returns its ETag header."
  [client invocation]
  (let [{:keys [status headers body]} (response client invocation)]
    (is (= 200 status))
    (is (nil? body))
    (get headers "etag")))

(defn- multi-page-items [client invocation]
  (let [pages (vec (az/pages client invocation))]
    (is (<= 2 (count pages)) "More than 100 results must span service pages")
    (is (every? :continuation (butlast pages)))
    (is (nil? (:continuation (peek pages))))
    (into [] (mapcat :items) pages)))

(defn- await-items
  "Revisions are indexed asynchronously; re-list for a bounded time until ready?."
  [client invocation ready?]
  (loop [remaining 30]
    (let [items (vec (az/items client invocation))]
      (if (or (ready? items) (zero? remaining))
        items
        (do (when-not *playback?* (Thread/sleep 1000))
            (recur (dec remaining)))))))

(defn- wait-for-poller [poller]
  (let [result (future/deref-unwrapped
                (az/wait poller {:interval-ms (if *playback?* 0 1000) :timeout-ms 120000}))]
    (is (= :succeeded (az/status poller)))
    result))

(deftest ^:live app-configuration-lifecycle
  (run-lifecycle
   (fn [client expected-value]
     (let [alpha {:key "pilot/alpha" :label "pilot"}
           beta {:key "pilot/beta" :label "pilot"}
           put (fn [kv entity & {:as conditions}]
                 {:op :put-key-value
                  :request (merge kv {:content-type kv-type :entity entity} conditions)})
           created-response (response client (put alpha {:value test-value :content-type "text/plain"
                                                         :tags {"stage" "created"}}
                                                  :if-none-match "*"))
           created (:body created-response)
           updated (az/invoke client (put alpha {:value test-value :content-type "text/plain"
                                                 :tags {"stage" "updated"}}
                                          :if-match (quoted (:etag created))))]
       (testing "create-only and optimistic-concurrency writes"
         (is (= "pilot/alpha" (:key created)))
         (is (= "pilot" (:label created)))
         (is (= expected-value (:value created)))
         (is (= "text/plain" (:content-type created)))
         (is (= {"stage" "created"} (:tags created)))
         (is (false? (:locked created)))
         (is (instance? Instant (:last-modified created)))
         (is (= (quoted (:etag created)) (get-in created-response [:headers "etag"])))
         (is (not= (:etag created) (:etag updated)))
         (is (= {"stage" "updated"} (:tags updated)))
         (is (= 412 (error-status client (put alpha {:value test-value} :if-none-match "*")))
             "If-None-Match: * must not overwrite an existing key-value")
         (is (= 412 (error-status client (put alpha {:value test-value} :if-match (quoted (:etag created)))))
             "A stale If-Match must be rejected"))
       (testing "read a key-value, a field subset, its headers and a conditional read"
         (let [current (az/invoke client {:op :get-key-value :request alpha})
               selected (az/invoke client {:op :get-key-value :request (assoc alpha :select ["key" "etag"])})]
           (is (= (dissoc updated :last-modified) (dissoc current :last-modified)))
           (is (= expected-value (:value current)))
           (is (= {:key "pilot/alpha" :etag (:etag updated)} (select-keys selected [:key :etag])))
           (is (not (contains? selected :value)) "$Select must omit other fields")
           (is (= (quoted (:etag updated)) (head-etag client {:op :check-key-value :request alpha})))
           (is (= 304 (error-status client {:op :get-key-value
                                            :request (assoc alpha :if-none-match (quoted (:etag updated)))}))
               "An unchanged key-value returns 304 Not Modified")))
       (testing "lock a key-value against writes, then unlock it"
         (is (true? (:locked (az/invoke client {:op :put-lock :request alpha}))))
         (is (= 409 (error-status client (put alpha {:value test-value}))) "A locked key-value is read-only")
         (is (false? (:locked (az/invoke client {:op :delete-lock :request alpha})))))
       (az/invoke client (put beta {:value test-value :tags {"stage" "created"}}))
       (doseq [i (range paged-count)]
         (az/invoke client (put {:key (format "pilot/page/%03d" i) :label "pilot-page"} {:value test-value})))
       (let [page-keys (into #{} (map #(format "pilot/page/%03d" %)) (range paged-count))]
         (testing "list key-values, keys, labels and revisions across pages"
           (is (= page-keys
                  (into #{} (map :key)
                        (multi-page-items client {:op :get-key-values
                                                  :request {:key "pilot/page/*" :label "pilot-page" :select ["key"]}}))))
           (is (string? (head-etag client {:op :check-key-values :request {:key "pilot/*" :label "pilot"}})))
           (is (= #{"pilot/alpha" "pilot/beta"}
                  (into #{} (map :key) (az/items client {:op :get-key-values
                                                         :request {:key "pilot/*" :label "pilot"}}))))
           (is (= (into page-keys ["pilot/alpha" "pilot/beta"])
                  (into #{} (map :name) (multi-page-items client {:op :get-keys :request {:name "pilot/*"}}))))
           (is (= 200 (:status (response client {:op :check-keys :request {:name "pilot/*"}}))))
           (is (= #{"pilot" "pilot-page"}
                  (into #{} (map :name) (az/items client {:op :get-labels :request {:name "pilot*"}}))))
           (is (= 200 (:status (response client {:op :check-labels :request {:name "pilot*"}}))))
           (let [wanted #{(:etag created) (:etag updated)}
                 revisions (await-items client {:op :get-revisions :request alpha}
                                        #(every? (set (map :etag %)) wanted))]
             (is (every? (set (map :etag revisions)) wanted)
                 "Revisions must include the created and updated versions")
             (is (every? #(= "pilot/alpha" (:key %)) revisions)))
           (is (= 200 (:status (response client {:op :check-revisions :request alpha}))))))
       (testing "snapshot lifecycle: create (LRO), read, list, archive and recover"
         (let [snapshot {:name "pilot-snapshot"}
               created-snapshot (wait-for-poller
                                 (az/begin client {:op :create-snapshot
                                                   :request (assoc snapshot
                                                                   :content-type snapshot-type
                                                                   :entity {:filters [{:key "pilot/*" :label "pilot"}]
                                                                            :composition-type "key_label"
                                                                            :retention-period 3600
                                                                            :tags {"stage" "pilot"}})}))
               _ (is (= "Succeeded" (:status (az/invoke client {:op :get-operation-details
                                                                :request {:snapshot "pilot-snapshot"}}))))
               current (az/invoke client {:op :get-snapshot :request snapshot})
               snapshot-items #(into #{} (map (juxt :key :value))
                                     (az/items client {:op :get-key-values
                                                       :request {:snapshot "pilot-snapshot"}}))]
           (is (= "pilot-snapshot" (:name created-snapshot) (:name current)))
           (is (= "ready" (:status created-snapshot) (:status current)))
           (is (= 2 (:items-count current)))
           (is (= "key_label" (:composition-type current)))
           (is (= [{:key "pilot/*" :label "pilot"}] (map #(select-keys % [:key :label]) (:filters current))))
           (is (= 3600 (:retention-period current)))
           (is (= {"stage" "pilot"} (:tags current)))
           (is (= (quoted (:etag current)) (head-etag client {:op :check-snapshot :request snapshot})))
           (is (= #{"pilot-snapshot"}
                  (into #{} (map :name) (az/items client {:op :get-snapshots :request {:name "pilot-*"}}))))
           (is (= 200 (:status (response client {:op :check-snapshots}))))
           (is (= #{["pilot/alpha" expected-value] ["pilot/beta" expected-value]} (snapshot-items)))
           (let [deleted (az/invoke client {:op :delete-key-value
                                            :request (assoc beta :if-match (quoted (:etag (az/invoke client {:op :get-key-value :request beta}))))})]
             (is (= "pilot/beta" (:key deleted)))
             (is (= 204 (:status (response client {:op :delete-key-value :request beta})))
                 "Deleting a missing key-value returns 204")
             (is (= #{["pilot/alpha" expected-value] ["pilot/beta" expected-value]} (snapshot-items))
                 "A snapshot keeps key-values deleted after it was created"))
           (let [archived (az/invoke client {:op :update-snapshot
                                             :request (assoc snapshot :content-type merge-patch
                                                             :if-match (quoted (:etag current))
                                                             :entity {:status "archived"})})
                 recovered (az/invoke client {:op :update-snapshot
                                              :request (assoc snapshot :content-type merge-patch
                                                              :entity {:status "ready"})})]
             (is (= "archived" (:status archived)))
             (is (instance? Instant (:expires archived)))
             (is (= "ready" (:status recovered)))
             (is (= 412 (error-status client {:op :update-snapshot
                                              :request (assoc snapshot :content-type merge-patch
                                                              :if-match (quoted (:etag current))
                                                              :entity {:status "archived"})}))
                 "A stale snapshot If-Match must be rejected"))))))))

(deftest ^:recorded app-configuration-lifecycle-playback
  (binding [*playback?* true]
    ((:test (meta #'app-configuration-lifecycle)))))

(deftest ^:live app-configuration-merge-patch-null
  (when-not (and (seq (System/getenv "AZURE_SUBSCRIPTION_ID"))
                 (seq (System/getenv "AZURE_TENANT_ID")))
    (throw (ex-info "Set AZURE_SUBSCRIPTION_ID and AZURE_TENANT_ID for the live merge-patch test" {})))
  (fixture/with-store
    (fn [store]
      (run-case
       :live store
       (fn [client value]
         (let [snapshot {:name "pilot-null-status"}]
           (az/invoke client {:op :put-key-value
                              :request {:key "pilot/null-status" :content-type kv-type :entity {:value value}}})
           (wait-for-poller (az/begin client {:op :create-snapshot
                                              :request (assoc snapshot :content-type snapshot-type
                                                              :entity {:filters [{:key "pilot/null-status"}]})}))
           (is (= 400 (error-status client {:op :update-snapshot
                                            :request (assoc snapshot :content-type merge-patch
                                                            :entity {:status nil})}))
               "The service, not request validation, rejects removing a snapshot's status")
           (is (= "ready" (:status (az/invoke client {:op :get-snapshot :request snapshot}))))))))))
