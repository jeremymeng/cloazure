(ns cloazure.storage-queue.pilot-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.storage-queue.fixture :as fixture]
            [cloazure.storage-queue.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def recording-file
  "Location of the test-proxy lifecycle recording relative to the repository root."
  "services/storage-queue/recordings/queue-lifecycle.json")

(defn- response [client invocation]
  (az/invoke client (assoc invocation :opts {:return :response})))

(defn- queue-client [client queue-name]
  (-> client (az/sub-client :queue)
      (az/with-defaults {:url (str (:endpoint client) "/" queue-name)})))

(defn- lifecycle [client]
  (let [service (az/sub-client client :service)
        alpha (queue-client client "pilot-alpha")
        beta (queue-client client "pilot-beta")]
    (testing "create queues and traverse the XML continuation marker"
      (is (= 201 (:status (response alpha {:op :queue-create :request {:metadata {"stage" "initial"}}}))))
      (is (= 201 (:status (response beta {:op :queue-create}))))
      (let [pages (vec (az/pages service {:op :service-get-queues
                                          :request {:prefix "pilot-" :maxresults 1 :include ["metadata"]}}))]
        (is (= [1 1] (mapv (comp count :items) pages)))
        (is (seq (:continuation (first pages))))
        (is (nil? (:continuation (peek pages))))
        (is (= #{"pilot-alpha" "pilot-beta"} (into #{} (map :name) (mapcat :items pages))))
        (is (= {"stage" "initial"} (some :metadata (mapcat :items pages))))))
    (testing "read and replace prefix metadata headers"
      (let [headers (:cloazure/headers (meta (response alpha {:op :queue-get-properties})))]
        (is (= {"stage" "initial"} (:metadata headers)))
        (is (= 0 (:approximate-messages-count headers))))
      (is (= 204 (:status (response alpha {:op :queue-set-metadata
                                           :request {:metadata {"stage" "updated" "team" "pilot"}}}))))
      (is (= {"stage" "updated" "team" "pilot"}
             (:metadata (:cloazure/headers (meta (response alpha {:op :queue-get-properties})))))))
    (testing "send, peek, receive, update and delete a message"
      (let [text "pilot <message> & payload"
            sent (-> (az/invoke alpha {:op :queue-send-message
                                       :request {:queue-message {:message-text text}}})
                     :items first)
            peeked (-> (az/invoke alpha {:op :queue-peek-messages}) :items first)
            received (-> (az/invoke alpha {:op :queue-receive-messages
                                           :request {:visibility-timeout 60}}) :items first)
            updated (response alpha {:op :queue-update-message
                                     :request {:message-id (:message-id received)
                                               :pop-receipt (:pop-receipt received)
                                               :visibility-timeout 0
                                               :queue-message {:message-text "pilot updated"}}})
            updated-peek (-> (az/invoke alpha {:op :queue-peek-messages}) :items first)
            receipt (get-in updated [:headers "x-ms-popreceipt"])]
        (is (seq (:message-id sent)))
        (is (= (:message-id sent) (:message-id peeked) (:message-id received) (:message-id updated-peek)))
        (is (= text (:message-text peeked) (:message-text received)))
        (is (= 1 (:dequeue-count received)))
        (is (= 204 (:status updated)))
        (is (= "pilot updated" (:message-text updated-peek)))
        (is (seq receipt))
        (is (= 204 (:status (response alpha {:op :queue-delete-message
                                             :request {:message-id (:message-id received)
                                                       :pop-receipt receipt}}))))))
    (testing "clear remaining messages and decode a structured XML error"
      (is (= 201 (:status (response alpha {:op :queue-send-message
                                           :request {:queue-message {:message-text "pilot clear"}}}))))
      (is (= 204 (:status (response alpha {:op :queue-clear}))))
      (is (empty? (:items (az/invoke alpha {:op :queue-peek-messages}))))
      (is (= 204 (:status (response alpha {:op :queue-delete}))))
      (is (= 204 (:status (response beta {:op :queue-delete}))))
      (let [failure (try
                      (az/invoke (queue-client client "pilot-missing") {:op :queue-get-properties})
                      (catch clojure.lang.ExceptionInfo error (ex-data error)))]
        (is (= 404 (:status failure)))
        (is (= "QueueNotFound" (:error-code failure)))
        (is (= "QueueNotFound" (get-in failure [:body "Code"])))))))

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- run-lifecycle [scenario mode {:keys [endpoint account credential]}]
  (when (= :record mode)
    (io/make-parents recording-file))
  (let [options (merge sanitizers/recording-options
                       {:mode mode :recording-file recording-file :secrets (if account [account] [])})]
    (ct/with-proxy [proxy {:mode mode}]
      (ct/with-recording [session proxy options]
        (let [client (az/client {:descriptor (fixture/descriptor)
                                 :endpoint endpoint :credential credential
                                 :opts {:timeout-ms 30000 :validate :both}
                                 :pipeline {:logging false :policies [(ct/policy-entry session)]}})
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (try
            (scenario client)
            (catch Exception error
              (let [^Throwable safe-error (ex-info "Queue Storage pilot request or scenario failed"
                                                   (select-keys (ex-data error) [:status :error-code
                                                                                 :cognitect.anomalies/category
                                                                                 :cloazure.malli/op :cloazure.malli/errors]))]
                (.setStackTrace safe-error (.getStackTrace error))
                (throw safe-error))))
          (when (and (= :record mode) (not= before (counters)))
            (throw (ex-info "Discarding the Queue Storage recording because assertions failed" {}))))))))

(deftest ^:live queue-lifecycle
  (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
    (when (= :playback mode)
      (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
    (fixture/with-account #(run-lifecycle lifecycle mode %))))

(deftest ^:recorded queue-lifecycle-playback
  (run-lifecycle lifecycle :playback {:endpoint sanitizers/playback-endpoint
                                      :credential (playback-credential)}))
