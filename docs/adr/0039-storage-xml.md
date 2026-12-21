# ADR 0039: Descriptor XML and shared Storage protocol support

- **Status:** Accepted
- **Work item:** [WStorage.2](https://github.com/jeremymeng/cloazure/issues/148)

## Context

Azure Queue, File Share, Blob, and Data Lake describe XML bodies alongside
raw uploads/downloads, fixed query values, a version header, and metadata
headers. The probe used `Azure/azure-rest-api-specs` at
`da3bbe59ba9d7c03f07679671bbdf2112a86abf0` and the existing emitter toolchain
(TypeSpec 1.18.0 and TCGC 0.74.0). Queue's list response exposed XML `Queues`
and `NextMarker` but logical wire keys `queueItems` and `nextMarker`. TCGC
also retained literal query strings in paths and exposed `x-ms-version` as
an on-client header with a version-specific default.

## Decision

- Extend descriptor v1 additively. Model and property XML names, scalar
  attributes, unwrapped scalar text, wrapped and unwrapped arrays, and
  record-like dictionaries with dynamic child elements are described
  separately from JSON. The model codec
  maps XML to the same logical wire keys, types and Malli schemas. XML
  namespaces, mixed text/element content, and `xsi:nil` are not modeled.
  Unwrapped scalar text can coexist with attributes on the same element,
  preserving File Share's `StringEncoded` value and flag as separate fields.
- Use the JDK's StAX implementation without a new runtime dependency. Disable
  DTD and external entity processing and reject documents that declare a
  DTD. Bound XML nesting. Malformed typed bodies are codec faults; malformed
  error bodies retain the HTTP error and its header code. Recognize a
  Storage `<Error>` under an XML media type, retaining nested details and
  keeping `x-ms-error-code` as the authoritative code when present.
- Emit fixed route query values as constant query parameters. Keep
  `x-ms-version` in the header with the projected default and expose it
  through the client API-version binding. Prefix header dictionaries expand
  `x-ms-meta-*` entries and collect their response suffixes, normalized to
  lower case by the HTTP layer. Use `:return :response` and its
  `:cloazure/headers` metadata for a bodyless response with a collection.
- For XML body paging, project the body before extracting item and
  continuation paths. No XML-specific paging metadata is needed, and the
  raw and descriptor JSON paging paths stay unchanged. The continuation is
  opaque; an absent or empty `NextMarker` ends iteration.
- Write `rfc3339-fixed-width` as UTC with exactly seven fractional digits,
  truncating any finer precision, for both XML elements and header values.
  Ordinary RFC 3339 formatting and the permissive reader are unchanged.

## Rollout

This change adds infrastructure only. Queue goes first, followed by File
Share, Blob, and Data Lake; their descriptors and live tests are separate.
Keep the `cloazure-descriptors` release and the default-ref update in that
handoff. Storage auth is Entra ID only; SAS and Shared Key are not added.
Multipart, Blob quick query, and large-upload conveniences are deferred.

For the next Queue phase, pin the spec commit above with API version
`2026-04-06` and provider namespace `Microsoft.Storage`. The Queue spec
already declares Entra ID with the `https://storage.azure.com/.default` scope.
The descriptors repository overlay should import the upstream client and
correct two protocol details:

```typespec
import "../.specs/specification/storage/data-plane/QueueStorage/client.tsp";
using Azure.ClientGenerator.Core;

#suppress "@azure-tools/typespec-client-generator-core/client-option" "Storage collection header"
@@clientOption(Storage.Queues.MetadataHeaders.metadata, "collectionHeaderPrefix", "x-ms-meta-", "clojure");
@@TypeSpec.Xml.name(Storage.Queues.QueueServiceStats, "StorageServiceStats");
```

For Blob, use the emitter's [scoped `exclude` client option](../../emitter/README.md)
on both `submitBatch` operations and `BlockBlob.query`. This omits the operations
before descriptor validation without overriding existing upstream `@@scope`
decorators, whose negated scope lists do not compose in the pinned TCGC.

Storage operations that act on the endpoint resource itself have no route,
which TypeSpec reports as `/`. Their endpoint (`{url}`) already addresses the
account, queue, share, file, container, blob, file system or path, so the
emitter writes that bare `/` as an empty `http.path` for every service. This
matches the `omitSlashFromEmptyRoute` (C#, Python) and `includeRootSlash: false`
(JS) client options that the upstream Queue, File, Blob and Data Lake
`client.tsp` files set, and the Rust emitter, which appends
nothing to the client endpoint for such a route. An empty path on a host-only
endpoint still requests `/`, and no non-Storage descriptor had a `/` route, so
those descriptors are unchanged. Overlays no longer need `@route("?")` for this.
