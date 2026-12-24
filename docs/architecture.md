# cloazure — Azure SDK for Clojure: Architecture

Status: draft v0.2 · Repo: `jeremymeng/cloazure` (to be created) · Companion docs: `cloazure-plan.md` (work items), `cloazure-descriptor-spec.md` (descriptor contract). After work item W0.1, the copies in the repo's `docs/` are the source of truth.

## 1. Goals

1. A **generic, data-driven ServiceClient**: a REST/HTTP client with an Azure-style request pipeline (retry, auth, logging, tracing, …).
2. **Core packages**: `cloazure.core` (the azure-core equivalent) and `cloazure.identity`.
3. **No per-service code generation.** TypeSpec service descriptions (compiled to descriptors) are loaded at runtime. They add operations to the generic client: as data (`invoke`), and optionally as interned functions.

Non-goals for v0: runtimes other than the JVM (ClojureScript, Babashka), convenience-layer handwritten models, and AMQP/messaging services.

## 2. Decisions (confirmed)

| Area | Decision |
|---|---|
| Runtime | JVM Clojure **1.12+**, **JDK 17+** (CI: 17/21/25; raised from 11, see ADR 0001); JVM only, so every namespace is `.clj` (see 12) |
| HTTP | `java.net.http` (JDK 17+) behind a pluggable `HttpClient` protocol |
| Async | `CompletableFuture` at the core; sync = `.join`; optional `cloazure.async` core.async adapter |
| Identity | Pure Clojure credentials in v0 (no MSAL4J). Client-secret, env, client-certificate and interactive/device-code are post-v0. The `identity-java` bridge wraps any Java `azure-identity` credential as the escape hatch. |
| Spec input | **TypeSpec only**: `.tsp` compiled by our TCGC-based emitter into one internal descriptor format, pre-generated in a `cloazure-descriptors` repo; direct `.tsp` loading for dev. No OpenAPI/Swagger input. |
| API shape | Data-oriented `invoke` core; optional generated function namespaces on top |
| Validation | Malli schemas derived from descriptor models (opt-in validation, always-on docs) |
| Build | `deps.edn` + `tools.build`, multi-module monorepo |
| v0 features | Paging, LRO, retries/backoff, logging + redaction, OpenTelemetry tracing, streaming bodies, test-proxy record/playback |
| Pilots | Key Vault Secrets, App Configuration, ARM (Resources) |

## 3. Module layout

```
cloazure/
  deps.edn                      ; aliases :dev :test :build, local/root deps between modules
  build.clj
  modules/
    core/          cloazure.core.*         ; pipeline, policies, errors, credential protocol, paging/LRO engines, context, wire serde
    http-jdk/      cloazure.http.jdk       ; java.net.http transport (default)
    identity/      cloazure.identity.*     ; credentials implementing cloazure.core.credential/TokenCredential
    identity-java/ cloazure.identity.java  ; bridge: wrap any com.azure TokenCredential (optional, heavy deps)
    descriptor/    cloazure.descriptor.*   ; load/validate descriptor JSON, resolution (classpath/cache/fetch), local tsp compile, model codec
    client/        cloazure.client         ; generic ServiceClient: invoke, ops, doc, pages/items, begin/wait; defservice
    malli/         cloazure.malli          ; descriptor -> malli schemas, validation
    otel/          cloazure.otel           ; OpenTelemetry tracing policy (optional dep)
    async/         cloazure.async          ; core.async adapter (optional dep)
    test/          cloazure.test           ; test-proxy fixtures, recorded tests helpers
  spec/descriptor/ v1.schema.json, fixtures/*.json + *.examples.edn  ; the descriptor contract (cloazure-descriptor-spec.md)
  emitter/         @cloazure/typespec-emitter (TypeScript; not published to npm in v0) -> descriptor JSON
  services/<svc>/  test-resources.bicep, live/recorded tests, recordings/ (no descriptors; those live in cloazure-descriptors)
  docs/            architecture.md, plan.md, descriptor-spec.md, adr/
```

Module dependencies (arrows point to dependencies; no cycles; only `core` may be depended on by everything):
```
http-jdk ──► core ◄── identity ◄── identity-java
             ▲  ▲
descriptor ──┘  └── otel, async
   ▲   ▲
malli  client ──► core, descriptor, http-jdk (default transport)
          ▲
         test ──► core, client
```
- `client` does not depend on `identity`. Users pass any `TokenCredential`.
- `client` depends on `malli` only optionally (dynamic `requiring-resolve`). `doc` shows descriptor types without it and Malli schemas with it.
- `identity` also depends on `http-jdk` for managed identity's default transport
  (ADR 0010); callers can inject any core `HttpClient`.

Allowed third-party deps per module:
| Module | Deps |
|---|---|
| core | `metosin/jsonista`, `org.clojure/tools.logging` |
| descriptor | core's deps, plus the JDK only |
| malli | `metosin/malli` |
| otel | `io.opentelemetry/opentelemetry-api` |
| async | `org.clojure/core.async` |
| identity-java | `com.azure/azure-identity` |
| test | none beyond the JDK and the test-proxy binary |

Adding any other dependency requires an ADR.

Each module is published to Clojars separately (e.g. `io.github.jeremymeng/cloazure-core`). This keeps heavy dependencies (MSAL4J, Java azure-identity, OTel, core.async) out of the core module and makes them opt-in.

## 4. cloazure.core

### 4.1 Request and response as data (wire level)
These maps are the **HTTP/wire level** that policies and transports see. Kebab-case model keys exist only above this layer, in the client and codec.
```clojure
{:method  :get                                            ; lower-case keyword
 :url     "https://myvault.vault.azure.net/secrets/foo"   ; fully built by the client
 :query   {"api-version" "7.5"}                           ; string keys; values String or vector of String
 :headers {"accept" "application/json"}                   ; lower-case string names; String values
 :body    <byte[] | String | InputStream | (fn [] InputStream) | nil> ; a function is called once per send, so it can be replayed
 :cloazure/ctx {:cancel <CancelToken> :try-timeout-ms .. :timeout-ms .. :attempt .. :operation .. :trace-ctx .. :log-opts ..}}

{:status 200 :headers {"content-type" "..."} :body <InputStream|byte[]|nil> :request <request>}
```
Response header names are lower-case strings. Multi-valued headers are joined with `, `.

### 4.2 Transport protocol
```clojure
(defprotocol HttpClient
  (send! [this request] "Returns CompletableFuture<response>."))
```
`http-jdk` implements this with `java.net.http.HttpClient/sendAsync`. Bodies are streamed by default (`BodyHandlers/ofInputStream`). Buffering is a policy or caller choice.

### 4.3 Pipeline
A **policy** is middleware, `(fn [next] (fn [req] -> CompletableFuture<resp>))`. This is the same idea as Ring middleware, but async. The pipeline is plain data, a vector of `{:name kw :position pos :policy f}`, so users can `assoc`, remove, or reorder steps.

`:position` is `:per-call`, `:per-retry` or `:before-transport` (like .NET's `HttpPipelinePosition`). At client creation, `cloazure.core.pipeline/assemble` places each user policy from the client options in the slot its `:position` names. Within a slot, policies keep the order they were passed in. SDK policies have fixed places. The assembled vector's order is its run order. After that, `insert-before`, `insert-after`, `remove-policy` and `replace-policy` edit the vector directly, and `:position` no longer moves anything. There are no phases and no topological sort (ADR 0004).

Assembled order (a slot is skipped while its policy doesn't exist yet):
1. `user-agent` / telemetry (`azsdk-clj-<pkg>/<ver> (Clojure x; JVM y; OS)`)
2. `request-id` (x-ms-client-request-id)
3. *per-call user policies* (`:per-call`)
4. `retry` (W1.3; exponential/fixed, `retry-after` / `retry-after-ms` / `x-ms-retry-after-ms` capped at `:max-delay-ms`, replays byte[]/String/function bodies; a plain InputStream body isn't retried and the last outcome carries `:cloazure/retry-skipped :non-replayable-body`; ADR 0005)
5. `redirect` (opt-in)
6. *per-retry user policies* (`:per-retry`)
7. `auth` (W2.1; HTTPS only by default, explicit HTTP opt-in on the bearer and API-key policies; CAE claims challenge answered once and no token or key for a different origin after a redirect; ADR 0009, ADR 0034. App Configuration HMAC and SAS credentials post-v0)
8. `tracing` (W6.2, optional `otel` module via the client's `:pipeline :tracing`; one span per HTTP attempt; its operation-span policy leads the `:per-call` slot as `:tracing-operation`; ADR 0027)
9. `logging` (W1.4; one record per attempt at debug; header/query values outside the Azure allow-lists become `REDACTED`; bodies are never read; ADR 0006)
10. *before-transport user policies* (`:before-transport`)
11. transport

Helpers: `cloazure.core.future/{then, catch, all, delay}` keep policy code readable without core.async. Custom async policies follow the cancellation contract in §4.5.

### 4.4 Errors
- Descriptor calls accept statuses listed in the operation's `responses`, including declared non-2xx outcomes. Undeclared statuses **throw `ex-info`** by default. Raw `az/request` has no descriptor and treats statuses 400 and up as errors. The `ex-data` uses the standard **Cognitect anomaly vocabulary** plus Azure details:
  `{:cognitect.anomalies/category :cognitect.anomalies/not-found, :cognitect.anomalies/message "...", :status 404, :error-code "SecretNotFound", :headers {...}, :body {...}, :request-id "...", :cloazure/response <raw response>}`.
  Keywords only; no dependency on the anomalies library.
- Category mapping: 400/422 → `incorrect`, 401/403 → `forbidden`, 404 → `not-found`, 409/412 → `conflict`, 429/503 → `busy`, other 5xx → `fault`, 501 → `unsupported`, connect/DNS/timeout → `unavailable`, cancellation → `interrupted`.
- Azure JSON error bodies (including OData/ARM variants) and Storage XML `<Error>` documents are parsed into `:error-code`, `:cognitect.anomalies/message` and kebab-cased `:error`.
- `cloazure.core.errors/response->ex-info` builds it (ADR 0007). `:error-code` prefers the `x-ms-error-code` header over the body. `:body` is the decoded body (JSON or Storage XML with wire-name string keys, or text). A 401's `www-authenticate` is parsed into `:www-authenticate`. `:cloazure/retry-skipped` from the response (ADR 0005) is kept. The `ex-message` is `"HTTP <status> <error-code>: <message>"`.
- Async: the `CompletableFuture` completes exceptionally with the same `ex-info`; `deref` unwraps `ExecutionException` to the original. The core.async adapter puts the exception object on the channel, following the common `<?` convention.
- Opt-out: `{:throw? false}` per call returns error responses as data instead of throwing. It is not needed for declared outcomes. `az/exists?` returns `true` for 204 and `false` for 404 on compatible descriptor HEAD operations, and always throws for undeclared statuses ([ADR 0036](adr/0036-declared-non-2xx-responses.md)).
- Unknown names (operations, request parameters, model properties in either `:keys` mode, client, endpoint and client parameters, sub-clients and option keys) still fail as `incorrect` with their usual reason and path. When some valid names are close, the message ends with `; did you mean :get-secret?` and `ex-data` has them under `:cloazure/suggestions`. A name is close when its case-insensitive optimal-string-alignment distance is at most max(1, ⌊n/3⌋) for an unknown name of length n; only the closest names are kept (ties, at most three, sorted). Nothing is auto-corrected ([ADR 0037](adr/0037-did-you-mean-hints.md)).

### 4.5 Context, cancellation, timeouts
Per-call options live under `:cloazure/ctx`:
- `:cancel`, a `cloazure.core.cancel` token;
- `:try-timeout-ms`, a per-attempt timeout;
- `:timeout-ms`, an overall timeout.

JDK `CompletableFuture`s don't pass cancellation back to the futures they were derived from, so cancelling a returned future can't reach the HTTP request through policies that compose futures. Cancellation therefore travels in the request, as a token (like .NET's `CancellationToken`, JS's `abortSignal` and Go's `context.Context`). `cloazure.core.cancel` provides `token`, `cancel!`, `cancelled?`, `on-cancel` (returns an unregister function) and `throw-if-cancelled!`.

`build-pipeline` creates one token per call at `[:cloazure/ctx :cancel]`. It's cancelled when the caller cancels its own token from `:cloazure/ctx`, when the caller cancels the future the pipeline returned, or when `:timeout-ms` runs out. The returned future then fails at once with the cancel reason: `interrupted` for a cancel and `unavailable` for a timeout. Built-in pieces watch the token: the redirect policy stops following and the test transport aborts its pending response (W1.2). The JDK transport must abort the HTTP request (W1.1). Retry must stop sleeping and not retry (W1.3). The bearer-token policy must stop a token fetch (W2.1).

Contract for custom async policies (ADR 0004):
1. Pass the request to `next` with its `:cloazure/ctx` intact. Change the request with `assoc`/`update`; don't replace it with a new map.
2. Don't rely on cancelling the future `next` returns; the token carries cancellation.
3. Before starting your own async work (sleeping, I/O, fetching a token), call `throw-if-cancelled!` or register `on-cancel`. For work already in flight, respond to cancellation via `on-cancel` (or equivalent) by failing your future with the `interrupted` category, and unregister when done.
4. A policy that only transforms the request or response needs no cancellation code.

### 4.6 Serialization
JSON via `jsonista` (fast, Jackson-based). **Keys follow Clojure convention: unqualified kebab-case keywords** (`:display-name`, `:content-type`), for both model properties and operation parameters.
- **Conversion is driven by the descriptor, not by guessing.** The emitter writes both `name` (kebab) and `wire` for every property and parameter; the runtime never converts case itself (see `cloazure-descriptor-spec.md` §1).
- **The loader builds per-model `name <-> wire` tables**, so round-trips are lossless.
- **Layering:** `cloazure.core.serde` owns wire codecs: JSON bytes ↔ string-keyed data, plus scalar encodings. `cloazure.descriptor.codec` owns descriptor-driven model mapping.
  - `cloazure.core.serde.json` (jsonista; compact, sorted keys; floats as Double or, with `{:bigdecimals? true}`, BigDecimal), `cloazure.core.serde.form` (urlencoded), `cloazure.core.serde.scalar` (one codec per descriptor §8 encoding, looked up by `[kind encoding wire-type]` or a TypeRef map) and `cloazure.core.serde.body` (reads any wire body). See ADR 0008.
- **Not converted:** dictionary/`additionalProperties` maps (tags, ARM `properties` bags without a schema, App Config labels), unknown properties not in the model, and values. These stay as string keys, so user data is never rewritten.
- **Enum values** stay as wire strings (`"Succeeded"`); optional keywordized enums can come later.
- **Escape hatch:** `:keys :wire` (client option or per-call `:opts`) returns and accepts raw wire-name keywords. `:return :raw` returns the undecoded response (see 7).
- **Unqualified, not namespaced** keys (`:display-name`, not `:keyvault.secret/display-name`), matching aws-api/most data APIs and keeping destructuring simple. Pipeline/meta keys we own use the `:cloazure/` namespace.

Also supported: descriptor-driven XML via JDK StAX (DTD and external entities disabled), binary/stream, and form encoding. XML mapping is separate from JSON and translates to the same logical wire keys; Storage header versions, metadata prefixes and fixed-width datetimes also use the descriptor ([ADR 0039](adr/0039-storage-xml.md)).

### 4.7 Paging and LRO engines
The engines live in core and **do not know about clients or descriptors' Clojure form**. Each takes:
- `send-fn`: `(fn [wire-request] -> CompletableFuture<wire-response>)`, normally the client's pipeline;
- the plain `paging` / `lro` metadata map from the descriptor (wire paths; `cloazure-descriptor-spec.md` §6–7);
- the initial wire request.

Model decoding happens in the client after the engine returns raw pages or the final response. For descriptor XML pages, the client supplies a reader that projects XML to the logical wire keys used by the engine, so item and continuation paths stay format-independent.
- **Paging** ([ADR 0023](adr/0023-paging-engine.md)): `cloazure.core.paging/pages` returns a lazy, unchunked seq of wire pages, and `page-async` returns a `CompletableFuture` of one page at a string continuation (the next link or token). The client wraps them as `az/pages`, `az/items`, `az/page-async` and `az/page-fn` (a `cloazure.async/items-chan` page supplier), decoding each page with the codec.
  - `az/pages-reducible` and `az/items-reducible` also support `into`, `transduce` and `reduce` with an initial value. They make fresh requests on each traversal and stop before the next page when the reducing function returns `reduced`.
- **LRO** ([ADR 0024](adr/0024-lro-engine.md)): `cloazure.core.lro` keeps the polling state as plain data and a `Poller` record offers `poll-async`, `wait-async`, `status`, `done?`, `result` and `resume-token`.
  - Strategies are selected from response headers: `Operation-Location`, then `Azure-AsyncOperation`, then `Location`, then status on the resource (`provisioningState`, PUT/PATCH). `final-state-via` decides where the final result comes from. A client-side `:poll` operation (e.g. Key Vault `get-deleted-secret` after `delete-secret`) covers operations that aren't LROs.
  - Poll intervals honor `retry-after-ms`, `x-ms-retry-after-ms` and `Retry-After`, defaulting to `polling.default-interval-ms`.
  - The resume token is an EDN string of the polling URLs and state (no credentials or bodies).
  - The client exposes `az/begin` (returns a poller), `az/wait` (returns the decoded result), `az/wait-async` (returns a `CompletableFuture` of the result), `az/poll!`, `az/status`, `az/done?`, `az/result` and `az/resume-token`. Cancelling the wait future or its `:cancel` token stops polling, not the operation. `lro-paging` operations page through `az/pages`/`az/items` from the final result.

## 5. cloazure.identity

The protocol lives in **core** (`cloazure.core.credential`), as in azure-core, so that `bearer-token-policy` and `client` don't depend on the identity module:
```clojure
(defprotocol TokenCredential
  (get-token [this {:keys [scopes claims tenant-id]}]   ; -> CompletableFuture<{:token String :expires-on Instant :refresh-on Instant?}>
  ))
```
- **Pure Clojure** credentials (v0): `azure-cli`, `azure-developer-cli`, `managed-identity` (IMDS, App Service, Arc, …), `workload-identity`, `chained`, and `default` (DefaultAzureCredential ordering minus deferred credentials: workload-identity → managed-identity → azure-cli → azure-developer-cli).
  - Chains continue only on credential-unavailable failures; `default` remembers the first credential that works (ADR 0018). Until `workload-identity` lands, `default` stops with `unsupported` when `AZURE_FEDERATED_TOKEN_FILE` is set instead of falling back to managed identity.
- **Deferred (post-v0):** `client-secret`, `env`, `client-certificate`, `interactive`/`device-code`. v0 has no MSAL4J dependency.
  - Adding `client-secret` later is cheap: `workload-identity` already implements the Entra `client_credentials` token-endpoint call with a `client_assertion`, so `client-secret` just swaps in `client_secret`.
  - Until then, the `identity-java` bridge covers these credentials via Java `azure-identity`.
- **Token cache** in core (`cloazure.core.credential.cache`), keyed by scopes, tenant and claims. It refreshes proactively at `refresh-on`, or 5 minutes before expiry without one, in the background while the token is still valid. It is single-flight, to avoid a thundering herd (ADR 0009).
- `identity-java` lets you use any `com.azure.core.credential.TokenCredential` (for example Java's full `DefaultAzureCredential`) as a cloazure credential.
- `bearer-token-policy` lives in core (`cloazure.core.policies.bearer-token`).
- **API keys** (ADR 0034): `cloazure.core.credential/key-credential` is a rotatable key (`update-key!`) that never prints. `cloazure.core.policies.api-key/api-key-policy` fills the `:auth` slot. It sets the named header on every attempt, follows the bearer policy's HTTPS-only rule and `:insecure-allow-credential-with-http?` opt-in, and never sends the key to a different origin. It also keeps the key out of logs, errors and the response's request copy. Only header keys are supported.

## 6. Service descriptor (the heart of the design)

One normalized JSON format that the emitter produces and the client consumes. **The normative contract is [descriptor-spec.md](descriptor-spec.md)** (v1), together with `spec/descriptor/v1.schema.json` and the fixtures in the repo. Summary:
- One file per service per api-version. Keys are kebab-case, so Clojure keywordizes them as-is.
- Top-level sections: `provenance`, `service`, `auth`, `clients` (with endpoint and client-level params), `operations` (http, params, body, responses, error, paging, lro) and `types` (models, enums).
- Every property and param carries `name` (kebab, computed by the emitter) and `wire`.
- Paging and LRO metadata use wire paths, so the core engines need no codec.

Excerpt (normalized Clojure data, with derived indexes omitted):
```clojure
{:descriptor-version 1
 :service {:id "keyvault.secrets" :api-version "7.5" :api-versions ["7.4" "7.5"]}
 :auth [{:type :oauth2 :scopes ["https://vault.azure.net/.default"]}]
 :clients {:secret-client {:endpoint {:template "{vaultBaseUrl}"
                                      :params [{:name :vault-base-url :wire "vaultBaseUrl" :in :endpoint :required true}]}
                           :params [{:name :api-version :wire "api-version" :in :query :default "7.5" :client-param true}]}}
 :operations {:get-secret {:wire "getSecret" :client :secret-client :kind :basic
                           :http {:method :get :path "/secrets/{secret-name}/{secret-version}"}
                           :params [{:name :secret-name :wire "secret-name" :in :path :required true :type {:kind :string}} ...]
                           :responses [{:status [200] :type {:kind :ref :name :SecretBundle}}]}}
 :types {:SecretBundle {:kind :model :properties [{:name :content-type :wire "contentType" ...}]}}}
```

For already available JSON, use `cloazure.descriptor.load/from-file`,
`from-resource` (a named classpath resource), or `from-string`. They check
the descriptor version and semantic relationships before returning the
descriptor. Descriptor names, identifier references and enum-like metadata
tokens become keywords. Wire names, wire paths, enum values and literal
parameter data do not; unknown descriptor fields are discarded.

Look up operations and types directly in `:operations` and `:types`.
`:cloazure/index` holds `:model-fields` (name/wire tables and prepared codec
lookups), `:operation-params`
(resolved parameters by name, name/wire tables, and per-response header
tables), and `:client-tree` (root names and children by parent name).
Reverse operation lookups are scoped by parameter location; reverse header
lookups use lowercase wire names. See [ADR 0016](adr/0016-descriptor-loader-index.md)
for the loader decisions and how they relate to generated SDKs.

`cloazure.descriptor.codec` maps request maps to wire parts
(`encode-request`: expanded endpoint and percent-encoded path, query,
lower-case headers and body) and wire responses to results with section 10
metadata (`decode-response`); `encode-value`, `decode-value` and
`decode-body` work on a single TypeRef. The client joins the endpoint and
path into the URL. See [ADR 0019](adr/0019-model-codec.md).

### Source
TypeSpec is the only input. Services without TypeSpec are out of scope.

| Source | How | When |
|---|---|---|
| **TypeSpec** | `@cloazure/typespec-emitter`, a TS emitter built on `@azure-tools/typespec-client-generator-core` (TCGC), compiles `.tsp` into descriptor JSON | Every service that has TypeSpec. Best fidelity: client hierarchy, client names, paging/LRO, versioning, access/usage. |

Compilation normally runs **ahead of time in CI**, not in the user's app (see 6.1). At runtime the client only reads descriptor JSON, so apps never need Node.

### 6.1 Generated descriptor repo: `jeremymeng/cloazure-descriptors`
A separate repo holding the generated descriptors, so pinned outputs are reviewed, versioned and reused rather than recompiled by every user.

```
cloazure-descriptors/
  manifest.edn            ; which services/versions to generate, and from where
  tspconfig.yaml          ; shared, emitter-agnostic settings (ADR 0014)
  package.json            ; pinned TypeSpec toolchain + package-lock.json, like the SDK repos' eng/emitter-package.json (ADR 0014)
  keyvault.secrets/client.tsp   ; per-service overlay: the compile entrypoint (ADR 0014)
  toolchain/              ; emitter.edn: cloazure repo + pinned commit of emitter/ (built in CI; not on npm)
  descriptors/
    keyvault.secrets/7.5.json
    keyvault.secrets/7.6.json
    appconfig/2024-09-01.json
    arm.resources/2024-03-01.json
  index.json              ; catalog: service -> api-versions -> file, sha256
```

`manifest.edn` entry:
```clojure
{:id "keyvault.secrets"
 :source :typespec
 :spec {:repo "Azure/azure-rest-api-specs"
        :commit "4d1c0f5e..."                        ; full SHA
        :directory "specification/keyvault/data-plane/Secrets"}
 :resource-provider-namespace "Microsoft.KeyVault"  ; data plane only; ARM uses @armProviderNamespace (ADR 0028)
 :api-versions ["7.5" "7.6"]}                       ; TypeSpec @versioned: one descriptor per version
```

**Client customizations** live here, never in `azure-rest-api-specs` ([ADR 0014](adr/0014-client-customization-overlays.md)). Every service has an overlay `<id>/client.tsp`, even if it is only one import line. The overlay imports the spec's `client.tsp` (or `main.tsp` if the spec has none) and adds TCGC augment decorators scoped to `"clojure"`, such as `@@clientName(KeyVault.getSecrets, "list-secrets", "clojure")` or `@@access(..., "clojure")`. The overlay is always the compile entrypoint. Unscoped customizations in the spec still apply; ones scoped to other languages don't. The compiler checks overlays, so stale ones fail. The manifest stays the service index, and the overlay holds only TypeSpec.

Generation (GitHub Actions):
- Run `npm ci` at the repo root: `package.json` and `package-lock.json` pin `@typespec/compiler`, `typespec-azure-core`, TCGC and the other libraries, the way each Azure SDK repo pins them in `eng/emitter-package.json`. Build our emitter from `jeremymeng/cloazure` at the commit pinned in `toolchain/emitter.edn` and install its packed tarball into the same `node_modules`. Sparse-check out the spec directory at the SHA into `.specs/` (gitignored; cone mode, blobless, depth 1). Nothing is installed inside `.specs/`: library imports from the overlay and the spec files walk up to the root `node_modules`. Then run `tsp compile <id>/client.tsp --config tspconfig.yaml --emit @cloazure/typespec-emitter --option api-version=<v>`, with the other emitter options taken from the manifest. The spec's `tspconfig.yaml` and the specs repo's own (pnpm) toolchain are not used. This layout is the initial approach: W3b.1 validates it in CI before it becomes a requirement. See ADR 0014 for import resolution.
- CI fails when a manifest entry and an overlay don't match. It only warns (never fails) when an overlay imports `main.tsp` but the spec now has a `client.tsp`.
  - One pinned toolchain, not one per spec commit (ADR 0014 decision 4): a spec that needs a newer library fails to compile, and the fix is a toolchain bump PR that regenerates every service. Our emitter declares TCGC and the compiler as **peer dependencies with a supported range**, so `npm ci` fails clearly if the pinned toolchain falls outside it.
- Output is deterministic (sorted keys, no timestamps), so a PR diff *is* the API diff.
- Each descriptor embeds `provenance` (spec repo/commit/directory, compiler/TCGC/emitter versions) and `descriptor-version`; content hashes live in `index.json`. Each descriptor will also record its overlay's path and git blob SHA (ADR 0014 decision 7; a W3.2 schema change that W3b.1 fills). The descriptors commit is not written into descriptors; it comes from the tag or SHA the runtime resolves (6.2), so unchanged descriptors stay byte-identical across commits.
- Triggers: manifest or overlay PRs regenerate the affected services; bumping `toolchain/emitter.edn` or the toolchain lockfile regenerates everything in one PR; a scheduled job looks for new api-versions or newer spec commits and opens bump PRs.
- Releases are git tags (e.g. `2026.12.0`). Publishing each service as a small Clojars jar (`cloazure-descriptors/keyvault.secrets`) is a later option.

So descriptors are as static as you expect: they change only when we bump a spec SHA, add an api-version, change an overlay, or release the emitter.

### 6.2 Runtime resolution
`cloazure.descriptor/load-descriptor` takes **one map argument**:
```clojure
(require '[cloazure.descriptor :as descriptor])
(descriptor/load-descriptor {:service "keyvault.secrets" :api-version "7.5"
                             :ref "2026.12.0"})    ; tag, branch or SHA
```
First hit wins:
1. **Classpath** `cloazure/descriptors/<service>/<api-version>.json`: from a descriptor jar or `prefetch` into `resources/`. Production path. It wins whatever `:ref` says.
2. **Local cache** `~/.cloazure/cache/descriptors/<owner>_<repo>/<commit>/...`: immutable per commit. Tags are resolved to a SHA once and recorded; branches are re-resolved on every load while fetching is allowed. Refs are resolved from git's smart-HTTP ref advertisement, so neither git nor the GitHub REST API is needed.
3. **Fetch** raw from `cloazure-descriptors` at the commit (`GITHUB_TOKEN` honored for GitHub; a mirror from `:mirror-url` or `CLOAZURE_DESCRIPTORS_MIRROR` serves `<mirror>/<commit>/<path>` and never receives the token). Cached and fetched files are verified against `index.json` hashes on every read. `{:fetch? false}` / `CLOAZURE_OFFLINE=1` turns a miss into an error.

The result carries `:cloazure.descriptor/resolution` (`:from`, `:ref`, `:commit`, `:sha256`). `clj -T:cloazure prefetch` (`cloazure.descriptor.prefetch`) reads a project `cloazure.edn` (services + ref) and bakes them into `resources/`. See [ADR 0031](adr/0031-runtime-descriptor-resolution.md).

### 6.3 Direct `.tsp` loading (dev / unreleased specs)
For specs not in the descriptor repo yet (a spec PR branch, a private spec, local edits), load TypeSpec directly. The same emitter and pipeline run locally; this path needs Node:
```clojure
(descriptor/load-descriptor {:source :typespec :path "../azure-rest-api-specs/specification/keyvault/data-plane/Secrets"
                             :api-version "7.6-preview"})
(descriptor/load-descriptor {:source :typespec :spec {:commit "..." :directory "specification/..."} :api-version "..."})
```
The toolchain is the one cloazure-descriptors pins (6.1), never the specs repo's: its `package.json` and `package-lock.json` are fetched at the resolved ref into `~/.cloazure/cache/toolchain/<key>/` (key = lockfile hash and emitter commit), installed with `npm ci` together with the emitter tarball, and reused. A `:spec` is sparse-cloned into `<toolchain>/specs/<sha>/` so its library imports walk up to that `node_modules`. A `:path` inside a cloazure-descriptors checkout compiles in place with that checkout's own root install; any other `:path` is copied into `<toolchain>/specs/path-<content-hash>/` first, so a `node_modules` in the user's checkout is never picked up. Results are cached by (spec content hash or SHA, toolchain key, api-version). Production code should use 6.2. The given entrypoint is compiled as-is; no overlay is looked up automatically. A bare spec directory gets no cloazure-descriptors overlay, so names can differ from released descriptors; point `:path` at an overlay in a cloazure-descriptors checkout to reproduce them (ADR 0014).

`cloazure.descriptor.typespec/load-descriptor` implements this (W3.6; [ADR 0022](adr/0022-local-typespec-loading.md)). `:ref` picks the cloazure-descriptors tag, branch or full commit SHA whose toolchain is used. It defaults to `default-ref`. A tag or branch is resolved to its commit with `git ls-remote` on every load, and everything is cached by that commit, so a ref that moves is never served stale. That repo uses SHA-256 object ids, so SHAs may have 40 or 64 hex digits. The emitter tarball for the commit in `toolchain/emitter.edn` is downloaded from a cloazure-descriptors release, directly from `releases/download/<tag>/` for a tag ref. It is verified against the `:sha256` pinned in `emitter.edn`; releases that predate that field are verified against the sha256 in their release notes. Without a release for the emitter commit, loading fails unless `:build-emitter? true` asks to build it from source. Node.js 22+ (the pinned `@typespec/compiler`'s minimum) is required. An overlay `<id>/client.tsp` in a checkout takes its service id and spec provenance from `manifest.edn`, so it compiles to the released descriptor. A `:path` outside a checkout has no commit: its descriptor records `spec-repo` `local` and the all-zero `spec-commit`, and `load-descriptor` reports its content hash as `sha256:<hex>` in `:cloazure.descriptor/typespec`, together with the ref and resolved descriptors commit. The overlay's manifest entry also supplies its `:resource-provider-namespace`; any other data-plane source needs the `:resource-provider-namespace` option or a clojure-scoped `@clientOption` in its TypeSpec, while an ARM spec takes it from `@armProviderNamespace` ([ADR 0028](adr/0028-descriptor-resource-provider-namespace.md)).

## 7. cloazure.client — the generic ServiceClient

The client has two layers ([ADR 0021](adr/0021-generic-client.md)). A descriptor is optional.

**Base layer (no descriptor).** A REST/HTTP client with the standard Azure pipeline (section 4.3: telemetry, request id, retry, optional redirects, bearer auth, logging, custom policies, any transport). `request` / `request-async` send raw requests, like JS `@azure-rest/core-client`, Python `PipelineClient.send_request` or .NET/Java protocol methods:
```clojure
(require '[cloazure.client :as az] '[cloazure.identity :as id])

(def arm (az/client {:endpoint    "https://management.azure.com"
                     :credential  (id/default-credential)
                     :scopes      ["https://management.azure.com/.default"]
                     :api-version "2022-12-01"}))          ; added to requests that don't set it

(az/request arm {:method :get :path "/subscriptions"})     ; => {"value" [...]}, string keys
(az/request-async arm {:method :put :path "/subscriptions/.../resourcegroups/demo"
                       :body {:location "westus"}})        ; CompletableFuture; maps/vectors sent as JSON
```
A request is `{:method :path|:url :query :headers :body :opts}`. `:path` (sent as given) is joined to `:endpoint`; `:url` is absolute. Map and vector bodies are JSON-encoded with string keys and `content-type: application/json`; bytes, String, InputStream and stream-function bodies are sent as-is. A status below 400 is success. JSON responses decode with string keys (no kebab mapping, since there is no schema), text and XML to a String, anything else to bytes; map and vector results carry `:cloazure/response` metadata. A status of 400 or more throws the section 4.4 ex-info.

**Descriptor layer.** With `:descriptor` (or `az/with-descriptor` on a base client) the client also gets operations, encoded and decoded by the codec and sent through the same pipeline and request path:
```clojure
(def kv (az/client {:descriptor  (descriptor/load-descriptor {:service "keyvault.secrets" :api-version "7.5"})
                    :endpoint    {:vault-base-url "https://myvault.vault.azure.net"}  ; or a string for a one-parameter template
                    :credential  (id/default-credential)                              ; scopes come from the descriptor's auth
                    :pipeline    {:retry {:max-retries 5}}}))

(az/ops kv)                                   ; => [:get-secret :set-secret ...]
(az/sub-clients kv)                           ; => descendant group names
(az/doc kv :get-secret)                        ; docs + param/result types as data, plus :malli request/result forms with cloazure.malli
(az/example kv :set-secret)                   ; synthetic request map, with cloazure.malli and test.check
(az/invoke kv {:op :get-secret :request {:secret-name "foo"}})       ; sync, throws on error
(az/invoke-async kv {:op :get-secret :request {...}})              ; CompletableFuture
(az/items kv {:op :get-secrets})                                     ; lazy seq via paging (W4.1)
(-> (az/begin kv {:op :delete-secret :request {...}
                  :poll {:op :get-deleted-secret :request {...}}})
    az/wait)                                                         ; decoded LRO result
(az/invoke kv {:op :get-secret :request {...} :opts {:return :response}})
```
An operation succeeds only on a status its descriptor declares; any other status, including an undeclared 2xx, throws. Client parameters come from the request map, then `:params`/`:endpoint` (or `:api-version`), then the descriptor default. There is no implicit credential: an oauth2-only descriptor needs `:credential`, and the base layer needs `:scopes` with a credential. For a descriptor that declares a header API key, `:credential` may be a `cloazure.core.credential/key-credential`. The credential type selects the scheme when both are declared, and `:api-key-header` overrides the descriptor's header name (ADR 0034). Pipeline defaults are retry and logging on, redirects and tracing off, and a shared JDK transport.

Invocation map: `{:op kw, :request map, :opts map}`. `:opts` is the only place for per-call options, and client-level defaults use the same keys under `(az/client {... :opts {...}})`. Raw requests take the same `:opts`, except `:keys` and `:validate`.

The `-async` suffix denotes a `CompletableFuture` variant. Use `az/await`
to get its value or rethrow the original `ex-info`. Reserve `!` for local
state changes: `poll!` advances a poller, `cancel!` changes a token, and
`intern-ops!` mutates a namespace. A remote write alone does not add `!`.

| Opt | Values (default first) | Meaning |
|---|---|---|
| `:return` | `:body`, `:response`, `:raw` | `:body`: decoded result, with response info in metadata (descriptor spec §10). `:response`: `{:status :headers :body <decoded>}`. `:raw`: the undecoded wire response, with the body as an `InputStream`. |
| `:throw?` | `true`, `false` | `false` returns `{:status :headers :body :cloazure/error}` for error statuses instead of throwing: `:body` is decoded by the operation's error type (string-keyed JSON for raw requests) and `:cloazure/error` is the ex-data that would have been thrown. Implies `:return :response`. |
| `:keys` | `:kebab`, `:wire` | Key style for request and result maps. |
| `:validate` | `nil`, `:request`, `:response`, `:both` | Checks the request map and/or the decoded result against the operation's Malli schemas. Requires `cloazure.malli` (`cloazure.malli/validate!`, ADR 0025); otherwise `unsupported`. An invalid request is `incorrect`, an invalid result `fault`. |
| `:timeout-ms`, `:try-timeout-ms`, `:cancel` | | Copied into `:cloazure/ctx`. Cancelling the future from `invoke-async`/`request-async` also cancels the call. |
| `:headers` | map | Extra wire headers, e.g. `if-match`. They replace encoded headers of the same name. |

### Optional function namespaces
```clojure
(az/defservice kv-ops kv)          ; macro, at load time: interns kv-ops/get-secret etc. with docstrings + :malli/schema
(kv-ops/get-secret {:secret-name "foo"})
```
Generated vars are thin wrappers around `invoke`: `(f)` sends `{}`, and `(f request)` and `(f request opts)` send an explicit request. Sibling namespaces hold the other wrappers: `kv-ops.async` (`invoke-async`, every operation), `kv-ops.pages` and `kv-ops.items` (paging operations), and `kv-ops.begin` and `kv-ops.begin-async` (LROs). They are named so that they can't collide with operation names, and `:wrappers` selects which kinds are generated. With `{:client-arg? true}` they take the client first instead of closing over one, in every wrapper namespace: `(f client)`, `(f client request)` and `(f client request opts)`. Names are kebab-cased from operation ids. Docstrings come from `:docs`, and `:malli/schema` is attached when `cloazure.malli/operation-schemas` resolves ([ADR 0026](adr/0026-defservice-and-sub-client.md)).

For IDE completion and arity linting, customers can run the experimental, opt-in `cloazure.descriptor.facade.alpha` tool in their own projects. Following the `.alpha` convention, that namespace may change or be removed, and a stable version would get a new namespace. It verifies a pinned descriptor against the release index and writes ordinary `.clj` namespaces with the same client-first arities, which they commit and regenerate when the pin changes. cloazure does not publish or maintain generated facades. Requiring that source does not load the descriptor or construct a client. The wrappers delegate to `invoke`, or to `items` and `pages` for declared paging; the supplied client still owns the real operation contract and execution. Each file records its pin and an output `:format-version`, which identifies the format; while the tool is alpha, the format and generator may change. The repository's only generated output is a golden test fixture under `modules/client/test`. See the [client README](../modules/client/README.md#static-operation-facades-alpha) and [ADR 0040](adr/0040-static-operation-facades.md).

The optional core.async module integrates through client-side callables
([ADR 0017's amendment](adr/0017-core-async-adapters.md#amendment-descriptor-client-bridges-2026-12-12)):
`(async/invoke-chan (az/invoke-fn kv) invocation)` and
`(async/items-chan (az/page-fn kv invocation) request)`. Put the shared cancel
token at `[:cloazure/ctx :cancel]` on the adapter request; each bridge copies
it into the client's `:opts :cancel`, overriding an invocation token.
Other client options belong in `:opts`, not the adapter context.
Neither core.async nor the async module is a dependency of client, and
the async module does not depend on client. Errors remain exception values
on the channel (`async/<?` and `async/<??` take and rethrow them), a nil
success such as a 204 arrives as `:cloazure.async/nil`, and closing a
channel does not cancel the call. Item streams park in a `go` block rather
than holding a thread ([ADR 0017's parked-adapter amendment](adr/0017-core-async-adapters.md#amendment-parked-adapters-and-rethrowing-takes-2026-12-15)).
LRO channel adapters are not provided.

### Client hierarchy
TypeSpec services may have sub-clients (operation groups). Each operation records its `client` (descriptor spec §3). `(az/sub-client kv :secret-client)` narrows `ops` to that client's own operations and its sub-clients', sharing the parent's pipeline and client params (ADR 0026). For ARM, client params such as the subscription id can be bound once with `(az/with-defaults client {:subscription-id ...})`.

### Customization layers
Shared API-surface fixes (names, access, client layout) are TCGC decorators in the service's cloazure-descriptors overlay (6.1, [ADR 0014](adr/0014-client-customization-overlays.md)). Per-application overrides such as aliases, hidden operations and default parameters are Clojure data applied at runtime, alongside `with-defaults` (W5.4) and `defservice` (W6.1); they never rewrite descriptors. Post-emit patching of descriptor JSON is rejected: it isn't validated against the spec and breaks silently when the spec changes.

## 8. Validation (cloazure.malli)
- Malli schemas are derived from descriptor `:types` ([ADR 0025](adr/0025-malli-schemas.md)). Each operation gets a closed `[:map ...]` request schema, keyed as the codec keys requests, and a result schema for its decoded body. `(cloazure.malli/operation-schemas descriptor op {:keys :kebab})` returns `{:request <Schema> :result <Schema>}`; it is the provider for `doc` and `defservice`'s `:malli/schema` metadata.
- Schemas describe the Clojure values of descriptor spec §8. Descriptor types sit in a local registry keyed `:<service-id>/<TypeName>`, and scalars are `:cloazure/*` value schemas (`cloazure.malli/registry`), so `m/form` is plain data. Request schemas make read-only and required constant properties optional and accept string or unqualified keyword keys in dictionaries and `unknown` data, as the encoder does; result schemas require every required property and take string keys only.
- `:validate :request | :response | :both | nil` (default `nil`). Invalid requests throw `incorrect`, invalid results `fault`; the ex-data lists `{:in :message}` errors without values. With `cloazure.malli` on the classpath, `doc` shows the schema forms. Malli generators (with `org.clojure/test.check`) make test data that round-trips through the codec.
- `az/example` resolves an optional Malli provider and generates a request map from the operation's request schema in the client's key style and sub-client scope. It validates and encodes the map without sending it. `{:seed 42 :size 6}` are the defaults; optional fields may appear, while bound parameters and descriptor defaults are left to the client and codec. Missing `cloazure.malli` or `org.clojure/test.check` throws `incorrect`. See [ADR 0032](adr/0032-request-examples.md) for the generation and request-only decisions.

## 9. Observability
- **Logging** via `clojure.tools.logging`. Headers and query params use an allow-list (others are redacted); bodies are off by default. Records include the retry attempt number (`[:cloazure/ctx :attempt]`, 1-based, set by retry). Creating a logging policy also installs a handler that logs `on-cancel` callback exceptions at warning level, unless a handler is already set (ADR 0006).
- **Tracing**: the `otel` module adds a span per operation (`azure.resource_provider.namespace`, `azure.client.request.id`) and per HTTP attempt (`http.request.method`, `server.address`, `http.response.status_code`, …), and propagates W3C `traceparent`. It uses the OTel API only, so the user supplies the SDK. It is opt-in: `(az/client {... :pipeline {:tracing (otel/tracing)}})`. Descriptor calls carry `[:cloazure/ctx :operation] {:service :client :op}`, which names the INTERNAL operation span `<client>.<op>`, plus the descriptor's `:resource-provider-namespace` for `azure.resource_provider.namespace`; the `:namespace` tracing option overrides it ([ADR 0028](adr/0028-descriptor-resource-provider-namespace.md)). The span's OTel `Context` goes on in `[:cloazure/ctx :trace-ctx]`, so attempt spans on retry threads are its children ([ADR 0027](adr/0027-otel-tracing.md)).

## 10. Testing strategy — live first
**Live tests are the primary signal.** They are end-to-end: real TLS, real auth, real service behavior. They are the only tests that prove the emitter → descriptor → codec → pipeline → Azure chain actually works. A green unit suite with no live run proves little for an SDK whose correctness depends on matching real services.

| Tier | Metadata | Role | Needs | Runs in |
|---|---|---|---|---|
| **Live** | `^:live` | **Primary acceptance gate** for anything that talks to Azure | Azure resources + a credential | by agents before every PR touching Azure-facing code; nightly in CI (W5.5); on demand via a PR label |
| Recorded | `^:recorded` | Fast CI replay of live tests. Never a substitute: each recorded test *is* a live test run in playback mode | test-proxy playback + recordings in `services/<svc>/recordings/` | every PR |
| Unit | (none) | Supporting. Pure logic (naming, codecs, pipeline order) and conditions that can't be triggered live on demand (503/429 retries, timeouts, cancellation, CAE challenges, IMDS/App Service/Arc shapes) | stub transport `cloazure.core.test-transport`, fixtures, emitter goldens | every PR on JDK 17/21/25 |

**Rules**
- An Azure-facing feature without a `^:live` test is not done. Each pilot has a `live-coverage.edn` that lists its in-scope ops, and CI fails if any op has no live test.
- Recordings are regenerated only from live runs. Hand-editing recordings is not allowed except via sanitizers.
- When a live test and a unit test disagree about service behavior, the live test wins. Fix the code and the unit test.
- Malli `:validate :both` is on in live suites, so drift between spec, descriptor and the real service surfaces as failures.
- A red nightly live run blocks releases. Until the nightly workflow (W5.5) exists, the local pre-release live gate (`clojure -M:live-gate --jars <version>`, run once on the `main` commit to be tagged: representative live tests for ARM Resources, Key Vault Secrets and Content Safety in parallel, plus a cleanup check; `--full` runs every live suite) must pass before a release ([ADR 0038](adr/0038-release-versioning.md)).

**Details**
- **Recorded**: `cloazure.test` integrates the Azure SDK **test-proxy**. It handles start/stop and sets the `x-recording-id` / `x-recording-mode` headers via a policy. Sanitizers scrub vault names, tokens, subscription ids and secrets. Recordings are committed to this repo (no assets repo in v0).
- **Live testing by agents:**
  - Agents run live tests with `azure-cli` credentials (`az` CLI or Azure PowerShell login on the machine).
  - If no valid login exists, or a resource needs interactive consent, the agent **stops and asks the user** to run `az login`. Agents never handle secrets or create service principals.
  - Resources are deployed from `services/<svc>/test-resources.bicep` into a resource group named `cloazure-test-<svc>-<short-id>` and deleted afterward (`az group delete --no-wait`).
- **Live in CI:** a nightly GitHub Actions workflow with OIDC federated credentials (H3, W5.5), required for v0. It follows the first alpha; until then the local live gate runs before each release (ADR 0038).

## 11. Risks and open questions
1. **Descriptor fidelity vs TCGC churn.** Owning an emitter means keeping up with TCGC. Mitigation: version the descriptor format; TCGC as a peer-dependency range; CI in `cloazure-descriptors` regenerates everything on emitter release so breakage shows up as a reviewed diff.
2. ~~**Swagger quirks.**~~ **Decided:** no OpenAPI/Swagger input; TypeSpec only. Services without TypeSpec are unsupported.
3. ~~**Keyword vs string keys and casing.**~~ **Decided:** kebab-case keywords via descriptor-driven mapping; dictionary keys stay strings; `{:keys :wire}` escape hatch (see Serialization).
4. ~~**Throw vs return anomalies.**~~ **Decided:** throw `ex-info` whose `ex-data` carries Cognitect anomaly categories; `{:throw? false}` opt-out (see Errors).
5. ~~**Descriptor distribution.**~~ **Decided:** TypeSpec only, pre-generated into a `cloazure-descriptors` repo from pinned spec SHAs; runtime reads JSON only (classpath → cache → fetch); direct `.tsp` compile for dev. Repo name: `cloazure-descriptors`.
6. ~~**App Configuration HMAC auth.**~~ **Deferred:** v0 uses Entra ID only (audience `https://azconfig.io/.default`, per-cloud). Post-v0: connection-string parsing + an HMAC-SHA256 signing policy placed after `retry` so every attempt is re-signed.
7. **Naming / branding.** **Decided:** `cloazure`; Clojars group `io.github.jeremymeng`. Namespaces are `cloazure.*`, independent of the group id.
8. **Managed identity verification.** IMDS, App Service and Arc can only be tested live on those hosts. In v0 they are verified with stub-transport tests against documented request/response shapes; live verification is optional and human-owned.

## 12. Engineering conventions (for every work item)
**Code**
- Clojure 1.12+, JDK 17+. Every namespace starts with `(set! *warn-on-reflection* true)`, and reflection warnings in `src/` fail CI.
- The JVM is the only runtime, so every namespace is `.clj` and reader conditionals aren't used.
- Public vars have docstrings. Implementation details go in `*.impl.*` namespaces or `defn-`. No `def`-level side effects such as threads, clients or I/O at load time.
- Async code returns `CompletableFuture`. It never blocks inside a policy, and uses `cloazure.core.future` helpers. Sync wrappers deref at the outermost API only.
- Errors follow 4.4. Never throw raw Java exceptions across a public API; wrap them in `ex-info` with an anomaly category.

**Layout and tests**
- Module layout: `modules/<m>/{deps.edn,src,test,resources}`. Namespaces are `cloazure.<module>.*` (core: `cloazure.core.*`).
- Tests live in `modules/<m>/test/cloazure/..._test.clj(c)` and run under kaocha with tiers per section 10.

**Gates**
- `clj-kondo --lint` with zero warnings.
- `cljfmt check`.
- `clojure -M:test` (unit + recorded) green.
- **For Azure-facing changes, `clojure -M:test --focus-meta :live` for the affected modules and services is green against real Azure. This is the primary gate (A§10).**
- The emitter additionally runs `npm test` and `npm run lint`.

**Process**
- One work item is one branch and one PR, linked to its GitHub issue. Stay inside the files the work item owns (plan "Owns" column).
- **Contracts** are the descriptor spec/schema/fixtures, the protocols (`HttpClient`, `TokenCredential`), the wire request/response maps, the policy shape, the `ex-data` shape and the invocation/opts map. They change only through a PR that updates the docs, fixtures and an ADR together, and is flagged to the coordinator. Anyone else who needs a contract change stops and reports back instead of working around it.
- New third-party dependencies need an ADR (see the allowed-deps table in section 3).
