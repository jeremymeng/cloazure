# ADR 0006: Logging and redaction policy

- Status: accepted (reviewed by the user on 2026-12-11, after a cross-SDK review)
- Date: 2026-12-11
- Sources: [W1.4](https://github.com/jeremymeng/cloazure/issues/17),
  [architecture sections 4.3 and 9](../architecture.md),
  [ADR 0002](0002-core-contracts.md), [ADR 0004](0004-pipeline-and-redirects.md),
  [ADR 0005](0005-retry-policy.md)

## Context

W1.4 asks for `tools.logging` at debug, a header/query allow-list ("the Azure
default list"), `REDACTED` for other values, and bodies off by default. The
`authorization` header and the `sig` query parameter must never appear in
captured logs. ADR 0004 adds two requirements: logging plugs into the existing
`:logging` slot (inside retry and redirect, so it runs once per HTTP attempt),
and `cloazure.core.cancel/on-cancel` callback exceptions must be logged at
warning level through `cancel/set-callback-error-handler!`.

The work item doesn't say which list is "the Azure default", which levels
other events use, what a record looks like, or how to describe bodies without
reading them. The other Azure SDKs were compared before deciding.

## Cross-SDK comparison

| SDK | Default header allow-list | Query allow-list | Redaction | Level of request/response records | Bodies |
|---|---|---|---|---|---|
| .NET `Azure.Core` ([DiagnosticsOptions.cs][net-opts], [AzureCoreEventSource.cs][net-es]) | 26 names (below) | `api-version` | value → `REDACTED` | Informational; error responses (status ≥ 400) Warning; exceptions Informational; retry attempt Informational | off (`IsLoggingContentEnabled`); content at Verbose, 4 KB cap |
| Java `azure-core` ([HttpLogOptions.java][java-opts], [HttpLoggingPolicy.java][java-policy]) | the .NET list minus `Content-Type`, plus `retry-after-ms` | `api-version` | value → `REDACTED` | Informational; "HTTP FAILED" Warning; whole policy off unless `HttpLogDetailLevel`/`AZURE_HTTP_LOG_DETAIL_LEVEL` is set | off unless `BODY`/`BODY_AND_HEADERS` |
| Python `azure-core` ([_universal.py][py]) | the .NET list minus `MS-CV`, plus `x-ms-error-code`, `x-vss-e2eid`, `x-msedge-ref` | `api-version` | value → `REDACTED` | `INFO` (configurable `http_logging_level`) | never logged by `HttpLoggingPolicy`; it says "A body is sent with the request" |
| JS `ts-http-runtime` ([sanitizer.ts][js-san], [logPolicy.ts][js-log]) | the .NET list plus `x-ms-useragent`, `x-ms-correlation-request-id`, `client-request-id`, `return-client-request-id`, `Accept-Encoding`, CORS headers | `api-version` | value → `REDACTED` | `info` | never (the sanitizer drops `body`) |
| Go `azcore` ([policy_logging.go][go-log], [sanitizer.go][go-san]) | exactly the .NET list | `api-version` | value → `REDACTED`; also redacts the URL inside error text | event-based (`EventRequest`, `EventResponse`); records include `Try=n` and durations | off (`IncludeBody`); text/JSON/XML only |
| Rust `typespec_client_core` ([logging.rs][rust-log], [sanitizer.rs][rust-san]) | shared `DEFAULT_ALLOWED_HEADER_NAMES` | `api-version` | value → `REDACTED` | `debug!`; failed responses `info!` | not logged |

The .NET default header list, which Go copies exactly:
`x-ms-request-id`, `x-ms-client-request-id`, `x-ms-return-client-request-id`,
`traceparent`, `MS-CV`, `Accept`, `Cache-Control`, `Connection`,
`Content-Length`, `Content-Type`, `Date`, `ETag`, `Expires`, `If-Match`,
`If-Modified-Since`, `If-None-Match`, `If-Unmodified-Since`, `Last-Modified`,
`Pragma`, `Request-Id`, `Retry-After`, `Server`, `Transfer-Encoding`,
`User-Agent`, `WWW-Authenticate`, `azure-deprecating`.

Common to every SDK: allow-lists rather than deny-lists; names matched
case-insensitively; names kept and values replaced by `REDACTED`; only
`api-version` allowed in the query; extra names are *added* to the defaults
through options; bodies off by default.

[net-opts]: https://github.com/Azure/azure-sdk-for-net/blob/main/sdk/core/Azure.Core/src/DiagnosticsOptions.cs
[net-es]: https://github.com/Azure/azure-sdk-for-net/blob/main/sdk/core/Azure.Core/src/Diagnostics/AzureCoreEventSource.cs
[java-opts]: https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/core/azure-core/src/main/java/com/azure/core/http/policy/HttpLogOptions.java
[java-policy]: https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/core/azure-core/src/main/java/com/azure/core/http/policy/HttpLoggingPolicy.java
[py]: https://github.com/Azure/azure-sdk-for-python/blob/main/sdk/core/azure-core/azure/core/pipeline/policies/_universal.py
[js-san]: https://github.com/Azure/azure-sdk-for-js/blob/main/sdk/core/ts-http-runtime/src/util/sanitizer.ts
[js-log]: https://github.com/Azure/azure-sdk-for-js/blob/main/sdk/core/ts-http-runtime/src/policies/logPolicy.ts
[go-log]: https://github.com/Azure/azure-sdk-for-go/blob/main/sdk/azcore/runtime/policy_logging.go
[go-san]: https://github.com/Azure/azure-sdk-for-go/blob/main/sdk/azcore/internal/sanitizer/sanitizer.go
[rust-log]: https://github.com/Azure/azure-sdk-for-rust/blob/main/sdk/core/typespec_client_core/src/http/policies/logging.rs
[rust-san]: https://github.com/Azure/azure-sdk-for-rust/blob/main/sdk/core/typespec_client_core/src/http/sanitizer.rs
[java-retry]: https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/core/azure-core/src/main/java/com/azure/core/http/policy/RetryPolicy.java
[go-retry]: https://github.com/Azure/azure-sdk-for-go/blob/main/sdk/azcore/runtime/policy_retry.go
[net-retry]: https://github.com/Azure/azure-sdk-for-net/blob/main/sdk/core/Azure.Core/src/Pipeline/RetryPolicy.cs

## Decisions

- **API.** `cloazure.core.policies.logging/logging-policy` takes an options
  map and returns middleware for the `:logging` slot of `assemble`:
  `:level` (a `tools.logging` level, default `:debug`),
  `:additional-allowed-headers` and `:additional-allowed-query-params`
  (string names added to the defaults, as in .NET, JS, Go, Python and Rust).
  Invalid options are `incorrect`. The logger is
  `cloazure.core.policies.logging`. Nothing is formatted when the level is
  disabled. `sanitized-url` and `sanitized-headers` are public so that tracing
  (W6.2) can reuse them.
- **Header allow-list.** The .NET/Go list above (lower-cased, since wire
  headers are lower-case), plus three additions: `x-ms-error-code` (Python;
  W1.5 reads it) and `retry-after-ms` and `x-ms-retry-after-ms` (Java has the
  first; ADR 0005's retry policy reads both). All three carry no secrets.
- **Query allow-list.** `api-version` only, as in every SDK. Values of other
  parameters become `REDACTED` both in the raw query of `:url` and in the
  `:query` map. Names are compared case-insensitively (after percent-decoding),
  so `SIG` and `sig` are both redacted.
- **URL.** The logged URL is the one the JDK transport sends: `:url` plus the
  `:query` pairs, in the same order. The fragment is dropped (the transport
  doesn't send it), and any user info is replaced by `REDACTED`. An
  unparseable URL is logged as `<invalid url>`, never raw.
- **Levels.** Request, response and failure records all use `:level`, by
  default `:debug` as W1.4 requires (Rust's choice). Error statuses aren't
  raised to warning as in .NET: W1.5 turns them into errors anyway, and
  expected 404s (existence checks) would otherwise fill warning logs.
  `on-cancel` callback exceptions are logged at `:warn` with the exception, as
  ADR 0004 requires.
- **Records.** One record before each attempt and one after it:
  - `Request [<x-ms-client-request-id>] attempt <n> GET <url> headers: {…} body: <kind>`
  - `Response [<id>] attempt <n> 200 (<elapsed> ms) headers: {…}`
  - `Request [<id>] attempt <n> failed (<elapsed> ms): <category>: <message>`

  Headers are printed as a sorted EDN map. The client request id plays the
  role of .NET's `[requestId]`; it's empty without the request-id policy.
  `attempt <n>` is omitted when the request has no
  `[:cloazure/ctx :attempt]` (no retry policy in the pipeline).
- **Failures.** The anomaly category and message are logged, not the
  exception object, because a backend would print the cause chain unscrubbed.
  Occurrences of the raw request URL in the message are replaced by the
  sanitized URL, as Go does.
- **Bodies.** Never logged and never read. The request record names the body
  kind (`none`, `String`, `byte[]`, `InputStream`, `InputStream function`);
  an `InputStream` isn't touched and a body function isn't called. Response
  streams pass through untouched. Body logging is not offered in v0; adding
  an opt-in later (text bodies of byte[]/String only, with a size cap as in
  .NET) wouldn't change these defaults.
- **Robustness and cancellation.** Failures while formatting a record are
  swallowed (Python does the same). The policy passes the request through
  unchanged and returns `next`'s future itself, so the ADR 0004 cancellation
  contract holds with no cancel code (rule 4: an observe-only policy).
- **Cancel callback handler.** `log-cancel-callback-error` is public.
  Loading the namespace has no side effects. Creating a `logging-policy` calls
  `install-cancel-callback-logger!`, which installs the logger only when no
  handler is set (`cancel/compare-and-set-callback-error-handler!` with `nil`),
  so a user's own handler is never replaced, and repeated calls are no-ops.
  `cancel/callback-error-handler` returns the current handler. A user can
  still replace the logger later with `cancel/set-callback-error-handler!`.
- **Retry attempt numbers.** The retry policy sets `[:cloazure/ctx :attempt]`
  on each attempt's request (ADR 0005, 2026-12-11 note), and the request,
  response and failure records include it. It's 1-based: 1 for the first try,
  2 for the first retry. That matches Java (`RetryPolicy` sets
  `requestRetryCount` to `tryCount + 1`, which `HttpLoggingPolicy` logs as
  `tryCount`; [RetryPolicy.java][java-retry]) and Go (`try := int32(1)`,
  logged as `Try=n`; [policy_retry.go][go-retry]). .NET counts retries
  instead: `HttpMessage.RetryNumber` is 0 on the first try and is logged only
  in its "Request retrying" event ([RetryPolicy.cs][net-retry]), so .NET's
  `RetryNumber` is our attempt minus 1.
- **`:log-opts`.** The `:cloazure/ctx :log-opts` key reserved in the
  architecture isn't read yet; per-call logging options are left for later.
- **Dependency.** `org.clojure/tools.logging` 1.3.0 was already a core
  dependency (architecture section 3); no dependency changes.

## Review outcome (2026-12-11)

1. Header list (.NET/Go list plus `x-ms-error-code`, `retry-after-ms`,
   `x-ms-retry-after-ms`): accepted.
2. All HTTP records at one configurable level, default debug, with no
   warning level for error statuses or failures: accepted.
3. Cancel-callback handler: changed from "installed when the namespace loads"
   to "installed when a `logging-policy` is created, only if no handler is
   set".
4. Retry attempt number: changed from "not logged" to "retry sets
   `[:cloazure/ctx :attempt]` and logging includes it". The user approved
   changing the W1.3 retry files in this PR.
5. No opt-in body logging in v0: accepted.

## Consequences

Adds `cloazure.core.policies.logging` to core, `callback-error-handler` and
`compare-and-set-callback-error-handler!` to `cloazure.core.cancel`, and the
`:attempt` key to retry's per-attempt requests. Acceptance is unit tests that
capture `tools.logging` output with `clojure.tools.logging.test` while sending
`authorization`, `set-cookie`, `sig` in the URL and `SIG` in `:query` through
the pipeline, and check that none of the secret values appear. Further tests
cover attempt numbers in the records and the handler installation.
