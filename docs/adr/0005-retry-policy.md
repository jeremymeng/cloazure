# ADR 0005: Retry policy

- Status: accepted (reviewed by the user on 2026-12-11, after a cross-SDK review)
- Date: 2026-12-11
- Sources: [W1.3](https://github.com/jeremymeng/cloazure/issues/16),
  [ADR 0002](0002-core-contracts.md), [ADR 0004](0004-pipeline-and-redirects.md)

## Context

W1.3 sets the retry scope: exponential (default 3 retries, base 800 ms, max
60 s, jitter) and fixed modes; 408/429/500/502/503/504 and connection errors;
`retry-after`, `retry-after-ms` and `x-ms-retry-after-ms`; no replay of
InputStream bodies; the overall `:timeout-ms` and cancellation. It doesn't say
how jitter is applied, what counts as a connection error, how the headers
combine, what happens to a non-replayable body, or what happens when the next
retry would pass the deadline. The decisions below fill those gaps.

How other Azure SDKs handle request bodies that can't be resent:

- Python rewinds the body with `tell`/`seek` and skips the retry when the body
  isn't seekable.
- .NET requires a seekable stream when the content is created and rewinds it
  on each attempt.
- Java buffers non-replayable bodies in memory when retries are on.
- JavaScript accepts `() => stream` factories and doesn't check plain streams.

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
  [0.8, 1.2). Fixed mode waits `base-delay-ms` every time, without jitter.
- **Server delays.** On a retryable response, the first valid header among
  `retry-after-ms`, `x-ms-retry-after-ms` (milliseconds, decimals rounded up)
  and `retry-after` (whole seconds or an RFC 1123 HTTP date; past dates mean 0)
  replaces the computed delay. This is the .NET order. Server delays are
  capped at `:max-delay-ms` in both modes and count against the overall
  deadline. Invalid values are ignored, and these headers never make a
  non-retryable status retry.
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
- **Replayable bodies (Python-style, plus JS-style factories).** nil, String
  and byte-array bodies are resent as they are. A zero-arg function returning
  a fresh `InputStream` is a new wire body type (an additive extension of
  ADR 0002; see its notes). Transports call it once per send, so each retry,
  and each body-preserving redirect, gets a fresh stream. There is no
  automatic in-memory buffering.
- **Plain InputStream bodies.** They're sent as-is, whatever `:max-retries`
  is. When a retry is due but the body can't be resent, retry doesn't retry
  and returns the last outcome, annotated with
  `:cloazure/retry-skipped :non-replayable-body`:
  - for a response, in the response map's metadata (the response is otherwise
    unchanged and its stream stays open);
  - for a failure, in the ex-data of a new `ex-info` with the same message, the
    original ex-data (or the `unavailable` category for a raw `IOException` or
    `TimeoutException`), and the original failure as its cause.

  The deadline rule comes first: if the next delay would reach the deadline,
  the last outcome is returned without the annotation. The redirect policy is
  unchanged for plain InputStream bodies: a body-preserving redirect still
  fails with `incorrect` (ADR 0004).
- **Streams.** Discarded retryable responses have their body stream closed.
  The final response's stream is left open for the caller.

## Consequences

An additive change to the wire request contract (ADR 0002): `valid-request?`,
the JDK transport and the redirect policy accept function bodies. W1.5 should
keep the `:cloazure/retry-skipped` annotation visible when it turns a response
into a service error. `retry` plugs into the existing `:retry` slot.
Acceptance is table-driven unit tests using the stub transport and a fake
clock. The only real waits are a 10 ms fixed delay and a 20 ms pipeline
timeout.

## Notes

- 2026-12-11 (W1.4, ADR 0006): retry now passes each attempt's request with
  its 1-based attempt number at `[:cloazure/ctx :attempt]` (1 for the first
  try, as Java and Go count it; .NET's `RetryNumber` is this minus 1). The
  rest of the request, `:cloazure/ctx` included, is unchanged. The logging
  policy includes the number in its records. No retry behavior changed.
