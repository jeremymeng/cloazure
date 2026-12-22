(ns cloazure.monitor-query-logs.pilot-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.monitor-query-logs.fixture :as fixture]
            [cloazure.monitor-query-logs.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def recording-file
  "Location of the test-proxy query recording relative to the repository root."
  "services/monitor-query-logs/recordings/logs-query.json")

(def ^:private print-query
  "A query that needs no ingested data, so its result is deterministic."
  "print answer = 42, name = 'cloazure', at = datetime(2026-01-02T03:04:05Z)")

(defn- rows
  "A result table's rows as maps keyed by column name."
  [{:keys [columns rows]}]
  (mapv #(zipmap (map :name columns) %) rows))

(defn- primary [result]
  (first (:tables result)))

(defn- query-scenario [client {:keys [workspace-id resource-id]}]
  (testing "query a workspace with statistics and an ISO 8601 timespan"
    (let [result (az/invoke client {:op :query-workspace
                                    :request {:workspace-id workspace-id
                                              :prefer "include-statistics=true"
                                              :body {:query print-query :timespan "PT1H"}}})
          table (primary result)]
      (is (= ["PrimaryResult"] (mapv :name (:tables result))))
      (is (= [{:name "answer" :type "long"} {:name "name" :type "string"} {:name "at" :type "datetime"}]
             (:columns table)))
      (is (= [{"answer" 42 "name" "cloazure" "at" "2026-01-02T03:04:05Z"}] (rows table)))
      (is (map? (:statistics result)) "Prefer: include-statistics adds query statistics")
      (is (nil? (:error result)))))
  (testing "a truncated result is a 200 with a partial error next to its rows"
    (let [result (az/invoke client {:op :query-workspace
                                    :request {:workspace-id workspace-id
                                              :body {:query "set truncationmaxrecords = 1; range x from 1 to 3 step 1"}}})]
      (is (= "PartialError" (get-in result [:error :code])))
      (is (= [{"x" 1}] (rows (primary result))))))
  (testing "query a resource by its ARM ID without the leading slash"
    (is (= [{"answer" 42 "name" "cloazure" "at" "2026-01-02T03:04:05Z"}]
           (rows (primary (az/invoke client {:op :query-resource
                                             :request {:resource-id (subs resource-id 1)
                                                       :body {:query print-query}}}))))))
  (testing "a batch returns one response per request, including failed ones"
    (let [{:keys [responses]}
          (az/invoke client {:op :query-batch
                             :request {:body {:requests [{:id "ok" :workspace workspace-id
                                                          :body {:query "print answer = 42" :timespan "P1D"}}
                                                         {:id "invalid" :workspace workspace-id
                                                          :body {:query "this is not kql"}}]}}})
          by-id (into {} (map (juxt :id identity)) responses)]
      (is (= #{"ok" "invalid"} (set (keys by-id))))
      (is (= 200 (get-in by-id ["ok" :status])))
      (is (= [{"answer" 42}] (rows (primary (get-in by-id ["ok" :body])))))
      (is (= 400 (get-in by-id ["invalid" :status])))
      (is (= "BadArgumentError" (get-in by-id ["invalid" :body :error :code])))))
  (testing "an invalid query fails with the service error code"
    (let [failure (try
                    (az/invoke client {:op :query-workspace
                                       :request {:workspace-id workspace-id :body {:query "this is not kql"}}})
                    (catch clojure.lang.ExceptionInfo error (ex-data error)))]
      (is (= 400 (:status failure)))
      (is (= "BadArgumentError" (:error-code failure))))))

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- run-scenario [scenario mode {:keys [credential] :as resources}]
  (when (= :record mode)
    (io/make-parents recording-file))
  (let [options (merge sanitizers/recording-options {:mode mode :recording-file recording-file})]
    (ct/with-proxy [proxy {:mode mode}]
      (ct/with-recording [session proxy options]
        (let [client (az/client {:descriptor (fixture/descriptor)
                                 :credential credential
                                 :opts {:timeout-ms 60000 :validate :both}
                                 :pipeline {:logging false :policies [(ct/policy-entry session)]}})
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (try
            (scenario client resources)
            (catch Exception error
              (let [^Throwable safe-error (ex-info "Logs Query pilot request or scenario failed"
                                                   (select-keys (ex-data error) [:status :error-code
                                                                                 :cognitect.anomalies/category
                                                                                 :cloazure.malli/op :cloazure.malli/errors]))]
                (.setStackTrace safe-error (.getStackTrace error))
                (throw safe-error))))
          (when (and (= :record mode) (not= before (counters)))
            (throw (ex-info "Discarding the Logs Query recording because assertions failed" {}))))))))

(def ^:private playback-resources
  {:workspace-id "00000000-0000-0000-0000-000000000000"
   :resource-id (str "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/"
                     sanitizers/playback-group
                     "/providers/Microsoft.OperationalInsights/workspaces/"
                     sanitizers/playback-workspace)})

(deftest ^:live logs-query
  (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
    (when (= :playback mode)
      (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
    (fixture/with-workspace #(run-scenario query-scenario mode %))))

(deftest ^:recorded logs-query-playback
  (run-scenario query-scenario :playback (assoc playback-resources :credential (playback-credential))))
