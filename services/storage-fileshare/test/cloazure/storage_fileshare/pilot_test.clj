(ns cloazure.storage-fileshare.pilot-test
  (:require [clojure.java.io :as io]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.body :as body]
            [cloazure.storage-fileshare.fixture :as fixture]
            [cloazure.storage-fileshare.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def recording-file
  "Repository-relative path of the Azure Files lifecycle recording."
  "services/storage-fileshare/recordings/file-share-lifecycle.json")

(defn- response
  ([client op] (response client op {}))
  ([client op request]
   (az/invoke client {:op op :request request :opts {:return :response}})))

(defn- headers [response]
  (:cloazure/headers (meta response)))

(defn- lifecycle [client]
  (let [share (fixture/target client :share fixture/share-name)
        new-share (fixture/target client :share "pilot-created")
        root (fixture/target client :directory fixture/share-name)
        path (str fixture/share-name "/pilot-dir")
        directory (fixture/target client :directory path)
        child (fixture/target client :directory (str path "/subdir"))
        file (fixture/target client :file (str path "/data%26more.bin"))
        backup {:file-request-intent "backup"}
        payload (byte-array [0 1 -128 -1 13 10])]
    (testing "read the provisioned share and check that file data access requires intent"
      (is (= {"purpose" "pilot"} (:metadata (headers (response share :share-get-properties)))))
      (is (= 201 (:status (response new-share :share-create {:quota 1 :metadata {"purpose" "file-rest"}}))))
      (is (= {"purpose" "file-rest"} (:metadata (headers (response new-share :share-get-properties)))))
      (let [denied (az/invoke root {:op :directory-get-properties
                                    :opts {:throw? false :return :response}})]
        (is (= 400 (:status denied)))
        (is (= "MissingRequiredHeader" (get-in denied [:headers "x-ms-error-code"])))))
    (testing "create directories and round-trip directory metadata"
      (is (= 201 (:status (response directory :directory-create backup))))
      (is (= 201 (:status (response child :directory-create backup))))
      (is (= 200 (:status (response directory :directory-set-metadata
                                    (assoc backup :metadata {"stage" "directory"})))))
      (is (= {"stage" "directory"}
             (:metadata (headers (response directory :directory-get-properties backup))))))
    (testing "create a file, write a byte range, and download a slice"
      (is (= 201 (:status (response file :file-create (assoc backup :file-content-length 8)))))
      (is (= 201 (:status (response file :file-upload-range
                                    (assoc backup :range "bytes=1-6" :file-range-write "update"
                                           :content-length (alength payload) :optional-body payload)))))
      (let [result (response file :file-download (assoc backup :range "bytes=2-5"))]
        (is (= 206 (:status result)))
        (is (= "bytes 2-5/8" (get-in result [:headers "content-range"])))
        (is (= [1 -128 -1 13] (vec (body/->bytes (:body result))))))
      (is (= 200 (:status (response file :file-set-metadata (assoc backup :metadata {"stage" "file"})))))
      (let [properties (headers (response file :file-get-properties backup))]
        (is (= {"stage" "file"} (:metadata properties)))
        (is (= 8 (:content-length properties)))))
    (testing "follow the opaque marker explicitly and decode mixed XML entries"
      (let [request (assoc backup :maxresults 1)
            list-page #(az/invoke directory {:op :directory-list-files-and-directories-segment
                                             :request %})
            first-page (list-page request)
            marker (:next-marker first-page)]
        (is (seq marker))
        (let [second-page (list-page (assoc request :marker marker))
              segments (map :segment [first-page second-page])]
          (is (empty? (:next-marker second-page)))
          (is (= [1 1] (mapv #(+ (count (:directory-items %)) (count (:file-items %))) segments)))
          (is (= ["subdir"] (mapv #(get-in % [:name :content]) (mapcat :directory-items segments))))
          (let [[entry] (mapcat :file-items segments)]
            (is (= "data&more.bin" (get-in entry [:name :content])))
            (is (= 8 (get-in entry [:properties :content-length])))))))
    (testing "delete the file and empty directories"
      (is (= 202 (:status (response file :file-delete backup))))
      (is (= 202 (:status (response child :directory-delete backup))))
      (is (= 202 (:status (response directory :directory-delete backup)))))))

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
              (let [^Throwable safe-error (ex-info "Azure Files pilot request or scenario failed"
                                                   (select-keys (ex-data error) [:status :error-code
                                                                                 :cognitect.anomalies/category
                                                                                 :cloazure.malli/op :cloazure.malli/errors]))]
                (.setStackTrace safe-error (.getStackTrace error))
                (throw safe-error))))
          (when (and (= :record mode) (not= before (counters)))
            (throw (ex-info "Discarding the Azure Files recording because assertions failed" {}))))))))

(deftest ^:live file-share-lifecycle
  (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
    (when (= :playback mode)
      (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
    (fixture/with-account #(run-lifecycle mode %))))

(deftest ^:recorded file-share-lifecycle-playback
  (run-lifecycle :playback {:endpoint sanitizers/playback-endpoint
                            :credential (playback-credential)}))
