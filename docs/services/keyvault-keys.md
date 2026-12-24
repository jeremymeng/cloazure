# Key Vault Keys with cloazure

This example creates two versions of a disposable RSA key in a standard
[Azure Key Vault](https://learn.microsoft.com/azure/key-vault/keys/about-keys),
then signs and verifies a synthetic SHA-256 digest with the original version.
The private key stays in the vault. No Azure Java SDK is required.

Use a test vault with Azure RBAC and the **Key Vault Crypto Officer** role.
Add `cloazure-client` and `cloazure-identity` as shown in the
[install guide](../../README.md#install) and sign in with `az login`.
The descriptor supplies the `https://vault.azure.net/.default` scope.

```clojure
(require '[clojure.string :as str]
         '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])
(import '(java.nio.charset StandardCharsets)
        '(java.security MessageDigest)
        '(java.util UUID))

(def vault
  (az/client {:descriptor (descriptor/load-descriptor
                            {:service "keyvault.keys" :api-version "2026-04-01"})
              :endpoint "https://my-vault.vault.azure.net"
              :credential (identity/azure-cli-credential)
              :pipeline {:logging false}}))

(def key-request {:key-name (str "pilot-" (UUID/randomUUID))})
(def create-request (assoc key-request :parameters {:kty "RSA" :key-size 2048
                                                   :key-ops ["sign" "verify"]}))

(defn key-id [bundle] (get-in bundle [:key :kid]))
```

Creating the same name again creates a new version. Use the first response's
key ID to address that specific version, even after creating the second.
`az/pages` follows `nextLink`; `:maxresults 1` requests one version per page.
Sign takes bytes under `:value` and returns signature bytes under `:result`.
Verify takes the same digest plus the signature; the descriptor handles
base64url encoding in both directions.

```clojure
(let [first-id (key-id (az/invoke vault {:op :create-key :request create-request}))]
  (try
    (let [second-id (key-id (az/invoke vault {:op :create-key :request create-request}))
          version (last (str/split first-id #"/"))
          versioned (assoc key-request :key-version version)
          found-id (key-id (az/invoke vault {:op :get-key :request versioned}))
          pages (vec (az/pages vault {:op :get-key-versions
                                      :request (assoc key-request :maxresults 1)}))
          ids (into #{} (map :kid) (mapcat :items pages))
          digest (.digest (MessageDigest/getInstance "SHA-256")
                          (.getBytes "synthetic signing example" StandardCharsets/UTF_8))
          signature (:result (az/invoke vault {:op :sign :request (assoc versioned :parameters
                                                                        {:algorithm "RS256" :value digest})}))
          verified (az/invoke vault {:op :verify :request (assoc versioned :parameters
                                                                 {:algorithm "RS256"
                                                                  :digest digest
                                                                  :signature signature})})]
      {:original-version? (= first-id found-id)
       :paged-versions? (and (= 2 (count pages)) (= #{first-id second-id} ids))
       :verified? (true? (:value verified))})
    (finally
      (az/invoke vault {:op :delete-key :request key-request}))))
;; => {:original-version? true :paged-versions? true :verified? true}
```

Delete soft-deletes every version of the disposable key; the test fixture
also deletes and purges its temporary vault. Use only synthetic data and
avoid logging request bodies, signatures or credential headers.
