# ADR 0017: core.async adapters and supplier-based item streams

- Status: accepted (reviewed by the user on 2026-12-12)
- Date: 2026-12-12
- Work item: [W6.3](https://github.com/jeremymeng/cloazure/issues/44)
- Contracts: [ADR 0002](0002-core-contracts.md),
  [ADR 0004](0004-pipeline-and-redirects.md),
  [architecture sections 4.4-4.7](../architecture.md)

## Context

W6.3 depends on WC.1, but W3.5's generic `invoke-async` and W4.1's paging
engine do not yet exist. Implementing or stubbing those other modules would
invent their APIs and exceed this work item's ownership. Deliver useful
adapters for existing pipeline futures now, without claiming client/paging
integration is complete. This PR references #44 without closing it.

## Pinned Azure SDK comparisons

These are inspected source snapshots, not links to a moving default branch.
They inform all four decisions below; they are not promises of identical
cancellation, scheduling or buffering behavior across languages.

| SDK and source | Demand / buffering | Cancellation / termination / execution |
|---|---|---|
| [.NET AsyncPageable](https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/AsyncPageable.cs) | `IAsyncEnumerable<T>` flattens `AsPages`; the async enumerator advances on demand. | Explicit `CancellationToken` is carried by the pageable and accepted by `GetAsyncEnumerator`; callers use `await foreach` or `MoveNextAsync` and dispose the enumerator. It is not a channel-close protocol. |
| [Java PagedFluxBase](https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/rest/PagedFluxBase.java) | Reactor `Flux` supplies item and `byPage` surfaces, with reactive subscription/demand rather than blocking takes. | Subscriber error and completion callbacks are distinct from item values. Subscription cancellation is a reactive lifecycle; no channel close is involved. This wrapper does not establish a universal callback scheduler. |
| [Python async paging](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/async_paging.py) | `AsyncItemPaged.__anext__` advances an async page iterator; `by_page` keeps page access available. | `await get_next`/`extract_data` stay asynchronous; `AzureError` propagates and retains a continuation token. This paging file has no channel-abandonment cancellation hook; task/transport cancellation is separate. |
| [JS paging interfaces](https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-paging/src/models.ts), [implementation](https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-paging/src/getPagedAsyncIterator.ts) | `PagedAsyncIterableIterator` offers `next` and `byPage`; async generators await a page and yield its items before advancing. | Promise rejection is the error path. The generic paging interface does not define an abort signal or cancellation-on-abandonment guarantee; operation options supply transport cancellation separately. |
| [Go runtime.Pager](https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/pager.go) | Explicit `More`/`NextPage`, one current page; no implicit async item iterator. | `NextPage(ctx)` passes explicit context to the fetcher; caller goroutines may wait. A fetch error makes `More` false, preventing infinite retries. There is no close/dispose method in this pager surface. |
| [Rust Pager / PageIterator](https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/pager.rs) | `Stream`/`poll_next` drive page futures and flatten items; continuation is an explicit state. | A failed request yields `Err`, changes state to `Done`, and never calls the callback again. `FusedStream` exposes termination. Polling is asynchronous; dropping a stream is not equivalent to cancelling an externally owned future. |

## Decisions

### 1. Explicit token cancellation, not channel-close cancellation

Keep ADR 0004's `[:cloazure/ctx :cancel]` token intact. `invoke-chan` accepts
an invocation function and a request. `future->chan` optionally takes
`{:cancel token}` for an already-started future. The underlying operation must
watch this token; cancelling a derived future alone cannot reliably reach I/O.

Closing or abandoning an output channel does not cancel the token or the
future. A core.async channel has no observable abandonment event. Wrapping
internal channel protocols to interpret every close as cancellation would
couple output lifecycle to I/O ownership and create races with normal producer
closure. Instead, callers explicitly cancel before abandoning an item stream.
Closing can stop a rejected item put, but not an in-flight page wait.

The .NET and Go explicit cancellation arguments and JS's separation of generic
paging from transport options support this choice. Java subscription disposal,
Python task cancellation and Rust stream dropping have different ownership
models; we do not emulate them through a plain channel. Cancellation wins a
pending result race and yields the token's exception. It cannot forcibly
interrupt a supplier that blocks before returning its future.

### 2. Fixed buffering and sequential pages

`invoke-chan`/`future->chan` use one-slot channels: completion does not require
a reader. `items-chan` defaults to a rendezvous channel; `{:buffer-size n}`
selects a fixed buffer, never sliding/dropping. Only one page is in flight.
Every item of a page must be accepted before the next page starts. With a
positive buffer, acceptance is not the same as consumption: up to n items may
remain unread. The current supplier page remains in memory, so page size is
not bounded by this adapter.

This is the simple demand-driven approach used by .NET/Python/JS iterators,
Go's explicit page calls and Rust polling. Java reactive demand is richer;
we deliberately do not introduce prefetch controls or mimic Reactor's internal
queue behavior. Empty pages with non-nil continuation advance normally.

### 3. No blocking on dispatch or completion threads

Invocation functions run in `core.async/thread`, including synchronous startup
failures. Future completion callbacks run on the future's completing thread
(or the registering thread for an already-completed future); token callbacks
run on the cancelling thread per ADR 0004. They only unwrap an already-complete
failure and perform a nonblocking `put!`/close, never wait for consumers.

Each item stream uses one core.async worker for sequential page waits and
`alts!!` item puts. It may park one thread while demand is absent; a separate,
short-lived invocation worker starts a page supplier. No worker pool is
created at namespace load and no dispatch thread is blocked. This trades
thread-per-active-stream overhead for simple cancellation and bounded item
queueing. Very high stream concurrency may motivate a later parked-state
implementation, but not a new executor/configuration surface now.

The .NET/Python/JS async-await and Rust polling models also separate suspension
from blocking I/O callbacks; Go can wait on the caller goroutine. Java Reactor
requires nonblocking subscription work but does not choose one scheduler for
all callbacks. We guarantee nonblocking completion callbacks, not one universal
callback thread or preservation of caller thread-local bindings.

### 4. One exception value, then terminal closure

Errors are values for `<!!` consumers, as required by architecture section 4.4,
not thrown on the reader thread. Nested `CompletionException` and
`ExecutionException` wrappers are removed using core's future helper. Original
service `ex-info` objects retain identity and anomaly data; ordinary Java
exceptions receive the core anomaly mapping.

On any paging error or cancellation, stop fetching, retain accepted buffered
items, discard unaccepted items, put one exception, then close. An unbuffered
terminal put waits for a consumer, but does not keep a producer worker parked.
Successful nil results and nil page items are explicit `incorrect` errors;
nil can only mean channel closure. A channel closed by its consumer cannot
receive a terminal error. Returned channels are output-only by convention.

Java/Python/JS/.NET deliver errors through their native exception or reactive
error paths, not as ordinary items. Go terminal fetch errors and Rust's
one-`Err`-then-`Done` behavior support stopping rather than silently retrying.
Our error-as-value representation is the deliberate Clojure channel adaptation.

## Supplier shape and deferred integration

`items-chan` accepts `(page-fn request) -> CompletableFuture<page>`, where
`page` is `{:items finite-sequential :continuation opaque-or-nil}`.
Each supplier request carries `:continuation`, initially taken from the
original request, and the original context. A missing/nil continuation ends
the stream; any other value is passed unchanged. The supplier owns decoding,
page-size selection, continuation interpretation and any raw body streams.
This is a module-local adapter contract, not a change to the core paging or
generic invocation contracts.

W3.5 can later supply a closure over `invoke-async`; W4.1 can supply decoded
pages. Direct client overloads and descriptor-driven end-to-end paging remain
deferred. Nothing is implemented or stubbed in those modules. Existing pipeline
invocation is already useful and live-testable through the channel layer.

## Review outcome (2026-12-12)

All five choices were accepted as written:

1. Cancellation is explicit through the `[:cloazure/ctx :cancel]` token only;
   closing or abandoning a channel does not cancel the underlying call.
2. Item channels are unbuffered by default with optional fixed buffering;
   page fetches are sequential; result channels hold one value.
3. One worker per active item stream; completion callbacks never block on
   consumers.
4. Already-accepted items are followed by one terminal exception, then the
   channel closes; nil results and nil items are errors.
5. The callable/page-supplier boundary is the integration point; direct
   client overloads and descriptor-driven paging remain deferred to W3.5 and
   W4.1. No new third-party dependency is added.

## Amendment: descriptor-client bridges (2026-12-12)

- Status: **accepted** (2026-12-12) by the user: the public `invoke-fn`
  name/signature, `:cloazure/ctx` cancel-token precedence over `:opts`,
  and bridging only cancellation. The accepted decisions above
  are unchanged.
- Scope: complete #44 now that `invoke-async` and `page-fn` have landed.
- Numbering checked against main: ADRs 0001-0029 exist; this is an amendment
  to the existing adapter boundary, not a new ADR.

### SDK comparison for the bridge

The six pinned snapshots above were re-inspected for this amendment:

| SDK | Equivalent boundary and implication |
|---|---|
| [.NET](https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/AsyncPageable.cs) | Pageable/enumerator cancellation is an explicit argument. Preserve one caller-owned token rather than derive cancellation from channel closure. |
| [Java](https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/rest/PagedFluxBase.java) | `PagedFluxBase` accepts suppliers/functions returning `Mono` pages. A callable bridge composes with an existing client without making the generic adapter depend on it; Reactor subscription cancellation is not our channel protocol. |
| [Python](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/async_paging.py) | Async paging invokes `get_next`/`extract_data` callbacks and propagates `AzureError`. Keep fetching/decoding client-owned; retain the channel adapter's existing error-as-value convention. |
| [JS](https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-paging/src/models.ts) | Generic paging uses Promise-returning page callbacks; transport cancellation is not a generic iterator option. The bridge explicitly maps cancellation to client options. |
| [Go](https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/pager.go) | `NextPage(ctx)` forwards the caller's context to its fetcher. Pass the same token through to the actual client call. |
| [Rust](https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/pager.rs) | The pager composes page-fetch futures and yields `Result` items. The callable remains the boundary; stream drop is not explicit cancellation of an externally owned token. |

These are equivalents for composition and cancellation ownership, not claims
that those SDKs expose a Clojure invocation-map helper.

### Decision

Add `cloazure.client/invoke-fn`, analogous to `page-fn`, returning
`(fn [request] -> CompletableFuture<decoded-result>)` over `invoke-async`.
The request is the normal invocation map plus optional `:cloazure/ctx`.
Remove that context before client invocation validation; copy only its
non-nil `:cancel` into `:opts :cancel`. This token wins over an invocation
option token, matching `page-fn`, so channel cancellation reaches the
underlying call. Without a context token, retain existing invocation/client
options. Put timeouts/headers/return options in `:opts`; this bridge does not
reinterpret other context entries or expand the invocation contract.

Validate the descriptor client when creating the callable, as `page-fn`
does. Invalid invocation/service failures use `invoke-async`'s failed future
and become exception values through `invoke-chan`. There is no direct client
overload in async and no new module dependency, buffering, scheduling,
cancellation-on-close or LRO behavior.

### Acceptance

Unit integration covers decoded success, retained options, a service
`ExceptionInfo` value, terminal closure, token precedence and cancellation
of the pending transport, plus absent/nil context tokens.

Read-only live acceptance uses the existing ARM resources golden descriptor:
`resource-groups-get` via `invoke-fn` and `resource-groups-list` via `page-fn`
and `items-chan`, with `$top=1` and at least two fetched Azure pages.
It requires `AZURE_SUBSCRIPTION_ID` (and optionally `AZURE_TENANT_ID`) from
the environment and at least two existing resource groups. It creates no
resources and explicitly cancels in `finally`. ARM has no recording harness
in this repository, so there is no ARM playback to extend; Key Vault's
separate pilot recordings are not substituted for this acceptance.

Amended 2026-12-17 (#143, user decision): the ARM live acceptance test was
removed because it depended on pre-existing resource groups and raced with
parallel live-gate workers that create and delete groups. The Key Vault
Secrets pilot now carries this acceptance, live and in recorded playback:
`items-chan` over `az/page-fn` with `:maxresults 1` crossing at least two
pages, then `invoke-chan` over `az/invoke-fn`, sharing one explicitly
cancelled token. Unit tests in `cloazure.async-client-test` cover the same
bridges over a test transport: cancel-token propagation to the pending
transport call, errors as values and closure after the last value.

## Amendment: parked adapters and rethrowing takes (2026-12-15)

- Status: proposed for review in the #115 `async-ergonomics` workstream
  (recommendation 35). It supersedes the threading part of decision 3 and the
  nil-result part of decision 4; decisions 1, 2 and 5 and the client bridge
  amendment are unchanged.

### Context

Every pipeline-backed callable (`az/invoke-fn`, `az/page-fn`, pipeline send
functions, credential caches, the JDK transport's `sendAsync`) already
returns its `CompletableFuture` without blocking. Running each one in
`async/thread` only paid for a thread hand-off, and each active item stream
pinned an OS thread in `<!!`/`alts!!` while it waited for a consumer, the
very cost decision 3 left open for "very high stream concurrency". Callers
also had to test `(instance? Throwable v)` after every take, and successful
nil results (204 No Content deletes and purges) became `incorrect` errors.

### Decisions

1. **Direct invocation.** `invoke-chan` calls the function on the calling
   thread, after the same request, callability and already-cancelled checks.
   A synchronous throw or a non-future return becomes an exception value.
   The function must return promptly; a caller with a blocking supplier wraps
   it in its own thread or executor. Completion and token callbacks are
   unchanged: they still never wait for a consumer.
2. **Parked item streams.** `items-chan` runs its sequential page/put state
   machine in a `go` block with `<!` and `alts!`. No thread is held while it
   waits for a page or a consumer, so the page supplier runs on a dispatch
   thread and must not block. Demand, buffering, cancellation priority,
   terminal-error and closure semantics are unchanged, and there is still no
   new executor or configuration surface.
3. **Rethrowing takes.** `<??` (function, like `<!!`) and `<?` (macro, like
   `<!`, inside `go`) take one value and throw it when it is a `Throwable`,
   preserving the identical exception object. Values stay exception values on
   the channel, so `<!`/`<!!` consumers and `a/into` pipelines keep working.
4. **Nil success sentinel.** A successful nil result becomes
   `:cloazure.async/nil` instead of an `incorrect` error; `<?`/`<??` return
   it as nil. Nil page items and nil pages remain `incorrect` errors, so on an
   item stream nil from `<?`/`<??` still only means closure. A sentinel was
   chosen over an option or an `{:ok :error}` envelope: it keeps one value
   shape for every channel and needs no per-call configuration.

### SDK comparison

Re-using the pinned snapshots above: .NET, Python and JS async enumerators
and Rust stream polling all suspend a logical task while awaiting a page or
consumer instead of blocking a thread, and their page callbacks are expected
to return an awaitable promptly; Go's caller goroutine waits but goroutines
are cheap. A parked `go` block is the core.async equivalent. Every SDK
surfaces errors by throwing/rejecting at the await point (Java via the
subscriber error callback, Go/Rust via returned errors), which `<?`/`<??`
mirror for channel consumers. For no-content operations the SDKs return a
value-less response or a void/unit/`None` result rather than an error, which
the sentinel mirrors.

### Compatibility

- A nil success is no longer an `incorrect` exception value; code that
  takes with plain `<!`/`<!!` sees `:cloazure.async/nil`.
- An `invoke-chan`/`items-chan` supplier that blocks before returning its
  future now blocks its caller (or a dispatch thread for `items-chan`)
  instead of a core.async worker, and token cancellation cannot complete the
  channel until that call returns.
- Item streams no longer run on `async-thread-macro` worker threads; code
  that relied on thread-local state there must not.