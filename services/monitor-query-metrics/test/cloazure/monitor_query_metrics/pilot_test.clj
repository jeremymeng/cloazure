(ns cloazure.monitor-query-metrics.pilot-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.monitor-query-metrics.fixture :as fixture]
            [cloazure.monitor-query-metrics.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.time Duration Instant)
           (java.time.temporal ChronoUnit)))

(set! *warn-on-reflection* true)

(def recording-file
  "Location of the test-proxy query recording relative to the repository root."
  "services/monitor-query-metrics/recordings/metrics-query.json")

(defn- live-window
  "The last three whole hours. Metrics arrive with a delay, so the scenario
   asserts on the result's structure, not on its values."
  []
  (let [end (.truncatedTo (Instant/now) ChronoUnit/HOURS)]
    {:start-time (str (.minus end (Duration/ofHours 3))) :end-time (str end)}))

(defn- within? [^Instant t start end]
  (and (not (.isBefore t (Instant/parse start))) (.isBefore t (Instant/parse end))))

(defn- metric-name
  "The metric's invariant name. Recordings redact JSON `value` strings, so
   read the localized name, which equals it for platform metrics."
  [metric]
  (get-in metric [:name :localized-value]))

(defn- query-scenario [client {:keys [subscription-id resource-id window]}]
  (testing "query two platform metrics for one resource over a bounded window"
    (let [{:keys [values]}
          (az/invoke client {:op :query-resources
                             :request (merge window
                                             {:subscription-id subscription-id
                                              :metric-namespace "Microsoft.Storage/storageAccounts"
                                              :metric-names ["Transactions" "Ingress"]
                                              :aggregation "total,average"
                                              :interval "PT1H"
                                              :batch-request {:resourceids [resource-id]}})})
          {:keys [starttime endtime interval resourceid value] :as item} (first values)
          points (for [metric value series (:timeseries metric) point (:data series)] point)]
      (is (= 1 (count values)) "One result per requested resource")
      (is (= (str/lower-case resource-id) (str/lower-case resourceid)))
      (is (= "PT1H" interval))
      (is (= "Microsoft.Storage/storageAccounts" (:namespace item)))
      (is (string? (:resourceregion item)))
      (is (instance? Instant (Instant/parse starttime)))
      (is (instance? Instant (Instant/parse endtime)))
      (is (= {"Transactions" "Count" "Ingress" "Bytes"}
             (into {} (map (juxt metric-name :unit)) value)))
      (is (not-any? :error-code value) "Metrics that succeed carry no error code")
      (is (every? (comp vector? :timeseries) value))
      (is (every? #(and (instance? Instant (:time-stamp %)) (within? (:time-stamp %) starttime endtime)) points)
          "Data points are Instants inside the returned window")
      (is (every? #(every? number? (vals (select-keys % [:total :average]))) points))))
  (testing "an unknown metric name fails with the service error code"
    (let [failure (try
                    (az/invoke client {:op :query-resources
                                       :request (merge window
                                                       {:subscription-id subscription-id
                                                        :metric-namespace "Microsoft.Storage/storageAccounts"
                                                        :metric-names ["NoSuchMetric"]
                                                        :batch-request {:resourceids [resource-id]}})})
                    (catch clojure.lang.ExceptionInfo error (ex-data error)))]
      (is (= 400 (:status failure)))
      (is (= "BadRequest" (:error-code failure))))))

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- run-scenario [scenario mode {:keys [endpoint credential] :as resources}]
  (when (= :record mode)
    (io/make-parents recording-file))
  (let [options (merge sanitizers/recording-options {:mode mode :recording-file recording-file})]
    (ct/with-proxy [proxy {:mode mode}]
      (ct/with-recording [session proxy options]
        (let [client (az/client {:descriptor (fixture/descriptor)
                                 :endpoint endpoint :credential credential
                                 :opts {:timeout-ms 60000 :validate :both}
                                 :pipeline {:logging false :policies [(ct/policy-entry session)]}})
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (try
            (scenario client resources)
            (catch Exception error
              (let [^Throwable safe-error (ex-info "Metrics Query pilot request or scenario failed"
                                                   (select-keys (ex-data error) [:status :error-code
                                                                                 :cognitect.anomalies/category
                                                                                 :cloazure.malli/op :cloazure.malli/errors]))]
                (.setStackTrace safe-error (.getStackTrace error))
                (throw safe-error))))
          (when (and (= :record mode) (not= before (counters)))
            (throw (ex-info "Discarding the Metrics Query recording because assertions failed" {}))))))))

(def ^:private playback-resources
  {:endpoint sanitizers/playback-endpoint
   :subscription-id "00000000-0000-0000-0000-000000000000"
   :resource-id (str "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/"
                     sanitizers/playback-group
                     "/providers/Microsoft.Storage/storageAccounts/"
                     sanitizers/playback-account)
   :window sanitizers/playback-window})

(deftest ^:live metrics-query
  (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
    (when (= :playback mode)
      (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
    (fixture/with-account #(run-scenario query-scenario mode (assoc % :window (live-window))))))

(deftest ^:recorded metrics-query-playback
  (run-scenario query-scenario :playback (assoc playback-resources :credential (playback-credential))))
