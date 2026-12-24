(ns cloazure.keyvault-keys.pilot-test
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.keyvault-keys.fixture :as fixture]
            [cloazure.keyvault-keys.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Instant)))

(set! *warn-on-reflection* true)

(def recording-file
  "Path shared by record, playback and the recording audit."
  "services/keyvault-keys/recordings/versioned-signing.json")

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- paged-ids [client invocation]
  (let [pages (vec (az/pages client (assoc-in invocation [:request :maxresults] 1)))]
    (is (<= 2 (count pages)) "maxresults=1 must cross a page boundary")
    (is (every? #(<= (count (:items %)) 1) pages))
    (is (every? :continuation (butlast pages)))
    (is (nil? (:continuation (peek pages))))
    (into #{} (map :kid) (mapcat :items pages))))

(defn- versioned-signing [client mode]
  (let [primary {:key-name "pilot-primary"}
        secondary {:key-name "pilot-secondary"}
        create (fn [key]
                 (get-in (az/invoke client {:op :create-key
                                            :request (assoc key :parameters
                                                            {:kty "RSA" :key-size 2048
                                                             :key-ops ["sign" "verify"]})})
                         [:key :kid]))
        first-id (create primary)
        second-id (create primary)
        secondary-id (create secondary)
        versioned (assoc primary :key-version (last (str/split first-id #"/")))
        digest (if (= :playback mode)
                 (byte-array 1)
                 (.digest (MessageDigest/getInstance "SHA-256")
                          (.getBytes "cloazure synthetic signing pilot" StandardCharsets/UTF_8)))]
    (testing "read the original version and list both keys and versions"
      (is (not= first-id second-id))
      (is (string? secondary-id))
      (is (= first-id (get-in (az/invoke client {:op :get-key :request versioned}) [:key :kid])))
      (is (= second-id (get-in (az/invoke client {:op :get-key :request primary}) [:key :kid])))
      (is (= #{"pilot-primary" "pilot-secondary"}
             (into #{} (map #(last (str/split % #"/"))) (paged-ids client {:op :get-keys}))))
      (is (= #{first-id second-id}
             (paged-ids client {:op :get-key-versions :request primary}))))
    (testing "sign and verify against the explicit original version"
      (let [{:keys [kid result]}
            (az/invoke client {:op :sign :request (assoc versioned :parameters
                                                         {:algorithm "RS256" :value digest})})]
        (is (= first-id kid))
        (is (and (bytes? result) (= (if (= :playback mode) 1 256) (alength ^bytes result))))
        (is (true? (:value (az/invoke client {:op :verify :request (assoc versioned :parameters
                                                                          {:algorithm "RS256"
                                                                           :digest digest
                                                                           :signature result})}))))))
    (testing "delete both disposable keys"
      (doseq [key [primary secondary]]
        (let [{:keys [status]} (az/invoke client {:op :delete-key :request key
                                                  :opts {:return :response}})]
          (is (= 200 status)))))))

(defn- run-case [mode {:keys [endpoint vault credential]} scenario]
  (let [descriptor (fixture/descriptor)
        options (assoc sanitizers/recording-options :mode mode :recording-file recording-file
                       :secrets (if vault [vault] []))]
    (fixture/without-request-details
     (fn []
       (ct/with-proxy [proxy {:mode mode}]
         (ct/with-recording [session proxy options]
           (let [client (az/client {:descriptor descriptor :endpoint endpoint :credential credential
                                    :opts {:validate :both :timeout-ms 30000}
                                    :pipeline {:logging false :policies [(ct/policy-entry session)]}})
                 counters #(select-keys @t/*report-counters* [:fail :error])
                 before (counters)]
             (scenario client mode)
             (when (and (= :record mode) (not= before (counters)))
               (throw (ex-info "Discarding the Key Vault Keys recording because assertions failed" {}))))))))))

(deftest ^:live key-vault-versioned-signing
  (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
    (when (= :playback mode)
      (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
    (fixture/with-vault #(run-case mode % versioned-signing))))

(deftest ^:recorded key-vault-versioned-signing-playback
  (run-case :playback {:endpoint sanitizers/playback-endpoint :credential (playback-credential)}
            versioned-signing))
