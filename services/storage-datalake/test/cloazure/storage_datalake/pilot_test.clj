(ns cloazure.storage-datalake.pilot-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.body :as body]
            [cloazure.storage-datalake.fixture :as fixture]
            [cloazure.storage-datalake.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def recording-file
  "Repository-relative path of the Data Lake Storage lifecycle recording."
  "services/storage-datalake/recordings/datalake-lifecycle.json")

(defn- call-safely [f]
  (try
    (f)
    (catch Exception error
      (let [^Throwable safe-error (ex-info "Data Lake Storage pilot request or scenario failed"
                                           (select-keys (ex-data error) [:status :error-code
                                                                         :cognitect.anomalies/category
                                                                         :cloazure.codec/reason :cloazure.codec/path
                                                                         :cloazure.malli/op :cloazure.malli/errors]))]
        (.setStackTrace safe-error (.getStackTrace error))
        (throw safe-error)))))

(defn- response
  ([client op] (response client op {}))
  ([client op request]
   (call-safely #(az/invoke client {:op op :request request :opts {:return :response}}))))

(defn- lifecycle [client]
  (let [service (fixture/target client :service "")
        filesystem (fixture/target client :file-system "/pilot-alpha")
        blob-filesystem (az/with-defaults filesystem
                          {:url (str (str/replace (:endpoint client) ".dfs." ".blob.") "/pilot-alpha")})
        second-filesystem (fixture/target client :file-system "/pilot-beta")
        directory (fixture/target client :path "/pilot-alpha/folder")
        source "/pilot-alpha/folder/a%20b.bin"
        file (fixture/target client :path source)
        renamed (fixture/target client :path "/pilot-alpha/folder/renamed.bin")
        payload (byte-array [0 1 -128 -1 13 10])
        acl "user::rw-,group::r--,other::---"]
    (testing "create filesystems and page through the JSON listing"
      (is (= 201 (:status (response filesystem :file-system-create {:resource "filesystem"}))))
      (is (= 201 (:status (response second-filesystem :file-system-create {:resource "filesystem"}))))
      (let [pages (vec (az/pages service {:op :service-list-file-systems
                                          :request {:resource "account" :prefix "pilot-" :max-results 1}}))]
        (is (= [1 1] (mapv (comp count :items) pages)))
        (is (seq (:continuation (first pages))))
        (is (nil? (:continuation (peek pages))))
        (is (= ["pilot-alpha" "pilot-beta"] (mapv :name (mapcat :items pages))))))
    (testing "create a directory and file, append and flush bytes, then read them back"
      (is (= 201 (:status (response directory :path-create {:resource "directory"}))))
      (is (= 201 (:status (response file :path-create {:resource "file"}))))
      (is (= 202 (:status (response file :path-append-data
                                    {:position 0 :content-length (alength payload) :body payload}))))
      (is (= 200 (:status (response file :path-flush-data
                                    {:position (alength payload) :content-type "application/octet-stream"}))))
      (let [read-back (response file :path-read)]
        (is (= 200 (:status read-back)))
        (is (= (vec payload) (vec (body/->bytes (:body read-back)))))))
    (testing "set and retrieve the POSIX ACL, then rename to a new URL"
      (is (= 200 (:status (response file :path-set-access-control {:acl acl}))))
      (let [properties (response file :path-get-properties {:action "getStatus"})
            access (response file :path-get-properties {:action "getAccessControl"})]
        (is (= (str (alength payload)) (get-in properties [:headers "content-length"])))
        (is (= acl (get-in access [:headers "x-ms-acl"]))))
      (is (= 201 (:status (response renamed :path-create {:rename-source source}))))
      (is (= (vec payload) (vec (body/->bytes (:body (response renamed :path-read)))))))
    (testing "follow a continuation header for JSON paths and decode the XML hierarchy"
      (let [pages (vec (az/pages filesystem {:op :file-system-list-paths
                                             :request {:recursive true :max-results 1}}))
            paths (vec (mapcat :items pages))]
        (is (= [1 1] (mapv (comp count :items) pages)))
        (is (seq (:continuation (first pages))))
        (is (nil? (:continuation (peek pages))))
        (is (= ["folder" "folder/renamed.bin"] (mapv :name paths)))
        (is (= "true" (:is-directory (first paths))))
        (is (= (str (alength payload)) (:content-length (peek paths)))))
      (let [names (mapv :name (az/items blob-filesystem {:op :file-system-list-blob-hierarchy-segment
                                                         :request {:delimiter "/" :prefix "folder/"}}))]
        (is (= ["folder/renamed.bin"] names))))
    (testing "delete the renamed file, directory and both filesystems"
      (is (= 200 (:status (response renamed :path-delete))))
      (is (= 200 (:status (response directory :path-delete {:recursive false}))))
      (is (= 202 (:status (response filesystem :file-system-delete {:resource "filesystem"}))))
      (is (= 202 (:status (response second-filesystem :file-system-delete {:resource "filesystem"})))))))

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- run-lifecycle [mode {:keys [endpoint account principal credential]}]
  (when (= :record mode)
    (io/make-parents recording-file))
  (let [options (merge sanitizers/recording-options
                       {:mode mode :recording-file recording-file
                        :secrets (filterv some? [account principal])})]
    (ct/with-proxy [proxy {:mode mode}]
      (ct/with-recording [session proxy options]
        (let [client (az/client {:descriptor (fixture/descriptor)
                                 :endpoint endpoint :credential credential
                                 :opts {:timeout-ms 30000 :validate :both}
                                 :pipeline {:logging false :policies [(ct/policy-entry session)]}})
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (call-safely #(lifecycle client))
          (when (and (= :record mode) (not= before (counters)))
            (throw (ex-info "Discarding the Data Lake Storage recording because assertions failed" {}))))))))

(deftest ^:live datalake-lifecycle
  (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
    (when (= :playback mode)
      (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
    (fixture/with-account #(run-lifecycle mode %))))

(deftest ^:recorded datalake-lifecycle-playback
  (run-lifecycle :playback {:endpoint sanitizers/playback-endpoint
                            :credential (playback-credential)}))
