# ADR 0009: Token cache and bearer-token policy

- Status: accepted, including the 2026-12-12 HTTP opt-in amendment
- Date: 2026-12-11
- Sources: [W2.1](https://github.com/jeremymeng/cloazure/issues/20),
  [architecture §4.3, §4.5 and §5](../architecture.md),
  [ADR 0002](0002-core-contracts.md), [ADR 0004](0004-pipeline-and-redirects.md),
  [ADR 0006](0006-logging-and-redaction.md), [ADR 0007](0007-service-errors.md)

## Context

W2.1 sets the scope:
- The cache is keyed by scopes, tenant and claims. It refreshes when
  `refresh-on` passes or within 5 minutes of `expires-on`, and it is
  single-flight.
- The policy is HTTPS-only. It adds `authorization: Bearer …` and answers a
  CAE `WWW-Authenticate` claims challenge once.

The W1.2 comment on issue #20 (ADR 0004) requires .NET's redirect behavior.
The open questions are:
- whether callers wait during a refresh;
- what happens when a refresh fails while a token is still valid;
- which 401s count as claims challenges;
- what happens to the cache after a challenge;
- how cancellation reaches a token request that other calls share.

The decisions below compare the six Azure SDK cores, read from `main` on
2026-12-11. Line numbers refer to those files:

- **.NET:** [`BearerTokenAuthenticationPolicy.cs`](https://github.com/Azure/azure-sdk-for-net/blob/main/sdk/core/Azure.Core/src/Pipeline/BearerTokenAuthenticationPolicy.cs) (N)
- **Java:** [`BearerTokenAuthenticationPolicy.java`](https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/core/azure-core/src/main/java/com/azure/core/http/policy/BearerTokenAuthenticationPolicy.java) (J) and [`AccessTokenCache.java`](https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/core/azure-core/src/main/java/com/azure/core/credential/AccessTokenCache.java) (JC)
- **Python:** [`_authentication.py`](https://github.com/Azure/azure-sdk-for-python/blob/main/sdk/core/azure-core/azure/core/pipeline/policies/_authentication.py) (P)
- **JS:** [`bearerTokenAuthenticationPolicy.ts`](https://github.com/Azure/azure-sdk-for-js/blob/main/sdk/core/core-rest-pipeline/src/policies/bearerTokenAuthenticationPolicy.ts) (JS) and [`tokenCycler.ts`](https://github.com/Azure/azure-sdk-for-js/blob/main/sdk/core/core-rest-pipeline/src/util/tokenCycler.ts) (JT)
- **Go:** [`policy_bearer_token.go`](https://github.com/Azure/azure-sdk-for-go/blob/main/sdk/azcore/runtime/policy_bearer_token.go) (G) and [`temporal/resource.go`](https://github.com/Azure/azure-sdk-for-go/blob/main/sdk/internal/temporal/resource.go) (GT)
- **Rust:** [`bearer_token_policy.rs`](https://github.com/Azure/azure-sdk-for-rust/blob/main/sdk/core/azure_core/src/http/policies/auth/bearer_token_policy.rs) (R)

## Cross-SDK comparison

| Question | .NET | Java | Python | JS | Go | Rust |
|---|---|---|---|---|---|---|
| When a token is due | `RefreshOn` if set, else `ExpiresOn − 5 min` (N:505-510) | `refreshAt` if set, else `expiresAt − 5 min` (JC:85, 115-118) | `refresh_on` if set, else 5 min; both plus 0–60 s jitter (P:40-41, 60-70) | `refreshAfter` if set, else 2 min; must refresh 1 s before expiry (JT:40-44, 142-146) | `RefreshOn` if set, else `ExpiresOn − 5 min` (G:55-61) | `expires_on − 5 min`; `refresh_on` not used (R:307-309) |
| Single-flight | Yes; one background update while callers use the valid token (N:408-467) | Yes; others use the valid token, wait if it expired (JC:174, 225-240) | Async only, callers wait (PA:72-76); sync has no lock (P:166-167) | Yes; background refresh, wait only near expiry (JT:225-233) | Yes; one eager refresher, others use the valid token (GT:84-108) | Write lock held during the fetch; everyone waits (R:253-283) |
| Refresh fails, token still valid | Swallowed; retry after 30 s (N:488-491) | Swallowed; no back-off after failure (JC:210-211, 360-364) | Error propagates (P:142) | Swallowed; retries every 3 s (JT:63-88) | Swallowed; next attempt 30 s after the last (GT:11-14, 93, 126-129) | Swallowed; no back-off (R:271-281) |
| Cache key | One slot, refetched when scopes, claims or tenant change (N:548-560) | One slot; context checked on the challenge path (JC:335-346, J:196-197) | One slot, not keyed (P:180) | One slot; tenant or claims force a refresh (JT:211-226) | One slot, not keyed (G:30) | One slot, not keyed (R:220) |
| After a 401 | Kept; the claims context replaces it | Claims context forces a refresh | `_token = None` (P:201) | Claims challenge nulls the token (JT:214-218) | `Expire()` on any 401 (G:143) | Cleared on any 401 (R:132-133) |
| HTTPS | Required (N:191-193) | Required (J:144-145) | Required; `enforce_https` opt-out (P:76-86) | Required (JS:223-226) | Required; `InsecureAllowCredentialWithHTTP` (G:35, 183-186) | Required; localhost opt-out for tests (R:36-37, 118-122) |
| CAE challenge test | `error="insufficient_claims"` + claims (N:239-259) | `insufficient_claims` + claims (J:109, 229-246) | `insufficient_claims` + claims (P:241-246) | Bearer + `insufficient_claims` + claims (JS:381-389) | `insufficient_claims` + claims (G:199) | None by default (R:68-70) |
| Claims decoding | Base64 (N:172) | Base64 (J:233-235) | Base64url + padding (P:247-248) | `atob` (JS:250) | Base64 (G:200) | n/a |
| Bad claims | 401 returned (N:179-183) | 401 returned | — | Warning, 401 returned (JS:251-256) | Error (G:206) | n/a |
| Retries | Once | Once | Once | Once | Once | Once (if configured) |
| 401 body | Not closed | Closed before retry (J:154-156) | Read only on error | Disposed before retry (JS:268-270) | Not closed | Not closed |
| Cross-origin redirect | Records the authorized authority; strips the header and skips challenges elsewhere (N:196-224) | Not in policy | Not in policy | Compares origin only if the request object is mutated (JS:239-289) | Not in policy | Not in policy |
| Cancellation into get-token | Yes; background refresh uses its own 30 s timeout (N:357-380, 478) | No (JC:119-120) | No | Yes, except on the challenge path (JS:136-140) | Yes (G:47) | Yes (R:324-328) |

## Decisions

- **Namespaces.** `cloazure.core.credential.cache/token-cache` wraps a
  `TokenCredential` and is itself a `TokenCredential`, so anything that takes a
  credential can take a cache. `invalidate!` drops one entry. In
  `cloazure.core.policies.bearer-token`, `bearer-token-policy` takes a
  credential and `{:scopes :tenant-id :cache-options}` and returns middleware
  for the `:auth` slot of `assemble`. It wraps the credential in one cache when
  it's called, at client creation, unless the credential is already a cache;
  passing a cache lets clients share one. `claims-challenge` is public so
  service policies can reuse it. No contract changes: `TokenCredential` and the
  wire maps are unchanged.
- **Refresh timing (decided in review, as in .NET, Java, Python, JS and Go).**
  A token with `:refresh-on` is due when `:refresh-on` passes, and the
  5-minute window doesn't apply. A token without `:refresh-on` is due
  5 minutes before `:expires-on`. Every SDK that supports `refresh-on` uses it
  *instead of* the window: .NET (N:505-510), Java (JC:85, 115-118), Python
  (P:60-70), JS (JT:40-44) and Go (G:55-61). This supersedes the wording in
  #20 ("when `refresh-on` passes or within 5 min of `expires-on`"), which
  could be read as "whichever comes first". The two readings differ only when
  `refresh-on` is later than `expires-on − 5 min`, which Entra doesn't issue.
  We have no jitter (only Python has it).
- **Single-flight with background refresh (.NET, Java, Go, JS).** A due but
  unexpired token is still returned, and the first caller after it becomes due
  starts one background request. Without an unexpired token, every caller waits
  on one shared request and gets its own copy of the future. A token is usable
  until `expires-on`, with no extra safety margin (JS uses 1 s).
- **Refresh failure while the token is valid (.NET, Go).** The failure is
  swallowed and the cached token kept. No background refresh starts until
  `:retry-delay-ms` (30 s) after the last attempt, whether it succeeded or
  failed, as in Go's `lastAttempt + 30s`. This also stops a refresh loop when a
  credential returns a token that is already inside the window. When there's
  no valid token, failures reach every waiter and aren't cached, so the next
  call tries again.
- **Cache key (from the plan).** Entries are keyed by
  `{:scopes :tenant-id :claims}`, with scopes kept as an ordered vector. The
  other SDKs keep one slot per policy and refetch when the context changes
  (.NET, Java, JS). A map gives the same results without refetching when the
  context alternates. Expired entries with no request in flight are pruned
  whenever a token is stored.
- **HTTPS only, no opt-out (.NET, Java, JS).** A non-`https` URL fails with an
  `incorrect` anomaly before any token is requested. Python, Go and Rust allow
  opting out for local emulators. Accepted in review: no opt-out for now;
  revisit if a v0 local target needs one. Superseded by the 2026-12-12 amendment.
- **CAE claims challenge (.NET, Java, JS, Go, Python).** A challenge is a 401
  whose `www-authenticate` has a `Bearer` challenge with
  `error="insufficient_claims"` and a `claims` param. It is parsed with W1.5's
  `errors/parse-www-authenticate` (ADR 0007), not new parsing. Claims are
  decoded as standard base64 or base64url, with or without padding, to UTF-8.
  That accepts what both .NET/Java/Go and Python accept. Invalid or empty
  claims leave the 401 unchanged (.NET, Java, JS). On a challenge, the policy
  does these steps once:
  1. Closes the 401 body (Java, JS).
  2. Invalidates the token for `{:scopes :tenant-id}`. Like Python, Go, JS and
     Rust, it doesn't reuse a token the service rejected.
  3. Gets a token for `{:scopes :tenant-id :claims}` through the cache, so
     concurrent challenges with the same claims share one request.
  4. Resends the request.

  The next response is returned as is, even another challenge. Other 401s
  don't touch the cache (.NET and Java; Go and Rust expire on any 401).
- **Bodies.** Resending needs a replayable body (nil, String, bytes or a body
  function; ADR 0005). With a plain `InputStream` body, the 401 is returned
  rather than failing.
- **Redirects (.NET; required by the W1.2 comment on #20).** For each call,
  the policy records the scheme, lower-cased host and effective port of the
  first request it authorizes. The record is kept in a weak map keyed by the
  call's `[:cloazure/ctx :cancel]` token, which `build-pipeline` creates per
  call and which stays the same across retries and redirects. .NET uses
  message properties for this; we have no per-call mutable object, and the
  redirect policy, which sits outside auth, never sees context that auth adds.
  A request to any other origin in that call is sent without `authorization`
  (removed if present), with no HTTPS check, and its 401 challenges are
  returned unchanged. Without a cancel token (the policy used outside
  `build-pipeline`), each request is treated as the first.
- **Cancellation (ADR 0004).** Before asking for a token, the
  policy calls `throw-if-cancelled!`. While waiting, it registers `on-cancel`
  and fails its own future with the token's reason: `interrupted`, or
  `unavailable` for `:timeout-ms`. It unregisters when the token arrives, and
  it passes `:cloazure/ctx` through unchanged. The shared request keeps
  running, because other calls or the cache may still use it. The
  `TokenCredential` contract has no cancel field (ADR 0002), so the
  credential's own work isn't aborted. Java and Python don't pass cancellation
  either; .NET, JS, Go and Rust do. Accepted in review: cancelling a call
  doesn't abort the shared request. Passing an optional `:cancel` to get-token
  would be a contract change, and the cache could only forward it when a
  request has a single waiter.
- **Secrets (ADR 0006).** Neither namespace logs. Error messages and ex-data
  never include a token; for example, a malformed credential result is a
  `fault` that describes the expected shape only. The logging policy already
  redacts `authorization`.
- **Tests.** Unit tests use a fake credential and the test transport:
  - 100 parallel requests through the pipeline cause one `get-token`;
  - a claims challenge is retried once, with the decoded claims;
  - refresh timing, background refresh and back-off use an injected clock;
  - the redirect, cancellation, timeout and HTTPS rules are covered.

  The live acceptance test (`bearer_token_live_test.clj`: list subscriptions
  through the policy with the W2.2 Azure CLI credential) is marked pending
  until `cloazure/identity/cli.clj` exists. It runs automatically once W2.2
  merges, and W2.2 should check the constructor name it resolves.

## Consequences

- W3.5 builds the `:auth` slot entry with `bearer-token-policy`.
- Credentials needn't cache, because the policy's cache handles refresh and
  single-flight.
## Review outcome

Reviewed by @jeremymeng on 2026-12-11 (PR #59):

1. **Refresh timing:** follow the other SDKs. `refresh-on` replaces the
   5-minute window; without it, refresh 5 minutes before `expires-on`. This
   supersedes the "whichever comes first" reading of #20's wording.
2. **HTTPS:** no opt-out. Accepted.
3. **Cancellation:** cancelling a call stops its wait but doesn't abort the
   shared token request; no `TokenCredential` contract change. Accepted.

## Amendment (2026-12-12): Bearer credentials over HTTP

**Status: accepted.** [#62](https://github.com/jeremymeng/cloazure/issues/62)
records the 2026-12-11 decision to allow an explicit opt-in for trusted plain
HTTP endpoints, such as local emulators and internal development services.

| SDK | Bearer policy behavior |
|---|---|
| .NET | [Requires HTTPS](https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Pipeline/BearerTokenAuthenticationPolicy.cs#L189-L195); no option. |
| Java | [Requires HTTPS in both sync and async paths](https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/policy/BearerTokenAuthenticationPolicy.java#L142-L171); no option. |
| Python | Requires HTTPS by default; [`enforce_https=False` is a pipeline call option](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/tests/test_authentication.py#L222-L244), not a policy constructor option. |
| JS | [Requires HTTPS](https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-rest-pipeline/src/policies/bearerTokenAuthenticationPolicy.ts#L222-L227); no bearer policy option. |
| Go | Requires HTTPS by default; [`BearerTokenOptions.InsecureAllowCredentialWithHTTP`](https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/policy/policy.go#L146-L157) permits authenticated HTTP at the policy level. |
| Rust | Requires HTTPS by default; [`allow_insecure_connections`](https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/policies/auth/bearer_token_policy.rs#L30-L38) is gated by the `test` feature and [only permits HTTP to `localhost` or `127.0.0.1`](https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/policies/auth/bearer_token_policy.rs#L85-L97). |

**Option:** `:insecure-allow-credential-with-http?` on
`bearer-token-policy`, following Go's policy-level name in Clojure boolean
style. Unlike a negated HTTPS setting, the name makes the action and risk
explicit: `true` sends bearer tokens in clear text over HTTP. The option is off
by default; an HTTP request that would otherwise be authorized fails with
`incorrect` before token acquisition. Setting it to `true` also permits HTTP
to any host, subject to the per-call origin rules below. Descriptor-client
options are unchanged.

Redirect rules are unchanged. Authorization remains tied to the first
origin (scheme, host and effective port) in the call. A different origin
receives no authorization header and its challenges are ignored. The
redirect policy still rejects HTTPS-to-HTTP downgrades.

### Review outcome (2026-12-12)

@jeremymeng approved the amendment as proposed without changes for
[PR #102](https://github.com/jeremymeng/cloazure/pull/102).
