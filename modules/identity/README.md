# cloazure-identity

## Managed identity

```clojure
(require '[cloazure.identity.managed-identity :as mi]
         '[cloazure.core.credential :as credential])

(def identity (mi/managed-identity)) ; system-assigned
;; Or exactly one of :client-id, :object-id, :resource-id:
;; (mi/managed-identity {:client-id "<user-assigned-client-id>"})

;; The returned map contains a sensitive :token; do not print or log it.
(def token-result
  (credential/get-token identity
                        {:scopes ["https://management.azure.com/.default"]
                         :cloazure/ctx {:timeout-ms 90000}}))
```

App Service is selected from `IDENTITY_ENDPOINT` + `IDENTITY_HEADER`, Arc
from `IDENTITY_ENDPOINT` + `IMDS_ENDPOINT`, otherwise IMDS. Incomplete or
unsupported endpoint configurations fail explicitly. Arc requires Windows or
Linux and access to its agent token directory. User-assigned Arc requests
fail closed unless the agent echoes the requested identity.

For legacy AKS pod identity or mock IMDS in a VNet or Docker Compose, set
`AZURE_POD_IDENTITY_AUTHORITY_HOST` to an HTTP(S) base URL such as
`http://mock-imds:8080`. It changes only the IMDS base URL, not the token
path, query, or App Service and Arc endpoints.

Options include `:http-client` (a core HttpClient implementation),
`:environment` (an environment snapshot override), and `:probe-imds? true`
(a 1s no-retry IMDS reachability check, intended for credential chains).
The credential honours `:cloazure/ctx` cancellation and timeouts, supports one
scope/resource, and rejects claims/tenant overrides. It does not cache tokens:
wrap it with the core token cache when W2.1 is available. The aggregate
`cloazure.identity` facade is left to W2.5.

Run unit tests:

```sh
clojure -M:test --focus cloazure.identity.managed-identity-test
```

The live test is skipped unless `CLOAZURE_LIVE_MANAGED_IDENTITY=1` is set
**on an Azure VM, App Service or Arc host with managed identity configured**:

```sh
clojure -M:test --focus cloazure.identity.managed-identity-test --focus-meta :live
```

Optionally set `CLOAZURE_LIVE_MANAGED_IDENTITY_CLIENT_ID` for a user-assigned
identity. The test only acquires a token; it does not use a subscription or
provision resources. See [ADR 0010](../../docs/adr/0010-managed-identity.md)
for the cross-SDK comparison, security constraints and decisions awaiting review.
