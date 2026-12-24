# Release History

All cloazure modules share one version and are released together
([ADR 0038](docs/adr/0038-release-versioning.md)). Sections use the Azure SDK
changelog format: `## <version> (<Unreleased|YYYY-MM-DD>)`. Before tagging a
release, set its date here; the release workflow publishes only a dated
section, and uses it as the GitHub release notes. See
[Releasing](CONTRIBUTING.md#releasing).

## 0.1.0-alpha.4 (Unreleased)

### Features Added

### Breaking Changes

### Bugs Fixed

### Other Changes

## 0.1.0-alpha.3 (2026-12-24)

### Features Added

- Azure Monitor Metrics Query (`monitor.query-metrics`, API `2024-02-01`)
  through the generic client with Microsoft Entra ID: multi-resource metric
  queries against a regional endpoint, with dimension filters and time series.
- Azure Monitor Logs Query (`monitor.query-logs`, API `v1`) through the
  generic client with Microsoft Entra ID: workspace, resource and batch KQL
  queries returning result tables, with statistics and partial errors.
- Azure AI Document Intelligence (`documentintelligence`, API `2024-11-30`)
  through the generic client with Microsoft Entra ID: analyze prebuilt models
  from a URL, base64 JSON or raw binary, and poll for the decoded result.
- Azure Key Vault Keys (`keyvault.keys`, API `2026-04-01`) through the
  generic client with Microsoft Entra ID: create and list key versions,
  sign and verify digests, and delete disposable keys.
- Azure Key Vault Certificates (`keyvault.certificates`, API `2026-04-01`)
  through the generic client with Microsoft Entra ID: create a self-signed
  certificate, wait for issuance, read the public certificate and its
  versions, and delete the disposable certificate.
- Experimental `cloazure.descriptor.facade.alpha` tool: generate static
  wrapper namespaces over the dynamic client from a pinned descriptor, for
  IDE completion, hover with request and result shapes, and clj-kondo arity
  checks. Its namespace and output format may change or be removed.

### Other Changes

- The default cloazure-descriptors release is now `2026.12.14`, which adds
  `keyvault.certificates` and includes `keyvault.keys`, `documentintelligence`,
  and both Azure Monitor Query descriptors.

## 0.1.0-alpha.2 (2026-12-21)

### Features Added

- Azure Queue Storage (`storage.queue`, API `2026-04-06`) through the
  generic client with Microsoft Entra ID, including marker paging, queue
  metadata, and the message lifecycle.
- Azure File Share Storage (`storage.file-share`) through the generic client
  with Microsoft Entra ID, including share, directory, and file operations,
  directory listings, range uploads, downloads, and metadata.
- Azure Blob Storage (`storage.blob`) through the generic client with Microsoft
  Entra ID, including flat and hierarchical listings, block upload, binary
  downloads and ranges, and metadata.
- Azure Data Lake Storage (`storage.datalake`, API `2026-06-06`) through the
  generic client with Microsoft Entra ID, including filesystem and path
  lifecycles, binary append and read, POSIX ACLs, and continuation paging.
- TypeSpec overlays can exclude operations from Clojure descriptors with a
  scoped `exclude` client option, including operations with unsupported payloads.

### Bugs Fixed

- The TypeSpec emitter preserves an empty resource route as an empty
  `http.path`, so the operation addresses the endpoint URL itself instead of
  appending `/`. Regenerated File Share and Queue descriptors now use empty
  paths for these operations, and the Blob and DataLake overlays no longer
  need their `@route("?")` workarounds.
- The DataLake overlay models list-paths `is-directory` and `content-length`
  as strings, matching the JSON response. The File Share overlay makes the
  listing `prefix` and directory `content-length` optional; file entries
  retain their required `content-length`.

### Other Changes

- The default cloazure-descriptors release is now `2026.12.10`, which adds
  `storage.datalake` descriptors (2026-06-06). It includes the `appconfig`,
  `arm.resources` and `loadtesting` spec updates with new api-versions, the
  `storage.blob` and `storage.file-share` descriptors with optional Blob
  listing `deleted` and `snapshot` fields, and pins an emitter that supports
  the scoped `exclude` client option, XML payloads and the other Storage
  protocol shapes (ADR 0039).

## 0.1.0-alpha.1 (2026-12-16)

First alpha. The API may still change between alphas.

### Features Added

- `cloazure-core`: the request pipeline and policies (request id, user agent,
  retry, redirect, logging, bearer token and API-key auth), `ex-info` errors
  with Cognitect anomaly categories, the `TokenCredential` protocol,
  `CompletableFuture` helpers and cancellation, paging and long-running
  operation engines, and the JSON, form and scalar wire serde.
- `cloazure-http-jdk`: the default `java.net.http` transport.
- `cloazure-identity`: Microsoft Entra ID credentials in Clojure: the default
  chain, a chained credential, Azure CLI, Azure Developer CLI and managed
  identity.
- `cloazure-identity-java`: a bridge to any credential from the Java
  `azure-identity` library.
- `cloazure-descriptor`: loading service descriptors from
  [cloazure-descriptors](https://github.com/jeremymeng/cloazure-descriptors)
  releases (default `2026.12.4`), from local files, or compiled from local
  TypeSpec, with a model codec between kebab-case Clojure maps and the wire,
  including JSON merge patch bodies.
- `cloazure-client`: the generic data-driven client: `invoke`, `items`,
  `begin`, `doc`, sync and `CompletableFuture` variants, and "did you mean"
  hints for unknown names.
- `cloazure-malli`: request and response validation, Malli schemas in
  `az/doc`, and `az/example`.
- `cloazure-otel`: OpenTelemetry spans for operations and HTTP attempts.
- `cloazure-async`: core.async channels for results and list items.
- `cloazure-test`: recording and playback with the Azure SDK test proxy.
- Tested live against Key Vault Secrets, App Configuration, Resource Manager
  (resource groups and resources), Load Testing and Azure AI Content Safety.
