# Java credential bridge

`cloazure.identity.java/java-credential` wraps any
`com.azure.core.credential.TokenCredential`, including Java azure-identity's
`DefaultAzureCredential`, client-secret and certificate credentials.
Java dependencies remain opt-in through this module; JDK 17+ is required.

```clojure
(require '[cloazure.core.credential :as credential]
         '[cloazure.identity.java :as identity-java])
(import '(com.azure.identity DefaultAzureCredentialBuilder))

(def cred
  (identity-java/java-credential
   (.build (DefaultAzureCredentialBuilder.))))

;; CompletableFuture<{:token String :expires-on Instant :refresh-on Instant?}>
(credential/get-token cred {:scopes ["https://management.azure.com/.default"]})
```

Pass `cred` to core's `bearer-token-policy` (or any API accepting a cloazure
credential). The policy supplies caching, proactive refresh and single-flight;
the bridge adds none. Any caching inside the Java credential remains intact.
Optional `:claims` and `:tenant-id` are forwarded unchanged, with tenant
permissions enforced by the Java credential's configuration. A request with
nonblank `:claims` is a claims (CAE) challenge, so the bridge also sets
`setCaeEnabled(true)` on the Java `TokenRequestContext`. Without claims it keeps
Java's CAE default, and it never configures a Java credential on the caller's
behalf.
Expiry and optional refresh timestamps retain their exact instant.
Empty, invalid or expired results fail rather than inventing token metadata;
non-Bearer token types are unsupported.

Java failures become anomaly `ex-info` with static messages, no raw causes,
response bodies, headers or input values. `CredentialUnavailableException`
also sets `:cloazure/credential-unavailable true`. HTTP exceptions preserve
only status and core's category mapping. Java SDK logging is separate:
configure it in the application and avoid sensitive-content logging.

Cancelling the returned future cancels that invocation's Reactor subscription.
A direct request can also carry `[:cloazure/ctx :cancel]`; its anomaly reason
is preserved. Cancellation is best effort: the Java credential controls whether
its underlying I/O or subprocess is actually stopped. The bearer policy's
shared cache intentionally does not forward per-call cancellation to the
shared acquisition (ADR 0009). Configure acquisition/process timeouts on the
Java credential; the adapter owns no threads, clients or close lifecycle.

## Live acceptance

With the Azure CLI already signed in:

```powershell
clojure -M:test --focus-meta :live --focus cloazure.identity.java-live-test
```

Optional `AZURE_TENANT_ID` selects the tenant; keep account configuration in the
environment, never source control. The tests wrap Java `AzureCliCredential`
and `DefaultAzureCredential`, then list ARM subscriptions through the cloazure
pipeline and bearer policy, expecting HTTP 200. No resource group is needed.
They never initiate login or print tokens or response bodies.

Design choices: [ADR 0012](../../docs/adr/0012-identity-java-bridge.md).
