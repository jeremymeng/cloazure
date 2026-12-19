# cloazure — Implementation Plan (work items)

Design: `cloazure-architecture.md` (cited as **A§n**). Descriptor contract: `cloazure-descriptor-spec.md` (**D§n**). Conventions that apply to every item: A§12.

## How to hand off a work item
**Kickoff prompt.** Give the agent:
1. the GitHub issue (created in W0.2), which copies the row and acceptance criteria below;
2. the three docs from the repo's `docs/`;
3. the Contracts rule from A§12.

**Agent rules.**
- Work only inside the item's **Owns** paths. If you need another item's API, use the already-merged code or the contract docs; never edit another item's files.
- If a contract is wrong or missing, stop and report back. Don't work around it.
- Live Azure steps (A§10): use the existing `az` / Azure PowerShell login. If none exists, ask the user to run `az login`.
- **Done means live.** Any item whose code talks to Azure is done only when its `^:live` acceptance tests pass against real Azure (A§10). Unit/stub tests support an item but never complete one on their own. After the live run, post a short summary comment on the issue: tests run, resource group used, pass/fail. Then open the PR, linked to the issue, and list anything deferred in the PR description.

**Owners.**
- **Agent**: fully automatable.
- **Agent+U**: automatable, but needs the user once (interactive `az login`, repo creation approval).
- **Human**: account or secret setup only the user can do.

**Parallelism.** Items with satisfied dependencies can run at the same time; their Owns paths don't overlap. Critical path: W0.1 → WC.1 → W1.2 → W3.5 → W4.1/W4.2 → W5.2–5.4.

## Human items
| ID | Item | Needed by |
|---|---|---|
| H1 | Approve creation of `jeremymeng/cloazure` and `jeremymeng/cloazure-descriptors` (an agent runs `gh repo create`). | W0.1, W3b.1 |
| H2 | Provide an Azure subscription for tests. Be available for `az login` when an agent asks. | W2.2, W3.5 exit, W5.x |
| H3 | OIDC federated credential + repo secrets for the nightly live-test CI workflow (**required for v0**). | W2.4 live, W5.5 |
| H4 | Clojars account, `io.github.jeremymeng` group verification, deploy token as a repo secret. | W7.1 |
| H5 | Review and merge contract PRs (WC.1, WC.2) and ADRs. | gate for phases 1–3 |

## Phase 0 — Scaffold
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| W0.1 | Repo scaffold | Agent+U | H1 | repo root, `modules/*/deps.edn` skeletons, `.github/`, `docs/` |
| W0.2 | GitHub issues for every work item | Agent | W0.1 | GitHub issues and labels only |

- **W0.1 deliverables.**
  - Layout per A§3, with an empty `src/test` and a smoke test per module, plus the `emitter/` npm skeleton (TypeScript, vitest, eslint).
  - Root `deps.edn` with aliases `:dev`, `:test` (kaocha with `:unit`/`:recorded`/`:live` focus metadata), `:build` (tools.build: `jar`, `install`, `deploy` per module) and `:lint`.
  - CI: lint, cljfmt and unit+recorded tests on JDK 17/21; emitter `npm test`.
  - README, MIT LICENSE, CONTRIBUTING (= A§12), `docs/` (copies of the three docs), and `docs/adr/0001-decisions.md` (the A§2 table plus A§11 decisions).
  - Acceptance: CI green on `main`; `clojure -M:test`, `clojure -M:lint` and `clojure -T:build jar :module core` succeed locally.
- **W0.2 deliverables.**
  - One issue per W*/H* item: title `[W1.3] Retry policy`, the body copied from this plan (deliverables, acceptance, Owns, deps), and labels `phase:N`, `owner:agent|agent+u|human`, `area:<module>`.
  - Dependencies expressed as GitHub sub-issues/"blocked by" links. A pinned tracking issue holds the graph.
  - Acceptance: every row has an issue, and every dependency is linked.

## Contracts — must merge before dependent phases (review: H5)
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| WC.1 | Core contracts as code | Agent | W0.1 | `modules/core/src/cloazure/core/{protocols,credential,anomaly}.clj`, `future.clj`, `docs/adr/0002-core-contracts.md` |
| WC.2 | Descriptor v1 schema + fixtures | Agent | W0.1 | `spec/descriptor/**`, `docs/descriptor-spec.md` |

- **WC.1 deliverables.**
  - `HttpClient` protocol (A§4.2) and `TokenCredential` protocol (A§5), with docstrings.
  - Wire request/response maps (A§4.1) documented as docstring + a malli-free predicate `valid-request?` for tests.
  - Policy shape and the pipeline entry map `{:name :position :policy}` (A§4.3).
  - The `ex-data` shape, plus category constants and `status->category` (A§4.4).
  - `cloazure.core.future`: `then`, `catch`, `all`, `delay`, `timeout`, `completed`, `failed`, `deref-unwrapped`.
  - Acceptance: unit tests for `status->category`, the future helpers and `deref-unwrapped` (unwraps `ExecutionException`/`CompletionException` to the original `ex-info`).
- **WC.2 deliverables.**
  - `spec/descriptor/v1.schema.json`.
  - All fixtures + `*.examples.edn` per D§11.
  - A schema-validation test on both sides: a Node script using ajv, and a JVM test with `com.networknt/json-schema-validator`, test scope only.
  - Acceptance: every fixture validates; every D§ construct appears in at least one fixture (checklist in the PR).

## Phase 1 — Core pipeline + transport (deps: WC.1)
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| W1.1 | JDK transport | Agent | WC.1 | `modules/http-jdk/**` |
| W1.2 | Pipeline + basic policies + stub transport | Agent | WC.1 | `core/src/cloazure/core/{pipeline,policies/request_id,policies/user_agent,policies/redirect,test_transport}.clj*` |
| W1.3 | Retry policy | Agent | W1.2 | `core/.../policies/retry.clj*` |
| W1.4 | Logging + redaction policy | Agent | W1.2 | `core/.../policies/logging.clj*` |
| W1.5 | Error construction + Azure error body parsing | Agent | WC.1 | `core/.../errors.clj*` |
| W1.6 | Wire serde | Agent | WC.1 | `core/.../serde/**` |

- **W1.1**
  - `sendAsync`; bodies as byte[]/String/InputStream in, InputStream out.
  - Connect/read timeouts, `:try-timeout-ms`, cancellation through the `[:cloazure/ctx :cancel]` token (abort the HTTP request when it's cancelled; A§4.5, ADR 0004), HTTP/1.1+2, proxy via JDK settings, lower-cased header names.
  - Acceptance: tests against a local `com.sun.net.httpserver` server cover streaming a 50 MB body without buffering, a timeout producing `:cognitect.anomalies/unavailable`, and cancellation producing `interrupted`.
- **W1.2**
  - `build-pipeline` (vector of entries → `send-fn`), with insert/remove/replace helpers by `:name`.
  - Policies: request-id, user-agent (A§4.3 format), opt-in redirect (max 3, strips `authorization` cross-host).
  - The `test-transport` stub: scripted responses, recorded requests.
  - Acceptance: order tests, per-call vs per-retry insertion, and a user-agent format test.
- **W1.3**
  - Exponential (default 3 retries, base 800 ms, max 60 s, jitter) and fixed modes.
  - Retries on 408/429/500/502/503/504 and connection errors.
  - Honors `retry-after`, `retry-after-ms` and `x-ms-retry-after-ms`.
  - Bodies: InputStream request bodies are not replayable, so the policy fails fast with an `ex-info` unless the body is a byte[]/String. *(Superseded by accepted ADR 0005: a plain InputStream is sent once and not retried, and the last outcome is annotated; `(fn [] InputStream)` bodies are replayable.)*
  - Respects the overall `:timeout-ms` and cancellation.
  - Acceptance: table-driven tests with the stub transport and a fake clock (no real sleeps over 50 ms).
- **W1.4**
  - `tools.logging` at debug; header/query allow-list (the Azure default list).
  - Redacted values become `REDACTED`; bodies are off by default.
  - Acceptance: the `authorization` header and the `sig` query param never appear in captured logs.
- **W1.5**
  - `response->ex-info`: parses `{"error":…}`, OData `{"odata.error":…}`, ARM nested `details`, and non-JSON bodies. Sets `:error-code` and `:cognitect.anomalies/message`; `:error` is kebab-cased via the generic camel→kebab of the error shape only.
  - Includes `x-ms-request-id` / `x-ms-client-request-id` as `:request-id`.
  - Acceptance: fixtures for KV, App Config and ARM error bodies.
- **W1.6**
  - jsonista JSON with string keys; form encoding.
  - Scalar codecs for every D§8 encoding (`rfc3339`, `rfc7231`, `unix-timestamp`, base64/base64url, ISO-8601 duration, seconds, milliseconds).
  - Acceptance: round-trip property tests (test.check) for each codec.
- **Phase 1 exit (Agent):**
  - **Live, unauthenticated:** through `[request-id user-agent retry logging]` → W1.1 transport against real Azure:
    1. `GET https://management.azure.com/metadata/endpoints?api-version=2022-09-01` returns 200 and decodes.
    2. `GET https://<any>.vault.azure.net/secrets?api-version=7.5` returns 401, which becomes an `ex-info` with `forbidden` and a parsed `www-authenticate`.
  - **Local:** retry-on-503 and 50 MB streaming against a local server.

## Phase 2 — Identity (deps: WC.1)
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| W2.1 | Token cache + bearer-token policy | Agent | W1.2 | `core/.../credential/cache.clj*`, `core/.../policies/bearer_token.clj*` |
| W2.2 | `azure-cli` + `azure-developer-cli` credentials | Agent+U | WC.1 | `modules/identity/src/cloazure/identity/{cli,azd}.clj` |
| W2.3 | `managed-identity` (IMDS, App Service, Arc) | Agent | W1.1 | `identity/.../managed_identity.clj` |
| W2.4 | `workload-identity` (+ shared Entra token-endpoint client) | Agent | W1.1 | `identity/.../{workload_identity,entra}.clj` |
| W2.5 | `chained` + `default` | Agent | W2.2–W2.4 | `identity/.../{chained,default}.clj`, `cloazure.identity` facade |
| W2.6 | `identity-java` bridge | Agent | WC.1 | `modules/identity-java/**` |

- **W2.1**
  - Cache keyed by scopes+tenant+claims; refresh when `refresh-on` passes or within 5 min of `expires-on`; single-flight.
  - Policy: HTTPS-only, adds `authorization: Bearer …`, handles a CAE `WWW-Authenticate` claims challenge once.
  - Acceptance:
    - concurrency test showing 100 parallel requests trigger 1 `get-token`;
    - a claims challenge retries once with claims;
    - **live:** `GET https://management.azure.com/subscriptions?api-version=2022-12-01` through the policy with the W2.2 credential returns 200 (runs once W2.2 merges).
- **W2.2**
  - Shells out to `az account get-access-token --output json` / `azd auth token --output json`, with Windows (`cmd /c`) handling, a timeout, tenant support and parsing of stderr into a helpful message.
  - Acceptance: unit tests with a fake process runner; a `^:live` test gets a token for `https://management.azure.com/.default` (asks the user to `az login` if needed).
- **W2.3**
  - Probes `IDENTITY_ENDPOINT`/`IDENTITY_HEADER` (App Service), `IMDS_ENDPOINT` (Arc, with challenge-file flow) and IMDS, each with its documented `api-version`. Supports user-assigned identity by client-id/object-id/resource-id.
  - Acceptance: stub-transport tests for each source's request/response shape (A§11.8).
- **W2.4**
  - Reads `AZURE_FEDERATED_TOKEN_FILE`, `AZURE_CLIENT_ID`, `AZURE_TENANT_ID` and `AZURE_AUTHORITY_HOST`; calls `client_credentials` with `client_assertion`.
  - The shared `entra` namespace is reused post-v0 by `client-secret`.
  - Acceptance:
    - stub-transport tests;
    - the token file is re-read on each refresh;
    - **live** in GitHub Actions via OIDC once H3 is done: the workflow gets an ARM token with `workload-identity` (GitHub OIDC token written to `AZURE_FEDERATED_TOKEN_FILE`).
- **W2.5**
  - `chained` reports aggregated errors; `default` uses the order in A§5.
  - `credential-unavailable` (an anomaly category plus a `:cloazure/credential-unavailable true` marker) moves on to the next credential; other failures stop the chain.
  - Acceptance: chain-order tests.
- **W2.6**
  - `(java-credential com.azure.core.credential.TokenCredential)` → cloazure credential.
  - Acceptance: a test with a stub Java credential.
- **Phase 2 exit (Agent+U):** `(get-token (default-credential) {:scopes ["https://vault.azure.net/.default"]})` succeeds locally via the CLI.

## Phase 3 — Emitter, descriptor runtime, generic client
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| W3.1 | Emitter: clients, operations, params, types, naming | Agent | WC.2 | `emitter/**` |
| W3.2 | Emitter: paging, LRO, multi-version, provenance, goldens | Agent | W3.1 | `emitter/**` (sequential after W3.1) |
| W3.3 | Descriptor loader + index | Agent | WC.2 | `modules/descriptor/src/cloazure/descriptor/{load,index}.clj*` |
| W3.4 | Model codec (kebab↔wire per types) | Agent | W3.3, W1.6 | `descriptor/.../codec.clj*` |
| W3.5 | Generic client: `client`, `ops`, `doc`, `invoke`, `invoke-async` | Agent+U | W3.4, W1.2, W1.5, W1.1, W2.1 | `modules/client/**` (except `defservice`) |
| W3.6 | Local `.tsp` loading | Agent | W3.2, W3.3 | `descriptor/.../typespec.clj` |
| W3.7 | Malli derivation + validation | Agent | W3.3 | `modules/malli/**` |

- **W3.1**
  - A TCGC-based emitter producing D§2–5, D§8–9.
  - Naming algorithm D§1 with collision errors; deterministic output; an `api-version` option; and a `service-id` option.
  - Client params resolve nearest-first per D§3; a sub-client param shadowing an ancestor's same-named param emits a warning, not an error.
  - Numeric TypeRefs per D§8: map the TCGC `wireType` of `duration` (`seconds`/`milliseconds`) and `datetime` (`unix-timestamp`) types to `wire-type` (`integer` or `float`); see ADR 0008.
  - Acceptance: vitest cases from small inline `.tsp` programs, including a shadowed client param that emits the warning; the output validates against `v1.schema.json`.
- **W3.2**
  - D§6–7 paging/LRO, `lro-paging`, one file per api-version, provenance.
  - LRO final state per D§7: map TypeSpec `custom-operation-reference` to `operation-location` with a warning; fail emission with a clear diagnostic on `custom-link` (a future contract extension is needed if a pilot service hits it).
  - Golden tests compile Key Vault Secrets, App Configuration and ARM Resources at pinned SHAs (recorded in `emitter/test/goldens/specs.json`) using the TypeSpec libraries pinned in `emitter/package-lock.json`, not the specs repo's toolchain (ADR 0014 decision 4).
  - Acceptance: goldens stable across two runs; schema-valid; ARM Resources includes resource-group create (LRO) and list (paging); vitest cases from inline `.tsp` programs show `custom-operation-reference` emitted as `operation-location` with a warning and `custom-link` failing with the diagnostic.
  - Follow-up from ADR 0014 decision 7 (accepted): an optional provenance field and emitter options recording the cloazure-descriptors overlay's path and git blob SHA; a contract change (schema, descriptor spec and fixtures together). The descriptors commit stays out of descriptors.
- **W3.3**
  - Loads JSON (file, classpath, string) and validates `descriptor-version`.
  - Keywordizes per A§6; builds indexes: ops by name, types by name, `name↔wire` tables per model and op, client tree.
  - Acceptance: loads every WC.2 fixture and every W3.2 golden; collision and unknown-ref tests.
- **W3.4**
  - Encode a request map → wire parts (path/query/header/body) and decode a wire body → result per D§8–10: dicts/unknown keep string keys, discriminators, nullable, spread bodies, binary, `:keys :wire`.
  - Acceptance:
    - table-driven from every `*.examples.edn`;
    - **live** (once W3.5 merges): KV `set-secret` with `tags` (dict), `content-type` and `attributes` (`unix-timestamp` datetimes), then `get-secret`; the values round-trip exactly.
- **W3.5**
  - Client construction per A§7 (endpoint template, client params, credential + scopes from `auth`, pipeline options); URL building with `allow-reserved`; the opts table A§7; response matching by status; errors via W1.5; result metadata D§10.
  - Acceptance:
    - stub-transport tests from fixture examples;
    - `^:live` Key Vault `set-secret`/`get-secret` with a descriptor from a W3.2 golden, against a vault deployed from `services/keyvault-secrets/test-resources.bicep` (the agent writes the bicep).
- **W3.6**
  - `{:source :typespec :path|:spec …}` (A§6.3), using a cloazure-pinned toolchain, never the specs repo's (ADR 0014):
    - Toolchain: fetch `package.json` and `package-lock.json` from cloazure-descriptors at the resolved ref (as descriptors are fetched in A§6.2) into `~/.cloazure/cache/toolchain/<key>/`, where `<key>` hashes the lockfile and the emitter commit. Run `npm ci` there and install the packed emitter tarball into the same `node_modules`. Reuse the directory while the key matches.
    - `:spec`: sparse-clone the spec directory at the SHA into `<toolchain>/specs/<sha>/`, so Node resolution from the entrypoint walks up to `<toolchain>/node_modules`. Nothing is installed under `specs/`.
    - `:path` inside a cloazure-descriptors checkout (an ancestor has `manifest.edn` and `package-lock.json`): compile in place; that checkout's own root `npm ci` supplies the packages, and a clear error says to run it if `node_modules` is missing.
    - Any other `:path`: copy the spec directory into `<toolchain>/specs/path-<content-hash>/` and compile the copy, so the user's checkout and any `node_modules` in it are never used. Relative imports that leave the directory fail with a missing-file error; use `:spec` or a descriptors checkout for those.
    - Run `tsp compile`; cache results by (SHA or content hash, toolchain key, api-version); clear error if Node or npm is missing. Compile the given entrypoint as-is; never look up a cloazure-descriptors overlay automatically.
  - Acceptance: a `^:integration` test (needs Node) compiles KV Secrets from a pinned SHA.
- **W3.7**
  - Malli registry from `:types`, per-op request/result schemas, `:validate` opt, and an `az/doc` enhancement via `requiring-resolve`.
  - Acceptance:
    - generated values (`malli.generator`) round-trip through the W3.4 codec for every fixture type;
    - **live:** run the pilot live suites with `:validate :both`. A schema failure on a real response is a bug in the emitter, the codec or the spec, and gets filed as an issue.

## Phase 3b — `cloazure-descriptors` (parallel with Phase 4)
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| W3b.1 | Descriptors repo + generation CI | Agent+U | W3.2, H1 | repo `jeremymeng/cloazure-descriptors` |
| W3b.2 | Runtime resolution + `prefetch` tool | Agent | W3.3 | `descriptor/.../{resolve,cache,fetch,prefetch}.clj` (prefetch ships in the jar; ADR 0031) |

- **W3b.1**
  - `manifest.edn` for the three pilots; one overlay `<id>/client.tsp` per service (the compile entrypoint, ADR 0014); a root `tspconfig.yaml`; a root `package.json` + `package-lock.json` pinning the TypeSpec toolchain; `toolchain/emitter.edn` (cloazure commit); `descriptors/**`; `index.json` with sha256.
  - Generation starts with the ADR 0014 layout: `npm ci` at the repo root, the emitter tarball installed into the same `node_modules`, and a sparse, blobless checkout of each service's spec directory into gitignored `.specs/` with nothing installed inside it. Validate this layout in CI before making it a requirement.
  - Compute each overlay's path and git blob SHA and pass them to the emitter once W3.2 adds the provenance field.
  - Onboarding tool: writes the manifest entry and a stub overlay importing the spec's `client.tsp`, or `main.tsp` if it has none.
  - Checks: fail when a manifest entry and an overlay don't match, or when an overlay's spec import isn't `<spec-directory>/{client,main}.tsp`; warn (never fail) when an overlay imports `main.tsp` but the spec has a `client.tsp` at the pinned commit.
  - Workflows: regenerate on manifest/overlay/toolchain PRs (including the lockfile), a scheduled bump check, tag releases.
  - Acceptance: tag `2026.12.0` (or the current month) exists with three services; regeneration on a no-op PR produces no diff.
- **W3b.2**
  - Classpath → cache → fetch (A§6.2), sha256 verification against `index.json`, `GITHUB_TOKEN` and a mirror base URL, `:fetch? false` / `CLOAZURE_OFFLINE`, and the `clj -T:cloazure prefetch` tool driven by `cloazure.edn`.
  - Acceptance: tests against a local HTTP server serving a fixture index; offline-mode error; tamper detection.

## Phase 4 — Paging + LRO (deps: W3.5)
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| W4.1 | Paging engine + `az/pages`, `az/items` | Agent | W3.5 | `core/.../paging.clj*`, `client/.../paging.clj` |
| W4.2 | LRO engine + `az/begin`, `az/wait`, resume tokens | Agent | W3.5 | `core/.../lro.clj*`, `client/.../lro.clj` |

- **W4.1**
  - Next-link (with reinjection and `next-link-op`) and continuation-token paging; lazy, chunk-free seqs; async per-page variant.
  - Acceptance: stub-transport tests from the `paging-*` fixtures; a `^:live` KV `get-secrets` over multiple pages (`maxresults=1`).
- **W4.2**
  - All D§7 `final-state-via` values; header-driven strategy selection; `Retry-After`; serializable resume token (EDN string); cancellation.
  - Acceptance:
    - stub tests from `lro-operation-location` and `arm-resource-group-mini`;
    - `^:live` ARM resource-group create/delete;
    - `^:live` KV `delete-secret` + `get-deleted-secret`.

## Phase 5 — Test proxy + pilots
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| W5.1 | `cloazure.test` test-proxy integration | Agent | W1.2 (can start right after Phase 1) | `modules/test/**` |
| W5.2 | Key Vault Secrets pilot tests + recordings | Agent+U | W4.1, W4.2, W5.1 | `services/keyvault-secrets/**` |
| W5.3 | App Configuration pilot (Entra ID only) | Agent+U | W4.1, W4.2, W5.1 | `services/appconfig/**` |
| W5.4 | ARM Resources pilot + `with-defaults` | Agent+U | W4.1, W4.2, W5.1 | `services/arm-resources/**`, `client/.../defaults.clj` |
| W5.5 | Nightly live-test CI workflow (**required for v0**) | Human→Agent | H3 | `.github/workflows/live.yml` |

- **W5.1**
  - Installs or locates the test-proxy (`dotnet tool` `Azure.Sdk.Tools.TestProxy`, or a Docker image); start/stop fixture; a policy that rewrites the host and sets recording headers; record/playback/live modes via `CLOAZURE_TEST_MODE`; default sanitizers.
  - Acceptance: round-trip a recording against a local HTTP server.
- **W5.2–W5.4**
  - **Live first:** every operation in the pilot scope has at least one `^:live` test against real resources from the service's bicep, covering CRUD, paging and LRO. App Config covers key-values CRUD, list and snapshots; ARM covers resource groups and a generic resources list.
  - `services/<svc>/live-coverage.edn` lists the in-scope ops, and a unit test fails if any listed op has no `^:live` test referencing it.
  - Recordings are then produced *from* those live runs.
  - Acceptance:
    - the full `^:live` suite passes against Azure;
    - `^:recorded` playback of the same tests passes in PR CI;
    - the recordings contain no secrets (a sanitizer test greps them).
- **Phase 5 exit:**
  - the nightly live workflow (W5.5) runs every pilot `^:live` suite green against Azure;
  - playback is green in PR CI.
- **W5.5:** nightly and on-demand (`workflow_dispatch`, plus a `run-live` PR label) runs of the full `^:live` suite via OIDC. It deploys bicep, runs the tests and tears down even on failure. A failure opens or updates an issue labeled `live-failure`. A red nightly blocks releases.

## Phase 6 — Ergonomics + observability
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| W6.1 | `defservice` macro + `sub-client` | Agent | W3.5 | `client/.../defservice.clj` |
| W6.2 | `otel` module | Agent | W1.2 | `modules/otel/**` |
| W6.3 | `async` module (core.async) | Agent | WC.1 | `modules/async/**` |
| W6.4 | REPL demo (`docs/demo.clj`) covering the three pilots | Agent+U | W5.2–W5.4 | `docs/demo.clj` |

- **W6.1** interns one var per op, with a docstring from `:docs` and `:malli/schema` metadata when malli is present.
- **W6.2** adds operation and HTTP-attempt spans with A§9 attributes and `traceparent` propagation.
  - Unit-tested with the OTel SDK testing exporter.
  - **Live:** a KV `get-secret` produces the expected operation span plus attempt span(s) with a real `server.address` and status code.
- **W6.3** provides `<!!`-friendly `invoke-chan` and `items-chan`; errors are put on the channel as exception objects.

## Phase 7 — Release
| ID | Item | Owner | Deps | Owns |
|---|---|---|---|---|
| W7.1 | Release tooling + first alpha | Agent+U | H4, Phase 5 | `build.clj` deploy targets, `CHANGELOG.md`, `.github/workflows/release.yml` |

- Versioning: `0.1.0-alpha.N`, one version for all modules. cljdoc config. Release on tag.
- **2026-12-16:** W5.5 follows the first alpha (user decision). Until it exists, the local live gate (`clojure -M:live-gate --jars <version>`) on the commit to be tagged is the release gate. Details in [ADR 0038](adr/0038-release-versioning.md) and [CONTRIBUTING.md](../CONTRIBUTING.md#releasing).
- **2026-12-17:** `0.1.0-alpha.1` released. User decision: the gate runs once, on the `main` commit to be tagged after the changelog PR merges, and not on the PR branch ([ADR 0038 amendment](adr/0038-release-versioning.md#amendment-gate-once-on-the-main-commit-to-be-tagged-2026-12-17)).
- **2026-12-17:** User decision: the gate runs representative services only (ARM Resources, Key Vault Secrets, Content Safety), in parallel, by default; `--full` keeps the whole live tier available, also in parallel with one worker per service ([ADR 0038 amendment](adr/0038-release-versioning.md#amendment-representative-parallel-gate-2026-12-17)).

## Post-v0 backlog
- **Credentials:** `client-secret`/`env` (reuse the `entra` namespace from W2.4), client-certificate, interactive/device-code (MSAL4J or pure).
- **Auth:** App Configuration HMAC/connection strings; SAS/key credentials.
- **Storage, Entra ID only:** shared XML/protocol infrastructure ([WStorage.2](https://github.com/jeremymeng/cloazure/issues/148), [ADR 0039](adr/0039-storage-xml.md)), then Queue, File Share, Blob, and Data Lake service onboarding. SAS, Shared Key, multipart, quick query, and large-upload helpers remain out of scope.
- **Other services and formats:** Event Grid/CloudEvents.
- **Other:** ETag/conditional-request helpers; sovereign-cloud audiences; Clojars descriptor jars; AOT static `defservice` namespaces.

## Decisions log
All decided, see A§11. The ones that shape work items:
- Kebab-case keys.
- `ex-info` with anomaly categories.
- TypeSpec only, via `cloazure-descriptors`.
- Client customizations live in `cloazure-descriptors` overlays (`<id>/client.tsp`, `"clojure"`-scoped TCGC decorators), never in the specs repo; descriptors compile only from the overlay (ADR 0014).
- Clojure 1.12+/JDK 17+ (raised from 11 on 2026-12-11; ADR 0001).
- No MSAL4J, `client-secret` or HMAC in v0.
- Emitter not published to npm.
- Agents run live tests via `az` login.
- **Live tests are the primary acceptance gate; nightly live CI is required for v0.**
- Work tracked as GitHub issues.
- Group `io.github.jeremymeng`.