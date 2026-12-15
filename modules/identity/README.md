# cloazure-identity

## Default and chained credentials

```clojure
(require '[cloazure.identity :as id])

(def credential (id/default-credential))
;; Tries managed identity (1s IMDS probe), then Azure CLI, then Azure
;; Developer CLI, and then uses the first one that worked.
;; Options: :tenant-id, :process-timeout-ms, :managed-identity {:client-id ...}

(def chain (id/chained-credential [(id/azure-cli-credential)
                                   (id/azure-developer-cli-credential)]))
```

A chain moves on only when a credential fails with an unavailable anomaly
carrying `:cloazure/credential-unavailable true` (see
`id/credential-unavailable?`); any other failure stops it. Failures list
every attempt in the message and in `:cloazure/credential-errors`.
`default-credential` also moves past any developer CLI failure.

Workload identity (W2.4) is not implemented yet. Its slot is first in
`default-credential`: when `AZURE_FEDERATED_TOKEN_FILE` is set, the chain
fails with `unsupported` rather than fall back to managed identity, which on
AKS could authenticate as the node. Use an explicit credential there.
See [ADR 0018](../../docs/adr/0018-credential-chains.md).

The live test lists ARM subscriptions with `default-credential` through the
bearer-token policy, using a signed-in Azure CLI off Azure:

```sh
clojure -M:test --focus cloazure.identity.default-live-test --focus-meta :live
```

## Managed identity

```clojure
(require '[cloazure.identity.managed-identity :as mi]
         '[cloazure.core.credential :as credential])

(def identity (mi/managed-identity-credential)) ; system-assigned
;; Or exactly one of :client-id, :object-id, :resource-id:
;; (mi/managed-identity-credential {:client-id "<user-assigned-client-id>"})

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
`cloazure.identity` facade exposes it as `managed-identity-credential`.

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
