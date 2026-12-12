# ADR 0027: OpenTelemetry tracing module

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-12
- Work item: [W6.2](https://github.com/jeremymeng/cloazure/issues/43)
- Contracts: [architecture §4.1, §4.3, §7, §9](../architecture.md),
  [ADR 0004](0004-pipeline-and-redirects.md) (pipeline slots),
  [ADR 0006](0006-logging-and-redaction.md) (redaction allow-lists),
  [ADR 0021](0021-generic-client.md) (generic client)

## Context

Architecture §9 asks the optional `otel` module for a span per operation
(`azure.resource_provider.namespace`, `azure.client.request.id`), a span
per HTTP attempt
(`http.request.method`, `server.address`, `http.response.status_code`, …)
and W3C `traceparent` propagation, using only the OpenTelemetry API. The
pipeline already reserves the `:tracing` SDK slot (inside retry, after auth,
before logging) and `[:cloazure/ctx :trace-ctx]`. Two things were missing:

1. The client had no way to fill the `:tracing` slot.
2. Policies only see wire requests, so they couldn't name the operation.

The descriptor has no resource provider namespace (`Microsoft.KeyVault`)
either.

## Pinned Azure SDK comparisons

Sources are pinned at .NET [`e452621`][net], Java [`706d0c8`][java], Python
[`e5345c9`][py], JS [`52eb93e`][js], Go [`ebcf913`][go], Rust [`fc8cef4`][rust]
and the Azure SDK [OpenTelemetry conventions][guide] at `e1863fe`.

| Topic | .NET | Java | Python | JS | Go | Rust |
|---|---|---|---|---|---|---|
| HTTP span position | last before transport, inside retry, after auth and logging ([N1]) | after retry and auth, before logging ([J1]) | after retry and auth, before logging ([P1]) | after retry; auth is outside retry ([T1]) | after retry and auth, before logging ([G1]) | after retry and auth, before logging ([R1]) |
| HTTP span name / kind | `{METHOD}`, CLIENT ([N2]) | `{METHOD}`, CLIENT ([J2]) | `{METHOD}`, CLIENT ([P2]) | `HTTP {METHOD}` ([T2]) | `HTTP {method}` ([G2]) | `{METHOD}` ([R2]) |
| HTTP span ERROR | `IsError` or exception; `error.type` = status ([N2]) | status >= 400; `error.type` = status ([J2]) | `error.type` for >= 400 ([P2]) | status >= 400 ([T2]) | status > 399 ([G2]) | 4xx/5xx; `error.type` = status ([R2]) |
| `traceparent` | adds only when absent ([N3]) | `set`, overwrites ([J3]) | `update`, overwrites ([P3]) | `set`, overwrites, always W3C ([T3]) | none in azcore ([G3]) | `TraceContextPropagator` into headers ([R3]) |
| Operation span | generated `Client.Method` scope ([N4]) | REST proxy, `Service.method` ([J4]) | `@distributed_trace`, `Client.method` ([P4]) | `withSpan("Client.method")` ([T4]) | generated `Client.Method` ([G4]) | per-call policy reading the method name from `Context` ([R4]) |
| Resource provider namespace source | assembly attribute ([N4]) | hardcoded in the builder ([J4]) | client instrumentation config ([P4]) | `createTracingClient({namespace})` ([T4]) | `ClientOptions` per module ([G4]) | `#[tracing::new("KeyVault")]` per client ([R4]) |
| Nested operation spans | suppressed ([N5]) | suppressed ([J5]) | suppressed ([P5]) | not suppressed ([T5]) | suppressed ([G5]) | suppressed ([R5]) |
| Parent context to HTTP span | ambient `Activity.Current` | explicit `Context` ([J6]) | ambient | explicit options plus ambient ([T6]) | explicit `context.Context` ([G6]) | explicit `Context` value ([R6]) |
| Paging / LRO | span per page and per poll ([N7]) | per proxied call (inferred) | decorated methods | not verified | span per page and per poll ([G7]) | one span per pager or poller ([R7]) |
| Enabling | listener on `ActivitySource` ([N8]) | plug-in jar via SPI ([J8]) | opt-in settings ([P8]) | register a plug-in ([T8]) | `azotel` provider in `ClientOptions` ([G8]) | `azure_core_opentelemetry` provider in options ([R8]) |

The conventions doc: one HTTP span per attempt and redirect named
`{http.request.method}` with kind CLIENT; ERROR for 4xx/5xx or failures,
without a description when the status explains it; `url.full` redacted as in
logging; no exception events; INTERNAL operation spans with `az.namespace`
and `error.type` ([guide]). The guide marks `az.namespace`,
`az.client_request_id` and `az.service_request_id` as deprecated; see the
amendment under "Review outcome".

## Decision

1. **Opt-in, OTel API only.** `cloazure.otel/tracing` returns
   `{:operation policy :attempt policy}`. Users pass it as the new client
   option `:pipeline {:tracing ...}`. Without it, no tracing code runs. Like
   Go, Rust and Java, tracing is enabled by a plug-in. `cloazure-otel` depends
   on `opentelemetry-api` only. `:open-telemetry` takes an `OpenTelemetry`;
   the default looks up `GlobalOpenTelemetry` on each call. The tracer's
   instrumentation scope is `cloazure`.
2. **Client hook (required changes outside `modules/otel`).**
   `cloazure.client` puts `:attempt` in the existing `:tracing` SDK slot and
   `:operation` first in the `:per-call` slot as `:tracing-operation`. That
   is after `request-id`, so the client request id exists, and outside retry,
   so one operation span covers every attempt. Descriptor calls add
   `[:cloazure/ctx :operation] {:service :client :op}`. Rust's
   public-API policy takes the same approach ([R4]). Core is unchanged.
3. **Operation span.** It is INTERNAL and named `<client>.<op>` from the
   descriptor's kebab names, e.g. `key-vault-client.get-secret`. All six SDKs
   use language-idiomatic `Client.method` names. The guide's new
   `{Namespace}.{Interface}.{Operation}` form needs TCGC cross-language ids
   that descriptors don't carry. Attributes:
   `azure.resource_provider.namespace` when `:namespace` is given, and
   `azure.client.request.id` (per architecture §9; see the amendment).
   It is parented to `[:cloazure/ctx :trace-ctx]` or `Context/current`. Its
   Context, marked as a cloazure operation, goes on in `:trace-ctx` and is
   made current while the call starts. That way attempt spans on retry
   threads are its children. An operation inside another cloazure operation
   span gets none, as in five of the six SDKs. Raw `request`s have no
   operation span. Each page and each LRO poll is a separate operation span
   named after the paging or LRO operation, as in .NET and Go.
4. **Attempt span.** It is CLIENT and named by the HTTP method. Attributes:
   `http.request.method`, `url.full`, `server.address`, `server.port`
   (explicit or the scheme default), `azure.client.request.id`,
   `user_agent.original`, and `http.request.resend_count` from the second
   attempt (from `[:cloazure/ctx :attempt]`). The response adds
   `http.response.status_code` and `azure.service.request.id`
   (`x-ms-request-id`). `url.full` uses the logging policy's
   `sanitized-url`: query values outside `api-version` plus
   `:additional-allowed-query-params` become `REDACTED`, userinfo is
   redacted and the fragment is dropped (ADR 0006).
5. **Errors.** A status of 400 or more sets `error.type` to the status and
   ERROR status without a description, on both spans. A failure sets
   `error.type` to its anomaly category (e.g.
   `cognitect.anomalies/unavailable`), or otherwise to the exception class
   name. No exception events are recorded, since messages may carry URLs.
   Note that a `{:throw? false}` 404 still marks the spans as errors: policies
   can't see which statuses a call expects.
6. **Propagation.** Every attempt injects its span context with
   `:propagator`, by default `W3CTraceContextPropagator` (`traceparent`,
   `tracestate`). An existing header is replaced, as in Java, Python and JS.
   With a no-op OpenTelemetry the span context is invalid, so nothing is
   sent.
7. **Ordering.** Each policy returns a future that completes only after its
   span has ended. Callers, and tests, therefore see finished spans as soon as
   the call returns. Cancellation still travels through the cancel token
   (ADR 0004).

## Review outcome (2026-12-12)

The user decided the three open questions:

1. **Resource provider namespace source.** Keep the per-client `:namespace`
   option.
   Adding a namespace field to descriptors (ARM from
   `@armProviderNamespace`, data plane from a manifest entry) is a follow-up:
   [#87](https://github.com/jeremymeng/cloazure/issues/87).
2. **Operation span names.** Keep `<client>.<op>`.
3. **Pager and poller spans.** Keep one span per page or poll request, as
   .NET, Java, Python, JS and Go do. Rust's one span per pager or poller
   stream is not adopted.

### Amendment (2026-12-12): Azure attribute names

The user chose to emit only the new Azure attribute names. cloazure is a new
library, so there is no existing telemetry to keep compatible:

| Deprecated (not emitted) | Emitted |
|---|---|
| `az.namespace` | `azure.resource_provider.namespace` |
| `az.client_request_id` | `azure.client.request.id` |
| `az.service_request_id` | `azure.service.request.id` |

The HTTP attributes (`http.request.method`, `url.full`, `server.address`,
`http.response.status_code`, …) already use the current names and are
unchanged.

- The guide's deprecation tables mark the `az.*` names as replaced by these
  keys ([operation span][guide-op-deprecated], [HTTP span][guide-http-deprecated]).
  They also say the `az.*` names remain RECOMMENDED until the `azure.*`
  names are stable.
- The guide tells existing libraries to keep `az.namespace` within the
  current major version ([guide-major]). That rule protects existing users,
  so it doesn't apply to a new library.
- The guide also says libraries SHOULD NOT use the `azure.*` names before
  they are stable ([guide-note]). This is a deliberate deviation: the user
  was shown this caveat and reaffirmed emitting only the new names. The
  names may still change in OpenTelemetry before they are stable.
- JS has open PRs that emit the new names alongside the old ones:
  `azure.resource_provider.namespace` in
  [Azure/azure-sdk-for-js#41105][js-41105] and current HTTP attributes in
  [Azure/azure-sdk-for-js#41122][js-41122]. Issue
  [Azure/azure-sdk-for-js#41113][js-41113] asks for the same for messaging
  spans. JS keeps the old names because it has existing users, and cloazure
  has none.

## Consequences

- `cloazure.client` has a new `:pipeline :tracing` option, and descriptor
  calls carry `[:cloazure/ctx :operation]`. Custom policies can read it.
- Unit tests use the OTel SDK `InMemorySpanExporter`
  (`opentelemetry-sdk-testing` in the root `:dev`/`:test` aliases only). The
  `^:live` test `cloazure.otel-live-test` checks a real Key Vault
  `get-secret`.

[net]: https://github.com/Azure/azure-sdk-for-net/tree/e4526217a579687eec756dd651844792da7e1b2d
[java]: https://github.com/Azure/azure-sdk-for-java/tree/706d0c8d43a513f1a19d07f3dd40b580afbd2d65
[py]: https://github.com/Azure/azure-sdk-for-python/tree/e5345c9da5382ac718401360bd48bda350e3e3c3
[js]: https://github.com/Azure/azure-sdk-for-js/tree/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f
[go]: https://github.com/Azure/azure-sdk-for-go/tree/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695
[rust]: https://github.com/Azure/azure-sdk-for-rust/tree/fc8cef4207d1e2cbfb04094a102999d5cf3d8000
[guide]: https://github.com/Azure/azure-sdk/blob/e1863fed06a59c14f5b6d38ecef6d6d75e9dbea7/docs/observability/opentelemetry-conventions.md#L63-L292
[guide-note]: https://github.com/Azure/azure-sdk/blob/e1863fed06a59c14f5b6d38ecef6d6d75e9dbea7/docs/observability/opentelemetry-conventions.md#L29-L33
[guide-major]: https://github.com/Azure/azure-sdk/blob/e1863fed06a59c14f5b6d38ecef6d6d75e9dbea7/docs/observability/opentelemetry-conventions.md#L80-L92
[guide-op-deprecated]: https://github.com/Azure/azure-sdk/blob/e1863fed06a59c14f5b6d38ecef6d6d75e9dbea7/docs/observability/opentelemetry-conventions.md#L150-L174
[guide-http-deprecated]: https://github.com/Azure/azure-sdk/blob/e1863fed06a59c14f5b6d38ecef6d6d75e9dbea7/docs/observability/opentelemetry-conventions.md#L246-L316
[js-41105]: https://github.com/Azure/azure-sdk-for-js/pull/41105/commits/32ddee35b5c937bdfb5ca5fa70d87550e4e58170
[js-41122]: https://github.com/Azure/azure-sdk-for-js/pull/41122/commits/e51f909e7fc79950a6b3d31535aa805178f7f83c
[js-41113]: https://github.com/Azure/azure-sdk-for-js/issues/41113
[N1]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Pipeline/HttpPipelineBuilder.cs#L142-L186
[N2]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Pipeline/Internal/RequestActivityPolicy.cs#L61-L134
[N3]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Pipeline/Internal/RequestActivityPolicy.cs#L139-L162
[N4]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/DiagnosticScopeFactory.cs#L59-L102
[N5]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/DiagnosticScope.cs#L31-L100
[N7]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/OperationInternalBase.cs#L40-L231
[N8]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/DiagnosticsOptions.cs#L88-L172
[J1]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/policy/HttpPolicyProviders.java#L82-L85
[J2]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/implementation/http/policy/InstrumentationPolicy.java#L123-L313
[J3]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/implementation/http/policy/InstrumentationPolicy.java#L137
[J4]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/implementation/http/rest/RestProxyBase.java#L272-L277
[J5]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core-tracing-opentelemetry/src/main/java/com/azure/core/tracing/opentelemetry/OpenTelemetryTracer.java#L138-L145
[J6]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core-tracing-opentelemetry/src/main/java/com/azure/core/tracing/opentelemetry/OpenTelemetryTracer.java#L155-L165
[J8]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/HttpPipelineBuilder.java#L79-L107
[P1]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_client.py#L50-L64
[P2]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/pipeline/policies/_distributed_tracing.py#L120-L255
[P3]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/pipeline/policies/_distributed_tracing.py#L179-L180
[P4]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/tracing/decorator.py#L65-L171
[P5]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/tracing/decorator.py#L107-L169
[P8]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/settings.py#L96-L124
[T1]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-rest-pipeline/src/createPipelineFromOptions.ts#L106-L115
[T2]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-rest-pipeline/src/policies/tracingPolicy.ts#L111-L173
[T3]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-rest-pipeline/src/policies/tracingPolicy.ts#L127-L132
[T4]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/tracing.ts#L7-L11
[T5]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/instrumentation/opentelemetry-instrumentation-azure-sdk/src/instrumenter.ts#L35-L51
[T6]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-tracing/src/tracingClient.ts#L25-L91
[T8]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-tracing/src/instrumenter.ts#L35-L81
[G1]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/pipeline.go#L70-L96
[G2]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/policy_http_trace.go#L42-L86
[G3]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/policy_http_trace.go#L19-L86
[G4]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/client.go#L198-L203
[G5]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/policy_http_trace.go#L103-L142
[G6]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/policy_http_trace.go#L109-L121
[G7]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/pager.go#L96
[G8]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/tracing/azotel/otel.go#L26-L111
[R1]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/typespec_client_core/src/http/pipeline.rs#L71-L89
[R2]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/policies/instrumentation/request_instrumentation.rs#L83-L189
[R3]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core_opentelemetry/src/span.rs#L102-L122
[R4]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/policies/instrumentation/public_api_instrumentation.rs#L17-L229
[R5]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/policies/instrumentation/public_api_instrumentation.rs#L123-L129
[R6]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/policies/instrumentation/request_instrumentation.rs#L120-L137
[R7]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/poller.rs#L572-L643
[R8]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core_opentelemetry/src/telemetry.rs#L28-L78
