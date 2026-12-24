(ns cloazure.keyvault-certificates.fixture
  (:require [cloazure.client :as az]
            [cloazure.descriptor :as descriptor]
            [cloazure.keyvault-secrets.fixture :as vault]))

(def ^:private certificate-descriptor
  (delay (descriptor/load-descriptor
          {:service "keyvault.certificates" :api-version "2026-04-01"})))

(defn descriptor
  "Returns the published Certificates descriptor used by the pilot."
  []
  @certificate-descriptor)

(defn client
  "Builds a certificate client with body validation and no request logging."
  [{:keys [endpoint credential]} policies]
  (az/client {:descriptor (descriptor) :endpoint endpoint :credential credential
              :opts {:validate :both :timeout-ms 30000}
              :pipeline {:logging false :policies policies}}))

(defn without-request-details
  "Runs f without exposing transport exception payloads."
  [f]
  (try
    (f)
    (catch Exception e
      (let [{:keys [stage status error-code]} (ex-data e)
            ^Throwable error (ex-info "Key Vault Certificates pilot request or scenario failed"
                                      (cond-> {}
                                        (keyword? stage) (assoc :stage stage)
                                        (integer? status) (assoc :status status)
                                        (and (string? error-code)
                                             (re-matches #"[A-Za-z][A-Za-z0-9_]{0,48}" error-code))
                                        (assoc :error-code error-code)))]
        (.setStackTrace error (.getStackTrace e))
        (throw error)))))

(defn with-vault
  "Runs f with a disposable RBAC vault after data-plane access propagates."
  [f]
  (descriptor)
  (vault/with-test-vault
    "keyvault-certificates" "kvcerts"
    (fn [vault]
      (without-request-details
       (fn []
         (let [client (client vault [])
               deadline (+ (System/currentTimeMillis) 900000)]
           (loop [delay-ms 1000]
             (let [{:keys [status]} (az/invoke client {:op :get-certificates :opts {:throw? false}})]
               (cond
                 (= 200 status) nil
                 (and (= 403 status) (< (System/currentTimeMillis) deadline))
                 (do (Thread/sleep delay-ms) (recur (min 30000 (* 2 delay-ms))))
                 :else (throw (ex-info "Key Vault data-plane access was not granted"
                                       {:stage :rbac :status status}))))))))
      (f vault))))
