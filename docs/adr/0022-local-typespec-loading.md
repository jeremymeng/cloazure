# ADR 0022: Local TypeSpec loading

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-12
- Work item: [W3.6](https://github.com/jeremymeng/cloazure/issues/31)
- Contracts: [architecture section 6.3](../architecture.md#63-direct-tsp-loading-dev--unreleased-specs),
  [ADR 0014](0014-client-customization-overlays.md),
  [ADR 0016](0016-descriptor-loader-index.md)

## Context

`cloazure.descriptor.typespec/load-descriptor` compiles a TypeSpec project into a
descriptor on the developer's machine, for specs that cloazure-descriptors has
not published yet. The input is `{:source :typespec :path …}` or
`{:source :typespec :spec {:repo :commit :directory …}}`.

The output has to match a published descriptor. To do that, local compiles must
use the same TypeSpec libraries and emitter that cloazure-descriptors used. That
repository pins them in its root `package.json` and `package-lock.json` and in
`toolchain/emitter.edn`. Its first release is
[`2026.12.0`](https://github.com/jeremymeng/cloazure-descriptors/releases/tag/2026.12.0)
(commit `553f205d…`). It attaches `cloazure-typespec-emitter-<commit>.tgz`,
and the release notes give the tarball's sha256. Release
[`2026.12.1`](https://github.com/jeremymeng/cloazure-descriptors/releases/tag/2026.12.1)
(commit `9ce1a180…`) also pins that sha256 in `toolchain/emitter.edn`. cloazure-descriptors uses
git's SHA-256 object format, so its commit SHAs have 64 hex digits.
Azure/azure-rest-api-specs uses SHA-1, so its SHAs have 40.

Main and open PR files were checked before choosing this number. PR #77 uses
0021 for W3.5.

## How other Azure SDKs do it

Azure SDK language repositories generate code with
[`tsp-client`](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/README.md).
The links below are pinned snapshots.

| Concern | tsp-client and SDK repositories | cloazure (this ADR) |
|---|---|---|
| Spec pin | [`tsp-location.yaml`](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/README.md#tsp-locationyaml) gives `repo`, `commit`, `directory` and `additionalDirectories`. | The same fields in `:spec`. `:commit` must be a full SHA of 40 or 64 hex digits. |
| Spec fetch | [`clone --no-checkout --filter=tree:0`](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/git.ts#L12-L21), then `sparse-checkout add` and a checkout of the commit ([commands.ts](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/commands.ts#L368-L398)). | `init`, `sparse-checkout set --cone`, `fetch --depth 1 --filter=blob:none <sha>`, then checkout. Only the pinned commit is fetched. |
| Toolchain pin | Each SDK repo checks in `eng/emitter-package.json` and `eng/emitter-package-lock.json`, for example [JS](https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/eng/emitter-package.json), [Python](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/eng/emitter-package.json) and [Go](https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/eng/emitter-package.json). The emitter is an npm package listed there, so the lockfile's integrity hash covers it. | cloazure-descriptors' root `package.json` and `package-lock.json` at the resolved commit. The emitter isn't published to npm, so `toolchain/emitter.edn` pins its commit and the packed tarball's sha256, and a release attaches the tarball. |
| Install | The lockfile is copied in as `package-lock.json` and [`npm ci`](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/commands.ts#L466-L485) runs in a temporary `TempTypeSpecFiles`, with the spec underneath so that imports resolve to its `node_modules`. | `npm ci`, then `npm install --no-save <emitter tgz>`, run in a cached toolchain directory. Specs go underneath it for the same import resolution. |
| Local spec | [`--local-spec-repo`](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/commands.ts#L329-L353) copies the directory and skips `node_modules`. | `:path` is copied the same way. Inside a cloazure-descriptors checkout it compiles in place (decision 6). |
| Reuse | None. `TempTypeSpecFiles` is [deleted after each run](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/commands.ts#L506-L512) unless `--save-inputs` is given. | Installs, spec checkouts and outputs are cached (decision 2), because `load-descriptor` can be called repeatedly from a REPL. |
| Node | tsp-client is itself a Node CLI and [requires Node 22.13+](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/README.md#prerequisites). | A JVM library that shells out to Node. It requires the pinned `@typespec/compiler`'s minimum, Node 22 (decision 5). |

## Decisions

### 1. Ref resolution: tags and branches resolve to a commit

- `:ref` selects the cloazure-descriptors tag, branch or commit whose toolchain
  is used. It defaults to `default-ref`.
- `:ref` must match `[A-Za-z0-9][A-Za-z0-9._/-]*` with no `.` or `..`
  segments. `sha?` accepts lower-case SHAs of exactly 40 or 64 hex digits.
- A full SHA is used as is. Any other ref is resolved on every `load-descriptor` call with
  `git ls-remote <repo> refs/tags/<ref> refs/tags/<ref>^{} refs/heads/<ref>`.
  The peeled tag wins over the tag, and a tag wins over a branch. This uses
  git's protocol, not the GitHub REST API, so it has no rate limit, and it
  works with the SHA-256 repository.
- Everything after that is keyed by the resolved commit, so a tag or branch
  that moves is never served stale. The last resolution of each ref is kept
  under `refs/<repo>/names/`. If git can't reach the remote, that resolution
  is used with a warning, so a warm cache still works offline.
- The toolchain files come from
  `raw.githubusercontent.com/<repo>/<commit>/`, which isn't the REST API either.
- `:spec :commit` must be a full SHA. Abbreviated SHAs are rejected because they
  are ambiguous and can't serve as cache keys.
- `load-descriptor` returns the descriptor with `:cloazure.descriptor/typespec`. It
  records `:descriptors-repo`, `:ref`, the resolved `:descriptors-commit` and
  the `:emitter` pin. The descriptor JSON can't hold these: its `provenance`
  has `additionalProperties: false`, and descriptor spec section 2 keeps the
  descriptors commit out of it so that unchanged descriptors stay
  byte-identical.
- The overlay's `overlay-git-blob` stays a SHA-1 blob id, computed after CRLF to
  LF normalization, even though cloazure-descriptors is a SHA-256 repository.
  That matches what its generator records.

### 2. Cache layout and keys

The cache root is `:cache-dir`, which defaults to `~/.cloazure/cache`.

```text
toolchain/refs/<owner_repo>/<commit>/        package.json, package-lock.json, toolchain/emitter.edn
toolchain/refs/<owner_repo>/names/<ref>.edn  last resolution of a tag or branch
toolchain/emitters/cloazure-typespec-emitter-<commit>.tgz  (+ .edn origin sidecar)
toolchain/<toolchain-key>/                   npm ci install, tspconfig.yaml, .cloazure-toolchain.edn
toolchain/<toolchain-key>/specs/<sha>/       sparse checkout of a :spec
toolchain/<toolchain-key>/specs/path-<hash>/ copy of a :path
typespec/<toolchain-key>/<source-key>/<service-id>/<api-version|_default>.json
```

- **Spec checkouts** live under the toolchain, at `toolchain/<key>/specs/<sha>`,
  so that their library imports resolve to that toolchain's `node_modules`.
  This is the same approach as tsp-client's `TempTypeSpecFiles`. The cost is
  one checkout per toolchain.
- **Toolchain key:** the first 16 hex digits of sha256(lockfile bytes, emitter
  repo, emitter commit, emitter directory). Commits that pin the same
  toolchain share one install.
- **Source key:**
  - for `:spec`, sha256(repo, commit, directories)
  - for `:path`, sha256(content hash, entry name)
  - for an in-place checkout, sha256(content hash of its `.tsp` files and
    `tspconfig.yaml`, overlay path), with toolchain key
    `checkout-<lockfile and emitter hash>`
- The content hash covers relative paths and bytes. It skips `node_modules` and
  `.git`.
- Together this is the issue's (SHA or content hash, emitter commit,
  api-version) key. The lockfile is added so that a toolchain bump also
  invalidates cached output.
- Outputs, tarballs and copies are staged and then moved into place
  atomically. Toolchain installs, emitter downloads and spec checkouts are
  serialized with a file lock plus a per-JVM monitor.
- Nothing is pruned yet; see [#79](https://github.com/jeremymeng/cloazure/issues/79).

### 3. Getting the emitter, verified against its pinned sha256

`toolchain/emitter.edn` pins `:sha256`, the sha256 of the packed tarball
(option (b) of the review).

- **Pinning works because packing is reproducible.** cloazure-descriptors'
  generator fails when the packed tarball differs from `:sha256`
  (jeremymeng/cloazure-descriptors#2). In that PR's CI, the cached tarball
  missed, the emitter was built from source at `f63b2cf6…`, and the result
  matched `c8be86c5…`, the sha256 of the asset the `2026.12.0` release workflow
  built in an earlier run.
- **Download:**
  - For a tag ref, the tarball comes directly from
    `https://github.com/<repo>/releases/download/<tag>/cloazure-typespec-emitter-<commit>.tgz`,
    without calling the REST API. If that release doesn't attach the tarball,
    loading fails; other releases aren't searched.
  - For a SHA or branch ref, every release is paged through with the REST API
    until one attaches the tarball.
  - Release downloads go to signed storage URLs, so they never carry a token.
- **Verification:** the download must match `:sha256`. On a mismatch it fails
  with `:emitter-checksum-mismatch` and caches nothing.
  - Releases made before the field existed, including `2026.12.0`, are
    verified against the sha256 in their release notes instead, with a warning
    (`:verified-against :release-notes`). This is temporary. For a tag ref
    the notes are read from the release's web page,
    `https://github.com/<repo>/releases/tag/<tag>`, not the REST API; for a
    SHA or branch ref they come with the release that the API search found.
  - If neither gives a sha256, it fails with `:emitter-unverified`.
- **Cache:** an `.edn` sidecar records `:source`, `:tag`, `:url`, `:sha256` and
  `:verified-against`. A tarball without a matching sidecar is treated as
  missing, so a hand-seeded tarball is never trusted.
- **No release:** loading fails with `:no-emitter-release`, a `not-found`
  anomaly whose message reads "No release of <repo> attaches the emitter for
  commit X". Building from source is opt-in with `:build-emitter? true`:
  - It does a sparse fetch, `npm ci`, `npm run build`, and an `npm pack` of
    `dist/src`, like `scripts/emitter.mjs`. That needs a registry that serves
    the emitter's devDependencies.
  - Its `package.json` formatting differs from the JS script's, so its
    sha256 differs from the pin. That is only logged, and the sidecar records
    `:source :build`.
- **GitHub API failures**, including rate limiting, never count as "no
  release". The error suggests setting `GITHUB_TOKEN`.
- **The tarball is obtained before `npm ci`**, so a missing release fails fast.

Publishing `@cloazure/typespec-emitter` to npm (option (c)), so that the
lockfile's integrity hash covers it as it does for the Azure SDKs, is deferred
to the Clojars release work (H4).

### 4. Local `:path` provenance

A `:path` outside a cloazure-descriptors checkout, or one inside a checkout but
not in the manifest, has no commit.

- The descriptor schema and the pinned emitter both require `spec-commit` to be
  40 hex digits. So it is the all-zero SHA, the convention handwritten fixtures
  already use for "no commit", with `spec-repo` `"local"`.
- The content hash goes in its own field,
  `:cloazure.descriptor/typespec :content-hash "sha256:<hex>"`. It can't be
  mistaken for a git SHA, and it needs no schema or emitter change.
- Putting it in the descriptor JSON would need a schema change and a new
  emitter release, which are not part of W3.6.

### 5. Missing Node is a clear error

Before any network or disk work, `compile-file` runs `node --version` and
`npm --version`.

- If a process fails to start, the error has category `unsupported` and reason
  `:node-missing`, `:npm-missing` or `:git-missing`. The message names the tool
  and the required version.
- Node older than 22 gives `:node-version`. 22 is the `engines.node` minimum
  (`>=22.0.0`) of `@typespec/compiler` 1.18.0, which the default release pins.
- `tsp compile` errors give `incorrect` with `:compile-failed` and the
  compiler output.

### 6. In-place `:path` versus copy

- **In place:** a `:path` is compiled in place when one of its ancestors is a
  cloazure-descriptors checkout, meaning it contains `manifest.edn` and
  `package-lock.json`.
  - It uses that checkout's own `node_modules`, so its result reproduces a
    published descriptor.
  - An overlay at `<id>/client.tsp`, which imports
    `../.specs/<spec-dir>/client.tsp`, takes its service id and spec provenance
    from `manifest.edn` and records `overlay-path` and `overlay-git-blob`.
  - If the checkout's toolchain isn't installed, the error is
    `:toolchain-missing` and tells the user to run `npm ci` and
    `npm run generate`.
- **Copy:** any other `:path` is copied into `specs/path-<hash>/` without its
  `node_modules` and `.git`. It's then compiled with the pinned toolchain, so a
  user's local `node_modules` is never used, as with tsp-client.
  - Relative imports that leave the directory fail.
  - Its provenance follows decision 4.

## Consequences

- Compiles are reproducible for a given resolved commit.
  - The `^:integration` test compiles the KV Secrets 7.5 descriptor from
    `:spec` at Azure/azure-rest-api-specs `99aa1b09…`, with the `default-ref`
    toolchain and the release's emitter tarball, verified against the
    `emitter.edn` pin (`:verified-against :emitter-edn`) with no release-notes
    fallback. The result equals the descriptor published at that release apart
    from overlay provenance.
- Installs are only `npm ci` plus a verified download.
- The first `load-descriptor` call needs network access to GitHub and the npm registry. After
  that, a warm cache serves it offline.
- Each `load-descriptor` call with a tag or branch ref runs one `git ls-remote`.
- Unauthenticated GitHub REST API calls are limited to 60 an hour per IP. Tag
  refs, including the default, make no REST API calls; only SHA and branch refs
  do. Setting `GITHUB_TOKEN` lifts the limit.

## Review outcome (2026-12-12)

The user accepted the coordinator's recommendation on each review item.

1. **Spec cache location:** kept at `toolchain/<key>/specs/<sha>`, as tsp-client
   does (decision 2).
2. **Mutable refs:** tags and branches resolve to a commit first. The cache is
   keyed by that commit, and the ref and resolved commit are reported in
   `:cloazure.descriptor/typespec` (decision 1).
3. **Emitter trust root:** option (b). `toolchain/emitter.edn` pins the
   tarball's `:sha256`, and packing is reproducible
   (jeremymeng/cloazure-descriptors#2). The release-notes hash remains a
   fallback, with a warning, for releases without the pin; `2026.12.1` is
   the first release with it and was the initial default. Option (c),
   publishing the emitter to npm, is deferred to H4 (decision 3).
4. **GitHub API dependency:** tag refs download directly from
   `releases/download/<tag>/<asset>` and read any release-notes fallback from
   the release web page. The REST API is used only to find the release for
   SHA refs (decision 3).
5. **Release search depth:** every release is paged through (decision 3).
6. **Local provenance:** the content hash is reported separately as
   `sha256:<hex>`, and `spec-commit` is the all-zero SHA. A prefixed
   `spec-commit` would fail the schema and the pinned emitter (decision 4).
7. **Node minimum:** the TypeSpec compiler's minimum rather than tsp-client's
   22.13. The review recorded that minimum as Node 20, but the pinned
   `@typespec/compiler` 1.18.0 declares `>=22.0.0`, so 22 is required
   (decision 5).
8. **Cache eviction:** deferred to
   [#79](https://github.com/jeremymeng/cloazure/issues/79).
9. **Build fallback:** opt-in with `:build-emitter? true`. By default, a
   missing release fails with "No release of <repo> attaches the emitter for
   commit X" (decision 3).

## Amendment: default toolchain drift (2026-12-12)

The amendment moved the default to
[`2026.12.2`](https://github.com/jeremymeng/cloazure-descriptors/releases/tag/2026.12.2),
whose emitter pin is `4dc86919ad1c19d3de864b6afa452664ae2cd112`. This brought
local compilation the `service.resource-provider-namespace` field from
[ADR 0028](0028-descriptor-resource-provider-namespace.md). Later defaults
follow the procedure below; `default-ref` names the current one. The default ref
selects a toolchain, not which local spec to load; it needs updating when
emitter changes should reach local-loading users.

`.github/workflows/emitter-drift.yml` runs `clojure -M:emitter-drift`. It reads
`toolchain/emitter.edn` at the default ref using authenticated `gh`, then compares
the checked-out commit's `emitter/` packed inputs with those at the pinned
emitter commit, by git object SHA. The packed inputs are the top-level entries
that cloazure-descriptors' `packEmitter` builds or packs: `src/`,
`package.json`, `package-lock.json`, `tsconfig.json`, `tsconfig.build.json`,
`README.md` and `LICENSE`. An input present on only one side is drift. Other
entries such as `test/` and `eslint.config.js` cannot change the pinned tarball
and are ignored, so a test-only emitter change is not drift. Different commits
with identical inputs pass. No timestamps or release ordering are involved.

Drift emits a non-blocking warning on PRs, including PRs that change `emitter/`.
It fails on pushes to `main`, daily scheduled runs, and manual dispatches.
API/command errors are explicit failures (non-blocking on PRs), not matches.
This avoids a release cycle deadlock: an emitter change must merge before a
descriptors release can pin it. A red main run during that interval is expected.

To resolve drift, release cloazure-descriptors with the new emitter commit and
its verified tarball, then bump `default-ref` in
`modules/descriptor/src/cloazure/descriptor/typespec.clj` to that release, and
the release the root README names; other tests and docs refer to
`default-ref`. Run the
local-loading integration tests against the release. The check becomes green
when the packed inputs match again.

## Amendment: emitter pins come from `main` (2026-12-19)

**Decision.** A cloazure-descriptors release pins only emitter commits that are
reachable from cloazure `main`. That repository's CI fails when
`toolchain/emitter.edn` names any other commit. Feature branches in cloazure
(such as `feature/storage`) may carry service onboarding, but emitter, schema
and runtime changes that a descriptors release needs land on `main` first.

**Why.** Local loading compiles with the emitter that the selected release
pins, so each cloazure version must be able to decode what that emitter
writes. If a release pinned a feature-branch emitter and the branch never
merged, cloazure `main` could not adopt that release or any later one, and the
pin would vanish if the branch were deleted. Moving the emitter into
cloazure-descriptors was rejected: it would remove this drift check, but every
descriptor feature changes the emitter together with the schema and the
runtime codec, and that would then need linked PRs and feature branches in
both repositories.
