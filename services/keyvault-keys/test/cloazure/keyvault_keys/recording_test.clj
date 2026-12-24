(ns cloazure.keyvault-keys.recording-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.serde.json :as json]
            [cloazure.keyvault-keys.pilot-test :as pilot]))

(def ^:private key-id
  #"https://sanitized-vault\.vault\.azure\.net(?::443)?/keys/pilot-(?:primary|secondary)(?:/[a-f0-9]{32})?")

(deftest committed-recording-is-sanitized
  (let [recording (slurp pilot/recording-file)
        entries (get (json/decode recording) "Entries")
        response-maps (filter map? (mapcat #(tree-seq coll? seq (get % "ResponseBody")) entries))
        ids (into #{} (keep #(get % "kid")) response-maps)
        auth-headers #{"authorization" "proxy-authorization" "cookie" "set-cookie" "x-api-key" "api-key"}
        credential-values (for [entry entries
                                section ["RequestHeaders" "ResponseHeaders"]
                                [header values] (get entry section)
                                :when (auth-headers (str/lower-case header))]
                            values)
        operation #(filter (fn [entry] (re-find % (get entry "RequestUri"))) entries)]
    (is (seq entries) "The pilot must commit a recording from Azure")
    (is (not (str/includes? (str/lower-case recording) "x-ms-keyvault-network-info")))
    (is (every? #{"00000000-0000-0000-0000-000000000000"}
                (re-seq #"(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}" recording)))
    (is (every? (fn [[_ host]] (= "sanitized-vault" host))
                (re-seq #"(?i)([a-z0-9-]+)\.vault\.azure\.net" recording)))
    (is (not (re-find #"(?i)Bearer\s+(?!Sanitized\b)[a-z0-9_.-]+" recording)))
    (is (every? #{"Sanitized"} (flatten credential-values)))
    (is (every? #(re-matches key-id %) ids))
    (is (= 2 (count (filter #(re-find #"/pilot-primary/[a-f0-9]{32}$" %) ids))))
    (is (not-any? #(and (contains? % "kty")
                        (some (fn [field] (contains? % field)) ["d" "dp" "dq" "p" "q" "qi" "k" "t" "keyHsm"]))
                  response-maps)
        "No response should contain private key material")
    (is (= [["AA" "AA"]]
           (mapv #(vector (get-in % ["RequestBody" "value"]) (get-in % ["ResponseBody" "value"]))
                 (operation #"/sign(?:\?|$)"))))
    (is (= [["AA" "AA" true]]
           (mapv #(vector (get-in % ["RequestBody" "digest"]) (get-in % ["RequestBody" "value"])
                          (get-in % ["ResponseBody" "value"]))
                 (operation #"/verify(?:\?|$)"))))))
