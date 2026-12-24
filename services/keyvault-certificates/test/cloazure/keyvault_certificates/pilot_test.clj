(ns cloazure.keyvault-certificates.pilot-test
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.keyvault-certificates.fixture :as fixture]
            [cloazure.keyvault-certificates.recording-test :as recording]
            [cloazure.keyvault-certificates.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.io ByteArrayInputStream)
           (java.security.cert CertificateFactory X509Certificate)
           (java.time Instant)
           (javax.security.auth.x500 X500Principal)))

(set! *warn-on-reflection* true)

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- invoke! [client invocation statuses]
  (let [{:keys [status body] error :cloazure/error}
        (fixture/without-request-details
         #(az/invoke client (assoc invocation :opts {:throw? false :return :response})))]
    (when-not (statuses status)
      (let [code (:error-code error)]
        (throw (ex-info "Unexpected Key Vault Certificates HTTP status"
                        (cond-> {:stage (:op invocation) :status status}
                          (and (string? code) (re-matches #"[A-Za-z][A-Za-z0-9_]{0,48}" code))
                          (assoc :error-code code))))))
    body))

(defn- await-issuance! [client request mode]
  (loop [remaining 60]
    (let [{:keys [status]} (invoke! client {:op :get-certificate-operation :request request} #{200})]
      (case (some-> status str/lower-case)
        "completed" nil
        "inprogress" (if (> remaining 1)
                       (do
                         (when-not (= :playback mode) (Thread/sleep 2000))
                         (recur (dec remaining)))
                       (throw (ex-info "Certificate issuance did not complete before the polling limit" {})))
        "failed" (throw (ex-info "Certificate issuance failed" {}))
        "canceled" (throw (ex-info "Certificate issuance was canceled" {}))
        (throw (ex-info "Certificate issuance returned an unexpected status" {}))))))

(defn- verify-public-certificate! [cer]
  (let [stream (ByteArrayInputStream. ^bytes cer)
        ^X509Certificate cert (.generateCertificate (CertificateFactory/getInstance "X.509") stream)
        subject (.getSubjectX500Principal cert)]
    (.verify cert (.getPublicKey cert))
    (is (zero? (.available stream)) "The response contains only the public certificate")
    (is (= (X500Principal. "CN=cloazure-pilot") subject))
    (is (= subject (.getIssuerX500Principal cert)))))

(defn- with-certificate-cleanup [client request f]
  (let [delete! #(invoke! client {:op :delete-certificate :request request} %)]
    (try
      (f)
      (catch Exception error
        (try
          (invoke! client {:op :delete-certificate-operation :request request} #{200 404})
          (catch Exception cleanup-error (.addSuppressed error cleanup-error)))
        (try
          (delete! #{200 404})
          (catch Exception cleanup-error (.addSuppressed error cleanup-error)))
        (throw error)))
    (delete! #{200})))

(defn- create-certificate! [client request]
  (invoke! client
           {:op :create-certificate
            :request (assoc request :parameters
                            {:certificate-policy
                             {:issuer-parameters {:name "Self"}
                              :key-properties {:exportable false :key-type "RSA" :key-size 2048}
                              :secret-properties {:content-type "application/x-pkcs12"}
                              :x509-certificate-properties {:subject "CN=cloazure-pilot"}}})}
           #{202}))

(defn- assert-deleted! [client request]
  (let [{:keys [status]} (fixture/without-request-details
                          #(az/invoke client {:op :get-certificate :request request
                                              :opts {:throw? false}}))]
    (is (= 404 status) "The deleted certificate is no longer readable")))

(defn- self-signed-lifecycle [client mode]
  (let [request {:certificate-name "pilot-self-signed"}
        create! (fn []
                  (create-certificate! client request)
                  (await-issuance! client request mode)
                  (invoke! client {:op :get-certificate :request request} #{200}))]
    (with-certificate-cleanup
      client request
      (fn []
        (let [first-cert (create!)
              second-cert (create!)
              version (last (str/split (:id first-cert) #"/"))
              original (invoke! client {:op :get-certificate
                                        :request (assoc request :certificate-version version)} #{200})
              versions (fixture/without-request-details
                        #(into #{} (map :id)
                               (az/items client {:op :get-certificate-versions :request request})))]
          (is (not= (:id first-cert) (:id second-cert)))
          (is (= (:id first-cert) (:id original)))
          (is (= (set [(:id first-cert) (:id second-cert)]) versions))
          (verify-public-certificate! (:cer original))
          (verify-public-certificate! (:cer second-cert)))))
    (assert-deleted! client request)))

(defn- cleanup-after-interruption [client]
  (let [request {:certificate-name "pilot-cleanup-failure"}
        ^Throwable interruption (ex-info "Simulated failure after starting certificate issuance" {})
        observed (try
                   (with-certificate-cleanup
                     client request
                     (fn []
                       (create-certificate! client request)
                       (throw interruption)))
                   (catch Exception error error))]
    (is (true? (identical? interruption observed)))
    (when (identical? interruption observed)
      (is (empty? (.getSuppressed interruption)) "Both cleanup calls succeeded"))
    (invoke! client {:op :get-certificate-operation :request request} #{404})
    (assert-deleted! client request)))

(defn- run-case [mode {:keys [vault] :as settings}]
  (let [options (assoc sanitizers/recording-options :mode mode :recording-file recording/recording-file
                       :secrets (if vault [vault] []))]
    (ct/with-proxy [proxy {:mode mode}]
      (ct/with-recording [session proxy options]
        (let [client (fixture/client settings [(ct/policy-entry session)])
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (self-signed-lifecycle client mode)
          (when (and (= :record mode) (not= before (counters)))
            (throw (ex-info "Discarding the Key Vault Certificates recording because assertions failed" {}))))))))

(deftest ^:live key-vault-self-signed-certificate
  (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
    (when (= :playback mode)
      (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
    (fixture/with-vault
      (fn [vault]
        (run-case mode vault)
        (when (= :live mode)
          (cleanup-after-interruption (fixture/client vault [])))))))

(deftest ^:recorded key-vault-self-signed-certificate-playback
  (run-case :playback {:endpoint sanitizers/playback-endpoint :credential (playback-credential)}))
