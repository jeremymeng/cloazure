# ADR 0013: Emitter mapping of clients, operations, parameters and types

**Amendment:** [ADR 0039](0039-storage-xml.md) adds XML mappings, route
query literals, and Storage header bindings.

- Status: accepted; paging, LRO, `api-version: all`, the output path and
  provenance are extended by [ADR 0015](0015-emitter-paging-lro-versions.md)
- Date: 2026-12-11
- Sources: [W3.1](https://github.com/jeremymeng/cloazure/issues/26),
  [descriptor spec](../descriptor-spec.md) sections 1-5 and 8-9,
  [ADR 0003](0003-descriptor-v1.md), [ADR 0008](0008-wire-serde.md)

## Context

W3.1 builds `@cloazure/typespec-emitter` on TCGC
(`@azure-tools/typespec-client-generator-core` 0.74, `@typespec/compiler` 1.18)
and has it emit descriptor sections 2-5 and 8-9. The descriptor spec fixes the
output shape. It leaves open how TCGC's client tree, method parameters and type
graph map onto that shape. Each choice below was compared with the Azure
TypeSpec emitters and TCGC, pinned to the revisions inspected on 2026-12-11:

- `microsoft/typespec` [`64ff7c6`][ms] (C#, Java and Python emitters)
- `Azure/typespec-azure` [`8f4fc2f`][ta] (TCGC, and the JS/TS and Go emitters in
  `packages/typespec-ts` and `packages/typespec-go`)
- `Azure/typespec-rust` [`fdafd98`][ru] (Rust)

Paging, LRO, multi-version output, deriving provenance from a specs checkout,
and goldens are W3.2.

## Decisions

Items marked **(review)** were put to the user for review; see
[Review outcome](#review-outcome). Unmarked items follow the descriptor spec or
an unambiguous majority of the emitters.

1. **Operation names (review).** `operations` is a single flat map for the
   whole service, but TCGC nests methods in sub-clients (operation groups). No
   other emitter needs service-wide unique names: Python, Go and C# keep
   methods per client ([Python][py-groups], [Go][go-method], [C#][cs-client]).
   Java's code model is the exception. It flattens to `group_operation`
   ([Java][java-opid]). We follow Java: an operation of the root client is
   `kebab(method)`, and an operation of a sub-client is
   `<sub-client name>-kebab(method)` (for example
   `resource-groups-create-or-update`). The prefix keeps the name stable when
   another group adds a method with the same name. Qualifying only names that
   collide would rename existing operations whenever a new one appears. Any
   remaining collision is an error. `wire` is the TypeSpec operation name.
2. **Naming algorithm.** The descriptor spec section 1 algorithm is used, with
   one superset rule: any character other than an ASCII letter or digit also
   separates words. Without it, names such as `@odata.nextLink` or `$filter`
   would fail the schema's name pattern. A name with no letters or digits is an
   error that asks for `@clientName`. The input is the TCGC client name. TCGC
   reads the language scope from the emitter name, so we pass
   `@cloazure/typespec-clojure` and the scope is `clojure`
   ([TCGC `parseEmitterName`][tcgc-scope]). Specs can then write
   `@clientName(x, "y", "clojure")`.
3. **Collisions are errors.** These are all errors: two properties of a model,
   two parameters of an operation (including spread body properties and the
   body parameter), two response headers, enum values, clients, operations, and
   two types with one TCGC name. No emitter detects collisions after casing in
   general. TCGC checks only collisions caused by `@clientName` and
   `@clientLocation` ([TCGC validation][tcgc-dup]). Go and Rust report enum
   value collisions ([Go][go-enum], [Rust][ru-enum]). Java appends counters
   ([Java][java-dedupe]). Silent renaming would change request-map keys, so we
   fail with a message naming both sources and the shared name.
4. **Numeric kinds (review; changed in review).** The descriptor has
   `int32`, `int64`, `uint64`, `integer`, `safeint`, `float32`, `float64` and
   `decimal`. `int8`, `int16`, `int32`, `uint8` and `uint16` become `int32`.
   `int64` and `uint32` become `int64`; every `uint32` fits a signed 64-bit
   value. `uint64` stays `uint64` and the unbounded TypeSpec `integer` stays
   `integer`. TypeSpec documents `integer` as "commonly represented as
   `BigInteger`" and `uint64` as 0..18,446,744,073,709,551,615
   ([intrinsics][tsp-ints]), and TCGC keeps both as distinct kinds
   ([TCGC kinds][tcgc-int-kinds]). A JVM `long` is signed, so collapsing
   either one into `int64` would overflow. Instead, the runtime keeps values
   within `Long` range as Long and uses `clojure.lang.BigInt` beyond it (descriptor
   spec section 8 states what the codec, W3.4, and malli schemas, W3.7, must
   do). `safeint` stays `safeint`. `float32` stays `float32`. `float`,
   `float64` and `numeric` become `float64`. `decimal` and `decimal128` become
   `decimal`. Per ADR 0008, numeric durations take `wire-type: integer` from
   int\*/uint\*/safeint/integer and `float` from float\*/decimal\*/numeric;
   unix timestamps are always `integer`.

   How the other emitters map these kinds:

   | Emitter | `uint64` | `uint32` | `integer` | `int64` |
   |---|---|---|---|---|
   | C# ([TypeFactory][cs-ints], [ulong JSON][cs-ulong]) | `ulong` | `uint` | `long` (overflows) | `long` |
   | Java ([precision][java-int-precision], [PrimitiveMapper][java-prim]) | `long` (overflows above 2^63-1) | `int` (overflows above 2^31-1) | `int` (32-bit) | `long` |
   | Python ([types][py-int-kinds]) | `int` (arbitrary precision) | `int` | `int` | `int` |
   | JS/TS ([modular][ts-number], [RLC][ts-rlc-number]) | `number` (loses precision above 2^53) | `number` | `number` | `number` |
   | Go ([scalars][go-uint64], [unsupported][go-integer]) | `uint64` | `uint32` | emitter error | `int64` |
   | Rust ([scalars][ru-uint64], [unsupported][ru-integer]) | `u64` | `u32` | emitter error | `i64` |

   Only Python represents both `uint64` and `integer` without loss. C#, Go and
   Rust have a native unsigned 64-bit type, which the JVM lacks, so cloazure
   follows Python's approach: Long while values fit and BigInt beyond, which
   is what Clojure's numeric tower does anyway. None of the emitters found
   uses BigInteger for `integer`. Go and Rust reject it, but cloazure can
   represent it exactly, so it does.
5. **String formats.** TCGC has only the `string` and `url` kinds. Azure
   scalars arrive as `string` with a cross-language id
   ([TCGC interfaces][tcgc-kinds]). The emitter walks the scalar's base chain
   and maps `TypeSpec.url` to `url`, `Azure.Core.uuid` to `uuid`,
   `Azure.Core.eTag` to `eTag`, and `Azure.Core.armResourceIdentifier` to
   `armId`. Other scalars, such as `azureLocation`, are plain strings. Go and
   Rust special-case `eTag` ([Go][go-etag], [Rust][ru-etag]), and Java
   special-cases `uuid` ([Java][java-uuid]). `uri` is never emitted.
   `offsetDateTime` becomes `datetime`, so the codec does not keep the offset.
6. **Endpoint.** For a union-typed endpoint, the emitter uses the first
   variant, which is the declared `@server`. TCGC appends a generic
   `{endpoint}` override variant. C#, Python and TS also take `variantTypes[0]`
   ([C#][cs-endpoint], [Python][py-endpoint], [TS][ts-endpoint]). Template
   arguments become `in: "endpoint"` params with `client-param: true`. A
   sub-client repeats its endpoint, as in the `kv-secrets-mini` fixture.
7. **Client params and shadowing.** Client params come from TCGC
   `clientInitialization.parameters` of kind `method`. `in`, `wire` and
   `style` come from the HTTP parameter bound to them. An HTTP parameter with
   `onClient` becomes `{"name":…,"client-param":true}`, as in TS, Go and Rust
   ([TS][ts-onclient], [Go][go-onclient], [Rust][ru-onclient]). TCGC marks the
   defaulted api-version method parameter optional, but `required` follows the
   HTTP parameter because it describes the wire (the fixture has
   `required: true` with a default). A sub-client omits a param whose
   definition is identical to an ancestor's. A different definition is kept,
   and the emitter warns `client-param-shadowed`, naming both clients
   (descriptor spec section 3). A client param that no operation sends has no
   wire location, so it is skipped.
8. **Spread bodies.** A body is spread when its type is a model and it is not
   exactly one method parameter of that same type. C#, Python and Rust use this
   test, and Go uses it together with TCGC's `Spread` usage flag
   ([C#][cs-spread], [Python][py-spread], [Go][go-spread], [Rust][ru-spread]). The properties of the flattened model become
   `in: "body-property"` params after the HTTP params.
9. **Collection styles.** TCGC itself produces `csv`, `ssv`, `pipes` and
   `multi` ([TCGC http.ts][tcgc-cf]). `simple` maps to `csv` and `form` to
   `multi`, as in C#, Go and Rust ([C#][cs-cf], [Go][go-cf], [Rust][ru-cf]).
   Path arrays use `csv`. `allowReserved` path params get
   `{"allow-reserved": true}`.
10. **Responses (review).** Responses are success responses in TCGC order.
    Entries that differ only in status code merge into one `status` array, as
    in the WC.2 fixtures (`[200, 201]`). No emitter merges like this; they keep
    one entry per status ([C#][cs-resp], [Java][java-resp]). This is a
    descriptor convenience only. Status ranges are an error. A bytes body or
    response with only non-JSON content types gets `encoding: "binary"`.
11. **Error type (review).** If an operation has one distinct exception type,
    it is used. If it has several, the `"*"` default wins, falling back to the
    first, and the emitter warns `multiple-error-types`. Emitters disagree
    here: TS keeps status-specific and default deserializers separately, and
    Java renames `"*"` to `default` ([TS][ts-exc], [Java][java-exc]). The
    descriptor has one `error` slot. `Azure.Core.Foundations.ErrorResponse`
    maps to `null` (the generic Azure error shape, descriptor spec section 5),
    like Python's and Rust's core error mapping ([Python][py-exc],
    [Rust][ru-exc]).
12. **Types.** Only types reachable from clients and operations are emitted,
    keyed by TCGC name. Inherited properties are flattened base-first, and a
    redeclared wire name replaces the base property in place. TCGC keeps only
    own properties per model ([TCGC types][tcgc-props]); Go, TS and Rust walk
    `baseModel` the same way. `@header` and `@statusCode` properties are
    dropped because they never appear in a JSON body. `@path` and `@query`
    properties stay, because TypeSpec serializes them in response bodies and
    in nested or explicit `@body` models.
    `read-only` means visibility is exactly `[Read]`, which is TCGC's
    `isReadOnly` rule, also used by Go and TS ([TCGC][tcgc-ro]).
    `additional-properties` is inherited from the nearest declaring base.
    Enums are extensible unless TCGC marks them `isFixed`, and `value-type` is
    `string` for string enums and `number` otherwise.
13. **Docs.** The descriptor has one `docs` field, so the emitter writes TCGC
    `doc`, falling back to `summary`. C#, Java, Go and Rust keep both fields,
    and Python prefers `summary` for types ([Python][py-docs]). `doc` holds the
    full description, which is what an API reference needs.
14. **Unsupported constructs fail (review).** Paging and LRO methods (until
    W3.2), cookie parameters, status ranges, tuples, more than one service
    namespace, structured (non-bytes, non-text) bodies or responses with no
    JSON content type (multipart, XML, form), and auth schemes other than
    OAuth2, header API key and no-auth (for example HTTP bearer or basic) all
    fail emission with a diagnostic
    naming the construct. C# and Java warn and skip
    ([C#][cs-unsupported], [Java][java-diags]). Go and Rust fail
    ([Go][go-errors], [Rust][ru-unsupported]). A runtime that executes the
    descriptor is safer with a loud failure than with a silently missing
    operation.
15. **Options and output.** `service-id` is required and must match the schema
    pattern. `api-version` defaults to the latest version of a versioned
    service and is required for an unversioned one. `all` is rejected because
    multi-version output is W3.2. `service.api-versions` lists every version
    the service declares (`@typespec/versioning`), not TCGC's client list
    trimmed to versions up to the selected one **(review)**, so every
    per-version file of a service agrees. Output is one canonical file,
    `<service-id>.json`, with sorted keys, 2-space indent and a trailing
    newline. The schema requires all six provenance fields, but deriving the
    spec source is W3.2, so the emitter never invents it: `spec-repo`,
    `spec-commit` (40-hex) and `spec-directory` are required options copied
    verbatim, and a missing or malformed one fails emission with
    `invalid-provenance` **(review)**. The emitter adds the compiler, TCGC and
    emitter versions itself. W3.2 may derive the spec source from the specs
    checkout and relax these options.
16. **Packaging.** TCGC, `@typespec/compiler`, `@typespec/http` and
    `@typespec/versioning` are peer dependencies with the ranges the emitter
    is tested against (architecture section 6.1), and dev dependencies for the
    tests. Tests compile inline `.tsp` programs with the compiler's
    `createTester`, run `$onEmit`, and validate the output with Ajv against
    `spec/descriptor/v1.schema.json`, plus the reference and uniqueness checks
    the schema cannot express.

## Review outcome

Reviewed by the user on 2026-12-11:

- Accepted as written: operation names (item 1), merged responses (item 10),
  the `"*"` error type (item 11), failing on unsupported constructs (item 14),
  `service.api-versions` listing every declared version (item 15), and the
  required spec source options for provenance (item 15).
- Changed: numeric kinds (item 4). The proposal collapsed `uint64` and
  `integer` into `int64`, following C#. The user asked "can we support
  uint64/Long?", so descriptor v1 gained distinct `uint64` and `integer`
  kinds. They are Long within range and `clojure.lang.BigInt` beyond it.
  `uint32` stays `int64`. The schema, descriptor spec and fixtures changed in
  the same PR, as section 1 of the descriptor spec requires before release.

## Consequences

The emitter can produce schema-valid descriptors for basic operations from
inline programs. Real specs that use paging or LRO fail until W3.2. Spec
authors fix naming problems with `@clientName(..., "clojure")` rather than
emitter code. Sub-client operation names are longer than in the hand-written
`kv-secrets-mini` fixture (for example `deleted-secrets-get-deleted-secret`).
That fixture documents shapes, not emitter names.

[ms]: https://github.com/microsoft/typespec/tree/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab
[ta]: https://github.com/Azure/typespec-azure/tree/8f4fc2f3b13f1e534ec76a42011e9f43025ec752
[ru]: https://github.com/Azure/typespec-rust/tree/fdafd98114a2886ac7efe4427c3bdb4cd55b0481
[py-groups]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/code-model.ts#L205-L235
[go-method]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/clients.ts#L538-L540
[cs-client]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/client-converter.ts#L100-L120
[java-opid]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L1112
[tcgc-scope]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/internal-utils.ts#L375-L398
[tcgc-dup]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/validations/types.ts#L47-L106
[go-enum]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/types.ts#L1374-L1391
[ru-enum]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L386-L409
[java-dedupe]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L711-L728
[tcgc-kinds]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/interfaces.ts#L338-L374
[go-etag]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/types.ts#L741-L745
[ru-etag]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L1171-L1179
[java-uuid]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L3171-L3178
[cs-endpoint]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/client-converter.ts#L125-L160
[py-endpoint]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/code-model.ts#L277-L310
[ts-endpoint]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/client-helpers.ts#L186-L191
[ts-onclient]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L2455-L2465
[go-onclient]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/clients.ts#L2229-L2238
[ru-onclient]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L2941-L2942
[cs-spread]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/operation-converter.ts#L1090-L1094
[py-spread]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/http.ts#L581-L606
[go-spread]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/clients.ts#L1846-L1854
[ru-spread]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L2126-L2134
[tcgc-cf]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/http.ts#L1058-L1108
[cs-cf]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/type/collection-format.ts#L14-L24
[go-cf]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/clients.ts#L2461-L2469
[ru-cf]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L2987-L3000
[cs-resp]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/operation-converter.ts#L746-L785
[java-resp]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L3076-L3090
[ts-exc]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L543-L612
[java-exc]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L1325-L1333
[py-exc]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/types.ts#L276-L289
[ru-exc]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L1167-L1168
[tcgc-props]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/types.ts#L1690-L1717
[tcgc-ro]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/types.ts#L1473-L1482
[py-docs]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/types.ts#L256
[cs-unsupported]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/operation-converter.ts#L160-L169
[java-diags]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/lib.ts#L29-L125
[go-errors]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/emitter.ts#L130-L152
[ru-unsupported]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L2034
[tsp-ints]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/compiler/lib/intrinsics.tsp#L17-L71
[tcgc-int-kinds]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/interfaces.ts#L338-L350
[cs-ints]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator/src/TypeFactory.cs#L364-L368
[cs-ulong]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator.ClientModel/src/Providers/MrwSerializationTypeDefinition.cs#L1669-L1675
[java-int-precision]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L3164-L3166
[java-prim]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/generator/http-client-generator-core/src/main/java/com/microsoft/typespec/http/client/generator/core/mapper/PrimitiveMapper.java#L95-L103
[py-int-kinds]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/types.ts#L456-L467
[ts-number]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/type-expressions/get-type-expression.ts#L52-L71
[ts-rlc-number]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/utils/model-utils.ts#L1164-L1216
[go-uint64]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/types.ts#L713-L729
[go-integer]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/types.ts#L549-L554
[ru-uint64]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L1315-L1360
[ru-integer]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L1227-L1228
