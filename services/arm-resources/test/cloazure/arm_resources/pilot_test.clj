(ns cloazure.arm-resources.pilot-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.arm-resources.fixture :as fixture]
            [cloazure.arm-resources.sanitizers :as sanitizers]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.test :as ct])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def ^:private playback-nonce "Sanitized")
(def ^:dynamic ^:private *playback?* false)

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- run-scenario [scenario client context]
  (try
    (scenario client context)
    (catch Exception e
      ;; Client anomalies may carry the original request, including auth headers.
      (let [{:keys [status error-code]} (ex-data e)
            ^Throwable safe-error
            (ex-info "ARM Resources pilot request or scenario failed"
                     (cond-> {:type (.getSimpleName (class e))}
                       (integer? status) (assoc :status status)
                       (and (string? error-code) (re-matches #"[A-Za-z][A-Za-z0-9_]{0,48}" error-code))
                       (assoc :error-code error-code)))]
        (.setStackTrace safe-error (.getStackTrace e))
        (throw safe-error)))))

(defn- run-case [mode {:keys [subscription nonce credential] :as context} scenario]
  (when (= mode :record)
    (io/make-parents fixture/recording-file))
  (ct/call-with-proxy
   {:mode mode}
   (fn [proxy]
     (ct/call-with-recording
      proxy
      (merge sanitizers/recording-options
             {:mode mode :recording-file fixture/recording-file
              :secrets (if (= mode :playback) [] [nonce])})
      (fn [session]
        (let [client (-> (az/client {:descriptor (fixture/descriptor) :credential credential
                                     :opts {:timeout-ms 30000 :validate :both}
                                     :pipeline {:logging false :policies [(ct/policy-entry session)]}})
                         (az/with-defaults {:subscription-id subscription}))
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (run-scenario scenario client context)
          (when (and (= mode :record) (not= before (counters)))
            (throw (ex-info "Discarding the ARM Resources recording because assertions failed" {})))))))))

(defn- run-lifecycle [scenario]
  (if *playback?*
    (run-case :playback {:subscription "00000000-0000-0000-0000-000000000000"
                         :nonce playback-nonce
                         :groups (fixture/groups playback-nonce)
                         :credential (playback-credential)}
              scenario)
    (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
      (when (= :playback mode)
        (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
      (fixture/with-resources #(run-case mode % scenario)))))

(defn- response-status [client invocation]
  (:status (az/invoke client (assoc invocation :opts {:throw? false}))))

(deftest ^:live arm-resources-lifecycle
  (run-lifecycle
   (fn [client {:keys [nonce] {:keys [seed crud]} :groups}]
     (let [groups (az/sub-client client :resource-groups)
           resources (az/sub-client client :resources)
           seed-request {:resource-group-name seed}
           crud-request {:resource-group-name crud}
           tags {fixture/tag nonce "cloazureStage" "created"}
           expected-name #(if *playback?* "Sanitized" %)]
       (testing "create, update and read the disposable resource group"
         (let [{:keys [status body]}
               (az/invoke groups {:op :resource-groups-create-or-update
                                  :request (assoc crud-request :parameters
                                                  {:location fixture/location :tags tags})
                                  :opts {:return :response}})
               updated-tags (assoc tags "cloazureStage" "updated")
               updated (az/invoke groups {:op :resource-groups-update
                                          :request (assoc crud-request :parameters {:tags updated-tags})})
               current (az/invoke groups {:op :resource-groups-get :request crud-request})]
           (is (= 201 status))
           (is (= (expected-name crud) (:name body) (:name current)))
           (is (= fixture/location (:location body) (:location current)))
           (is (= tags (select-keys (:tags body) (keys tags))))
           (is (= updated-tags
                  (select-keys (:tags updated) (keys tags))
                  (select-keys (:tags current) (keys tags))))))
       (testing "list only the groups tagged for this run"
         (let [actual (az/items groups {:op :resource-groups-list
                                        :request {:filter (str "tagName eq '" fixture/tag "' and tagValue eq '" nonce "'")}})]
           (is (true? (= (frequencies (map expected-name [seed crud])) (frequencies (map :name actual))))
               "The filtered list returns both pilot groups and no unrelated groups")))
       (testing "follow a continuation to list both Bicep resources"
         (let [pages (vec (az/pages resources {:op :resources-list-by-resource-group
                                               :request (assoc seed-request :top 1)}))
               items (into [] (mapcat :items) pages)]
           (is (= [1 1] (mapv (comp count :items) pages)))
           (is (string? (:continuation (first pages))))
           (is (nil? (:continuation (peek pages))))
           (is (= #{"alpha" "beta"} (into #{} (map #(get-in % [:tags "cloazurePilotItem"])) items)))
           (is (every? #(= "microsoft.managedidentity/userassignedidentities"
                           (some-> (:type %) str/lower-case))
                       items))))
       (testing "delete the seeded group as a Location LRO"
         (let [status (response-status groups {:op :resource-groups-check-existence :request seed-request})]
           (is (= 204 status)))
         (let [poller (az/begin groups {:op :resource-groups-delete :request seed-request})]
           (is (= :in-progress (az/status poller)))
           (let [result (future/deref-unwrapped (az/wait poller {:timeout-ms 600000
                                                                 :interval-ms (if *playback?* 0 1000)}))]
             (is (nil? result))
             (is (= :succeeded (az/status poller)))))
         (let [status (response-status groups {:op :resource-groups-check-existence :request seed-request})]
           (is (= 404 status))))))))

(deftest ^:recorded arm-resources-lifecycle-playback
  (when-not (.isFile (io/file fixture/recording-file))
    (throw (ex-info "ARM Resources recording is missing; generate it with the live tier in record mode" {})))
  (binding [*playback?* true]
    ((:test (meta #'arm-resources-lifecycle)))))
