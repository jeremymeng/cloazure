# ADR 0016: Descriptor loading and lookup indexes

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-12
- Work item: [W3.3](https://github.com/jeremymeng/cloazure/issues/28)
- Sources: [architecture section 6](../architecture.md#6-service-descriptor-the-heart-of-the-design),
  [descriptor spec](../descriptor-spec.md), [ADR 0003](0003-descriptor-v1.md),
  [ADR 0013](0013-emitter-mapping.md), [ADR 0014](0014-client-customization-overlays.md),
  [ADR 0015](0015-emitter-paging-lro-versions.md)

## Context

Cloazure executes versioned metadata instead of generating an SDK for each
service. The Azure SDK emitters below are the closest analogue: they bind
names, wire locations, and client ownership while generating SDK code. None
of these emitter paths loads cloazure-style metadata at SDK runtime, so the
file/classpath/string API and the runtime validation boundary have no direct
equivalent. Each source link pins the revision inspected.

| SDK | Name and wire binding | Ownership and model shape |
|---|---|---|
| .NET | [Model fields][net-field] and [endpoint parameters][net-wire] retain both `name` and `serializedName`; endpoint parameters carry location and client scope. | The emitter links [parent and child clients][net-client] in its code model. |
| Java | The emitter creates [model properties][java-wire] with a Java name and separate serialized name. | The generator keeps [subclients or operation groups][java-client]; grouped operations get a [group-qualified ID][java-id]. |
| Python | [HTTP parameters][py-wire] record wire name, location and implementation scope. [Spread bodies][py-spread] map wire property names back to method inputs. | The emitter walks [client children and operation groups][py-client]. |
| JS/TS | The emitter selects [header vs. other wire names][ts-wire] and [lowercases header keys][ts-header]. | It builds [child client accessors][ts-child]; operations access [`onClient` inputs in client context][ts-client] rather than re-resolving a name at runtime. |
| Go | The adapter gives [models their JSON serialized names][go-wire] and splits [path, header and query bindings][go-param] into distinct generated parameter types. | The adapter builds [child client accessors][go-client] and distinguishes [client vs. method inputs][go-param]. |
| Rust | The adapter keeps the [Rust member and JSON serialized names][rust-wire] separately and distinguishes [client vs. method inputs][rust-param]. | The adapter binds [child client accessors][rust-client] during generation. |

For inheritance, [.NET][net-base], [Java][java-base] and [Python][py-base]
keep parent links in their code models. [JS/TS][ts-header] walks ancestors
for response mappings, [Go][go-base] resolves the root discriminator
interface during generation, and [Rust][rust-base] collects inherited
properties explicitly. Cloazure keeps base links for validation, but consumes
already-flattened properties rather than rebuilding the model at runtime.

## Decisions

1. **Explicit sources; version and semantics at load time.** Use
   `cloazure.descriptor.load/{from-file,from-resource,from-string}`. All three
   return the same data and fail with a Cognitect anomaly, a reason and a
   source (plus a descriptor path for semantic failures). A reader using
   core's existing jsonista dependency rejects duplicate JSON members and
   trailing content before information can be overwritten or dropped.
   The loader checks v1 and its graph invariants, not the emitter's closed
   JSON Schema: projecting known fields lets older runtimes ignore additive
   fields. The emitter still validates structure against the schema.
   Catalog resolution, cache/fetch, and `.tsp` compilation remain separate.
2. **Preserve wire and literal data; derive scoped reverse lookups.** Keep
   operation and type definitions keyed by their name keywords. Convert only
   descriptor fields, name/reference identifiers and metadata tokens.
   Preserve wire names, discriminator keys, paging/LRO wire paths, literal
   values and the distinction between absent and nil defaults. Indexes live
   under `:cloazure/index`, not among JSON fields. Reject ambiguous model
   wire names and operation parameter names; reverse operation lookup keys
   are scoped by location so, as in the generated bindings above, query and
   header namespaces are independent. Header reverse keys are lowercase,
   consistent with JS/TS and cloazure's wire header maps; forward tables
   retain declared spelling. Response tables are separate per response.
   Whole-body parameters appear by client name only, not as synthetic wire
   names.
3. **Validate connectivity before serving lookups.** Derive root/child names
   from parent links; accept multiple roots but not cycles or inconsistent
   operation ownership. An operation's resolved parameter index uses the
   nearest declaring client (ADR 0003); the descriptor itself still
   records the reference. Check path and endpoint placeholders in both
   directions after resolving bindings. Verify flattened model inheritance
   by wire name, consistent with the overwrite-by-wire emitter rule in
   ADR 0013, and validate discriminator, subtype, paging and TypeRef
   references. Model `base` links cannot cycle, but recursive TypeRefs are
   valid. Paging/LRO wire paths remain opaque to the index; they address
   wire payloads, and an LRO result path need not address its logical
   `final-type`.

The loader supports the existing v1 schema, optional overlay provenance,
and per-version files without introducing a schema change or implementing
the model codec.

## Review outcome (2026-12-12)

The user accepted all three decisions as written:

1. Explicit sources; version and semantics at load time.
2. Preserving wire and literal data with scoped reverse lookups.
3. Validating connectivity before serving lookups.

[net-wire]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/client-converter.ts#L182-L208
[net-client]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/client-converter.ts#L100-L120
[net-field]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/type-converter.ts#L304-L316
[net-base]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/emitter/src/lib/type-converter.ts#L273-L286
[java-wire]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L3668-L3682
[java-client]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L946-L970
[java-id]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L1112
[java-base]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/emitter/src/code-model-builder.ts#L3565-L3575
[py-wire]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/http.ts#L640-L680
[py-spread]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/http.ts#L581-L606
[py-client]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/code-model.ts#L205-L242
[py-base]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/emitter/src/types.ts#L320
[ts-wire]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L2166-L2186
[ts-header]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L2724-L2749
[ts-client]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L2455-L2465
[ts-child]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/build-classical-client.ts#L138-L151
[go-wire]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/types.ts#L1284-L1307
[go-param]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/clients.ts#L2561-L2594
[go-client]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/clients.ts#L528-L536
[go-base]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/tcgcadapter/types.ts#L1130-L1152
[rust-wire]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L962-L974
[rust-param]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L2924-L2942
[rust-client]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L1755-L1767
[rust-base]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L511-L549
