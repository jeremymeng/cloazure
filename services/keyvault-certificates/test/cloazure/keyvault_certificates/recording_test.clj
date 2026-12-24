(ns cloazure.keyvault-certificates.recording-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]
            [cloazure.keyvault-certificates.sanitizers :as sanitizers])
  (:import (java.net URI)))

(def recording-file
  "Path shared by record, playback, and the recording audit."
  "services/keyvault-certificates/recordings/self-signed-lifecycle.json")

(def ^:private credentials
  #{"authorization" "proxy-authorization" "cookie" "set-cookie" "x-api-key" "api-key"})

(def ^:private private-fields
  #{"d" "dp" "dq" "p" "q" "qi" "k" "t" "keyHsm" "privateKey" "private_key" "pfx"
    "x5c" "password" "pwd"})

(def ^:private requests
  {"POST" #"/certificates/pilot-self-signed/create"
   "GET" #"/certificates/pilot-self-signed(?:/pending|/versions|/[a-f0-9]{32}|/)?"
   "DELETE" #"/certificates/pilot-self-signed(?:/pending)?"})

(deftest committed-recording-is-sanitized
  (let [recording (slurp recording-file)
        entries (get (json/decode recording) "Entries")
        routes (mapv (fn [entry] [(get entry "RequestMethod")
                                  (.getPath (URI/create (get entry "RequestUri")))])
                     entries)
        maps-in #(filter map? (tree-seq coll? seq %))
        response-maps (mapcat #(maps-in (get % "ResponseBody")) entries)
        request-maps (mapcat #(maps-in (get % "RequestBody")) entries)
        versions (some (fn [entry]
                         (when (str/ends-with? (.getPath (URI/create (get entry "RequestUri"))) "/versions")
                           (get entry "ResponseBody")))
                       entries)
        certificate-id (re-pattern sanitizers/certificate-id-pattern)
        ids (keep #(get % "id") response-maps)]
    (is (seq entries) "The pilot must commit a recording from Azure")
    (is (true? (every? (fn [[method path]]
                         (when-let [pattern (requests method)] (boolean (re-matches pattern path))))
                       routes))
        "Only the certificate lifecycle may be recorded, never a backing key or secret request")
    (is (true? (every? #(some #{%} routes)
                       [["POST" "/certificates/pilot-self-signed/create"]
                        ["GET" "/certificates/pilot-self-signed/pending"]
                        ["GET" "/certificates/pilot-self-signed/versions"]
                        ["DELETE" "/certificates/pilot-self-signed"]])))
    (is (false? (boolean (re-find #"(?i)x-ms-keyvault-(?:network-info|rbac-assignment-id)"
                                  recording))))
    (is (true? (every? #{"00000000-0000-0000-0000-000000000000"}
                       (re-seq #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}" recording))))
    (is (true? (every? (fn [[_ host]] (= "sanitized-vault" host))
                       (re-seq #"(?i)([a-z0-9-]+)\.vault\.azure\.net" recording))))
    (is (false? (boolean (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording))))
    (is (true? (every? #{"Sanitized"}
                       (flatten (for [entry entries
                                      section ["RequestHeaders" "ResponseHeaders"]
                                      [header values] (get entry section)
                                      :when (credentials (str/lower-case header))]
                                  values)))))
    (is (true? (not-any? #(some private-fields (keys %)) (concat request-maps response-maps)))
        "No request or response should contain private key or secret material")
    (is (true? (and (vector? (get versions "value"))
                    (= [versions] (filterv #(contains? % "value") (concat request-maps response-maps)))))
        "The only value field is the public certificate version list")
    (is (true? (every? #(or (= "Sanitized" %) (boolean (re-matches certificate-id %))) ids)))
    (is (= 2 (count (set (map #(get % "id") (get versions "value")))))
        "The proxy preserves the two synthetic versioned IDs for playback")
    (is (true? (every? #{"AA"} (keep #(get % "csr") response-maps))))
    (is (true? (every? #{"Sanitized"}
                       (mapcat #(keep % ["status_details" "message"]) response-maps))))
    (is (true? (every? false? (keep #(get % "exportable") request-maps))))
    (is (= 2 (count (filter #(= false (get % "exportable")) request-maps)))
        "Both versions must explicitly use non-exportable keys")))
