# ADR 0022: Local TypeSpec loading

- Status: proposed (awaiting the user's review; see "Review items")
- Date: 2026-12-12
- Work item: [W3.6](https://github.com/jeremymeng/cloazure/issues/31)
- Contracts: [architecture section 6.3](../architecture.md#63-direct-tsp-loading-dev--unreleased-specs),
  [ADR 0014](0014-client-customization-overlays.md),
  [ADR 0016](0016-descriptor-loader-index.md)

## Context

`cloazure.descriptor.typespec/load` compiles a TypeSpec project into a
descriptor on the developer's machine, for specs that cloazure-descriptors has
not published yet. The input is `{:source :typespec :path …}` or
`{:source :typespec :spec {:repo :commit :directory …}}`.

The output has to match a published descriptor. To do that, local compiles must
use the same TypeSpec libraries and emitter that cloazure-descriptors used. That
repository pins them in its root `package.json` and `package-lock.json` and in
`toolchain/emitter.edn`. Its first release is
[`2026.12.0`](https://github.com/jeremymeng/cloazure-descriptors/releases/tag/2026.12.0)
(commit `553f205d…`). It attaches `cloazure-typespec-emitter-<commit>.tgz`,
and the release notes give the tarball's sha256. cloazure-descriptors uses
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
| Toolchain pin | Each SDK repo checks in `eng/emitter-package.json` and `eng/emitter-package-lock.json`, for example [JS](https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/eng/emitter-package.json), [Python](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/eng/emitter-package.json) and [Go](https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/eng/emitter-package.json). The emitter is an npm package listed there, so the lockfile's integrity hash covers it. | cloazure-descriptors' root `package.json` and `package-lock.json`, fetched at `:ref`. The emitter isn't published to npm, so `toolchain/emitter.edn` pins its commit and a release attaches the tarball. |
| Install | The lockfile is copied in as `package-lock.json` and [`npm ci`](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/commands.ts#L466-L485) runs in a temporary `TempTypeSpecFiles`, with the spec underneath so that imports resolve to its `node_modules`. | `npm ci`, then `npm install --no-save <emitter tgz>`, run in a cached toolchain directory. Specs go underneath it for the same import resolution. |
| Local spec | [`--local-spec-repo`](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/commands.ts#L329-L353) copies the directory and skips `node_modules`. | `:path` is copied the same way. Inside a cloazure-descriptors checkout it compiles in place (decision 5). |
| Reuse | None. `TempTypeSpecFiles` is [deleted after each run](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/commands.ts#L506-L512) unless `--save-inputs` is given. | Installs, spec checkouts and outputs are cached (decision 2), because `load` can be called repeatedly from a REPL. |
| Node | tsp-client is itself a Node CLI and [requires Node 22.13+](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/README.md#prerequisites). | A JVM library that shells out to Node 20+, so it has to detect a missing Node itself (decision 4). |

## Decisions

### 1. Ref resolution: tag or full SHA, 40 or 64 hex digits

- `:ref` selects the cloazure-descriptors tag or commit whose toolchain is used.
  It defaults to `default-ref`, currently `"2026.12.0"`.
- `:ref` must match `[A-Za-z0-9][A-Za-z0-9._-]*`, which rejects paths and
  `..`. `sha?` accepts lower-case SHAs of exactly 40 or 64 hex digits.
- `:spec :commit` must be a full SHA. Abbreviated SHAs are rejected because they
  are ambiguous and can't serve as cache keys.
- A ref is resolved by fetching `package.json`, `package-lock.json` and
  `toolchain/emitter.edn` from `raw.githubusercontent.com/<repo>/<ref>/`, which
  accepts tags and SHAs alike. The emitter commit in `emitter.edn` must be a
  SHA.
- The overlay's `overlay-git-blob` stays a SHA-1 blob id, computed after CRLF to
  LF normalization, even though cloazure-descriptors is a SHA-256 repository.
  That matches what its generator records.

### 2. Cache layout and keys

The cache root is `:cache-dir`, which defaults to `~/.cloazure/cache`.

```text
toolchain/refs/<owner_repo>/<ref>/    package.json, package-lock.json, toolchain/emitter.edn
toolchain/emitters/cloazure-typespec-emitter-<commit>.tgz  (+ .edn origin sidecar)
toolchain/<toolchain-key>/            npm ci install, tspconfig.yaml, .cloazure-toolchain.edn
toolchain/<toolchain-key>/specs/<sha>/          sparse checkout of a :spec
toolchain/<toolchain-key>/specs/path-<hash>/    copy of a :path
typespec/<toolchain-key>/<source-key>/<service-id>/<api-version|_default>.json
```

- **Toolchain key:** the first 16 hex digits of sha256(lockfile bytes, emitter
  repo, emitter commit, emitter directory). Refs that pin the same toolchain
  share one install.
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

### 3. Getting the emitter

1. Look for a cloazure-descriptors release that attaches
   `cloazure-typespec-emitter-<commit>.tgz`:
   - For a tag ref, try `releases/tags/<ref>` first.
   - Otherwise, or if that release doesn't attach the tarball, search the 100
     most recent releases.
2. Take the sha256 from the paragraph of the release notes that names the asset.
   If there is none, fail with `:emitter-unverified`.
3. Download `browser_download_url`. No token is sent, because the URL redirects
   to signed storage. Check the sha256; on a mismatch, fail with
   `:emitter-checksum-mismatch` and cache nothing.
4. Move the tarball into place and write an `.edn` sidecar recording `:source`,
   `:tag`, `:url` and `:sha256`. A tarball without a sidecar is treated as
   missing, so a hand-seeded tarball is never trusted.
5. Build from source only when no release attaches the tarball: a sparse fetch
   of the emitter directory at the commit, `npm ci`, `npm run build`, and an
   `npm pack` of `dist/src` with the dev-only fields stripped. This mirrors
   cloazure-descriptors' `scripts/emitter.mjs`. The sidecar records
   `:source :build`.
6. GitHub API failures, including rate limiting, are not treated as "no
   release". They raise an error that suggests setting `GITHUB_TOKEN`, so an
   outage never silently switches to building from source.

With the release path, a normal install doesn't need the emitter's
devDependencies (TypeScript, ESLint and so on). Those are what broke `npm ci`
on a machine whose npm feed lacked `typescript-eslint@8.75.0`.

### 4. A clear error when Node is missing

Before any network or disk work, `compile-file` runs `node --version` and
`npm --version`.

- If a process fails to start, the error has category `unsupported` and reason
  `:node-missing`, `:npm-missing` or `:git-missing`. The message names the tool
  and the required version.
- Node older than 20 gives `:node-version`.
- `tsp compile` errors give `incorrect` with `:compile-failed` and the
  compiler output.

### 5. In-place `:path` versus copy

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
  - Its provenance is `spec-repo "local"`, and `spec-commit` is the first 40
    hex digits of its content hash.

## Consequences

- Compiles are reproducible for a given `:ref`. The `^:integration` test
  compiles the KV Secrets 7.5 descriptor from `:spec` at
  Azure/azure-rest-api-specs `99aa1b09…` with the `2026.12.0` toolchain and the
  release's emitter tarball. The result equals the descriptor published at
  `2026.12.0` apart from overlay provenance.
- Installs are only `npm ci` plus a verified download, unless no release exists
  for the emitter commit.
- The first `load` needs network access to GitHub and the npm registry. After
  that, the cache serves it offline.
- Unauthenticated GitHub API calls are limited to 60 an hour per IP. Shared IPs
  hit this limit, as happened during this work. Setting `GITHUB_TOKEN` avoids
  it.

## Review items

1. **Spec cache location.** The issue says `~/.cloazure/cache/specs/<sha>`. This
   implementation uses `toolchain/<key>/specs/<sha>` so that spec imports
   resolve to the toolchain's `node_modules`, as with tsp-client's
   `TempTypeSpecFiles`. The cost is one checkout per toolchain. Accept this, or
   keep `specs/<sha>` and pass the library path some other way?
2. **Mutable refs.** Fetched toolchain files are cached under the ref name for
   good. A moved tag is never refetched, and a branch name such as `main` is
   accepted and frozen. Should non-SHA refs be resolved to a SHA first
   (one API call), or should branch names be rejected?
3. **Emitter trust root.** The sha256 and the tarball come from the same
   release, so the check catches corruption and tampering in transit but not a
   compromised release. The alternatives are:
   - (a) cross-check GitHub's asset `digest` field
   - (b) record the sha256 in `toolchain/emitter.edn` at the ref, fetched
     without the API
   - (c) publish `@cloazure/typespec-emitter` to npm so that the lockfile's
     integrity hash covers it, as the Azure SDKs do
4. **GitHub API dependency.** Finding the release uses the REST API, which
   enforces the rate limit. Option (b) above, plus the direct
   `releases/download/<tag>/<asset>` URL, would avoid the API for tag refs.
5. **Release search depth.** Only the 100 most recent releases are searched for
   a SHA ref or an untagged emitter. Is that enough, or should the search
   paginate?
6. **Local provenance.** `spec-commit` for a plain `:path` is a 40-hex content
   hash, which looks like a SHA-1. Would a distinct field or prefix be better?
7. **Node minimum.** This implementation requires Node 20+; tsp-client requires
   22.13+. Should cloazure require the same?
8. **Cache eviction.** Nothing is ever pruned. Is a cleanup function needed
   now, or later?
9. **Build fallback.** It still needs a registry that serves the emitter's
   devDependencies. Should it be opt-in, failing by default with "no release
   for emitter commit X"?
