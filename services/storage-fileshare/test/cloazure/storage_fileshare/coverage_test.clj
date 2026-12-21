(ns cloazure.storage-fileshare.coverage-test
  (:require [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [cloazure.descriptor.codec :as codec]
            [cloazure.dev.guide :as guide]
            [cloazure.malli :as malli]
            [cloazure.storage-fileshare.fixture :as fixture]))

(defn- lifecycle-operations []
  (let [forms (binding [*read-eval* false]
                (read-string
                 (str "(" (slurp "services/storage-fileshare/test/cloazure/storage_fileshare/pilot_test.clj") ")")))
        scenario (some #(when (and (seq? %) (= 'lifecycle (second %))) %) forms)]
    (into #{}
          (keep (fn [form]
                  (cond
                    (map? form) (:op form)
                    (and (seq? form) (= 'response (first form))) (nth form 2))))
          (tree-seq coll? seq scenario))))

(deftest declared-operations-match-the-live-scenario
  (let [declared (edn/read-string (slurp "services/storage-fileshare/live-coverage.edn"))
        ops (set (keys (:operations (fixture/descriptor))))]
    (is (seq declared))
    (is (= #{} (set/difference declared ops)))
    (is (= declared (lifecycle-operations)))
    (is (= #{} (set/difference (guide/ops "docs/services/storage-fileshare.md") declared)))))

(deftest listing-preserves-encoded-xml-names-and-directory-properties
  (let [descriptor (fixture/descriptor)
        op :directory-list-files-and-directories-segment
        listing (codec/decode-body
                 descriptor {:kind :ref :name :ListFilesAndDirectoriesSegmentResponse}
                 (str "<EnumerationResults ServiceEndpoint=\"https://sanitizedfiles.file.core.windows.net/\""
                      " ShareName=\"pilot-share\" DirectoryPath=\"\">"
                      "<Entries><Directory><Name Encoded=\"true\">name%EF%BF%BE</Name><Properties/></Directory>"
                      "<File><Name>data.bin</Name><Properties><Content-Length>8</Content-Length></Properties></File>"
                      "</Entries><NextMarker/></EnumerationResults>")
                 "application/xml")]
    (is (= {:encoded true :content "name%EF%BF%BE"}
           (get-in listing [:segment :directory-items 0 :name])))
    (is (= listing (malli/validate! descriptor op :response listing)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"content-length"
                          (malli/validate! descriptor op :response
                                           (update-in listing [:segment :file-items 0 :properties]
                                                      dissoc :content-length))))))
