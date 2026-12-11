# ADR 0004: Pipeline assembly and redirect behavior

- Status: proposed (user review); the pipeline assembly and ordering section
  was decided by the user on 2026-12-11
- Date: 2026-12-11
- Sources: [W1.2](https://github.com/jeremymeng/cloazure/issues/15),
  [architecture sections 4.1-4.5](../architecture.md),
  [ADR 0002](0002-core-contracts.md)

## Context

The shared contract defines middleware and named entries but not helper
signatures, missing-name handling, how `:position` is used, or detailed
redirect behavior. W1.2 needs explicit decisions without changing the existing
wire maps or future helpers.

## Pipeline assembly and ordering (decided by the user)

- `:position` is one of `:per-call`, `:per-retry` or `:before-transport`, like
  .NET's `HttpPipelinePosition`. Entries with any other position are
  `incorrect`.
- `assemble` runs once, at client creation. It takes a map of SDK policies,
  keyed by SDK slot, and the user policies from client options. User policies go
  into the slot their `:position` names, and keep their given order within a
  slot. The fixed order is: `user-agent`, `request-id`, *per-call slot*,
  `retry`, `redirect`, *per-retry slot*, `auth`, `tracing`, `logging`,
  *before-transport slot*, then the transport. A missing SDK policy leaves no
  gap. That is how `retry` (W1.3), `auth` (W2.1), `tracing` (W6.2, the
  optional otel module) and `logging` (W1.4) plug in later without changing the
  order. SDK entries get their slot's position: per-call for `user-agent`,
  `request-id` and `retry`; per-retry for `redirect`, `auth`, `tracing` and
  `logging`. Unknown SDK slot keys, malformed user entries and duplicate names
  are `incorrect`.
- `tracing` sits after `retry`, so it creates one span per HTTP attempt, as in
  .NET and Java. It comes after `auth` and before `logging`, as in the earlier
  architecture §4.3 list (decided by the user on 2026-12-11).
- This puts `user-agent` before `request-id`, the reverse of the earlier
  architecture §4.3 list. The architecture document was updated to match.
- The assembled result is a plain vector. Its order is the run order, first
  entry outermost. `build-pipeline` never re-sorts it. `insert-before`,
  `insert-after`, `remove-policy` and `replace-policy` edit it by unique entry
  name. After assembly, an inserted entry's `:position` is checked but doesn't
  move the entry. Missing names, duplicate names and malformed entries produce
  `incorrect` anomalies rather than silently editing the wrong place.
- There are no phases or before/after constraints, and no topological sort.

### Comparison with other Azure SDKs

| SDK | Placement model |
|---|---|
| JS (`core-rest-pipeline`) | A mutable pipeline object built up step by step by the client and the user. Policies name a phase (Serialize, Retry, Sign, …) and optional `afterPhase`, `beforePolicies` and `afterPolicies` constraints. Order is computed by a topological sort when the pipeline runs. |
| .NET (`Azure.Core`) | `AddPolicy(policy, HttpPipelinePosition.PerCall/PerRetry/BeforeTransport)` on client options; the builder places each list at fixed spots. |
| Java (`azure-core`) | Each policy reports `HttpPipelinePosition.PER_CALL` or `PER_RETRY`; client builders place them around SDK policies. |
| Python, Go | Separate per-call and per-retry policy lists inserted at fixed spots. |
| Rust | Separate per-call and per-try lists inserted at fixed spots. |

Cloazure follows the fixed-slot model (.NET's three positions). The JS model
needs a sort because its pipeline is a mutable object that the client and the
user assemble incrementally. Here, the pipeline is data assembled in one place,
so a sort isn't needed. A sort would also be harder to reason about and could
fail on cycles. After assembly, users edit the vector directly with plain data
functions.

## Other decisions proposed for review

- `build-pipeline` takes the ordered entry vector and an `HttpClient` or async
  send function. It wraps entries once, first entry outermost. An empty vector
  uses the transport directly. It does not install default policies implicitly.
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
