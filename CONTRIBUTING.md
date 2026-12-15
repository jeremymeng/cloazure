# Contributing to cloazure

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
bb portable                              # .cljc namespaces in Babashka

cd emitter && npm ci && npm run lint && npm test
```

Repository layout:

- `modules/<m>/`: the published modules, `io.github.jeremymeng/cloazure-<m>`
  (see the [root README](README.md#modules) and
  [`docs/architecture.md`](docs/architecture.md) §3).
- `emitter/`: the TypeSpec emitter (`@cloazure/typespec-emitter`, TypeScript,
  not published to npm in v0).
- `spec/descriptor/`: the descriptor JSON Schema and fixtures.
- `services/<svc>/`: per-service test resources, live and recorded tests and
  recordings. Descriptors live in the separate `jeremymeng/cloazure-descriptors`
  repository.
- `docs/`: [architecture](docs/architecture.md), [plan](docs/plan.md),
  [descriptor spec](docs/descriptor-spec.md), [ADRs](docs/adr/), the
  [service guides](docs/services/) and a [REPL demo](docs/demo.clj) of the
  three pilots against live Azure
  (`clojure -M:dev -i docs/demo.clj -e "(cloazure.demo/run-all)"`).

### Executable docs

Every ```` ```clojure ```` block in `README.md` and `docs/services/*.md` is
code that runs (`cloazure.dev.guide`, in `tools/src`). Blocks in a file run in
order in one namespace, and a `;; => value` line after a form asserts the
form's value. The unit tier compiles every block, so renamed vars and
namespaces fail `clojure -M:test`. Each service's `^:live` `guide_test.clj`
runs its guide against disposable resources, replacing placeholders such as
`https://my-vault.vault.azure.net`; the Key Vault one also runs the README.
Use ```` ```edn ```` or another language for code that shouldn't run.

## Conventions

These are the engineering conventions from
[`docs/architecture.md`](docs/architecture.md) §12. They apply to every work item
in [`docs/plan.md`](docs/plan.md). If this file and the architecture doc
disagree, the architecture doc wins; fix both in one PR.

## Code

- Clojure 1.12+, JDK 17+. Every namespace starts with
  `(set! *warn-on-reflection* true)`, and reflection warnings in `src/` fail CI.
- `.cljc` only for namespaces that load and work on both the JVM and
  [Babashka](https://babashka.org): anomalies, error parsing, wire and
  credential contracts, normalization utilities, descriptor indexing and
  malli derivation. Babashka reads `#?(:clj ...)` branches, so these may use
  only host classes and libraries that Babashka includes; add a `:bb` branch
  only for a JVM library that Babashka replaces (jsonista → cheshire in
  `cloazure.core.errors`). Namespaces built on JVM-only machinery
  (`CompletableFuture` composition, cancellation, the request pipeline, wire
  serde, transports) are `.clj`. `bb portable` loads every `.cljc` namespace
  in Babashka and exercises it; add a module's `src` to `bb.edn` when it gains
  its first `.cljc` file.
- Public vars have docstrings. Implementation details go in `*.impl.*`
  namespaces or `defn-`. No `def`-level side effects such as threads, clients
  or I/O at load time.
- Async code returns `CompletableFuture`. It never blocks inside a policy, and
  uses `cloazure.core.future` helpers. Sync wrappers deref at the outermost API
  only.
- Errors follow architecture §4.4. Never throw raw Java exceptions across a
  public API; wrap them in `ex-info` with an anomaly category.

## Layout and tests

- Module layout: `modules/<m>/{deps.edn,src,test,resources}`. Namespaces are
  `cloazure.<module>.*` (core: `cloazure.core.*`). Modules depend on each other
  with `:local/root`; the build turns these into Maven coordinates in each pom.
- Tests live in `modules/<m>/test/cloazure/..._test.clj(c)` and run under
  kaocha with tiers per architecture §10. A test's tier comes from var or
  namespace metadata:

  | Tier | Metadata | Run with |
  |---|---|---|
  | Unit | none | `clojure -M:test --focus-meta :unit` |
  | Recorded | `^:recorded` | `clojure -M:test --focus-meta :recorded` |
  | Live | `^:live` | `clojure -M:test --focus-meta :live` |
  | Integration (needs Node, e.g. local `.tsp` compile) | `^:integration` | `clojure -M:test --focus-meta :integration` |

  `clojure -M:test` runs unit and recorded tests. Tier selection is
  implemented by the `cloazure.dev.kaocha-tiers` plugin (`tools/src`), so
  selecting a tier that has no tests yet runs nothing rather than everything.

## Gates

- `clojure -M:lint`: `clj-kondo` with zero warnings, no reflection warnings in
  module `src/`, and `cljfmt check`. `clojure -M:lint fix` applies formatting.
- `clojure -M:test` (unit + recorded) green.
- `bb portable`: every `.cljc` namespace loads and works in Babashka.
- **For Azure-facing changes, `clojure -M:test --focus-meta :live` for the
  affected modules and services is green against real Azure. This is the
  primary gate (architecture §10).** Live tests use an existing `az` or Azure
  PowerShell login; if none exists, stop and ask the user to run `az login`.
  Never handle secrets or create service principals.
- The emitter additionally runs `npm test` and `npm run lint` in `emitter/`.
- `clojure -T:build jar :module <m>` builds a module jar.

PR CI (`.github/workflows/ci.yml`) runs lint on JDK 21, unit + recorded tests
and jar builds on JDK 17 and 21, the descriptor contract checks (Ajv on
Node 24 and networknt on each JDK), and the emitter's lint, build and tests.
It runs no live tests and uses no secrets; the nightly live workflow is work
item W5.5.

The separate `.github/workflows/emitter-drift.yml` compares the checked-out
`emitter/` packed inputs (`src/`, `package.json`, `package-lock.json`,
`tsconfig.json`, `tsconfig.build.json`, `README.md`, `LICENSE`) by git object
SHA with those at the emitter commit pinned by the default
cloazure-descriptors release; other `emitter/` changes, such as `test/` or
`eslint.config.js`, are not drift. PR drift is a non-blocking warning; pushes to
`main`, daily scheduled runs and manual dispatches fail on drift. To resolve
it, release cloazure-descriptors with the updated emitter, then bump
`default-ref` in `modules/descriptor/src/cloazure/descriptor/typespec.clj` and
update the current-default tests/docs. Run the local-loading integration tests
with Node 22+:

```sh
clojure -M:test --focus cloazure.descriptor.typespec-test --focus-meta :integration
```

Run the drift check locally with authenticated `gh` using
`clojure -M:emitter-drift`. Emitter changes can merge before the descriptors
release exists; a red main run is expected until the default catches up.
See [ADR 0022's amendment](docs/adr/0022-local-typespec-loading.md#amendment-default-toolchain-drift-2026-12-12).

## Process

- One work item is one branch and one PR, linked to its GitHub issue. Stay
  inside the files the work item owns (plan "Owns" column).
- **Contracts** are the descriptor spec/schema/fixtures, the protocols
  (`HttpClient`, `TokenCredential`), the wire request/response maps, the policy
  shape, the `ex-data` shape and the invocation/opts map. They change only
  through a PR that updates the docs, fixtures and an ADR together, and is
  flagged to the coordinator. Anyone else who needs a contract change stops and
  reports back instead of working around it.
- New third-party dependencies need an ADR (see the allowed-deps table in
  architecture §3).
