# Key Vault Certificates with cloazure

This example creates a disposable self-signed X.509 certificate in
[Azure Key Vault](https://learn.microsoft.com/azure/key-vault/certificates/about-certificates).
It reads the public certificate and lists its versions. The private key
is non-exportable and the example never fetches the backing secret.

Use a test vault with Azure RBAC and the **Key Vault Certificates Officer**
role. Add `cloazure-client` and `cloazure-identity` as shown in the
[install guide](../../README.md#install) and sign in with `az login`.
The descriptor supplies the `https://vault.azure.net/.default` scope.

The create request returns `202 Accepted` with a certificate operation in
the body. The separate `/pending` operation returns HTTP `200` while
issuance is in progress, so an HTTP-status poller cannot detect completion.
The JavaScript and Python SDKs also inspect the operation body and fetch
the certificate separately when issuance completes. The example below
polls with a fixed upper bound and stops on failed or unknown states
without printing service diagnostics.

```clojure
(require '[clojure.string :as str]
         '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])
(import '(java.util UUID))

(def vault
  (az/client {:descriptor (descriptor/load-descriptor
                            {:service "keyvault.certificates" :api-version "2026-04-01"})
              :endpoint "https://my-vault.vault.azure.net"
              :credential (identity/azure-cli-credential)
              :opts {:timeout-ms 15000}
              :pipeline {:logging false}}))

(defn certificate-call! [invocation expected-statuses]
  (let [{:keys [status body]}
        (try
          (az/invoke vault (assoc invocation :opts {:throw? false :return :response}))
          (catch Exception _
            (throw (ex-info "Certificate request could not be completed" {:op (:op invocation)}))))]
    (when-not (expected-statuses status)
      (throw (ex-info "Unexpected certificate HTTP status" {:op (:op invocation) :status status})))
    body))

(defn await-certificate! [request]
  (loop [remaining 60]
    (let [{:keys [status]}
          (certificate-call! {:op :get-certificate-operation :request request} #{200})]
      (case (some-> status str/lower-case)
        "completed" nil
        "inprogress" (if (> remaining 1)
                       (do (Thread/sleep 2000) (recur (dec remaining)))
                       (throw (ex-info "Certificate issuance did not complete before the polling limit" {})))
        "failed" (throw (ex-info "Certificate issuance failed" {}))
        "canceled" (throw (ex-info "Certificate issuance was canceled" {}))
        (throw (ex-info "Certificate issuance returned an unexpected status" {}))))))
```

`:cer` contains the decoded public X.509 certificate bytes. The version
list returns certificate IDs and metadata rather than private keys or
certificate bytes. With a disposable name, it is safe to try deleting both
the pending operation and the certificate after an issuance failure. A
successful delete soft-deletes all versions; the pilot fixture also
deletes and purges its temporary vault.

```clojure
(let [request {:certificate-name (str "pilot-" (UUID/randomUUID))}
      create-request (assoc request :parameters
                            {:certificate-policy
                             {:issuer-parameters {:name "Self"}
                              :key-properties {:exportable false :key-type "RSA" :key-size 2048}
                              :secret-properties {:content-type "application/x-pkcs12"}
                              :x509-certificate-properties {:subject "CN=cloazure-pilot"}}})
      issued? (volatile! false)]
  (try
    (certificate-call! {:op :create-certificate :request create-request} #{202})
    (await-certificate! request)
    (vreset! issued? true)
    (let [{:keys [id cer]} (certificate-call! {:op :get-certificate :request request} #{200})
          versions (try
                     (into #{} (map :id)
                           (az/items vault {:op :get-certificate-versions :request request}))
                     (catch Exception _
                       (throw (ex-info "Certificate versions could not be listed" {}))))]
      {:public-certificate? (and (bytes? cer) (pos? (alength ^bytes cer)))
       :version-listed? (contains? versions id)})
    (finally
      (try
        (when-not @issued?
          (certificate-call! {:op :delete-certificate-operation :request request} #{200 404}))
        (finally
          (certificate-call! {:op :delete-certificate :request request} #{200 404}))))))
;; => {:public-certificate? true :version-listed? true}
```

External issuers, certificate contacts, private-key export, and
backup/restore are not covered by this example.
