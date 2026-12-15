# ADR 0024: LRO engine, client begin/wait and resume tokens

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-12
- Work item: [W4.2](https://github.com/jeremymeng/cloazure/issues/36)
- Contracts: [descriptor spec §7](../descriptor-spec.md),
  [architecture §4.5, §4.7](../architecture.md),
  [ADR 0015](0015-emitter-paging-lro-versions.md) (LRO metadata),
  [ADR 0021](0021-generic-client.md) (generic client),
  [ADR 0023](0023-paging-engine.md) (paging engine)

## Context

W4.2 adds long-running operations: every descriptor §7 `final-state-via`
value, polling strategy chosen from response headers, `Retry-After`, a
serializable resume token and cancellation. Architecture §4.7 puts the engine
in core, on wire requests and responses, with a poller offering `poll!`,
`done?`, `result` and `resume-token`, and the client exposing `az/begin` and
`az/wait`. ADR 0023 left `lro-paging` to this item.

Two pilot facts shape the acceptance tests (ADR 0015 findings):

- ARM resource-group **create** is synchronous upstream (200/201); **delete**
  is an LRO with `final-state-via: location`.
- Key Vault `delete-secret` is not an LRO in TypeSpec. The .NET, Java, Python
  and JS SDKs wrap it in a client-side poller over `get-deleted-secret`
  ([N8], [J8], [P8], [T8]); Go and Rust don't.

## Pinned Azure SDK comparisons

Sources: azure-sdk-for-net `e4526217`, azure-sdk-for-java `706d0c8d`,
azure-sdk-for-python `e5345c9d`, azure-sdk-for-js `52eb93e0`,
azure-sdk-for-go `ebcf913f`, azure-sdk-for-rust `fc8cef42` (the same pins as
ADR 0023). Links are at the end. Java and Python figures are for azure-core;
their management cores were not inspected.

| Topic | .NET | Java | Python | JS/TS | Go | Rust (ARM poller) |
|---|---|---|---|---|---|---|
| Header order | Operation-Location, Azure-AsyncOperation, Location, else resource ([N1]) | Operation-Location, Location, else done ([J1]) | Same as Java ([P1]) | operation-location ?? azure-asyncoperation, Location, PUT body ([T1]) | Azure-AsyncOperation, Operation-Location, Location, PUT/PATCH body ([G1]) | Same as Go ([R1]) |
| 202 without headers | Failure (inferred, [N1]) | Done ([J1]) | Done ([P1]) | Done ([T1]) | PUT/PATCH body polling; POST/DELETE error ([G1]) | Same as Go ([R1]) |
| Final GET after a status monitor | `GetFinalUri` ([N2]) | resourceLocation, PUT/PATCH original, POST Location ([J2]) | `get_final_get_url`, same rules as .NET ([P2]) | `findResourceLocation` + body resourceLocation ([T2]) | Same rules ([G2]) | Same rules ([R2]) |
| Terminal statuses | succeeded, failed, canceled; lower-cased ([N3]) | case-insensitive enum ([J3]) | succeeded, failed, canceled ([P3]) | substring match, canceled/cancelled ([T3]) | Succeeded/Completed, Failed, Canceled/Cancelled ([G3]) | + cancelled, completed ([R3]) |
| Failure error | `RequestFailedException` with the response ([N3]) | `AzureException`, no body ([J3]) | `HttpResponseError` ([P3]) | `Error` from body error ([T3]) | `ResponseError` from the last response ([G3]) | Error parsed from the body ([R3]) |
| Default interval | 1 s ([N4]) | Caller-supplied ([J4]) | 30 s ([P4]) | 2 s ([T4]) | 30 s ([G4]) | 30 s ([R4]) |
| Retry-After vs interval | max of both ([N4]) | Retry-After wins ([J4]) | Retry-After wins ([P4]) | Retry-After wins ([T4]) | Retry-After wins ([G4]) | Retry-After wins ([R4]) |
| Resume token | `RehydrationToken` JSON of URLs and modes ([N5]) | None found | base64 JSON with the initial response ([P5]) | JSON of the state ([T5]) | JSON of the poller's URLs and state ([G5]) | None found |
| Stop polling | `CancellationToken` ([N6]) | Unsubscribe ([J6]) | None ([P1]) | `abortSignal` ([T6]) | `context.Context` ([G4]) | Drop the future |
| KV delete poller | 404 pending; 200/403 done; no recoveryId: done; 2 s ([N8]) | non-404 done; 1 s ([J8]) | 404 pending; 403 done; 2 s ([P8]) | 404 pending; 403 done; 2 s ([T8]) | None | None |

No core poller handles `lro-paging`; generated code composes an LRO with a
pager. Go's op poller extracts a `ResultPath` from the status body ([G2]).

## Decisions

1. **Core engine on wire data, pure state plus a poller.**
   `cloazure.core.lro` takes `send-fn`, a spec (§7 metadata in core form:
   `:final-state-via` keyword, `:default-interval-ms`, `:final-get?`, optional
   `:poll` and `:context`) and the initial wire request. The state is plain
   data, advanced by pure functions (`start`, `advance`, `request-for`); the
   async layer (`begin-async`, `step-async`, `run-async`) sends requests. A
   `Poller` record holds the state in an atom and offers `poll-async`,
   `wait-async`, `status`, `done?`, `result` and `resume-token`, as
   architecture §4.7 describes. Core knows nothing about descriptors or the
   codec.
2. **Strategy order follows the descriptor spec and .NET/JS:**
   Operation-Location, then Azure-AsyncOperation, then Location, then the
   resource's `properties.provisioningState` for PUT and PATCH (`:resource`).
   Go and Rust check Azure-AsyncOperation first; a response carrying both is
   rare, and the spec already fixed this order. A PUT/PATCH 201 or 202
   without headers polls the original URI, as Go and Rust do; a 200 or 204
   without headers (or with a terminal provisioningState) is done at once.
   **A 202 to POST or DELETE without a polling link fails** with a fault
   anomaly, like Go and Rust and the ARM RPC; Java, Python and JS report
   success and lose the result. Headers are honoured on any 2xx initial
   status.
3. **Statuses.** Status monitors are read from the body `status`; Location
   polls are in progress on 202 and otherwise use provisioningState when
   present, else succeeded (Go); resource polls use provisioningState.
   Terminal values, case-insensitively: succeeded (and Go/Rust's completed),
   failed, canceled and cancelled. Anything else is in progress. A status
   monitor without `status` is a fault. A Location poll's new Location header
   replaces the polling link.
4. **Final result (all `final-state-via` values).** After a status monitor
   (Operation-Location or Azure-AsyncOperation) succeeds, the final GET URL is
   the .NET/Python/Go/Rust rule: none for DELETE; Location for
   `final-state-via: location` when the initial response had one; none for
   POST with `operation-location` or `azure-async-operation` (the monitor
   holds the result); the original URI for `original-uri`; the monitor's
   `resourceLocation`; the original URI for PUT/PATCH; Location for POST;
   else none. With no URL the last monitor response holds the result. Location
   and resource polling end on the response that holds the result (Go,
   Rust, .NET), except `original-uri`, which re-reads the original URI. The
   final GET is skipped when the operation has no `final-type`
   (`:final-get? false`). The client decodes the result as `final-type` at
   `result-path`, or as the operation's declared response when the initial
   response was already final.
5. **Failures.** A failed or canceled operation fails `wait` and `result`
   with a **fault** anomaly whose ex-data carries `:cloazure.lro/status`
   (`:failed` or `:canceled`), the service status string, and the usual
   service-error keys from the response body (`:error-code`, `:error`,
   `:request-id`). A poll with an error HTTP status throws the ordinary
   service error. The poller remembers a failure: `done?` is true and
   `status` is `:failed`/`:canceled`.
6. **Polling interval and `Retry-After`.** Before each poll the engine waits
   for the last response's `retry-after-ms`, `x-ms-retry-after-ms` or
   `Retry-After` (seconds or HTTP date) — the same headers and order as the
   retry policy, .NET, Go and Rust — and otherwise the `wait` option
   `:interval-ms`, else the descriptor's `polling.default-interval-ms`
   (1000). Retry-After wins over the caller's interval, as in all SDKs
   except .NET, which takes the larger. No minimum is enforced, so tests can
   poll with `:interval-ms 0`.
7. **Resume token: an EDN string of polling data.** `resume-token` prints the
   state's URLs (original request URL and query, polling link, initial
   Location, final URL), method, strategy, phase, status, `final-state-via`,
   and the client context `{:service :op :poll-op}` or `{:raw true}`. It
   never holds credentials, headers other than a client-side poll request's,
   or response bodies, unlike Python's token. `from-token` reads it with
   `clojure.edn` (no tagged literals, no eval) and validates it.
   `(az/begin client {:resume-token t})` resumes on any client for the same
   service; a token for another service or operation is `incorrect`. A token
   taken after completion re-reads the result (final GET or one more poll),
   and one from a failed operation polls again. Go's token is likewise its
   poller's URLs; .NET's `RehydrationToken` is the same idea in JSON.
8. **Cancellation stops polling, not the operation.** `wait` takes `:cancel`
   (a `cloazure.core.cancel` token) and `:timeout-ms` (overall, unavailable
   anomaly); cancelling the returned future works too. Each stops the delay,
   cancels the in-flight poll through the pipeline and fails the future
   (`interrupted` or `unavailable`). The operation continues on the service
   and the poller can wait again or be resumed. This matches .NET, JS and Go;
   no core SDK cancels the service operation generically (Java takes a
   service-specific function), so neither do we. `:timeout-ms` in the call
   `:opts` applies to each request.
9. **Client API.** `az/begin-async` returns a `CompletableFuture` of the
   poller once the initial response is accepted; `az/begin` waits for it.
   `az/wait` blocks and returns the decoded result. Use `az/wait-async`
   for a `CompletableFuture` and `az/await` to rethrow failures directly
   (updated in [#115](https://github.com/jeremymeng/cloazure/issues/115)).
   `az/poll!`, `az/poll-async`, `az/status`, `az/done?`, `az/result` and
   `az/resume-token` complete the poller API. Invocations are those of
   `invoke` (`{:op :request :opts}`), or a raw `request` map with an optional
   `:lro {:final-state-via kw}`. `:return` and `:throw?` are rejected, as for
   paging. Polls are GETs through the client pipeline with the call's context
   options but **without the initial request's per-call `:headers`** (an
   `if-match` must not reach the status monitor).
10. **Client-side polling (`:poll`).** An operation without lro metadata may
    pass `:poll {:op :request :pending-statuses}`: after the initial request
    succeeds, that operation is sent until its status is not pending
    (default `#{404}`), and its decoded response is the result. This covers
    Key Vault `delete-secret` + `get-deleted-secret` without hand-written
    pollers. **Deviation:** .NET, Python and JS also treat 403 as done (no
    `get` permission on deleted secrets) and skip polling when the deletion
    has no `recoveryId`; the generic rule makes 403 a service error and
    always polls (kept after review; see "Review outcome").
11. **`lro-paging`.** `az/wait` returns the decoded final result (the first
    page model). `az/pages`, `az/items`, `az/page-async` and `az/page-fn` on
    an `lro-paging` operation begin the LRO, wait for it, take the first page
    from the final result at `result-path`, and follow next links with GETs
    decoded as `final-type`. A `:continuation` skips the LRO. This replaces
    ADR 0023 decision 10's `unsupported` failure. `cloazure.core.paging`
    exposes `read-page` with an optional result path for this.

## Consequences

- Descriptor LROs, raw ARM LROs and client-side polls share one engine and
  one token format.
- Tokens are readable EDN; their fields are internal and may change with
  `:cloazure.lro/version`.
- Acceptance: stub tests over `lro-operation-location` (Operation-Location
  `lro-paging` with `result-path`, `original-uri` without result) and
  `arm-resource-group-mini` (Azure-AsyncOperation PUT, Location DELETE),
  plus `^:live` ARM resource-group create (raw `begin` on PUT) and delete
  (descriptor LRO resumed from its token), and Key Vault `delete-secret` +
  `get-deleted-secret`.

## Review questions

1. Failed/canceled operations use the `fault` category, distinguished by
   `:cloazure.lro/status` (decision 5). Alternative: `conflict` or
   `interrupted` for canceled.
2. A 202 to POST/DELETE without a polling link fails (decision 2), as in Go
   and Rust, rather than succeeding as in Java, Python and JS.
3. Retry-After overrides `:interval-ms` (decision 6) rather than .NET's
   maximum of both.
4. Client-side `:poll` treats only `:pending-statuses` as pending and other
   undeclared statuses as errors; Key Vault's 403-is-done and
   no-`recoveryId` shortcuts are not built in (decision 10).
5. Per-call `:headers` are not sent with polls (decision 9).

## Review outcome (2026-12-12)

The user accepted all five review questions as proposed:

1. Failed and canceled operations both use the **`fault`** category,
   distinguished by `:cloazure.lro/status` (decision 5).
2. A 202 to POST/DELETE without a polling link **fails**, as in Go and
   Rust (decision 2).
3. Retry-After **overrides** `:interval-ms` (decision 6).
4. **No** Key Vault 403-is-done or no-`recoveryId` shortcuts in client-side
   `:poll` (decision 10).
5. Per-call `:headers` are **not** sent with polls (decision 9).

All other decisions were accepted as written.

[N1]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/NextLinkOperationImplementation.cs#L595-L631
[N2]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/NextLinkOperationImplementation.cs#L379-L423
[N3]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/NextLinkOperationImplementation.cs#L525-L584
[N4]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/DelayStrategy.cs#L75-L83
[N5]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/NextLinkOperationImplementation.cs#L197-L238
[N6]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/OperationPoller.cs#L95-L112
[N8]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/DeleteSecretOperation.cs#L29-L104
[J1]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/util/polling/DefaultPollingStrategy.java#L96-L99
[J2]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/util/polling/OperationResourcePollingStrategy.java#L208-L235
[J3]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/util/polling/implementation/PollResult.java#L34-L48
[J4]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/util/polling/PollingUtil.java#L111-L117
[J6]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/util/polling/PollerFlux.java#L258-L276
[J8]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/SecretAsyncClient.java#L659-L662
[P1]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/polling/base_polling.py#L650-L691
[P2]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/polling/base_polling.py#L359-L398
[P3]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/polling/base_polling.py#L948-L982
[P4]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/polling/base_polling.py#L889-L897
[P5]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/polling/base_polling.py#L719-L781
[P8]: https://github.com/Azure/azure-sdk-for-python/tree/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_shared
[T1]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-lro/src/http/operation.ts#L89-L132
[T2]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-lro/src/http/operation.ts#L43-L87
[T3]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-lro/src/http/operation.ts#L134-L156
[T4]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-lro/src/poller/operation.ts#L304-L311
[T5]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-lro/src/poller/poller.ts#L129-L134
[T6]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-lro/src/poller/poller.ts#L138-L160
[T8]: https://github.com/Azure/azure-sdk-for-js/tree/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/lro/delete
[G1]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/poller.go#L93-L120
[G2]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/internal/pollers/op/op.go#L114-L144
[G3]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/internal/poller/util.go#L17-L44
[G4]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/poller.go#L226-L292
[G5]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/internal/pollers/op/op.go#L30-L42
[R1]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/poller/resource_manager.rs#L195-L221
[R2]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/poller/resource_manager.rs#L644-L700
[R3]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/poller.rs#L56-L100
[R4]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/poller.rs#L757-L766
