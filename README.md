# cloazure

An Azure SDK for Clojure, driven by data.

cloazure has one generic client instead of a library per service. Each Azure
service is described by its TypeSpec, compiled ahead of time into a
*descriptor* (JSON) and loaded at runtime. The client reads the descriptor to
build requests, decode responses, page through lists and poll long-running
operations. Adding a service or an API version means loading another
descriptor, not upgrading a generated SDK.

Requests and results are plain Clojure maps with kebab-case keys. Errors are
`ex-info`s with [Cognitect anomaly](https://github.com/cognitect-labs/anomalies)
categories. Every call has a `CompletableFuture` variant, with optional
core.async adapters.

> **Status: alpha.** cloazure is published on
> [Clojars](https://clojars.org/groups/io.github.jeremymeng). The API may
> still change between alpha releases.

- [Install](#install)
- [Quickstart](#quickstart)
- [Supported services](#supported-services)
- [Modules](#modules)
- [Core concepts](#core-concepts)
- [Documentation](#documentation)
- [Contributing](#contributing)

## Install

You need JDK 17+ and the [Clojure CLI](https://clojure.org/guides/install_clojure).

Add these dependencies to your `deps.edn` to run the [quickstart](#quickstart):

```edn
{:deps {io.github.jeremymeng/cloazure-client   {:mvn/version "0.1.0-alpha.3"}
        io.github.jeremymeng/cloazure-identity {:mvn/version "0.1.0-alpha.3"}}}
```

`cloazure-client` brings in core, descriptor and the JDK HTTP transport.
Add other [modules](#modules) only when you need them. All modules are
released together, so use the same version for each. See the
[changelog](CHANGELOG.md) for what changed in each release.

## Quickstart

This reads and writes a secret in Azure Key Vault. Sign in with `az login` as
a user with the **Key Vault Secrets Officer** role on a vault, and use the
vault's URL.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])

;; 1. A credential: managed identity, then the Azure CLI or Azure Developer CLI.
(def credential (identity/default-credential))

;; 2. A client for a service, from its published descriptor. The first load
;;    downloads the descriptor; later loads read it from ~/.cloazure/cache.
(def kv (az/client {:descriptor (descriptor/load-descriptor {:service "keyvault.secrets" :api-version "7.6"})
                    :endpoint "https://my-vault.vault.azure.net"
                    :credential credential}))

;; 3. Call an operation with a request map.
(az/invoke kv {:op :set-secret
               :request {:secret-name "greeting" :parameters {:value "hello"}}})

(:value (az/invoke kv {:op :get-secret :request {:secret-name "greeting"}}))
;; => "hello"

;; 4. List operations return a lazy seq across pages.
(some #(clojure.string/ends-with? (:id %) "/greeting") (az/items kv {:op :get-secrets}))
;; => true
```

### Named functions

`invoke` is all you need, but `az/defservice` interns one function per
operation, with docstrings. A zero-argument call sends `{}`; any required
parameters still need values or defaults.

```clojure
(az/defservice kv-ops kv)

(:value (kv-ops/get-secret {:secret-name "greeting"}))
;; => "hello"
```

For applications that pass clients around, `(az/defservice kv-ops kv
{:client-arg? true})` generates functions that take the client first, as in
`(kv-ops/get-secret kv {:secret-name "greeting"})`; `kv` then only supplies
the operation list and docs.

Paging, long-running and async variants live in sibling namespaces, so their
names never collide with operation names: `kv-ops.async/get-secret` returns a
`CompletableFuture`, and `kv-ops.items/get-secrets` and `kv-ops.pages/get-secrets`
return lazy seqs. For long-running operations, such as ARM deletes,
`ops.begin/...` and `ops.begin-async/...` return a poller. Each namespace is
created only for operations of the matching kind, and
`{:wrappers #{:items}}` limits which kinds are generated.

`az/sub-clients` lists descendant operation groups, `az/sub-client`
narrows a client to one of them, and
`az/with-defaults` binds client parameters such as an ARM subscription once.
Both return new clients that share the parent's pipeline. Reading a resource
group needs the **Reader** role on it:

```clojure
(def arm
  (-> (az/client {:descriptor (descriptor/load-descriptor {:service "arm.resources" :api-version "2025-04-01"})
                  :credential credential})
      (az/with-defaults {:subscription-id "00000000-0000-0000-0000-000000000000"})))

(def groups (az/sub-client arm :resource-groups))

(az/ops groups)
;; => [:resource-groups-check-existence :resource-groups-create-or-update :resource-groups-delete :resource-groups-export-template :resource-groups-get :resource-groups-list :resource-groups-update]

(:name (az/invoke groups {:op :resource-groups-get
                          :request {:resource-group-name "my-resource-group"}}))
;; => "my-resource-group"
```

The [service guides](#supported-services) continue from here.

## Supported services

Any TypeSpec-described service can be compiled into a descriptor. These are
published in [cloazure-descriptors](https://github.com/jeremymeng/cloazure-descriptors)
releases, with service guides and live tests in this repository:

| Service | `:service` | API versions | Guide |
|---|---|---|---|
| Key Vault Secrets | `keyvault.secrets` | 7.5, 7.6, 2025-07-01, 2026-04-01 and previews | [docs/services/keyvault-secrets.md](docs/services/keyvault-secrets.md) |
| Key Vault Keys | `keyvault.keys` | 2026-04-01 | [docs/services/keyvault-keys.md](docs/services/keyvault-keys.md) |
| Key Vault Certificates | `keyvault.certificates` | 2026-04-01 | [docs/services/keyvault-certificates.md](docs/services/keyvault-certificates.md) |
| App Configuration (Microsoft Entra ID auth) | `appconfig` | 2023-11-01, 2024-09-01, 2026-04-01 and 2026-05-01-preview | [docs/services/appconfig.md](docs/services/appconfig.md) |
| Queue Storage (Microsoft Entra ID auth) | `storage.queue` | 2026-04-06 | [docs/services/storage-queue.md](docs/services/storage-queue.md) |
| File Share Storage (Microsoft Entra ID auth) | `storage.file-share` | 2026-06-06, 2026-10-06, 2026-12-06, 2027-03-07 | [docs/services/storage-fileshare.md](docs/services/storage-fileshare.md) |
| Blob Storage (Microsoft Entra ID auth) | `storage.blob` | 2025-11-05, 2026-02-06, 2026-04-06, 2026-06-06, 2026-10-06, 2026-12-06, 2027-03-07 | [docs/services/storage-blob.md](docs/services/storage-blob.md) |
| Data Lake Storage (Microsoft Entra ID auth) | `storage.datalake` | 2026-06-06 | [docs/services/storage-datalake.md](docs/services/storage-datalake.md) |
| Resource Manager: Resources | `arm.resources` | 2025-04-01 | [docs/services/arm-resources.md](docs/services/arm-resources.md) |
| Load Testing (data plane) | `loadtesting` | 2022-11-01, 2026-04-01 | [docs/services/loadtesting.md](docs/services/loadtesting.md) |
| Monitor Metrics Query | `monitor.query-metrics` | 2024-02-01 | [docs/services/monitor-query-metrics.md](docs/services/monitor-query-metrics.md) |
| Monitor Logs Query | `monitor.query-logs` | v1 | [docs/services/monitor-query-logs.md](docs/services/monitor-query-logs.md) |
| Azure AI Document Intelligence | `documentintelligence` | 2024-11-30 | [docs/services/document-intelligence.md](docs/services/document-intelligence.md) |

`descriptor/load-descriptor` uses the release that this version of cloazure
pins (currently `2026.12.14`). Pass `:ref` to use another release tag, branch
or commit, for example `{:service "loadtesting" :api-version "2026-04-01"
:ref "2026.12.3"}`.

Each guide covers setup and 3–5 common scenarios, chosen to match the other
Azure SDKs' READMEs, plus error handling and an async example. Every code
block in this README and the guides runs in the live test suite, so the
examples stay in step with the API.

## Modules

Each module is a separate artifact, so heavier dependencies stay opt-in.

| Module | Add it when you want | Namespaces |
|---|---|---|
| `cloazure-client` | the descriptor-driven client: `invoke`, `items`, `begin`, `doc` (brings in core, descriptor, http-jdk) | `cloazure.client` |
| `cloazure-identity` | Microsoft Entra ID credentials: default chain, Azure CLI, Azure Developer CLI, managed identity | `cloazure.identity` |
| `cloazure-identity-java` | any credential from the Java `azure-identity` library, such as a client secret or certificate | `cloazure.identity.java` |
| `cloazure-async` | core.async channels for results and list items | `cloazure.async` |
| `cloazure-malli` | request and response validation (`:validate`), Malli schemas in `az/doc`, and `az/example` | `cloazure.malli` |
| `cloazure-otel` | OpenTelemetry tracing spans for operations and HTTP attempts | `cloazure.otel` |
| `cloazure-descriptor` | descriptor loading and `prefetch` on their own; included by `cloazure-client` | `cloazure.descriptor` |
| `cloazure-core` | the HTTP pipeline, policies, errors and futures; included by `cloazure-client` | `cloazure.core.*` |
| `cloazure-http-jdk` | the default `java.net.http` transport; included by `cloazure-client` | `cloazure.http.jdk` |
| `cloazure-test` | recording and playback with the Azure SDK test proxy, for testing your own code | `cloazure.test` |

The Maven group is `io.github.jeremymeng`, for example
`io.github.jeremymeng/cloazure-client`.

## Core concepts

### Descriptors and refs

A descriptor is the JSON form of one API version of a service: its clients,
operations, parameters, models, paging and long-running behavior, and auth
scopes. `descriptor/load-descriptor` resolves one by `:service` and `:api-version`,
first from the classpath, then the local cache, then the
cloazure-descriptors release at `:ref`, checking its SHA-256. For offline or
locked-down deployments, bake descriptors into your `resources/` with the
[`prefetch` tool](modules/descriptor/src/cloazure/descriptor/prefetch.clj)
and set `CLOAZURE_OFFLINE=1`. During development, `{:source :typespec ...}`
compiles a local or GitHub `.tsp` directly (needs Node.js 22+).

### Discovery

The descriptor is documentation you can query at the REPL:

```clojure
(az/ops kv)
;; => [:backup-secret :delete-secret :get-deleted-secret :get-deleted-secrets :get-secret :get-secret-versions :get-secrets :purge-deleted-secret :recover-deleted-secret :restore-secret :set-secret :update-secret]

(:http (az/doc kv :get-secret))
;; => {:method :get, :path "/secrets/{secret-name}/{secret-version}"}
```

`az/doc` also lists each parameter with its docs. With `cloazure-malli`,
`(:malli (az/doc kv :get-secret {:schema? true}))` returns the request and
result schema forms (`true` is the default; pass `false` to omit them).
For REPL instrumentation of named functions, see the
[Malli module guide](modules/malli/README.md#repl-instrumentation).
With `cloazure-malli` and
`org.clojure/test.check`, `(az/example kv :set-secret)` generates a sample
request map, and `(clojure.repl/doc kv-ops/get-secret)` shows the docstring
of a [named function](#named-functions).

### Data in, data out

Request maps hold path, query, header and body parameters by kebab-case name;
the descriptor maps them to wire names, so `:secret-name` becomes the
`{secret-name}` path segment and `:content-type` the `contentType` JSON
property. Dates are `java.time.Instant`s and bytes are byte arrays. A map
result carries the response as metadata, and `:opts {:return :response}`
returns `{:status :headers :body}` instead.

### Errors

Any status the operation doesn't declare throws an `ex-info`. Its `ex-data`
has the anomaly category, `:status`, `:error-code` and `:request-id`:

```clojure
(try
  (az/invoke kv {:op :get-secret :request {:secret-name "no-such-secret"}})
  (catch clojure.lang.ExceptionInfo e
    (let [{:keys [status error-code] :cognitect.anomalies/keys [category]} (ex-data e)]
      [status error-code category])))
;; => [404 "SecretNotFound" :cognitect.anomalies/not-found]
```

Pass `:opts {:throw? false}` to get errors back as data. Invalid requests and
client options fail with the `:cognitect.anomalies/incorrect` category before
anything is sent.

### Sync, async and core.async

`invoke`, `begin` and `wait` block; `items` fetches on realization.
`invoke-async`, `begin-async` and
`page-async` return `CompletableFuture`s, and cancelling one cancels the
HTTP request. Use `az/await` to wait on a future and get the original
`ex-info` on failure. `cloazure.async` adapts calls to core.async channels.

```clojure
(:value @(az/invoke-async kv {:op :get-secret :request {:secret-name "greeting"}}))
;; => "hello"
```

### Paging

`az/items` is a lazy seq of items across pages, and `az/pages` a lazy seq of
pages with their `:continuation`, so you can stop and resume later. Pages are
fetched only as you consume them.

For transducers, use `az/items-reducible` or `az/pages-reducible`. They
fetch pages afresh on each traversal and stop fetching when a reduction
finishes early, for example with `into` and `(take 10)`.

### Long-running operations

`az/begin` starts an operation and returns a poller; `az/wait` polls it to
completion and returns the decoded result. If your code used to deref the
result of `az/wait`, remove that deref; use `az/wait-async` when you need
the `CompletableFuture`. Use `@poller` to wait for the
result directly, `(deref poller timeout-ms timeout-val)` to bound the wait,
or `(realized? poller)` to check completion without sending a poll. A timed-out
wait does not cancel the service operation. `az/status` reads its state,
and `az/resume-token` saves it, so another process can pick it up with
`(az/begin client {:resume-token token})`. Operations that the service
doesn't model as long-running, such as Key Vault deletion, can poll another
operation with `:poll`:

```clojure
(def deletion
  (az/begin kv {:op :delete-secret
                :request {:secret-name "greeting"}
                :poll {:op :get-deleted-secret :request {:secret-name "greeting"}}}))

(:recovery-id @deletion)

(az/status deletion)
;; => :succeeded
```

### Clients and the pipeline

Clients are immutable handles, not maps. Use `az/with-defaults` to bind
client parameters such as an ARM `:subscription-id` once. Every request goes through a pipeline
of retry (exponential backoff, `Retry-After`), bearer-token auth with a token
cache, logging with redaction and optional tracing; `:pipeline` in
`az/client` configures it or adds your own policies. `:opts {:validate :both}`
checks requests and results against the descriptor's Malli schemas. Without
a descriptor, `az/request` sends raw requests through the same pipeline.

Use `clojure.datafy/datafy` to inspect a client's operation and sub-client
lists without sending requests. Navigate their entries with `clojure.datafy/nav`
for operation docs or a narrowed client. Datafying a descriptor hides its
internal index, and datafying a poller returns a status snapshot, not wire data.

Set `:pipeline {:logging {:on-event tap>}}` to emit redacted HTTP attempt
events to taps instead of the default `tools.logging` output. Header and
query values follow the same allow-lists; URL hosts and paths remain visible.
If you supply a `cloazure.http.jdk/http-client` as the transport, you own it:
close it after consuming its response bodies (JDK 21+). Service clients do
not close supplied or shared transports.

For REPL doubles, a map or function can implement `HttpClient` or
`TokenCredential` with metadata. Use the qualified method symbol
`cloazure.core.protocols/send!` or `cloazure.core.credential/get-token` as
the metadata key, and a `(fn [this request] ...)` returning a future as its value.

## Documentation

- [Published client API docs on cljdoc](https://cljdoc.org/d/io.github.jeremymeng/cloazure-client/0.1.0-alpha.3/api/cloazure.client).
- Service guides: [Key Vault Secrets](docs/services/keyvault-secrets.md),
  [App Configuration](docs/services/appconfig.md),
  [Queue Storage](docs/services/storage-queue.md),
  [File Share Storage](docs/services/storage-fileshare.md),
  [Blob Storage](docs/services/storage-blob.md),
  [Data Lake Storage](docs/services/storage-datalake.md),
  [ARM Resources](docs/services/arm-resources.md),
  [Load Testing](docs/services/loadtesting.md),
  [Monitor Metrics Query](docs/services/monitor-query-metrics.md),
  [Monitor Logs Query](docs/services/monitor-query-logs.md), and
  [Azure AI Document Intelligence](docs/services/document-intelligence.md).
- [`docs/demo.clj`](docs/demo.clj): a REPL walkthrough of three services on
  disposable resources.
- Module READMEs: [client](modules/client/README.md),
  [identity](modules/identity/README.md),
  [identity-java](modules/identity-java/README.md),
  [async](modules/async/README.md), [malli](modules/malli/README.md),
  [http-jdk](modules/http-jdk/README.md), [test](modules/test/README.md).
- [Architecture](docs/architecture.md), the [descriptor
  spec](docs/descriptor-spec.md) and the [decision records](docs/adr/).
- The [TypeSpec emitter](emitter/README.md) that produces descriptors.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for building, testing, linting, the
test tiers and the repository layout. The work plan is in
[`docs/plan.md`](docs/plan.md).

## License

[MIT](LICENSE)
