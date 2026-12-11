# ADR 0005: Retry policy

- Status: proposed (awaiting the user's review)
- Date: 2026-12-11
- Sources: [W1.3](https://github.com/jeremymeng/cloazure/issues/16),
  [ADR 0002](0002-core-contracts.md), [ADR 0004](0004-pipeline-and-redirects.md)

## Context

W1.3 sets the retry scope: exponential (default 3 retries, base 800 ms, max
60 s, jitter) and fixed modes; 408/429/500/502/503/504 and connection errors;
`retry-after`, `retry-after-ms` and `x-ms-retry-after-ms`; no replay of
InputStream bodies; the overall `:timeout-ms` and cancellation. It doesn't say
how jitter is applied, what counts as a connection error, how the headers
combine, when a non-replayable body fails, or what happens when the next
retry would pass the deadline. The decisions below fill those gaps without
changing ADR 0002 or ADR 0004.

## Decisions

- **API.** `cloazure.core.policies.retry/retry-policy` takes an options map
  (`:mode`, `:max-retries`, `:base-delay-ms`, `:max-delay-ms`) and returns
  middleware for the `:retry` SDK slot of `assemble`. `:max-retries` counts
  retries after the first attempt, so the default makes at most 4 attempts.
  Invalid options are `incorrect`. Tests inject `:clock`
  (`{:now-ms f :sleep f}`, where `:sleep` returns a `CompletableFuture`) and
  `:random`. The defaults are `System/currentTimeMillis`, `future/delay` and
  `ThreadLocalRandom`.
- **Delays, matching .NET `Azure.Core`.** Exponential retry *n* (1-based)
  waits `min(max-delay, base × jitter × 2^(n-1))`, with the jitter factor in
  [0.8, 1.2). Fixed mode waits `base-delay-ms` every time, with no jitter or
  cap.
- **Server delays.** On a retryable response, the first valid header among
  `retry-after-ms`, `x-ms-retry-after-ms` (milliseconds, decimals rounded up)
  and `retry-after` (whole seconds or an RFC 1123 HTTP date; past dates mean 0)
  replaces the computed delay. This is the .NET order. Server delays aren't
  capped by `:max-delay-ms` but count against the overall deadline. Invalid
  values are ignored, and these headers never make a non-retryable status
  retry.
- **Connection errors.** A failed attempt is retried when it's an `ex-info`
  with category `unavailable` or `busy`, or a raw `IOException` or
  `TimeoutException`. The JDK transport (W1.1) reports I/O failures and
  per-attempt timeouts as `unavailable`, so both are retried. Other categories
  (`incorrect`, `fault`, `interrupted`, …) aren't retried.
- **Overall deadline.** When `[:cloazure/ctx :timeout-ms]` is set, retry sets
  its deadline at `now + timeout-ms` when the call enters the policy. If the
  next delay would reach the deadline, retry doesn't sleep and returns the last
  response or failure as is. That keeps the real status, such as a 503 with its
  error body, for W1.5 instead of an `unavailable` timeout after a sleep that
  can't succeed. The pipeline's own timer still cancels the token at the
  deadline, which aborts an in-flight attempt or sleep with `unavailable`.
- **Cancellation (ADR 0004 contract).** Retry checks the token before each
  attempt and doesn't retry a failure that arrives after cancellation. While
  sleeping, it registers `on-cancel` to fail the sleep with the token's reason
  (`interrupted` or `unavailable`) and to cancel the timer future. It
  unregisters the callback when the sleep ends. It passes the original request,
  `:cloazure/ctx` included, to every attempt.
- **Non-replayable bodies (fail fast, per W1.3).** When `:max-retries` is
  positive, retry checks the body before the first attempt. Bodies other than
  nil, a String or a byte array (an InputStream) fail at once with
  `incorrect`, and nothing is sent. A replay is never needed when
  `:max-retries` is 0, so InputStream bodies still stream then. This is
  stricter than the redirect policy, which only rejects an InputStream when a
  body-preserving redirect actually happens. A redirect is rare and visible
  only after the response, so failing up front there would block uploads for
  no reason. A retry can be due after any attempt, and a failure in the
  middle of a call would leave a partly consumed stream. Callers that
  stream uploads either buffer the body or install retry with
  `:max-retries 0`.
- **Streams.** Discarded retryable responses have their body stream closed.
  The final response's stream is left open for the caller.

## Open questions for review

- Up-front failure for InputStream bodies blocks streaming uploads unless the
  caller buffers the body or sets `:max-retries 0`. A per-request opt-out (or
  failing only when a retry is due, as redirect does) is an option if that
  proves too strict.
- Returning the last outcome when the next delay would cross the deadline,
  instead of failing early with `unavailable`.
- Server delays aren't capped by `:max-delay-ms`.

## Consequences

No dependency or contract change. `retry` plugs into the existing `:retry`
slot. Acceptance is table-driven unit tests using the stub transport and a
fake clock. The only real waits are a 10 ms fixed delay and a 20 ms pipeline
timeout.
