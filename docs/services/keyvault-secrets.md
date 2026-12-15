# Key Vault Secrets with cloazure

[Azure Key Vault](https://learn.microsoft.com/azure/key-vault/secrets/about-secrets)
stores secrets such as passwords and connection strings. cloazure calls it
through the generic client and the `keyvault.secrets` descriptor, so every
operation is `az/invoke`, `az/items` or `az/begin` with a plain map.

The scenarios mirror the examples in the
[JavaScript](https://github.com/Azure/azure-sdk-for-js/blob/85a510fdf6b15c9d345ff3310f51ec06eed7702e/sdk/keyvault/keyvault-secrets/README.md#examples)
and
[Python](https://github.com/Azure/azure-sdk-for-python/blob/cd2ef4374febd00b1bfa4554caa4db5064df43f7/sdk/keyvault/azure-keyvault-secrets/README.md#examples)
SDK READMEs.

- [Setup](#setup)
- [Set and get a secret](#set-and-get-a-secret)
- [Update secret properties](#update-secret-properties)
- [List secrets and versions](#list-secrets-and-versions)
- [Delete, recover and purge](#delete-recover-and-purge)
- [Handle errors](#handle-errors)
- [Async and core.async](#async-and-coreasync)

Every code block in this guide runs, in order, in
[`guide_test.clj`](../../services/keyvault-secrets/test/cloazure/keyvault_secrets/guide_test.clj)
against a disposable vault.

## Setup

Add `cloazure-client` and `cloazure-identity` to your dependencies, and
`cloazure-async` for the core.async example (see the
[root README](../../README.md#install)). You need a vault that uses
[Azure RBAC](https://learn.microsoft.com/azure/key-vault/general/rbac-guide)
and the **Key Vault Secrets Officer** role, which includes purging.

`descriptor/load-descriptor` fetches the published descriptor once and caches it under
`~/.cloazure/cache`. `identity/default-credential` tries managed identity,
then the Azure CLI and the Azure Developer CLI, so `az login` is enough on a
dev box. The token scope comes from the descriptor.

```clojure
(require '[clojure.string :as str]
         '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])
(import '(java.time Duration Instant))

(def secrets
  (az/client {:descriptor (descriptor/load-descriptor {:service "keyvault.secrets" :api-version "7.6"})
              :endpoint "https://my-vault.vault.azure.net"
              :credential (identity/default-credential)}))
```

`(az/ops secrets)` lists the operations, and `(az/doc secrets :set-secret)`
shows one operation's parameters and HTTP shape.

## Set and get a secret

`set-secret` creates a secret, or a new version when the name exists.
Results are maps with kebab-case keys; the version is the last segment of
the secret's `:id`.

```clojure
(defn version [secret] (last (str/split (:id secret) #"/")))

(def first-version
  (az/invoke secrets {:op :set-secret
                      :request {:secret-name "db-password"
                                :parameters {:value "first-s3cr3t" :content-type "text/plain"}}}))

(az/invoke secrets {:op :set-secret
                    :request {:secret-name "db-password" :parameters {:value "second-s3cr3t"}}})

(:value (az/invoke secrets {:op :get-secret :request {:secret-name "db-password"}}))
;; => "second-s3cr3t"

(:value (az/invoke secrets {:op :get-secret
                            :request {:secret-name "db-password"
                                      :secret-version (version first-version)}}))
;; => "first-s3cr3t"
```

## Update secret properties

`update-secret` changes a version's metadata, not its value. Timestamps are
`java.time.Instant`s in both directions.

```clojure
(def latest (az/invoke secrets {:op :get-secret :request {:secret-name "db-password"}}))

(def updated
  (az/invoke secrets {:op :update-secret
                      :request {:secret-name "db-password"
                                :secret-version (version latest)
                                :parameters {:content-type "text/plain"
                                             :tags {"env" "dev"}
                                             :secret-attributes {:expires (.plus (Instant/now) (Duration/ofDays 90))}}}}))

(:tags updated)
;; => {"env" "dev"}

(instance? Instant (get-in updated [:attributes :expires]))
;; => true
```

## List secrets and versions

`az/items` is a lazy seq across pages; the next page is fetched only when you
consume that far. List results carry IDs and attributes but no values.

```clojure
(az/invoke secrets {:op :set-secret
                    :request {:secret-name "api-key" :parameters {:value "k3y"}}})

(defn secret-name [item] (last (str/split (:id item) #"/")))

(into (sorted-set) (map secret-name) (az/items secrets {:op :get-secrets}))
;; => #{"api-key" "db-password"}

(count (az/items secrets {:op :get-secret-versions :request {:secret-name "db-password"}}))
;; => 2
```

`az/pages` gives the pages themselves. `:maxresults` is the service's page
size:

```clojure
(mapv (comp count :items) (az/pages secrets {:op :get-secrets :request {:maxresults 1}}))
;; => [1 1]
```

## Delete, recover and purge

In a soft-delete vault, deletion takes a few seconds. `delete-secret` isn't a
service long-running operation, so `az/begin` polls `get-deleted-secret`
until it stops returning 404. `az/wait` blocks and returns the decoded result.

```clojure
(def deleting
  (az/begin secrets {:op :delete-secret
                     :request {:secret-name "api-key"}
                     :poll {:op :get-deleted-secret :request {:secret-name "api-key"}}}))

(def deleted (az/wait deleting))

(az/status deleting)
;; => :succeeded

(str/ends-with? (:recovery-id deleted) "/deletedsecrets/api-key")
;; => true

(into [] (map secret-name) (az/items secrets {:op :get-deleted-secrets}))
;; => ["api-key"]
```

Recover the deleted secret, polling until it is readable again:

```clojure
(:value (az/wait (az/begin secrets {:op :recover-deleted-secret
                                    :request {:secret-name "api-key"}
                                    :poll {:op :get-secret :request {:secret-name "api-key"}}})))
;; => "k3y"
```

Purging deletes a soft-deleted secret permanently:

```clojure
(az/wait (az/begin secrets {:op :delete-secret
                            :request {:secret-name "api-key"}
                            :poll {:op :get-deleted-secret :request {:secret-name "api-key"}}}))

(az/invoke secrets {:op :purge-deleted-secret :request {:secret-name "api-key"}})
;; => nil
```

## Handle errors

A service error throws an `ex-info` whose `ex-data` has the HTTP status, the
service error code and a [Cognitect anomaly](https://github.com/cognitect-labs/anomalies)
category:

```clojure
(try
  (az/invoke secrets {:op :get-secret :request {:secret-name "no-such-secret"}})
  (catch clojure.lang.ExceptionInfo e
    (select-keys (ex-data e) [:status :error-code :cognitect.anomalies/category])))
;; => {:status 404, :error-code "SecretNotFound", :cognitect.anomalies/category :cognitect.anomalies/not-found}
```

Or get the response as data with `:throw? false`:

```clojure
(let [{:keys [status] :cloazure/keys [error]}
      (az/invoke secrets {:op :get-secret
                          :request {:secret-name "no-such-secret"}
                          :opts {:throw? false}})]
  [status (:error-code error)])
;; => [404 "SecretNotFound"]
```

## Async and core.async

`az/invoke-async` returns a `CompletableFuture`, so independent calls run
concurrently. `az/await` waits and rethrows the
original `ex-info` rather than an `ExecutionException`.

```clojure
(->> ["feature-a" "feature-b" "feature-c"]
     (mapv #(az/invoke-async secrets {:op :set-secret
                                      :request {:secret-name % :parameters {:value "on"}}}))
     (mapv (comp :value az/await)))
;; => ["on" "on" "on"]
```

With the optional `cloazure-async` module, results and pages arrive on
core.async channels. A failure arrives on the channel as an exception value;
`ca/<??` (or `ca/<?` inside a `go` block) takes a value and rethrows one.

```clojure
(require '[clojure.core.async :as a]
         '[cloazure.async :as ca])

(:value (ca/<?? (ca/invoke-chan (az/invoke-fn secrets)
                                {:op :get-secret :request {:secret-name "feature-a"}})))
;; => "on"

(->> (ca/items-chan (az/page-fn secrets {:op :get-secrets}) {})
     (a/into [])
     a/<!!
     (into (sorted-set) (map secret-name)))
;; => #{"db-password" "feature-a" "feature-b" "feature-c"}
```

See the [`cloazure.client` docstrings](../../modules/client/src/cloazure/client.clj)
for every option, and [`docs/demo.clj`](../demo.clj) for a longer REPL
walkthrough.
