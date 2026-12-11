# ADR 0004: Pipeline assembly and redirect behavior

- Status: proposed (user review)
- Date: 2026-12-11
- Sources: [W1.2](https://github.com/jeremymeng/cloazure/issues/15),
  [architecture sections 4.1-4.5](../architecture.md),
  [ADR 0002](0002-core-contracts.md)

## Context

The shared contract defines middleware and named entries but not helper
signatures, missing-name handling, or detailed redirect behavior. W1.2 needs
explicit decisions without changing the existing wire maps or future helpers.

## Decisions proposed for review

- `build-pipeline` takes the ordered entry vector and an `HttpClient` or async
  send function. It wraps entries once, first entry outermost. An empty vector
  uses the transport directly. It does not install default policies implicitly.
  `:position` is metadata, not a sorting instruction: vector edits must remain
  authoritative as architecture section 4.3 promises.
- `insert-before`, `insert-after`, `remove-policy`, and `replace-policy` address
  unique entry names. Missing names, duplicate names, and malformed entries
  produce `incorrect` anomalies rather than silently editing the wrong place.
  Insert per-call entries before `:retry`; insert per-retry entries after
  `:redirect` (or after `:retry` without redirect), before authentication.
  W1.3 owns the real retry implementation; tests here use a two-attempt policy.
- Request IDs preserve a caller-supplied `x-ms-client-request-id`; otherwise a
  UUID is generated before retry/redirect. User-agent telemetry appends
  `azsdk-clj-<package>/<version> (Clojure x; JVM y; OS)` to any caller prefix.
  Package/version must be HTTP tokens; runtime properties are sanitized.
- Redirects are opt-in by including the policy, with a fixed maximum of three
  followed responses. It follows 301/302/303/307/308 with a nonblank `location`;
  missing locations and the fourth redirect remain response data for W1.5.
  Relative targets resolve against the current URL, including query-only
  references (which Java URI resolution does not handle correctly by itself).
  The target's query replaces the old `:query` map; fragment-only references
  retain the current URL/query. Fragments are removed before sending.
- A 303 changes any method except HEAD to GET. A 301/302 changes POST to GET;
  307/308 preserve method/body. Changing to GET removes the body and entity
  framing/content headers. Otherwise, an InputStream body fails explicitly
  rather than being replayed after consumption.
- Origin changes (scheme, case-insensitive host, effective port) strip
  `authorization`, `proxy-authorization`, `cookie`, and `host`. HTTPS-to-HTTP
  redirects and target user info are rejected. Discarded response streams are
  closed, including when a redirect is rejected; terminal streams stay open.
  This is stricter than the plan's cross-host authorization minimum.
  Downstream auth policies remain responsible for deciding whether to
  authenticate the new target; this policy does not supply an auth allow-list.
- The pipeline forwards cancellation to the outer policy's future; redirect
  forwards it to the currently active attempt. These boundaries use JDK
  completion callbacks because WC.1's composition helpers intentionally do not
  propagate cancellation. Async user policies must
  propagate cancellation through their own composed stages. Context stays
  unchanged. `:cancel` is opaque because WC.1 specifies no cancel-token API;
  a coordinated future contract must define that API before token integration.
  Per-attempt timeout belongs to W1.1 and overall retry deadlines to W1.3.
- The test transport derefs to recorded requests and consumes finite scripted
  response maps, exceptions, futures, or request functions atomically. Exhaustion
  fails with `fault`; it never repeats the final response silently.

## Consequences

No dependency or WC.1 contract change is needed. W1.2 has no Azure-facing
transport, so its acceptance uses order, retry-placement, telemetry, redirect,
and scripted-transport unit tests rather than live Azure calls. These proposed
choices need review before dependent work assumes them.
