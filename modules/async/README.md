# cloazure-async

Optional `core.async` adapters for existing `CompletableFuture` operations.
This module depends only on core and core.async, not on the generic client.

```clojure
(require '[clojure.core.async :as a]
         '[cloazure.async :as az-async]
         '[cloazure.core.cancel :as cancel])

;; send is an existing pipeline function: request -> CompletableFuture.
(def token (cancel/token))
(def response
  (a/<!! (az-async/invoke-chan
          send {:method :get :url "https://management.azure.com/metadata/endpoints"
                :query {"api-version" "2022-09-01"}
                :cloazure/ctx {:cancel token :timeout-ms 30000}})))
(when (instance? Throwable response) (throw response))
;; A raw response's body stream is still owned by the caller: close it.
```

`future->chan` adapts an already-started future. `invoke-chan` calls a supplied
function on a core.async **worker**, not a dispatch thread. Both return a
one-slot channel: one result or exception, followed by closure. Completion
does not wait for a consumer. Nested future exceptions are unwrapped; service
`ex-info` objects retain their identity and anomaly data. A successful nil
result is an `incorrect` exception, since a channel cannot contain nil.

## Supplier-based item streams

```clojure
;; page-fn receives request plus :continuation, initially nil unless provided.
;; It returns CompletableFuture<{:items sequential :continuation opaque-or-nil}>.
(def items
  (az-async/items-chan page-fn {:cloazure/ctx {:cancel token}}
                       {:buffer-size 0}))
(loop []
  (when-some [item (a/<!! items)]
    (if (instance? Throwable item)
      (throw item)
      (do (consume item) (recur)))))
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
page size. Each active item stream can park one worker thread. It does not
park dispatch threads or transport completion threads.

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

W3.5 (`invoke-async`) and W4.1 (descriptor-driven paging) are not implemented.
These functions deliberately accept callables rather than inventing client
APIs. A future W3.5 closure can call `invoke-async`; W4.1 can supply decoded
pages in the shape above. Direct client overloads and end-to-end
descriptor/client paging acceptance remain deferred. See proposed
[ADR 0017](../../docs/adr/0017-core-async-adapters.md).
