# cloazure-async

Optional `core.async` adapters for existing `CompletableFuture` operations.
This module depends only on core and core.async, not on the generic client.

```clojure
(require '[clojure.core.async :as a]
         '[cloazure.async :as az-async]
         '[cloazure.client :as az]
         '[cloazure.core.cancel :as cancel])

;; kv is a descriptor-backed Key Vault client from az/client.
(def token (cancel/token))
(def response
  (az-async/<?? (az-async/invoke-chan
                 (az/invoke-fn kv)
                 {:op :get-secret :request {:secret-name "example"}
                  :opts {:timeout-ms 30000}
                  :cloazure/ctx {:cancel token}})))
;; response is the decoded secret bundle; a failure was thrown by <??.
```

`future->chan` adapts an already-started future. `invoke-chan` calls a supplied
function on the **calling thread** and adapts the future it returns. Both
return a one-slot channel: one result or exception, followed by closure.
Completion does not wait for a consumer. Nested future exceptions are
unwrapped; service `ex-info` objects retain their identity and anomaly data.

The invocation function must return its future promptly, without blocking:
`az/invoke-fn`, `az/page-fn` and pipeline send functions do, so `invoke-chan`
and `items-chan` are safe inside `go` blocks. Wrap a function that blocks
before returning its future in your own thread or executor.

## Taking values

Errors are values on the channel, not exceptions thrown by `<!`/`<!!`.
`<??` (blocking, like `<!!`) and the `<?` macro (inside `go`, like `<!`) take
a value and rethrow an exception value, the usual core.async idiom:

```clojure
(a/go
  (try
    (consume (az-async/<? (az-async/invoke-chan (az/invoke-fn kv) invocation)))
    (catch Exception e (report e))))
```

A successful nil result, such as a 204 No Content delete or purge, arrives as
the `:cloazure.async/nil` sentinel because a channel cannot carry nil. `<?`
and `<??` return it as nil. With plain `<!`/`<!!`, check for the sentinel
yourself. On a one-result channel, nil from `<?`/`<??` therefore means a nil
success; on an item stream it means closure, since nil items remain errors.

## Supplier-based item streams

```clojure
(def items
  (az-async/items-chan (az/page-fn kv {:op :get-secrets :request {:maxresults 1}})
                       {:cloazure/ctx {:cancel token}}
                       {:buffer-size 0}))
(try
  (loop []
    (when-some [item (az-async/<?? items)]
      (consume item)
      (recur)))
  (finally (cancel/cancel! token)))
```

Page suppliers own fetching, decoding and continuation interpretation. Every
page must have sequential `:items` (finite, including an empty collection).
Absent/nil `:continuation` ends the stream; any non-nil value, including false,
is passed unchanged to the next request. The original request/context is kept.
Nil items are errors, not end-of-stream markers.

The default is an unbuffered rendezvous channel. A non-negative
`:buffer-size` selects a fixed, non-dropping buffer. One page is in flight;
the next page starts only after all current items have been accepted by the
channel. Positive buffering permits that many accepted but unconsumed items.
Memory also includes the current page: this adapter cannot bound a supplier's
page size. Each item stream is a parked `go` block: waiting for a page or a
consumer holds no thread, so many concurrent streams are cheap. The page
supplier is called from that block and must not block.

Errors are terminal: accepted items remain in order, then one exception is
put, then the channel closes. A consumer must drain the error to observe
closure on an unbuffered channel.

## Cancellation and integration boundary

Use an explicit token at `[:cloazure/ctx :cancel]`, and call
`cancel/cancel!` **before abandoning** the stream. The supplier/transport must
honor that same token to abort underlying I/O. Cancellation interrupts pending
page waits and item puts, and produces the token's exception as a terminal
value. Unaccepted items are discarded; accepted buffered items are not.
Completion and cancellation race: the first outcome wins.

Closing or abandoning the output channel is **not** cancellation. Closing can
stop the producer at its next rejected put but cannot interrupt a pending
page. Cancellation does not forcibly interrupt a supplier function that blocks
before returning its future. Output channels are for taking values; callers
must not put their own values on them. Raw response stream ownership remains
with the caller/supplier.

The client provides `az/invoke-fn` over `invoke-async` and `az/page-fn` over
`page-async`. Both copy the adapter request's non-nil
`[:cloazure/ctx :cancel]` token into `:opts :cancel`, overriding an invocation
option token, so the channel and I/O share one cancellation signal. Without
a context token, existing invocation/client options remain in effect, but
channel-side cancellation requires a token in the context. Other context
entries are not forwarded: put timeouts and other client options in `:opts`
(in the invocation passed to `page-fn` for paging).

The async module still accepts callables and has no client dependency.
Pipeline send functions and custom page suppliers remain supported.
Descriptor-client live acceptance runs in the Key Vault Secrets pilot
(`services/keyvault-secrets`), live and in recorded playback: `items-chan`
over `az/page-fn` with `:maxresults 1` must cross a real page boundary, and
`invoke-chan` over `az/invoke-fn` reads a secret. LRO channel adapters are
out of scope.
See accepted
[ADR 0017](../../docs/adr/0017-core-async-adapters.md).
