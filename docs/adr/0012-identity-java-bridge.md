# ADR 0012: Java credential bridge

- Status: accepted (reviewed by the user on 2026-12-11; see "Review outcome")
- Date: 2026-12-11
- Work item: [W2.6](https://github.com/jeremymeng/cloazure/issues/25)
- Contracts: [ADR 0002](0002-core-contracts.md),
  [ADR 0009](0009-token-cache-and-bearer-policy.md),
  [ADR 0011](0011-cli-credentials.md), architecture sections 3-5 and 12

## Context and cross-SDK comparison

The optional identity-java module is the escape hatch for authentication
mechanisms outside cloazure's pure Clojure v0 credentials. Its existing
dependency is azure-identity 1.14.0, resolving azure-core 1.53.0 and Reactor
3.4.38. No dependency or core contract changes are needed.

The following contracts were inspected at the pinned sources below. These are
comparisons of public contracts, not claims that every credential implements
every optional feature or that each language needs an equivalent JVM bridge.

| Choice | .NET | Java | Python | JS | Go | Rust |
|---|---|---|---|---|---|---|
| Async boundary | `ValueTask<AccessToken>`, plus sync API [N1] | `Mono<AccessToken>`, sync defaults to blocking [J1] | Async credential protocol returns an awaitable [P2] | `Promise<AccessToken or null>` [S1] | `(AccessToken, error)` with context [G1] | Async trait returning `Result<AccessToken>` [R1] |
| Request fields | Scopes, claims, tenant, CAE and PoP options [N2] | Scopes, claims, tenant, CAE and PoP options [J2] | Scopes, claims, tenant and CAE options [P1] | Scopes, claims, tenant, CAE and PoP options [S1] | Scopes, claims, tenant and CAE [G1] | Scopes plus method options; no claims/tenant fields in this trait [R1] |
| Token and refresh metadata | String, offset expiry, optional offset refresh and token type [N3] | String, offset expiry, optional offset refresh and token type [J3] | Epoch seconds; optional refresh in `AccessTokenInfo`, not legacy `AccessToken` [P1] | Epoch milliseconds, optional refresh and token type [S1] | `time.Time` expiry and refresh (zero means absent) [G1] | Secret-wrapped token, offset expiry, no refresh field [R1] |
| Cancellation surface | Explicit `CancellationToken` [N1] | No cancellation field; Reactor subscription can be cancelled [J1], [RC] | No explicit cancellation field on credential protocol [P2] | `abortSignal` [S1] | Explicit `context.Context` [G1] | Async future; no separate cancellation argument in the credential trait [R1] |
| Cache ownership | Caller manages token lifetime [N1] | Direct callers must manage refresh/caching [J1] | Contract returns token metadata; policy cache compared in ADR 0009 [P1] | Direct callers must manage refresh/caching [S1] | Contract returns refresh metadata; policy cache compared in ADR 0009 [G1] | Contract returns expiry; policy cache compared in ADR 0009 [R1] |
| Failure distinction / diagnostics | Unavailable extends failed authentication; can retain aggregate causes [N4] | `CredentialUnavailableException` extends `ClientAuthenticationException` [J4] | Unavailable extends authentication error [P3] | Unavailable and authentication errors are distinct; may retain causes/body [S2] | Unavailable marker vs failed authentication; error can print response body [G2] | Trait uses core `Result`; secret token has redacted debug output [R1] |

## Decisions

1. **Thin asynchronous adapter and ownership.**
   `cloazure.identity.java/java-credential` accepts any Java `TokenCredential`
   and returns a core `TokenCredential`. Call Java `getToken`, never
   `getTokenSync` or Reactor `block`; adapt with `Mono.toFuture`. This follows
   Java's async API [J1] and cloazure's existing future contract, analogous to
   the async boundaries in .NET/Python/JS/Rust and context-aware Go [N1], [P2],
   [S1], [R1], [G1]. Reject a noncredential at construction with `incorrect`;
   request/acquisition failures complete a future exceptionally. The caller
   configures and owns the Java credential and any executor/client lifecycle.
   No new global executors or load-time I/O.
2. **Lossless request and token mapping, within the accepted contract.**
   Each invocation gets a fresh `TokenRequestContext`, preserving scope order
   and forwarding claims and tenant unchanged. Do not convert scopes to a
   resource, parse claims, select a tenant, or bypass Java's additional-tenant
   restrictions. .NET/Java/Python/JS/Go expose these request fields; Rust's
   inspected trait does not [N2], [J2], [P1], [S1], [G1], [R1].
   Convert Java expiry/refresh with `OffsetDateTime.toInstant`, keeping full
   precision and omitting absent refresh. Follow .NET/Java/Python-info/JS/Go
   refresh metadata rather than synthesizing a refresh time like an identity
   implementation might; Rust has no refresh field [N3], [J3], [P1], [S1], [G1], [R1].
   The core protocol has no CAE opt-in or PoP fields, but a request carrying
   claims is a claims (CAE) challenge: the cloazure bearer policy passes the
   challenge's claims on (ADR 0009). When `:claims` is a nonblank string, the
   bridge forwards it and also calls `setCaeEnabled(true)` on the Java
   `TokenRequestContext` [J2]. Java's own `BearerTokenAuthenticationPolicy`
   builds its challenge context with `setClaims(...)` and `setCaeEnabled(true)`
   [J5]; .NET, JS and Go policies likewise request CAE when they handle claims
   challenges [N5], [S3], [G3]. Python forwards challenge claims but enables CAE
   only with the policy's `enable_cae` opt-in [P4]. Without claims, the bridge
   keeps Java's default (CAE off). Java, .NET, JS and Go policies also enable CAE
   on initial requests [J5], [N5], [S3], [G3]. Cloazure needs a core-level
   opt-in for that, which is deferred to a future contract decision.
3. **Validation and Bearer-only results.**
   Require a nonempty vector of nonblank string scopes, optional string
   claims and nonblank tenant, without imposing the CLI's shell-specific
   allow-lists on general Java credentials. Invalid input is `incorrect`.
   A null publisher, empty Mono, missing/blank token, missing expiry or expired
   result is `fault`, not a successful nil token or invented expiry.
   JS permits null at the contract boundary [S1]; .NET/Java/Python/Go/Rust
   describe concrete token values [N3], [J3], [P1], [G1], [R1]. Cloazure requires a
   usable token map (ADR 0009), so do not adopt JS's nullable success.
   Reject non-Bearer token types with `unsupported`: .NET/Java/JS model PoP
   explicitly [N3], [J3], [S1], while the current cloazure policy always sends
   Bearer. Silently dropping token type would misrepresent a PoP token.
4. **No bridge cache, retry or acquisition timeout.**
   Keep any cache inside the supplied Java credential intact, but add none.
   The bearer policy supplies ADR 0009's keyed single-flight cache and
   refresh behavior. Direct callers can wrap the bridge in `token-cache`.
   This follows the caller-managed lifetime guidance in .NET/Java/JS
   [N1], [J1], [S1]; ADR 0009 compares policy-level caching in all six SDKs.
   Configure transport/process deadlines on the Java credential rather than
   adding another timeout/retry stack that could conflict with its SDK.
5. **Explicit best-effort cancellation.**
   Forward cancellation of the returned future to the `Mono.toFuture`
   subscription [RC]. For a direct request, also support the optional
   `[:cloazure/ctx :cancel]` convention already used by ADR 0011: check before
   starting, fail with its reason and cancel the subscription while pending,
   unregister on every terminal outcome. Unlike .NET/JS/Go, Java has no
   request cancellation parameter [N1], [S1], [G1], [J1]; Python/Rust also have no
   dedicated argument on the inspected credential interfaces [P2], [R1].
   Subscription cancellation does not guarantee that a Java credential
   kills a CLI process or aborts underlying I/O. Preserve ADR 0009's shared
   cache boundary: cancelling one pipeline call stops its wait, not the
   shared acquisition. No protocol signature changes.
6. **Static, secret-free anomaly translation.**
   Unwrap Reactor and future transport wrappers, then classify by type,
   never arbitrary exception text. Unavailable is distinct from failed
   authentication in .NET/Java/Python/JS/Go [N4], [J4], [P3], [S2], [G2];
   Rust's credential trait uses a general core result [R1].
   Map Java unavailable to `unavailable` plus
   `:cloazure/credential-unavailable true`. HTTP exceptions keep only
   `:status` and ADR 0002's category (unexpected 2xx still means `fault`).
   Authentication without a response is `forbidden`; I/O/timeout is
   `unavailable`; interruption/cancellation is `interrupted`; invalid
   argument is `incorrect`; unsupported operation is `unsupported`; all
   other exceptions are `fault`. Sync throws and async failures behave alike.
   Do not preserve arbitrary delegate `ex-info` data, causes, suppressed
   errors, request/response objects or messages.
   This deliberately trades diagnostics for secret safety, following
   ADRs 0006/0011 rather than SDKs retaining raw response details
   [S2], [G2]. Rust's secret-redacted debug type supports the same objective
   [R1], but cloazure's public token map remains unchanged.
   The bridge itself never logs; Java SDK logging is application-controlled
   and cannot be sanitized retroactively by this adapter.

## Verification

Stub Java credentials cover field forwarding, CAE on claims requests only,
fresh contexts, exact timestamp
conversion, absent refresh, uncached calls, pending completion, invalid inputs
and tokens, synchronous/asynchronous failures, secret-free exception graphs,
future/context cancellation and callback cleanup. Tests use synthetic values.

Live tests wrap Java `AzureCliCredential` and `DefaultAzureCredential` using
an existing CLI login, then call ARM subscriptions through the cloazure
pipeline and bearer-token policy, expecting 200. Tenant configuration is
environment-only. No resource group, token printing or account identifiers
are required in source control.

## Consequences

The Java escape hatch is usable without changing core or pure Clojure identity.
The existing heavy dependency remains confined to identity-java. JDK 17 stays
the minimum (CI 17/21); implementation and live checks run locally on JDK 21.

## Review outcome (2026-12-11)

The user reviewed the proposed decisions and marked this ADR accepted:

- Accepted as written: Bearer-only and expired-result rejection (decision 3),
  no bridge cache, retry or acquisition timeout (decision 4), best-effort
  cancellation (decision 5) and static, secret-free diagnostics (decision 6).
  Decision 1 was unchanged.
- Changed CAE (decision 2), which was proposed to stay disabled. A request
  with claims is a CAE claims challenge, so the bridge enables CAE and forwards
  the claims, matching Java's bearer policy [J5]. Requests without claims keep
  Java's default.
- Deferred a general core CAE opt-in (for initial requests) to a later
  contract decision.

[N1]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/TokenCredential.cs
[N2]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/TokenRequestContext.cs
[N3]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/AccessToken.cs
[N4]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/CredentialUnavailableException.cs
[N5]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Pipeline/BearerTokenAuthenticationPolicy.cs#L108-L121
[J5]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/policy/BearerTokenAuthenticationPolicy.java#L77-L116
[J1]: https://github.com/Azure/azure-sdk-for-java/blob/e083a77beb0b421e9c2f32d2ab08aa2eea1c2e2c/sdk/core/azure-core/src/main/java/com/azure/core/credential/TokenCredential.java
[J2]: https://github.com/Azure/azure-sdk-for-java/blob/e083a77beb0b421e9c2f32d2ab08aa2eea1c2e2c/sdk/core/azure-core/src/main/java/com/azure/core/credential/TokenRequestContext.java
[J3]: https://github.com/Azure/azure-sdk-for-java/blob/e083a77beb0b421e9c2f32d2ab08aa2eea1c2e2c/sdk/core/azure-core/src/main/java/com/azure/core/credential/AccessToken.java
[J4]: https://github.com/Azure/azure-sdk-for-java/blob/96e4888661152b4b906ca01e2cca8951a37a7606/sdk/identity/azure-identity/src/main/java/com/azure/identity/CredentialUnavailableException.java
[RC]: https://github.com/reactor/reactor-core/blob/734e7791a8574dd932816a6cb66e247df6ebf97a/reactor-core/src/main/java/reactor/core/publisher/MonoToCompletableFuture.java
[P1]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/credentials.py
[P2]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/credentials_async.py
[P3]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_exceptions.py
[P4]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/pipeline/policies/_authentication.py#L96-L123
[S1]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/core/core-auth/src/tokenCredential.ts
[S2]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/errors.ts
[S3]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/core/core-rest-pipeline/src/policies/bearerTokenAuthenticationPolicy.ts#L126-L172
[G1]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/internal/exported/exported.go
[G2]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/errors.go
[G3]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/policy_bearer_token.go#L76-L96
[R1]: https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/core/azure_core/src/credentials.rs
