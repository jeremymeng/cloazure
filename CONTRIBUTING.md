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
clojure -M:live-gate                     # pre-release live gate, representative (see Releasing)
clojure -M:live-gate --full              # every live test, one worker per service, with the cleanup check
clojure -M:dev                           # REPL with every module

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
  `(set! *warn-on-reflection* true)`, and reflection warnings in `src/`,
  service tests and the demo fail CI.
- The JVM is the only runtime, so every namespace is `.clj` and reader
  conditionals aren't used.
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
  module `src/`, `services/*/test` or `docs/demo.clj` (loaded, not run), and
  `cljfmt check` with `.cljfmt.edn`, over module `src/` and
  `test/`, `services/*/test`, `tools/`, `build.clj` and `docs/demo.clj`.
  `clojure -M:lint fix` applies formatting. `.clj-kondo/config.edn` loads the
  clj-kondo configs that `cloazure-client` and `cloazure-test` export from
  `resources/clj-kondo.exports/`.
- `clojure -M:test` (unit + recorded) green.
- **For Azure-facing changes, `clojure -M:test --focus-meta :live` for the
  affected modules and services is green against real Azure. This is the
  primary gate (architecture §10).** Live tests use an existing `az` or Azure
  PowerShell login; if none exists, stop and ask the user to run `az login`.
  Never handle secrets or create service principals.
- The emitter additionally runs `npm test` and `npm run lint` in `emitter/`.
- `clojure -T:build jar :module <m>` builds a module jar.

PR CI (`.github/workflows/ci.yml`) runs lint on JDK 21, unit + recorded tests
and jar builds on JDK 17, 21 and 25, the descriptor contract checks (Ajv on
Node 24 and networknt on each JDK), and the emitter's lint, build and tests.
It runs no live tests and uses no secrets; the nightly live workflow is work
item W5.5. Until it exists, the [live gate](#releasing) runs representative
live tests locally before each release. `.github/workflows/release.yml` builds, verifies
and publishes releases; see [Releasing](#releasing).

The separate `.github/workflows/emitter-drift.yml` compares the checked-out
`emitter/` packed inputs (`src/`, `package.json`, `package-lock.json`,
`tsconfig.json`, `tsconfig.build.json`, `README.md`, `LICENSE`) by git object
SHA with those at the emitter commit pinned by the default
cloazure-descriptors release; other `emitter/` changes, such as `test/` or
`eslint.config.js`, are not drift. PR drift is a non-blocking warning; pushes to
`main`, daily scheduled runs and manual dispatches fail on drift. To resolve
it, release cloazure-descriptors with the updated emitter, then bump
`default-ref` in `modules/descriptor/src/cloazure/descriptor/typespec.clj` and
the release named in the root `README.md` (a unit test checks they match);
other tests and docs refer to `default-ref`. Run the local-loading integration
tests with Node 22+:

```sh
clojure -M:test --focus cloazure.descriptor.typespec-test --focus-meta :integration
```

Run the drift check locally with authenticated `gh` using
`clojure -M:emitter-drift`. Emitter changes can merge before the descriptors
release exists; a red main run is expected until the default catches up.
See [ADR 0022's amendment](docs/adr/0022-local-typespec-loading.md#amendment-default-toolchain-drift-2026-12-12).
cloazure-descriptors pins only emitter commits reachable from `main`, so land
emitter changes on `main` before a descriptors release needs them, even when
service work stays on a feature branch
([ADR 0022 amendment](docs/adr/0022-local-typespec-loading.md#amendment-emitter-pins-come-from-main-2026-12-19)).

## Releasing

Every module is released to Clojars together, at one version such as
`0.1.0-alpha.1`, from a tag named exactly that version
([ADR 0038](docs/adr/0038-release-versioning.md)). Clojars versions are
immutable, so a release needs the maintainer's go-ahead.

1. **Changelog and README.** On a PR to `main`, set the release date on the
   version's section in [`CHANGELOG.md`](CHANGELOG.md)
   (`## 0.1.0-alpha.1 (2026-12-20)`) and add an empty
   `## <next version> (Unreleased)` section above it. Set the version in the
   root `README.md`'s install coordinates and cljdoc link to the release:
   cljdoc renders that README from the tagged commit, and the Release
   workflow's `release-check` fails when they name another version. Merge it.
   Don't run the live gate on this PR's branch.
2. **Live gate.** Nightly live CI (W5.5) doesn't exist yet, so after the
   changelog PR merges, run the live gate locally once, on the resulting
   `main` commit, against the jars at the release version. That same commit
   is the one you tag:

   ```sh
   git fetch origin
   git switch --detach origin/main
   clojure -M:live-gate --jars 0.1.0-alpha.1
   ```

   The gate needs a clean worktree and an `az login` to the test
   subscription; if the sign-in has expired (for example `AADSTS70043`), it
   says so and stops. It installs every module jar into `~/.m2` once, then
   runs a representative live test per service in parallel, each in its own
   JVM against those jars: the ARM Resources lifecycle (management plane,
   paging, LRO), the Key Vault secret lifecycle (Entra ID data plane), the
   Content Safety rotated API key (API-key auth), and a Storage Blob
   staged-block round trip (Entra ID, XML block-list commit, binary download)
   ([ADR 0038 amendment](docs/adr/0038-release-versioning.md#amendment-representative-parallel-gate-2026-12-17)).
   Each worker must run exactly its one test; output lines are prefixed with
   the service, and subscription and tenant IDs are redacted. It then
   verifies cleanup: no `cloazure*` resource groups, subscription deployments
   or soft-deleted Key Vaults, App Configuration stores, Cognitive Services
   accounts or Log Analytics workspaces may be left. It ends with a per-service summary and `PASSED` or
   `FAILED`; release only after `PASSED`.
   `clojure -M:live-gate` without `--jars` runs the same tests against the
   sources. `--full` runs every `^:live` test instead (including the broader
   Storage Blob lifecycle and guide scenarios), also in parallel: one
   worker per service, plus `client` and `modules` workers for the module
   live tests. `--parallel N` caps how many workers run at once
   (`--parallel 1` runs them serially), and kaocha arguments such as
   `--focus <ns>` run a focused live run; neither `--full` nor a focused run
   is needed for a release.
3. **Dry run (optional).** `clojure -T:build release-check :version
   '"0.1.0-alpha.1"'`, `clojure -T:build jar-all :version '"0.1.0-alpha.1"'`
   and `clojure -T:build verify-poms :version '"0.1.0-alpha.1"'` do what the
   workflow checks; the Release workflow can also be dispatched manually as a
   dry run.
4. **Tag.** Tag the `main` commit the gate passed on. `main` may have moved
   since, so use the commit printed in the gate's `Live gate: commit <sha>`
   line, not `origin/main`:
   `git tag 0.1.0-alpha.1 <commit> && git push origin 0.1.0-alpha.1`.
   `.github/workflows/release.yml` checks the commit is on `main`, builds and
   verifies every jar and pom, deploys them to Clojars with the
   `CLOJARS_USERNAME` and `CLOJARS_PASSWORD` secrets (it warns and publishes
   nothing when they aren't set), and creates the GitHub release from the
   changelog section. If it fails halfway, re-run it: modules already on
   Clojars are skipped.
5. **After.** Check the modules on
   [Clojars](https://clojars.org/groups/io.github.jeremymeng) and their
   [cljdoc](https://cljdoc.org/d/io.github.jeremymeng/cloazure-client) build
   (configured in [`docs/cljdoc.edn`](docs/cljdoc.edn)).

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
