# ADR 0015: Emitter paging, LRO, multi-version output, provenance and goldens

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-11
- Work item: [W3.2](https://github.com/jeremymeng/cloazure/issues/27)
- Sources: [descriptor spec](../descriptor-spec.md) sections 2, 5-7,
  [ADR 0003](0003-descriptor-v1.md), [ADR 0013](0013-emitter-mapping.md),
  [ADR 0014](0014-client-customization-overlays.md) (accepted in PR #70)

## Context

W3.1 emits basic operations and rejects paging and LRO methods, `api-version:
all`, and takes the spec source as required options. W3.2 adds descriptor
sections 6-7, `lro-paging`, one descriptor per api-version, the overlay
provenance that ADR 0014 decision 7 assigns to W3.2, and goldens compiled from
Key Vault Secrets, App Configuration and ARM Resources.

TCGC 0.74 exposes paging as `SdkPagingServiceMetadata` and LROs as
`SdkLroServiceMetadata`. Choices were compared with the Azure emitters at:

- `Azure/typespec-azure` [`8f4fc2f`][ta] (TCGC, `typespec-azure-core`, TS and Go)
- `microsoft/typespec` [`64ff7c6`][ms] (C#, Python and Java)
- `Azure/typespec-rust` [`fdafd98`][ru]

Those heads carry TCGC 0.75. Every mapping below was also checked against
TCGC 0.74 by the vitest cases in `emitter/test/paging-lro.test.ts`.

## Decisions

1. **Paging paths use JSON wire names.** `item-path`, `next-link-path` and a
   body continuation `path` are TCGC `pageItemsSegments`, `nextLinkSegments`
   and `continuationTokenResponseSegments` mapped to their JSON wire names
   (`serializationOptions.json.name`). C#, Python and Java do the same
   ([C#][cs-paging], [Python][py-paging], [Java][java-paging]); TS uses client
   names because its runtime reads deserialized objects ([TS][ts-paging]).
   The descriptor spec requires wire paths so the core paging engine works
   without the model codec. A header continuation token becomes
   `{"in":"header","header":<wire name>}`, and `request-param` is the
   descriptor name of the operation parameter bound to
   `continuationTokenParameterSegments`.
2. **Unrepresentable paging fails emission.** Descriptor v1 next links are
   response-body paths fetched with GET. A next link in a response header
   (only C# supports it; Python, Java and Go reject or skip it
   ([Go][go-paging])), a `POST` next link (`@Legacy.nextLinkVerb`), and a
   method with both a next link and a continuation token are reported as
   `unsupported`. `nextLinkOperation` maps to `next-link-op` by operation
   name; TCGC never sets it at these revisions ([TCGC][tcgc-paging]).
3. **Paging with neither a next link nor a token fails.** The
   schema's paging `oneOf` needs one of the two. Go and Rust emit a one-page
   pager ([Go][go-paging]); C#, TS and Python degrade to "stop after the first
   page". Guessing `nextLink` would invent metadata, so the emitter reports
   `unsupported`. If a pilot needs it, the contract can allow a null
   `next-link-path` with a null `continuation` later.
4. **`next-link-reinject` lists only what TCGC reports.** TCGC fills
   `nextLinkReInjectedParametersSegments` only for
   `Azure.Core.Legacy.parameterizedNextLink<[...]>` ([TCGC][tcgc-reinject]);
   a plain `@nextLink` has none. Each segment maps to the descriptor name of
   its operation parameter (or client-param reference), like C# and Go
   ([C#][cs-paging], [Go][go-reinject]). The emitter does not add
   `api-version` implicitly, so all three goldens have empty lists, while
   the hand-written `paging-next-link.json` fixture reinjects `api-version`.
   Whether the paging runtime (W4.x) keeps the next link's own `api-version`
   unchanged is a runtime decision, not emitter metadata.
5. **`final-state-via` comes from TCGC; custom values follow the contract.**
   The four standard values pass through. `custom-operation-reference` maps
   to `operation-location` with the `lro-custom-operation-reference` warning,
   as C# and Rust do ([C#][cs-final], [Rust][ru-lro]). `custom-link` (a
   polling or final-result link in a response-body field or a non-standard
   header, [azure-core][core-final]) fails with `lro-custom-link`, as in C#.
   TS silently omits both ([TS][ts-lro]); Go, Python and Java do not read
   `finalStateVia`.
6. **`final-type` is the logical result.** `final-type` is TCGC
   `finalResponse.result` and `result-path` the wire names of
   `finalResponse.resultSegments`; a missing `finalResponse` (void final
   result, [TCGC][tcgc-final]) gives null for both. TS and Go also use the
   logical result plus its path ([TS][ts-lro], [Go][go-lro]); C# keeps the
   envelope. This matches the WC.2 `lro-operation-location.json` fixture.
7. **`polling.default-interval-ms` is always 1000.** TypeSpec and
   TCGC carry no interval, and no emitter sets one: TS passes a caller option
   to core-lro and Go relies on azcore's default. The WC.2 fixtures use 1000;
   `Retry-After` takes precedence at runtime.
8. **`lro-paging`.** TCGC `lropaging` maps to `lro-paging` with both
   metadata objects, and `paging` describes the final result
   ([TCGC][tcgc-lropaging]), as in TS, Go, C#, Python and Java
   ([TS][ts-lropaging]); Rust skips such methods ([Rust][ru-lropaging]).
9. **Non-2xx normal responses are dropped with a warning.** (Superseded by
   [ADR 0036](0036-declared-non-2xx-responses.md).) ARM
   `checkExistence` declares 404 as a normal response, but descriptor
   `responses` are 2xx only. The emitter drops it and warns
   `non-success-response`, so the runtime raises a 404 service error that
   callers can catch. The alternative, a contract change allowing non-2xx
   statuses in `responses`, is left for when a runtime needs boolean results.
10. **One descriptor per api-version.** `api-version: all` emits
    every version declared with `@versioned`, each from its own TCGC context so
    TCGC projects the program to that version. Every run, including a single
    version, writes `<service-id>/<api-version>.json`, matching
    `cloazure-descriptors/descriptors/<id>/<version>.json` (architecture
    section 6.1). W3.1 wrote `<service-id>.json`. An unversioned service still
    needs an explicit version.
11. **Provenance.** The spec source stays in required options instead of being
    derived from a checkout: with ADR 0014 the generator passes them from
    `manifest.edn` (decision 5), and a `.specs/` sparse checkout can't prove
    which directory the overlay imports. The optional
    `provenance.overlay {path, git-blob}` field is the ADR 0014 decision 7
    contract change (schema, descriptor spec, `kv-secrets-mini.json` and
    invalid cases in one change). `overlay-path` and `overlay-git-blob` must be
    set together; the path must be relative with `/` separators and no `.` or
    `..` segments, and the blob 40 lower-case hex. The emitter checks formats
    but doesn't hash the file itself; the generator (W3b.1) computes the blob
    from git, so line-ending conversion in a working tree can't change it.
    The descriptors commit is never recorded.
12. **Goldens.** `emitter/test/goldens` mirrors the cloazure-descriptors layout
    of ADR 0014 decision 4. `specs.json` pins `Azure/azure-rest-api-specs`
    [`99aa1b0`][specs] and the three spec directories; `specs.mjs` makes the
    sparse, blobless, depth-1 `.specs/` checkout (a no-op when current); each
    service compiles through `<service-id>/client.tsp`, which imports the
    spec's `client.tsp`. The toolchain is `emitter/package-lock.json`, and a
    test asserts that the compiler, http, rest, versioning, openapi, events,
    sse, streams, xml, azure-core, azure-resource-manager and TCGC versions
    equal the root importer's versions in the specs repo's `pnpm-lock.yaml` at
    that commit, so the goldens use exactly the specs' locked libraries without
    installing pnpm or modifying `.specs/`. Each service is compiled twice and
    must give identical bytes, pass the schema and semantic checks, and equal
    the committed `descriptors/<service-id>/<api-version>.json`. The goldens'
    `provenance.overlay` uses the overlay's path in that directory.

## Findings from the pinned specs

- **ARM resource-group create is not an LRO upstream.** At [`99aa1b0`][specs],
  `ResourceGroups.createOrUpdate` is `ArmResourceCreateOrReplaceSync`
  ([ResourceGroup.tsp L56-L60][rg-create]), so the golden has a basic `put`
  with 200/201 responses. This matches the ARM API, which creates resource
  groups synchronously. The WC.2 `arm-resource-group-mini.json` fixture models
  it as an LRO; that fixture is hand-written and shows shapes, not upstream
  behaviour. The golden covers resource-group LRO through `delete`
  (`ArmResourceDeleteWithoutOkAsync`, `final-state-via: location`,
  [L81-L93][rg-delete]) and paging through `list` (`ArmResourceListByParent`,
  [L100-L119][rg-list]). Other ARM LROs (generic resources, tags, move and
  export) all use `ArmLroLocationHeader`, so every ARM LRO maps to `location`.
- **App Configuration needs two overlay customizations.** `application/json`
  and `application/*+json` in the `PutKeyValue` content-type union both
  kebab-case to `application-json`, and the service's `Error` and
  `Azure.Core.Foundations.Error` share the TCGC name `Error`. The golden
  overlay fixes both with `"clojure"`-scoped decorators, the same fixes the
  spec's `client.tsp` applies for Go, Java and Python. These are what the
  cloazure-descriptors overlay needs when W3b.1 onboards App Configuration.
- **Key Vault Secrets** compiles through a one-line overlay: 10 api-versions,
  next-link paging over `value`/`nextLink`, no LROs.

## Review outcome (2026-12-12)

The user accepted all five review items as written:

1. Decision 3, paging with neither a next link nor a continuation token fails
   emission: accepted.
2. Decision 4, no implicit `api-version` in `next-link-reinject`: accepted.
3. Decision 7, a 1000 ms polling fallback with `Retry-After` precedence:
   accepted.
4. Decision 9, non-2xx normal responses dropped with a warning: accepted.
5. Decision 10, always-versioned output paths
   (`<service-id>/<api-version>.json`): accepted.

The pinned ARM finding stands: resource-group create/update is synchronous,
`delete` covers LRO and `list` covers paging. The App Configuration
`"clojure"`-scoped overlay customizations carry forward to W3b.1
([#33](https://github.com/jeremymeng/cloazure/issues/33)).

## Consequences

- Real Azure specs with paging and LROs produce schema-valid descriptors.
  Unsupported paging shapes, `custom-link` and unrepresentable responses fail
  or warn loudly instead of being guessed.
- `npm test` needs `git` and network the first time to fetch about 1 MB of
  spec files; later runs reuse `.specs/`.
- A specs bump that changes the pinned TypeSpec libraries fails the lockfile
  test until `emitter/package-lock.json` is bumped to match.
- W3b.1 passes `overlay-path` and `overlay-git-blob`, and can start App
  Configuration's overlay from the golden one.

[ta]: https://github.com/Azure/typespec-azure/tree/8f4fc2f3b13f1e534ec76a42011e9f43025ec752
[ms]: https://github.com/microsoft/typespec/tree/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab
[ru]: https://github.com/Azure/typespec-rust/tree/fdafd98114a2886ac7efe4427c3bdb4cd55b0481
[specs]: https://github.com/Azure/azure-rest-api-specs/tree/99aa1b09f5ef59e56dedd40d56a1c76c756afcb5
[tcgc-paging]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/methods.ts#L170-L295
[tcgc-reinject]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/methods.ts#L247-L262
[tcgc-lropaging]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/methods.ts#L126-L137
[tcgc-final]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/methods.ts#L639-L680
[core-final]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-azure-core/src/lro-helpers.ts#L701-L786
[ts-paging]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L1890-L1927
[ts-lro]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L1683-L1700
[ts-lropaging]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L1717-L1812
[go-paging]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/clients.ts#L1458-L1577
[go-reinject]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/clients.ts#L1586-L1623
[go-lro]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/clients.ts#L1322-L1350
[cs-paging]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/operation-converter.ts#L923-L1039
[cs-final]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/type/operation-final-state-via.ts#L5-L37
[py-paging]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/http.ts#L319-L360
[java-paging]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L1548-L1718
[ru-lro]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L1989-L2026
[ru-lropaging]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L1768-L1777
[rg-create]: https://github.com/Azure/azure-rest-api-specs/blob/99aa1b09f5ef59e56dedd40d56a1c76c756afcb5/specification/resources/resource-manager/Microsoft.Resources/resources/ResourceGroup.tsp#L56-L60
[rg-delete]: https://github.com/Azure/azure-rest-api-specs/blob/99aa1b09f5ef59e56dedd40d56a1c76c756afcb5/specification/resources/resource-manager/Microsoft.Resources/resources/ResourceGroup.tsp#L81-L93
[rg-list]: https://github.com/Azure/azure-rest-api-specs/blob/99aa1b09f5ef59e56dedd40d56a1c76c756afcb5/specification/resources/resource-manager/Microsoft.Resources/resources/ResourceGroup.tsp#L100-L119
