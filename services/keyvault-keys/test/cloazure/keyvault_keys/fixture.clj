(ns cloazure.keyvault-keys.fixture
  (:require [cloazure.client :as az]
            [cloazure.descriptor :as descriptor]
            [cloazure.keyvault-secrets.fixture :as vault]))

(def ^:private key-descriptor
  (delay (descriptor/load-descriptor {:service "keyvault.keys" :api-version "2026-04-01"})))

(defn descriptor
  "Returns the pinned Keys descriptor shared by the live and recorded tests."
  []
  @key-descriptor)

(defn without-request-details
  "Runs f without exposing request, response or credential data on failure."
  [f]
  (try
    (f)
    (catch Exception e
      (let [{:keys [status error-code]} (ex-data e)
            ^Throwable error (ex-info "Key Vault Keys pilot request or scenario failed"
                                      (cond-> {}
                                        (integer? status) (assoc :status status)
                                        (and (string? error-code)
                                             (re-matches #"[A-Za-z][A-Za-z0-9_]{0,48}" error-code))
                                        (assoc :error-code error-code)))]
        (.setStackTrace error (.getStackTrace e))
        (throw error)))))

(defn with-vault
  "Runs f with a disposable RBAC vault after data-plane access propagates."
  [f]
  (let [descriptor (descriptor)]
    (vault/with-test-vault
      "keyvault-keys" "kvkeys"
      (fn [{:keys [endpoint credential] :as vault}]
        (without-request-details
         (fn []
           (let [client (az/client {:descriptor descriptor :endpoint endpoint :credential credential
                                    :pipeline {:logging false} :opts {:timeout-ms 30000}})
                 deadline (+ (System/currentTimeMillis) 900000)]
             (loop [delay-ms 1000]
               (let [{:keys [status]} (az/invoke client {:op :get-keys :opts {:throw? false}})]
                 (cond
                   (= 200 status) nil
                   (and (= 403 status) (< (System/currentTimeMillis) deadline))
                   (do (Thread/sleep delay-ms) (recur (min 30000 (* 2 delay-ms))))
                   :else (throw (ex-info "Key Vault data-plane access was not granted" {:status status})))))
             (f vault))))))))
