(ns cloazure.contentsafety.pilot-test
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.contentsafety.fixture :as fixture]
            [cloazure.contentsafety.sanitizers :as sanitizers]
            [cloazure.core.credential :as credential]
            [cloazure.test :as ct]))

(set! *warn-on-reflection* true)

(def ^:private recording-file "services/contentsafety/recordings/analyze-text-api-key.json")
(def ^:private playback-endpoint "https://sanitized-account.cognitiveservices.azure.com")
(def ^:private invalid-key "cloazure-synthetic-invalid-key")
(def ^:private key-header "ocp-apim-subscription-key")
(def ^:dynamic ^:private *playback?* false)

(defn- run-scenario [scenario client keys]
  (try
    (scenario client keys)
    (catch Exception e
      ;; Never rethrow client data: it could contain request material.
      (let [{:keys [status]} (ex-data e)
            ^Throwable safe-error (ex-info "Content Safety API-key request or scenario failed"
                                           (cond-> {:type (.getSimpleName (class e))}
                                             (integer? status) (assoc :status status)))]
        (.setStackTrace safe-error (.getStackTrace e))
        (throw safe-error)))))

(defn- run-case [mode {:keys [endpoint account key1 key2]} scenario]
  (let [options (merge sanitizers/recording-options
                       {:mode mode :recording-file recording-file
                        :secrets (cond-> [] account (conj account) (not= :playback mode) (into [key1 key2]))})]
    (ct/with-proxy [proxy {:mode mode}]
      (ct/with-recording [session proxy options]
        (let [key (credential/key-credential key1)
              client (az/client
                      {:descriptor (fixture/descriptor)
                       :endpoint endpoint :credential key
                       :opts {:timeout-ms 30000 :validate :both}
                       :pipeline {:logging false :retry false :policies [(ct/policy-entry session)]}})
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (run-scenario scenario client {:credential key :key1 key1 :key2 key2})
          (when (and (= mode :record) (not= before (counters)))
            (throw (ex-info "Discarding the Content Safety recording because assertions failed" {}))))))))

(defn- run-live [scenario]
  (if *playback?*
    (run-case :playback {:endpoint playback-endpoint :key1 "playback-key-1" :key2 "playback-key-2"} scenario)
    (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
      (when (= :playback mode)
        (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
      (fixture/with-account #(run-case mode % scenario)))))

(defn- analyze [client text]
  (az/invoke client {:op :analyze-text
                     :request {:body {:text text :categories ["Hate" "Violence"]
                                      :output-type "FourSeverityLevels"}}
                     :opts {:return :raw}}))

(defn- check-benign [{:keys [status request] :as raw} client text]
  (is (= 200 status))
  (is (nil? (get-in request [:headers key-header]))
      "The response's request copy never carries the key")
  (.close ^java.io.InputStream (:body raw))
  (let [result (az/invoke client {:op :analyze-text
                                  :request {:body {:text text :categories ["Hate" "Violence"]}}})]
    (is (= #{"Hate" "Violence"} (set (map :category (:categories-analysis result)))))
    (is (every? #(= 0 (:severity %)) (:categories-analysis result)))))

(defn- analyze-text-with-a-rotated-api-key-scenario
  [client {:keys [credential key1 key2]}]
  (testing "the descriptor's Ocp-Apim-Subscription-Key header authenticates"
    (check-benign (analyze client "The weather is pleasant today.") client "Hello from the cloazure live test."))
  (testing "a rotated invalid key is rejected and never appears in the error"
    (credential/update-key! credential invalid-key)
    (let [error (try (az/invoke client {:op :analyze-text :request {:body {:text "Rotation check."}}})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
      (is (= 401 (:status (ex-data error))))
      (is (not (str/includes? (str (ex-message error) (pr-str (ex-data error))) invalid-key)))
      (is (not (str/includes? (pr-str (ex-data error)) key1)))))
  (testing "rotating to the account's second key restores access without a new client"
    (credential/update-key! credential key2)
    (check-benign (analyze client "Rotated to the secondary key.") client "Secondary key works.")))

(deftest ^:live analyze-text-with-a-rotated-api-key
  (run-live analyze-text-with-a-rotated-api-key-scenario))

(deftest ^:recorded analyze-text-with-a-rotated-api-key-playback
  (binding [*playback?* true]
    (run-live analyze-text-with-a-rotated-api-key-scenario)))
