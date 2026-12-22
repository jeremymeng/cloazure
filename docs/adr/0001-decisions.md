# ADR 0001: Foundational decisions

- Status: accepted
- Date: 2026-12-10
- Sources: [`docs/architecture.md`](../architecture.md) §2, §3, §11;
  [`docs/plan.md`](../plan.md) decisions log

## Context

cloazure is an Azure SDK for Clojure built around a generic, data-driven
ServiceClient that loads TypeSpec-derived service descriptors at runtime. This
ADR records the decisions confirmed before the Phase 0 scaffold (W0.1). Later
ADRs may supersede individual entries.

## Decisions

| Area | Decision |
|---|---|
| Runtime | JVM Clojure **1.12+**, **JDK 17+** (CI: 17/21/25; raised from 11+, see note below). JVM only: every namespace is `.clj`, with no ClojureScript or Babashka target (architecture §12; amended 2026-12-15). |
| HTTP | `java.net.http` (JDK 17+) behind a pluggable `HttpClient` protocol. |
| Async | `CompletableFuture` at the core; sync = `.join`; optional `cloazure.async` core.async adapter. |
| Identity | Pure Clojure credentials in v0, no MSAL4J. Client-secret, env, client-certificate and interactive/device-code are post-v0. The `identity-java` bridge wraps any Java `azure-identity` credential as the escape hatch. |
| Spec input | **TypeSpec only.** `.tsp` is compiled by our TCGC-based emitter into one descriptor format, pre-generated in `jeremymeng/cloazure-descriptors`; direct `.tsp` loading for development. No OpenAPI/Swagger input; services without TypeSpec are out of scope. |
| Emitter | `@cloazure/typespec-emitter` (TypeScript) lives in `emitter/` and is **not published to npm** in v0; `cloazure-descriptors` builds it from a pinned commit. |
| API shape | Data-oriented `invoke` core; optional generated function namespaces on top. |
| Keys | Unqualified **kebab-case keywords** for model properties and operation params, mapped to wire names by the descriptor (the emitter computes both); dictionary keys stay strings; `:keys :wire` escape hatch. |
| Errors | Non-success responses **throw `ex-info`** whose `ex-data` uses the **Cognitect anomaly vocabulary** (keywords only, no library dependency) plus Azure details; `{:throw? false}` opt-out. |
| Validation | Malli schemas derived from descriptor models (opt-in validation, always-on docs). |
| Build | `deps.edn` + `tools.build`, multi-module monorepo. |
| Modules and coordinates | `modules/{core,http-jdk,identity,identity-java,descriptor,client,malli,otel,async,test}`, each published to Clojars as `io.github.jeremymeng/cloazure-<module>`. Namespaces are `cloazure.*`, independent of the group id. |
| Dependencies | Third-party deps are limited per module (architecture §3 table); adding one requires an ADR. |
| v0 features | Paging, LRO, retries/backoff, logging + redaction, OpenTelemetry tracing, streaming bodies, test-proxy record/playback. |
| App Configuration auth | Microsoft Entra ID only in v0. HMAC/connection strings are post-v0. |
| Pilots | Key Vault Secrets, App Configuration, ARM Resources. |
| Testing | **Live tests are the primary acceptance gate** for Azure-facing code; recorded tests replay them in PR CI; unit tests support. Agents run live tests with an existing `az` login. Nightly live CI (OIDC) is required for v0. |
| Process | Work is tracked as GitHub issues, one work item per branch and PR. |
| Naming | Project `cloazure`; Clojars group `io.github.jeremymeng`; descriptors repo `cloazure-descriptors`. |
| License | MIT. |

## Amendments

- 2026-12-11: The runtime floor is raised from JDK 11 to **JDK 17**, and the
  CI matrix drops 11 (now 17/21). On JDK 11–15, cancelling a
  `java.net.http.HttpClient/sendAsync` future does not abort an exchange that
  is still waiting for response headers (JDK-8245462, JDK-8252515; fixed in
  JDK 16), so the W1.1 transport could not guarantee that token cancellation
  releases the connection. JDK 17 is the oldest LTS release with the fix.
- 2026-12-17: The CI matrix adds JDK 25, the current LTS (now 17/21/25). The
  runtime floor stays at JDK 17.

### Subprocesses on Clojure 1.12.0

Use `clojure.java.process/start` when the caller needs to manage the child
process or interpret its exit status. In the
[pinned implementation](https://github.com/clojure/clojure/blob/d4bb93f0d1ab2004f89c6ead1b32449fd7ed1a6d/src/clj/clojure/java/process.clj),
`process/exec` waits without a timeout, gives the caller no process handle,
and returns only captured stdout on success. It inherits stderr by default,
does not close a piped stdin or expose an encoding option, and throws a
plain `RuntimeException` on nonzero exit with no structured status or output.
`:out :string` is not a supported redirect; capturing stdout uses `:pipe`.

- CLI credentials need separate bounded streams, closed stdin, process-tree
  cancellation, and secret-free error classification ([ADR 0011](0011-cli-credentials.md)).
- TypeSpec commands need a timed wait with forceful cleanup and UTF-8
  combined output for failure diagnostics.
- Test-proxy startup needs a handle for readiness and teardown. Installation
  inherits all three streams and maps nonzero status to `unavailable`;
  `exec` cannot distinguish a nonzero exit from another runtime failure
  without relying on exception text.
- Emitter drift keeps UTF-8 stdout separate from stderr and reports stderr
  and the numeric exit code on failure.

## Consequences

- The Phase 0 scaffold pins Clojure 1.12.0 and the allowed third-party
  dependencies in each module's `deps.edn`; modules reference each other with
  `:local/root`, and `build.clj` rewrites those to Maven coordinates in poms.
- PR CI runs lint, formatting, unit tests and jar builds on JDK 17/21 plus
  the emitter's `npm` lint/build/test. Live tests need the OIDC setup of plan
  item H3 and are added by W5.5; PR CI uses no secrets.
- Out of scope for v0: ClojureScript, handwritten convenience models,
  AMQP/messaging services, OpenAPI input, MSAL4J, client-secret/env,
  client-certificate and interactive/device-code credentials, and App
  Configuration HMAC.
