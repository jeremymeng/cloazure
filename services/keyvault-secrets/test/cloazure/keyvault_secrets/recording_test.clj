(ns cloazure.keyvault-secrets.recording-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]))

(set! *warn-on-reflection* true)

(def ^:private guid #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
(def ^:private vault-host #"(?i)([a-z0-9-]+)\.vault\.azure\.net")
(def ^:private pilot-id
  #"https://sanitized-vault\.vault\.azure\.net(?::443)?/secrets/pilot-(?:primary|secondary)(?:/[a-f0-9]{32})?")
(def ^:private auth-headers
  #{"authorization" "proxy-authorization" "cookie" "set-cookie" "x-api-key" "api-key"})

(defn- backup? [entry]
  (re-find #"/secrets/[^/?]+/backup(?:\?|$)" (get entry "RequestUri")))

(defn- restore? [entry]
  (re-find #"/secrets/restore(?:\?|$)" (get entry "RequestUri")))

(deftest committed-recording-is-sanitized
  (let [recording (slurp (io/file "services" "keyvault-secrets" "recordings" "secret-lifecycle.json"))
        entries (get (json/decode recording) "Entries")
        response-ids (into #{}
                           (comp (mapcat #(tree-seq coll? seq (get % "ResponseBody")))
                                 (keep #(when (map? %) (get % "id"))))
                           entries)
        credential-values (for [entry entries
                                section ["RequestHeaders" "ResponseHeaders"]
                                [header values] (get entry section)
                                :when (auth-headers (str/lower-case header))]
                            values)]
    (is (seq entries) "The pilot must commit a recording from Azure")
    (is (not (str/includes? recording "cloazure-pilot-synthetic-secret")))
    (is (not (str/includes? recording "cloazurekv")))
    (is (not (str/includes? (str/lower-case recording) "x-ms-keyvault-network-info"))
        "Key Vault connection metadata must not be recorded")
    (is (every? #{"00000000-0000-0000-0000-000000000000"} (re-seq guid recording))
        "GUIDs, including tenant and subscription IDs, must be sanitized")
    (is (every? (fn [[_ host]] (= "sanitized-vault" host)) (re-seq vault-host recording))
        "Vault hosts must be sanitized")
    (is (every? #(re-matches pilot-id %) response-ids)
        "Preserved IDs must refer only to synthetic secrets on the sanitized host")
    (is (= 2 (count (filter #(re-find #"/pilot-primary/[a-f0-9]{32}$" %) response-ids)))
        "The recording must retain both primary secret version IDs")
    (is (not (boolean (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording))))
    (is (every? #{"Sanitized"} (flatten credential-values))
        "Recorded credential headers must be redacted")
    (is (boolean (some backup? entries)) "The backup response must be recorded")
    (is (boolean (some restore? entries)) "The restore request must be recorded")
    (doseq [entry entries
            :let [response (get entry "ResponseBody")
                  request (get entry "RequestBody")]]
      (if (backup? entry)
        (is (true? (= "AA" (get response "value"))) "The response backup blob must be redacted")
        (when (string? (get response "value"))
          (is (true? (= "Sanitized" (get response "value"))) "Response secret values must be redacted")))
      (if (restore? entry)
        (is (true? (= "AA" (get request "value"))) "The request backup blob must be redacted")
        (when (contains? request "value")
          (is (true? (= "Sanitized" (get request "value"))) "Request secret values must be redacted"))))))
