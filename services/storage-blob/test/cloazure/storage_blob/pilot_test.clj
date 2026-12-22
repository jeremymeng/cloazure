(ns cloazure.storage-blob.pilot-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.body :as body]
            [cloazure.storage-blob.fixture :as fixture]
            [cloazure.storage-blob.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def recording-file
  "Repository-relative path of the Blob Storage lifecycle recording."
  "services/storage-blob/recordings/blob-lifecycle.json")

(defn- response
  ([client op] (response client op {}))
  ([client op request]
   (az/invoke client {:op op :request request :opts {:return :response}})))

(defn- headers [response]
  (:cloazure/headers (meta response)))

(defn- names [items]
  (mapv #(get-in % [:name :content]) items))

(defn- lifecycle [client]
  (let [service (fixture/target client :service "")
        alpha (fixture/target client :container "/pilot-alpha")
        beta (fixture/target client :container "/pilot-beta")
        root-path "/pilot-alpha/a%26b.bin"
        nested-path "/pilot-alpha/folder/child.bin"
        block (fixture/target client :block-blob root-path)
        blob (fixture/target client :blob root-path)
        nested-block (fixture/target client :block-blob nested-path)
        nested-blob (fixture/target client :blob nested-path)
        first-id (byte-array [1])
        second-id (byte-array [2])
        first-bytes (byte-array [0 1 -128])
        second-bytes (byte-array [-1 13 10])]
    (testing "create containers, update metadata, and follow a list marker"
      (is (= 201 (:status (response alpha :container-create {:metadata {"purpose" "initial"}}))))
      (is (= 201 (:status (response beta :container-create))))
      (is (= {"purpose" "initial"} (:metadata (headers (response alpha :container-get-properties)))))
      (is (= 200 (:status (response alpha :container-set-metadata {:metadata {"stage" "container"}}))))
      (let [pages (vec (az/pages service {:op :service-list-containers
                                          :request {:prefix "pilot-" :maxresults 1 :include ["metadata"]}}))
            items (vec (mapcat :items pages))]
        (is (= [1 1] (mapv (comp count :items) pages)))
        (is (seq (:continuation (first pages))))
        (is (nil? (:continuation (peek pages))))
        (is (= ["pilot-alpha" "pilot-beta"] (mapv :name items)))
        (is (= {"stage" "container"} (:metadata (first items))))))
    (testing "commit staged binary blocks in XML list order and upload a nested blob"
      (doseq [[id payload] [[second-id second-bytes] [first-id first-bytes]]]
        (is (= 201 (:status (response block :block-blob-stage-block
                                      {:block-id id :content-length (alength ^bytes payload) :body payload})))))
      (is (= 201 (:status (response block :block-blob-commit-block-list
                                    {:blocks {:latest [first-id second-id]}
                                     :blob-content-type "application/octet-stream"}))))
      (is (= 201 (:status (response nested-block :block-blob-upload
                                    {:content-length (alength first-bytes) :body first-bytes})))))
    (testing "download the full blob and a byte range, then round-trip metadata"
      (let [full (response blob :blob-download)
            partial (response blob :blob-download {:range "bytes=1-4"})]
        (is (= 200 (:status full)))
        (is (= [0 1 -128 -1 13 10] (vec (body/->bytes (:body full)))))
        (is (= 206 (:status partial)))
        (is (= "bytes 1-4/6" (get-in partial [:headers "content-range"])))
        (is (= [1 -128 -1 13] (vec (body/->bytes (:body partial))))))
      (is (= 200 (:status (response blob :blob-set-metadata {:metadata {"stage" "blob"}}))))
      (let [properties (headers (response blob :blob-get-properties))]
        (is (= {"stage" "blob"} (:metadata properties)))
        (is (= 6 (:content-length properties)))))
    (testing "page through flat blobs and a hierarchy with a prefix-only page"
      (let [pages (vec (az/pages alpha {:op :container-list-blobs :request {:maxresults 1}}))
            items (vec (mapcat :items pages))]
        (is (= [1 1] (mapv (comp count :items) pages)))
        (is (seq (:continuation (first pages))))
        (is (nil? (:continuation (peek pages))))
        (is (= ["a&b.bin" "folder/child.bin"] (names items)))
        (is (= [6 3] (mapv #(get-in % [:properties :content-length]) items))))
      (let [pages (vec (az/pages alpha {:op :container-list-blob-hierarchy-segment
                                        :request {:delimiter "/" :maxresults 1}}))]
        (is (= [1 0] (mapv (comp count :items) pages)))
        (is (seq (:continuation (first pages))))
        (is (nil? (:continuation (peek pages))))
        (is (= ["a&b.bin"] (names (mapcat :items pages))))
        (is (= ["folder/"] (names (mapcat #(get-in % [:body :hierarchical-list :blob-prefixes]) pages))))))
    (testing "delete blobs and containers"
      (is (= 202 (:status (response blob :blob-delete))))
      (is (= 202 (:status (response nested-blob :blob-delete))))
      (is (= 202 (:status (response alpha :container-delete))))
      (is (= 202 (:status (response beta :container-delete)))))))

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- run-lifecycle [mode {:keys [endpoint account credential]}]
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
            (lifecycle client)
            (catch Exception error
              (let [^Throwable safe-error (ex-info "Blob Storage pilot request or scenario failed"
                                                   (select-keys (ex-data error) [:status :error-code
                                                                                 :cognitect.anomalies/category
                                                                                 :cloazure.malli/op :cloazure.malli/errors]))]
                (.setStackTrace safe-error (.getStackTrace error))
                (throw safe-error))))
          (when (and (= :record mode) (not= before (counters)))
            (throw (ex-info "Discarding the Blob Storage recording because assertions failed" {}))))))))

(deftest ^:live blob-lifecycle
  (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
    (when (= :playback mode)
      (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
    (fixture/with-account #(run-lifecycle mode %))))

(deftest ^:live blob-block-round-trip
  (fixture/with-account
    (fn [{:keys [endpoint credential]}]
      (let [client (az/client {:descriptor (fixture/descriptor)
                               :endpoint endpoint :credential credential
                               :opts {:timeout-ms 30000 :validate :both}
                               :pipeline {:logging false}})
            container (fixture/target client :container "/block-round-trip")
            block (fixture/target client :block-blob "/block-round-trip/content.bin")
            blob (fixture/target client :blob "/block-round-trip/content.bin")
            first-id (byte-array [1])
            second-id (byte-array [2])]
        (is (= 201 (:status (response container :container-create))))
        (doseq [[id payload] [[second-id (byte-array [-1 13 10])]
                              [first-id (byte-array [0 1 -128])]]]
          (is (= 201 (:status (response block :block-blob-stage-block
                                        {:block-id id :content-length (alength ^bytes payload) :body payload})))))
        (is (= 201 (:status (response block :block-blob-commit-block-list
                                      {:blocks {:latest [first-id second-id]}
                                       :blob-content-type "application/octet-stream"}))))
        (let [{:keys [status body]} (response blob :blob-download)]
          (is (= 200 status))
          (is (= [0 1 -128 -1 13 10] (vec (body/->bytes body)))))))))

(deftest ^:recorded blob-lifecycle-playback
  (run-lifecycle :playback {:endpoint sanitizers/playback-endpoint
                            :credential (playback-credential)}))
