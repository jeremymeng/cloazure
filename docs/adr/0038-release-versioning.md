# ADR 0038: Release versioning, publishing and the pre-release live gate

**Status:** Accepted 2026-12-16 (W7.1, [#46](https://github.com/jeremymeng/cloazure/issues/46)).
Implements the Phase 7 line of [`docs/plan.md`](../plan.md) ("`0.1.0-alpha.N`,
one version for all modules. cljdoc config. Release on tag").

## Context

cloazure ships ten modules from one repository
([architecture §3](../architecture.md)). Before this ADR they built locally
(`clojure -T:build jar-all`) with a `0.1.0-SNAPSHOT` default, but nothing
decided how releases are versioned, tagged and published, how sibling modules
pin each other, or what has to pass before a release. Clojars versions are
immutable, so these choices have to be right before the first alpha.

The plan made a red nightly live run block releases, but the nightly
workflow (W5.5, [#41](https://github.com/jeremymeng/cloazure/issues/41)) now
follows the first alpha, by the user's decision on 2026-12-16. Live tests are
still the primary acceptance gate (architecture §10), so they have to run
somewhere before a release.

### How the Azure SDKs do it

Pinned references:
[release policy](https://github.com/Azure/azure-sdk/blob/df43da71b285cfe5979b34a4bc73817074f54bf4/docs/policies/releases.md),
[Java](https://github.com/Azure/azure-sdk-for-java/blob/4e4a9159f2431f58dab3b66100380b3b6b9e579c/eng/versioning/version_client.txt),
[JS](https://github.com/Azure/azure-sdk-for-js/blob/3849f6d01990d03db53c51209136ae378e73ba02/sdk/identity/identity/package.json),
[Python](https://github.com/Azure/azure-sdk-for-python/blob/8d172c0e91f0d1e45912120ef0faa572ed082743/sdk/identity/azure-identity/pyproject.toml),
[Go](https://github.com/Azure/azure-sdk-for-go/blob/2e6f947f8bdef9e80053031fadb7d788661eed74/sdk/azidentity/go.mod),
[.NET](https://github.com/Azure/azure-sdk-for-net/blob/397dadb17eac47efadaca478528f7d741562bc44/sdk/identity/Azure.Identity/src/Azure.Identity.csproj),
[Rust](https://github.com/Azure/azure-sdk-for-rust/blob/d96d2f948aff187852e598cd0949a099090b0cd4/sdk/identity/azure_identity/Cargo.toml).

- **Version per package.** Every Azure SDK language versions each package on
  its own (for example Java `azure-core` 1.62.0 next to `azure-identity`
  1.19.1, [version_client.txt L80/L127](https://github.com/Azure/azure-sdk-for-java/blob/4e4a9159f2431f58dab3b66100380b3b6b9e579c/eng/versioning/version_client.txt#L80)).
  Java adds the `azure-sdk-bom` so users get a consistent set.
- **Prerelease labels.** SemVer with `-beta.N` for public previews in Java,
  JS, .NET, Go and Rust; Python uses PEP 440 `bN`. "Alpha" in Azure means
  date-stamped daily dev builds (`-alpha-YYYYMMDD.r`) on isolated feeds, not
  public previews
  ([releases.md L259-L260](https://github.com/Azure/azure-sdk/blob/df43da71b285cfe5979b34a4bc73817074f54bf4/docs/policies/releases.md#L259-L260)).
- **Sibling pinning.** Packages released from one pipeline track each other's
  exact current version
  ([releases.md L297-L301](https://github.com/Azure/azure-sdk/blob/df43da71b285cfe5979b34a4bc73817074f54bf4/docs/policies/releases.md#L297-L301));
  Java does this with the `current-version` column
  ([L1-L6](https://github.com/Azure/azure-sdk-for-java/blob/4e4a9159f2431f58dab3b66100380b3b6b9e579c/eng/versioning/version_client.txt#L1-L6)),
  Rust with a path dependency that also carries the published version
  (`azure_core = { path = "../../core/azure_core", version = "1.2.0-beta.3" }`,
  [Cargo.toml L19](https://github.com/Azure/azure-sdk-for-rust/blob/d96d2f948aff187852e598cd0949a099090b0cd4/sdk/identity/azure_identity/Cargo.toml#L19)),
  and .NET with a `ProjectReference`
  ([csproj L14](https://github.com/Azure/azure-sdk-for-net/blob/397dadb17eac47efadaca478528f7d741562bc44/sdk/identity/Azure.Identity/src/Azure.Identity.csproj#L14)).
  Across release groups they use minimum ranges: JS `^1.17.0`, Python
  `azure-core>=1.31.0`, Go a minimum module version.
- **Tags.** `<package>_<version>` in multi-package repos; a repo that is
  itself the shipping unit tags the bare `<version>`
  ([releases.md L160-L164](https://github.com/Azure/azure-sdk/blob/df43da71b285cfe5979b34a4bc73817074f54bf4/docs/policies/releases.md#L160-L164)).
- **Changelog and GitHub releases.** `CHANGELOG.md` with
  `## <version> (<Unreleased|YYYY-MM-DD>)` sections and `Features Added`,
  `Breaking Changes`, `Bugs Fixed`, `Other Changes` headings; GitHub releases
  carry the notes but no artifacts
  ([releases.md L166-L179](https://github.com/Azure/azure-sdk/blob/df43da71b285cfe5979b34a4bc73817074f54bf4/docs/policies/releases.md#L166-L179)).
- **Release gates.** Live tests run in CI pipelines before release; the
  policy also has main hold the next version right after a release
  ([L266-L270](https://github.com/Azure/azure-sdk/blob/df43da71b285cfe5979b34a4bc73817074f54bf4/docs/policies/releases.md#L266-L270)).

## Decision

1. **One version for every module.** All ten modules release together at the
   same version, so cloazure is one shipping unit, like a single Azure SDK
   release group. A user who lists `cloazure-client 0.1.0-alpha.3` and
   `cloazure-identity 0.1.0-alpha.3` always gets a matching set, with no BOM.
   Modules that didn't change are re-released at the new version anyway.
   Independent versions can come later, if modules start to move at different
   speeds after 1.0.
2. **Version scheme `X.Y.Z-alpha.N`, then `-beta.N`, then `X.Y.Z`.** The
   first release is `0.1.0-alpha.1`; N counts up with no leading zeros.
   `-alpha.N` keeps the plan's name for releases before an API review; it has
   the Azure `-beta.N` shape and, unlike Azure's date-stamped alphas, it is
   published to the public registry (Clojars). The dot matters: Maven, and so
   tools.deps, compare `alpha.10` numerically, giving
   `0.1.0-alpha.1 < 0.1.0-alpha.9 < 0.1.0-alpha.10 < 0.1.0-beta.1 < 0.1.0`
   (checked with Maven resolver's `GenericVersionScheme`), whereas the README's
   old `0.1.0-alpha1` form has no separator. `cloazure.dev.release/release-version?`
   accepts only `X.Y.Z`, `X.Y.Z-alpha.N` and `X.Y.Z-beta.N`.
3. **The version comes from the tag, not from source.** Builds default to
   `0.1.0-SNAPSHOT`; the release workflow passes the tag as `:version`. There
   are no version-bump commits, so the Azure "main holds N+1" rule maps to
   the topmost `## <next> (Unreleased)` section in `CHANGELOG.md`.
4. **Coordinates.** `io.github.jeremymeng/cloazure-<module>` on Clojars (group
   verified, H4) for `core`, `http-jdk`, `identity`, `identity-java`,
   `descriptor`, `client`, `malli`, `otel`, `async` and `test`.
5. **Sibling modules pin the exact release version.** In the repo, modules
   refer to each other with `:local/root`; `build.clj` rewrites those to
   `{:mvn/version <release>}` in each pom, as Rust carries `path` and
   `version` together. The pom holds a plain version, not a Maven range,
   because tools.deps resolves ranges poorly; if a user mixes versions,
   tools.deps picks the newest, which with one shared version is the set the
   user asked for. `verify-poms` fails a release whose cloazure dependencies
   aren't all at the release version.
6. **What's published.** Source jars of `src/` and `resources/` (including the
   `clj-kondo.exports` of `cloazure-client` and `cloazure-test`), no AOT, with
   poms that carry the description, MIT license and `<scm>` with `<tag>` set to
   the release commit SHA, which cljdoc uses to find sources and articles.
   Not published: `tools/`, `services/`, `spec/`, the emitter (it ships
   through cloazure-descriptors) and descriptors (see the "Clojars descriptor
   jars" item in the plan's later section).
7. **Tag and changelog.** The repo is the shipping unit, so the tag is the
   bare version, `0.1.0-alpha.1` (no `v`), as in the Azure policy and the
   cloazure-descriptors tags. One root `CHANGELOG.md` in the Azure format
   (one changelog, because there is one version). A release needs a dated,
   non-empty section for its version.
8. **Release workflow** (`.github/workflows/release.yml`). A tag push checks
   that the tagged commit is on `main`, runs `release-check`, `jar-all` and
   `verify-poms`, uploads `target/`, and then, only when both
   `CLOJARS_USERNAME` and `CLOJARS_PASSWORD` are configured, deploys those same
   artifacts with `deploy-all :prebuilt true` and creates a GitHub release
   (prerelease for alpha and beta) from the changelog section, with no
   artifacts attached. Without credentials it warns and publishes nothing.
   Pull requests touching the release tooling and manual dispatches are dry
   runs. Unit and recorded tests are not repeated: the tagged commit is on
   `main`, where CI ran them.
9. **Re-runnable deploys.** `deploy-all` deploys in dependency order and skips
   a module whose pom is already on Clojars, so a release that fails halfway
   is finished by re-running the workflow instead of needing a new version.
10. **Pre-release live gate, local until W5.5.** Before a release tag is
    pushed, the maintainer runs `clojure -M:live-gate --jars <version>` on the
    exact commit to be tagged (once, on `main`; see the [2026-12-17
    amendment](#amendment-gate-once-on-the-main-commit-to-be-tagged-2026-12-17)).
    It refuses a dirty worktree, checks the `az`
    sign-in with a real token request (reporting an expired sign-in such as
    AADSTS70043), installs every module jar at that version, and runs `^:live`
    tests in live mode against those jars, with no module sources on the
    classpath. By default that is a representative selection run in parallel
    (see the [representative-gate
    amendment](#amendment-representative-parallel-gate-2026-12-17)); `--full`
    runs the whole `^:live` tier, one worker per service, also in parallel:
    the Key Vault, App Configuration, ARM, Load
    Testing and Content Safety pilots, the guide and README tests, and the
    module live tests. It then checks that no `cloazure*` resource groups,
    subscription deployments or soft-deleted Key Vaults, App Configuration
    stores or Cognitive Services accounts are left, comparing with a snapshot
    taken before the run, and refuses to start if any already exist. The
    release happens only when the gate passes. When W5.5 lands, a green
    nightly run on the tagged commit replaces the local gate.
11. **cljdoc.** `docs/cljdoc.edn` lists the README, changelog, service guides,
    architecture, descriptor spec and contributing guide for every module, and
    puts the module's own README first for modules that have one.

## Consequences

- Users depend on one version across modules; a patch to one module
  re-releases all ten.
- Releasing needs a maintainer's Azure sign-in until W5.5, and the gate takes
  as long as its slowest selected live test (provisioning included).
- The tag workflow can't publish from an unreviewed branch, a dirty tree, an
  undated changelog or a SNAPSHOT version; a partial publish is recoverable.
- The first `-beta.N` or stable release, and any move to per-module versions,
  needs a new ADR.

## Amendment: gate once, on the `main` commit to be tagged (2026-12-17)

Accepted by the user on 2026-12-17 ("run the live tests on `main` after
merging, then tag `main`"; "Once before pushing tag is enough"). It clarifies
decision 10.

- The live gate runs once per release: after the release-prep PR (the one that
  dates the changelog section) merges, on the resulting `main` commit. That
  same `main` commit is the one tagged.
- No live gate run on the release-prep PR branch is required; PR CI covers the
  branch.
- Precedent: `0.1.0-alpha.1` was the one exception. The gate passed on the
  release-prep PR head
  [`73cfca4`](https://github.com/jeremymeng/cloazure/commit/73cfca488378567c753f993fed029fe00980d0ce),
  and that commit was tagged. It is on `main` as the second parent of the
  merge commit
  [`4da5914`](https://github.com/jeremymeng/cloazure/commit/4da5914b5468fce185b1ca478c47a66d72c47400),
  which has the same tree, so the workflow's on-`main` check passed. Later
  releases tag the gated `main` commit.
- The tooling is unchanged: the gate tests whatever commit is checked out, and
  `release.yml` still requires the tagged commit to be on `main`.

## Amendment: representative, parallel gate (2026-12-17)

Accepted by the user on 2026-12-17 ("we only want the live test gate to run
for representative services, not all services that we support"), who then
asked for the gate to be representative by default and to run those checks
in parallel. Later that day the user asked for `--full` to run in parallel
too ("each JVM per service").
It changes what decision 10 runs, not when: the gate still runs once, on the
`main` commit to be tagged.

- By default the gate runs one focused `^:live` scenario per
  representative service, each in its own JVM and all at once:

  | Service | Test | Covers |
  |---|---|---|
  | ARM Resources | `cloazure.arm-resources.pilot-test/arm-resources-lifecycle` | management plane, paging, LRO |
  | Key Vault Secrets | `cloazure.keyvault-secrets.pilot-test/key-vault-secret-lifecycle` | Entra ID data plane |
  | Content Safety | `cloazure.contentsafety.pilot-test/analyze-text-with-a-rotated-api-key` | API-key auth and key rotation |
  | Storage Blob | `cloazure.storage-blob.pilot-test/blob-block-round-trip` | Entra ID data plane, XML block-list commit and binary download |

  The list is `representative` in `cloazure.dev.live-gate`; changing it
  needs the user's decision.
- The jars are built and installed once, before the workers start. Each
  fixture provisions its own randomly named resource group (and vault or
  account), and live mode uses no test proxy, so workers share only the `az`
  sign-in and the subscription. The gate checks the Bicep CLI first so that
  the workers don't race to install it.
- A worker must run exactly its one test with at least one assertion and no
  errors or failures; kaocha exits 0 when a misspelled or untagged focus
  skips everything, so the gate reads kaocha's summary instead of trusting
  the exit code. The gate waits for every worker, including its fixture
  cleanup, even after another fails, then prints each worker's result and
  duration and runs the same leftover-resource check.
- The gate no longer prints the subscription or tenant ID and redacts both
  from worker output.
- `clojure -M:live-gate --full [--jars <version>]` runs every `^:live` test,
  also in parallel: `full-partition` in `cloazure.dev.live-gate` assigns each
  `^:live` namespace to one worker per service (Key Vault Secrets, App
  Configuration, ARM Resources, Load Testing, Content Safety), plus `client`
  for the client module's live tests and `modules` for the other modules'
  (core, http-jdk, identity, identity-java, otel). Each worker must run
  exactly the number of `^:live` deftests its namespaces declare, pending ones
  included (so conditional live tests use `:kaocha/pending`, which kaocha
  counts, not `:kaocha/skip`). A unit test, and the gate itself before it starts, fail when a
  `^:live` namespace is in no worker or in more than one. Both App
  Configuration tests stay in one worker, so at most one store exists at a
  time.
- The async module's ARM live test is removed: it needed at least two
  pre-existing resource groups and read groups that other workers create and
  delete. Its live acceptance, `items-chan` over `az/page-fn` crossing a real
  page boundary and `invoke-chan` over `az/invoke-fn`, moved into the Key
  Vault Secrets pilot, which runs live and in recorded playback ([ADR 0017
  acceptance](0017-core-async-adapters.md#acceptance)).
- `--parallel N` caps how many workers run at once in either mode (default:
  all of them); `--parallel 1` runs them one after another. Kaocha arguments
  (`--focus <ns>`) still run one focused live run. Neither `--full` nor a
  focused run is required for a release. PR CI coverage is unchanged;
  developers still run the live tests for the services their change affects.
