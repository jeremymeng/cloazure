# ADR 0002: Core contracts

- Status: accepted
- Date: 2026-12-11
- Sources: [WC.1](https://github.com/jeremymeng/cloazure/issues/12),
  [architecture §4.1–4.5 and §5](../architecture.md), [ADR 0001](0001-decisions.md)

## Context

Transport, pipeline, identity, and client work items need a shared contract
before their implementations can proceed. The wire maps here are distinct
from the [descriptor-driven model maps](../descriptor-spec.md#10-request-and-result-maps-runtime-view).

## Decisions

- `cloazure.core.protocols/HttpClient` exposes `send!`, returning a
  `CompletableFuture` of the wire response. A received HTTP response is data even
  for non-success statuses; the transport does not turn it into a service error.
  `valid-request?` checks shape, not application-level validity. It requires a
  lower-case method keyword and an absolute HTTP(S) URL with a host. `:query`,
  `:headers`, `:body` and `:cloazure/ctx` can be omitted. Query and headers are
  maps when present; `:body` may be `nil`. Context is a map when present, with
  its entries treated as opaque by the predicate. Extension keys are allowed.
- Policies wrap a wire send function with another async send function.
  Pipeline entries are `{:name keyword :position pos :policy f}`. User policies
  go at `:per-call` (before retry) or `:per-retry` (inside retry). Assembly and
  built-in policies belong to later work items.
- `cloazure.core.credential/TokenCredential` takes `:scopes` (a vector of
  strings), with optional `:claims` and `:tenant-id`. `get-token` returns a
  `CompletableFuture` of a token string and an expiry `java.time.Instant`,
  keyed by `:token` and `:expires-on`, with optional `:refresh-on` as an
  `Instant` for proactive refresh.
- `cloazure.core.anomaly` defines the Cognitect category keywords and their HTTP
  mappings from architecture §4.4. **Accepted coordinator decision:**
  `status->category` returns `nil` only for 2xx; HTTP `408` maps to
  `unavailable` and remains retryable under W1.3. Other unspecified 4xx map to
  `incorrect`, and other 5xx and unexpected 1xx/3xx map to `fault`. Invalid
  status values also map to `fault`. Every error must carry a category;
  success and retry decisions still belong to the caller. W1.5 owns
  constructing service `ex-info` with response and Azure error details.
- `cloazure.core.future` composes `CompletableFuture` without an additional
  dependency or blocking in policies. `then` and `catch` take the future first
  and flatten a `CompletableFuture` returned by the callback. `catch` sees
  the original cause, not `ExecutionException`/`CompletionException` wrappers.
  `all` takes a collection of futures and returns a future of an input-order
  vector. `delay` takes milliseconds and completes with `nil`. `timeout` takes
  a future and milliseconds, timing out only the derived future with an
  `unavailable` anomaly. Cancelling a public request and aborting its
  underlying work is the responsibility of the pipeline and transport, not
  these combinators. `deref-unwrapped` uses `.join` and rethrows the original
  `ex-info`, preserving its identity and data, even through nested wrappers.

## Consequences

Later work can implement these contracts without pulling in Malli, Azure
libraries, or core.async. The helper behavior is covered by local unit tests.
Future contract changes require a coordinated contract PR under architecture §12.

## Notes

- 2026-12-11 (W1.3, user-approved, ADR 0005): additive wire-request extension.
  `:body` may also be a zero-arg function returning a fresh `InputStream`.
  `valid-request?` accepts it, and transports call it once per send, so the
  retry and redirect policies can resend a streamed body by sending the same
  request again. Existing body types are unchanged; a plain `InputStream` is
  still sent at most once.
