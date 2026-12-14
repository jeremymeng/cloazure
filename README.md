# cloazure

An Azure SDK for Clojure. cloazure provides a generic, data-driven
ServiceClient with an Azure-style request pipeline. Services are described by
TypeSpec, compiled ahead of time into descriptor JSON and loaded at runtime, so
there is no per-service code generation.

> **Status:** Phase 0 scaffold. The modules below contain placeholder
> namespaces only. See [`docs/plan.md`](docs/plan.md) for the work items.

- Clojure 1.12+, JDK 17+ (CI runs JDK 17 and 21).
- `java.net.http` transport behind a pluggable `HttpClient` protocol.
- `CompletableFuture` at the core, with an optional core.async adapter.
- Kebab-case keyword keys, mapped to wire names by the service descriptor.
- Errors are `ex-info` with Cognitect anomaly categories in `ex-data`.
- Pilot services: Key Vault Secrets, App Configuration (Microsoft Entra ID
  only) and ARM Resources.

## Modules

Each module is published to Clojars separately, so heavy dependencies stay
opt-in ([`docs/architecture.md`](docs/architecture.md) §3).

| Module | Coordinate | Namespaces | Depends on |
|---|---|---|---|
| `modules/core` | `io.github.jeremymeng/cloazure-core` | `cloazure.core.*` | — |
| `modules/http-jdk` | `io.github.jeremymeng/cloazure-http-jdk` | `cloazure.http.jdk` | core |
| `modules/identity` | `io.github.jeremymeng/cloazure-identity` | `cloazure.identity.*` | core, http-jdk |
| `modules/identity-java` | `io.github.jeremymeng/cloazure-identity-java` | `cloazure.identity.java` | core, identity |
| `modules/descriptor` | `io.github.jeremymeng/cloazure-descriptor` | `cloazure.descriptor.*` | core |
| [`modules/client`](modules/client/README.md) | `io.github.jeremymeng/cloazure-client` | `cloazure.client` | core, descriptor, http-jdk |
| `modules/malli` | `io.github.jeremymeng/cloazure-malli` | `cloazure.malli` | descriptor |
| `modules/otel` | `io.github.jeremymeng/cloazure-otel` | `cloazure.otel` | core |
| `modules/async` | `io.github.jeremymeng/cloazure-async` | `cloazure.async` | core |
| `modules/test` | `io.github.jeremymeng/cloazure-test` | `cloazure.test` | core, client |

Other top-level directories:

- `emitter/`: the TypeSpec emitter (`@cloazure/typespec-emitter`, TypeScript,
  not published to npm in v0).
- `spec/descriptor/`: the descriptor JSON Schema and fixtures.
- `services/<svc>/`: per-service test resources, live and recorded tests and
  recordings. Descriptors live in the separate `jeremymeng/cloazure-descriptors`
  repository.
- `docs/`: [architecture](docs/architecture.md), [plan](docs/plan.md),
  [descriptor spec](docs/descriptor-spec.md), [ADRs](docs/adr/) and a
  [REPL demo](docs/demo.clj) of the three pilots against live Azure
  (`clojure -M:dev -i docs/demo.clj -e "(cloazure.demo/run-all)"`).

## Development

Requires JDK 17+ and the [Clojure CLI](https://clojure.org/guides/install_clojure).
Development in this repository (the emitter and the descriptor contract
checks) uses Node.js 24+. At runtime, loading local `.tsp` through
`cloazure.descriptor.typespec` needs Node.js 22+ on the user's machine.

```sh
clojure -M:test                          # unit + recorded tests (kaocha)
clojure -M:test --focus-meta :live       # live tests against Azure
clojure -M:lint                          # clj-kondo, reflection warnings, cljfmt
clojure -M:lint fix                      # apply cljfmt formatting
clojure -T:build jar :module core        # target/core/cloazure-core-<version>.jar
clojure -T:build jar-all                 # every module
clojure -M:dev                           # REPL with every module

cd emitter && npm ci && npm run lint && npm test
```

See [CONTRIBUTING.md](CONTRIBUTING.md) for conventions and test tiers.

## License

[MIT](LICENSE)
