# ADR 0031: Runtime descriptor resolution and prefetch

- Status: accepted
- Date: 2026-12-12
- Work item: [W3b.2](https://github.com/jeremymeng/cloazure/issues/34)
- Contracts: [architecture section 6.2](../architecture.md#62-runtime-resolution),
  [ADR 0016](0016-descriptor-loader-index.md),
  [ADR 0022](0022-local-typespec-loading.md)

## Review outcome (2026-12-12)

All seven decisions were approved without changes.

## Context

Published descriptors live in
[`jeremymeng/cloazure-descriptors`](https://github.com/jeremymeng/cloazure-descriptors).
Each release tag holds `descriptors/<service>/<api-version>.json` and an
`index.json` (`index-version` 1) that maps every service and api-version to
its `path` and the `sha256` of the file's bytes. That repository uses git's
SHA-256 object format, so its commits have 64 hex digits. Section 6.2 fixes
the order classpath, cache, fetch; this ADR settles the details W3b.2 had to
choose. Cache pruning is separate
([#79](https://github.com/jeremymeng/cloazure/issues/79)).

## How others do it

No Azure SDK language loads service metadata at runtime: the emitters
generate code, and
[tsp-client](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/git.ts#L12-L21)
fetches specs from GitHub only at generation time. The closest analogues are
outside Azure:

| Concern | Cognitect aws-api | Go modules | cloazure (this ADR) |
|---|---|---|---|
| Where metadata comes from | One Maven artifact per service; the runtime reads [`cognitect/aws/<service>/service.edn` from the classpath](https://github.com/cognitect-labs/aws-api/blob/1012ba936c5ce4dab72fc890536b525d3b842897/src/cognitect/aws/service.clj#L15-L31) and never fetches. | A module proxy ([`GOPROXY`](https://go.dev/ref/mod#goproxy-protocol)), cached in the module cache. | Classpath first (a descriptor jar or `prefetch`), then a local cache, then GitHub or a mirror. |
| Integrity | Maven's own. | Every download is checked against [`go.sum` and the checksum database](https://go.dev/ref/mod#authenticating). | Cached and fetched files are checked against `index.json` at the resolved commit. |
| Offline | Always. | [`GOPROXY=off`](https://go.dev/ref/mod#environment-variables) turns a download into an error. | `{:fetch? false}` or `CLOAZURE_OFFLINE=1`. |
| Mirrors | Maven mirrors. | Any `GOPROXY` URL. | `:mirror-url` / `CLOAZURE_DESCRIPTORS_MIRROR`. |

## Decisions

### 1. One public entry point and its result

- `cloazure.descriptor/load-descriptor` takes one map. Without `:source` it resolves a
  published descriptor (`cloazure.descriptor.resolve/load-descriptor`); with
  `:source :typespec` it compiles locally (ADR 0022). Any other `:source` is
  an `incorrect` anomaly.
- `:service` and `:api-version` are required; there is no "latest" default.
  `:ref` defaults to `typespec/default-ref`, the same release local TypeSpec
  loading uses. Other options: `:fetch?`, `:mirror-url`, `:descriptors-repo`
  and `:cache-dir` (default `~/.cloazure/cache`, shared with ADR 0022).
- The descriptor gains `:cloazure.descriptor/resolution`: `:from`
  (`:classpath`, `:cache` or `:fetch`), plus `:resource`, or `:file`,
  `:descriptors-repo`, `:ref`, `:commit` and `:sha256`. As with
  `:cloazure.descriptor/typespec`, this stays out of the descriptor JSON.
- After loading, the descriptor's `service.id` and `service.api-version` must
  match the request (`:descriptor-mismatch`), so a misplaced file is caught.

### 2. Classpath wins regardless of `:ref`

A resource at `cloazure/descriptors/<service>/<api-version>.json` is used
whatever `:ref` says, as section 6.2's "first hit wins" requires. Classpath
descriptors are part of the application, like aws-api's, and are not
checked against an index. A project that changes its ref must run `prefetch`
again.

### 3. Refs resolve over git's smart-HTTP protocol

- A full SHA (40 or 64 hex digits) is used as is.
- Other refs are resolved from the ref advertisement at
  `https://github.com/<repo>.git/info/refs?service=git-upload-pack`. That is
  plain HTTP: no `git` executable (unlike ADR 0022, which already needs git
  for spec checkouts), no rate-limited REST call, and it lists 64-digit ids.
  A peeled annotated tag wins over the tag, and a tag over a branch.
- A **tag is resolved once** and recorded under
  `descriptors/<repo>/refs/tags/`, as section 6.2 says; release tags are not
  moved. This differs from ADR 0022, which re-resolves on every compile.
- A **branch is resolved on every load** while fetching is allowed. Its last
  resolution is used offline, or with a warning when GitHub is unreachable.

### 4. Cache layout and verification

- `<cache-dir>/descriptors/<owner>_<repo>/<commit>/index.json` and
  `.../<commit>/descriptors/<service>/<api-version>.json`. A commit's files
  never change; writes are atomic.
- A descriptor is checked against its `sha256` in `index.json` on **every**
  read, not only after download. A fetched file that doesn't match is never
  cached (`:checksum-mismatch`, a `fault`). A cached file that doesn't match
  is deleted; it is fetched again when fetching is allowed and is a
  `:checksum-mismatch` error otherwise.
- `index.json` is the trust anchor: it is fetched over HTTPS at the commit and
  is not itself verified. An `index-version` other than 1 is `unsupported`.

### 5. Mirrors and `GITHUB_TOKEN`

- `:mirror-url`, else `CLOAZURE_DESCRIPTORS_MIRROR`, replaces
  `https://raw.githubusercontent.com/<repo>`; files are read from
  `<mirror>/<commit>/<path>`. The mirror is trusted for `index.json` as GitHub
  is.
- Ref resolution still goes to GitHub. Behind a mirror without GitHub
  access, pin a full SHA or `prefetch`.
- `GITHUB_TOKEN` is sent to GitHub only (`Bearer` to the raw host, `Basic
  x-access-token` to git), never to a mirror.

### 6. Offline mode

`{:fetch? false}` or `CLOAZURE_OFFLINE` set to `1` or `true` turns any
network access into an `unavailable` anomaly with reason `:offline` that
suggests `prefetch`. The variable wins over `:fetch? true`, so it can enforce
offline runs in CI. A warm cache (recorded tag, cached index and file) works
offline.

### 7. The `prefetch` tool

- `cloazure.descriptor.prefetch/prefetch` lives in the module's `src/`, not in
  `modules/descriptor/build/prefetch.clj` as the plan's "Owns" column says,
  so that it ships in the published jar that `-T` tool aliases depend on:

  ```clojure
  ;; deps.edn
  :aliases {:cloazure {:deps {io.github.jeremymeng/cloazure-descriptor {:mvn/version "..."}}
                       :ns-default cloazure.descriptor.prefetch}}
  ;; cloazure.edn
  {:ref "2026.12.4"                                ; optional
   :services {"keyvault.secrets" ["7.5" "7.6"]}
   :resources "resources"}                         ; optional
  ```

- `clojure -T:cloazure prefetch` resolves each entry through the cache and
  fetch steps (never the classpath), loads it to validate it, and writes it to
  `<resources>/cloazure/descriptors/<service>/<api-version>.json`, skipping
  unchanged files. Arguments override the config's keys; `:config` picks
  another file. It doesn't delete files that are no longer listed.

## Consequences

- The runtime needs no Node, git or GitHub REST quota, and works offline
  after `prefetch` or a warm cache.
- A compromised mirror can serve a matching tampered index and descriptor;
  checksums only catch corruption or a file that disagrees with its index.
- Changing `default-ref` changes which release unpinned callers resolve.
