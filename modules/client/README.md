# cloazure-client

`cloazure.client` provides the descriptor-driven Azure client. See the
[architecture](../../docs/architecture.md#7-cloazureclient--the-generic-serviceclient)
for client construction and invocation.

## Discovering request shapes at the REPL

```clojure
(require '[cloazure.client :as az] '[clojure.pprint :refer [pprint]])

(az/ops kv)
(az/doc kv :set-secret)
(pprint (az/example kv :set-secret))
(pprint (az/example kv :set-secret {:seed 19 :size 4}))
```

`example` returns a synthetic request map for the given operation (a keyword
or string), in the client's `:kebab` or `:wire` key style. It observes
`az/sub-client` scope. The seed defaults to `42`; size defaults to `6` and
accepts integers from `0` to `100`. Size is a generator hint, not a hard
length limit. Optional fields may appear; parameters supplied by the client
or by descriptor defaults are omitted.

Add `io.github.jeremymeng/cloazure-malli` and `org.clojure/test.check` to
your REPL dependencies (`clojure -M:dev` already includes both). Missing
dependencies and unknown operations throw `incorrect` anomalies. The helper
validates the map and checks encoding locally. It does not call Azure or
produce a result example. Replace the synthetic values with real ones before
using the map in `az/invoke`; valid Clojure data may still fail Azure service
rules. See [ADR 0032](../../docs/adr/0032-request-examples.md).
