# ADR 0003: Descriptor v1 schema and executable fixtures

- Status: accepted
- Date: 2026-12-11
- Sources: [WC.2](https://github.com/jeremymeng/cloazure/issues/13),
  [descriptor spec](../descriptor-spec.md), [ADR 0002](0002-core-contracts.md)

## Context

The emitter and runtime need a shared, closed structural contract before either
exists. The draft specifies most fields but leaves some shapes, omission rules,
and the EDN examples format undefined. These decisions were accepted in H5;
they are not changes to runtime implementations.

## Decisions

- JSON Schema 2020-12 validates structure, not cross-object relationships.
  Object fields shown in the spec are required except `docs`, string `format`,
  and parameter `default`/`constant`. Nullable fields are emitted explicitly.
  An absent default/constant means none is declared; emitters omit the key and
  never write JSON null to mean "none". `"default": null` is a declared nil
  default and is valid only when the parameter type is `nullable`. Param
  `constant` and TypeRef `constant` values are never null: an always-null
  parameter is meaningless, and "literal or null" is a `nullable` wrapping a
  non-null `constant`. The schema enforces all three rules with `not` and
  `if`/`then`, so no extra semantic check is needed. Loaders keep a missing
  `:default` distinct from `:default nil`; clients test `(find param :default)`,
  following the Clojure/Malli split between an optional (missing) key and a
  `[:maybe T]` value.
- A client parameter is declared once in `client.params`. An operation references
  it with `{"name":"api-version","client-param":true}` rather than repeating its
  definition. Lookup uses the owning client and then its ancestors, nearest first;
  if a sub-client and an ancestor declare the same name, the nearest declaration
  wins and the emitter warns about the shadowing (not an error). Endpoint parameters
  remain complete parameters in `endpoint.params`. Client hierarchy consistency,
  reference resolution, duplicate names, inheritance flattening, and placeholder
  binding are semantic checks, not guarantees of JSON Schema.
- Continuation paging is exclusive with next-link paging. Header responses use
  `{"in":"header","header":"x-ms-continuation"}`; body responses use
  `{"in":"body","path":["@nextToken"]}`. The inactive alternative's fields are
  absent. Token paging emits null next-link path/op and an empty reinjection list.
  Operation `kind` determines whether paging/LRO metadata must be non-null.
- Enum `value-type` is `string` or `number` (JSON wire families); every value must
  agree with it. Enum membership validation remains the optional Malli layer's
  concern. String `format` and temporal/bytes encodings are descriptor tokens,
  not JSON Schema instance-format assertions.
- Each EDN companion is `{:descriptor "file.json" :examples [...]}`. Each example
  names an operation and carries `:client-params`, `:request`, `:wire-request`,
  `:wire-response`, and `:result`; optional `:result-meta` is separate because EDN
  cannot attach metadata to every value. Wire maps follow ADR 0002. JSON bodies
  are exact strings, with sorted keys and no whitespace. Queries remain separate
  from the URL; response header names are lower-case. EDN tagged literals
  `#cloazure/bytes`, `#cloazure/instant`, `#cloazure/date`, `#cloazure/time`, and
  `#cloazure/duration` represent byte vectors and ISO text for later test adapters.
  Numbers with `M` represent BigDecimal. Binary examples represent bytes, not an
  assertion about streaming identity. LRO examples describe the initiating HTTP
  exchange and its decoded response, not the later polling sequence.
- Body examples supply `content-type` from their single `content-types` entry
  unless already declared as a constant header. Base64url encoders emit the
  RFC 4648 URL-safe alphabet without `=` padding; decoders accept both padded
  and unpadded input. Standard base64 retains padding. This follows
  [TypeSpec's HTTP encoding scenarios](https://github.com/microsoft/typespec/blob/main/packages/http-specs/specs/encode/bytes/main.tsp)
  and Azure SDK [Java Base64Url](https://github.com/Azure/azure-sdk-for-java/blob/main/sdk/core/azure-core/src/main/java/com/azure/core/util/Base64Url.java)
  and [.NET Base64Url](https://github.com/Azure/azure-sdk-for-net/blob/main/sdk/core/Azure.Core/src/Shared/Base64Url.cs),
  rather than requiring the optional padding allowed by RFC 4648.
  The fixtures cover unpadded encoding and both input forms for decoding.
  RFC 7231 values use IMF-fixdate in GMT.
  These wire expectations are explicit so later codec/client work does not
  silently choose a different representation.
- **Amendment (2026-12-11, W1.6, accepted with ADR 0008):** numeric TypeRefs
  now require `wire-type`. `duration` with `seconds`/`milliseconds` takes
  `integer` or `float`; `datetime` with `unix-timestamp` takes only `integer`
  (TypeSpec only allows integer types there); no other TypeRef has it. The
  emitter maps it from the TCGC `wireType`. Before this, the runtime had to
  guess whether a service expected `1.5` or an integer. Integer encoders
  truncate fractions toward zero. See descriptor spec §8 and ADR 0008; the
  schema, `codec-edge-cases` fixtures and invalid mutations were updated in
  the same PR, as section 1's versioning rule requires.
- Ajv 8 and networknt JSON Schema Validator 1.5.6 are test-only dependencies in
  standalone manifests under `spec/descriptor/`; no published module gains them.
  JVM checks use Clojure's built-in test runner and networknt's Jackson tree API,
  avoiding another JSON dependency. Commands are documented in that directory.

## Consequences

All seven fixtures can be consumed before emitter/codec/client implementations
exist. Both validators exercise the same valid fixtures and invalid mutations.
EDN examples are parsed and checked for shape, operation references and WC.1 wire
request compatibility; they are golden expectations, not a codec implementation
or evidence that serialization/paging/polling is implemented. No network calls
are needed. Root CI now runs both validators: Ajv on Node 22 and networknt on the
JDK 11/17/21 matrix.

TypeSpec Azure core's `FinalStateValue` also defines `custom-link` and
`custom-operation-reference`. v1 excludes both from the `final-state-via` enum;
an earlier draft kept them as structural-only reserved tokens, which no
consumer could execute. Research behind the decision:

- TypeSpec Azure core
  ([final-state.ts](https://github.com/Azure/typespec-azure/blob/main/packages/typespec-azure-core/src/state/final-state.ts),
  [lro-helpers.ts](https://github.com/Azure/typespec-azure/blob/main/packages/typespec-azure-core/src/lro-helpers.ts))
  produces `custom-link` when the final-result link is a response-body field,
  and `custom-operation-reference` when the status monitor or final result is a
  referenced operation. Header links already resolve to the four standard
  values.
- The C# emitter
  ([operation-final-state-via.ts](https://github.com/microsoft/typespec/blob/main/packages/http-client-csharp/emitter/src/type/operation-final-state-via.ts))
  maps `custom-operation-reference` to `operation-location`, as a workaround
  for specs that should have produced `operation-location`, and throws
  "Unsupported LRO final state value" for `custom-link`.
- The JS/TS emitter
  ([typespec-ts `operation-helpers.ts`](https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L1685-L1694))
  writes `resourceLocationConfig` only for the four standard values;
  [core-lro's `ResourceLocationConfig`](https://github.com/Azure/azure-sdk-for-js/blob/main/sdk/core/core-lro/src/http/models.ts)
  accepts only `azure-async-operation`, `location`, `original-uri` and
  `operation-location`. Java chooses polling from polling metadata; Python's
  TypeSpec emitter doesn't pass final-state-via through; Go uses it only with
  `@useFinalStateVia`.

Decision: like C#, the emitter maps `custom-operation-reference` to
`operation-location` with a warning, and fails emission with a clear diagnostic
on `custom-link` (descriptor spec §7, plan W3.2). If a pilot service hits
`custom-link`, supporting it needs a coordinated v1 contract extension that
defines the body-link strategy data, not a guessed strategy.
