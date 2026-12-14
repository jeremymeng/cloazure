# ADR 0033: Explicit null in JSON Merge Patch requests

Status: **Accepted** — reviewed by the user on 2026-12-14 and approved as
proposed (see "Review outcome"). Extends [ADR 0019](0019-model-codec.md)
and [ADR 0025](0025-malli-schemas.md) for [#106](https://github.com/jeremymeng/cloazure/issues/106).

## Decision

Use the selected request media type, not the HTTP method or the declared
nullability, to recognize [JSON Merge Patch](https://www.rfc-editor.org/rfc/rfc7396).
Resolve `Content-Type` using the codec's existing precedence: a declared
header (constant, request, bound client parameter, or default) takes
precedence over the first body media type. Match the media type without its
parameters and case-insensitively.

For `application/merge-patch+json`, a present object member with `nil`
becomes JSON `null`; an absent one stays absent. This includes model
properties, dictionary entries and typed additional properties, including
inside nested objects. Spread bodies apply the same null policy and do not
insert defaults for omitted members. An explicit `nil` does not suppress a
required constant, and read-only members are not sent. Arrays are replaced
whole; their items use the usual value codec and do not inherit
member-deletion semantics. The whole body argument, HTTP parameters and
responses retain their existing rules.

Malli derives a patch variant of the request body schema, keeping declared
requiredness and validating non-`nil` values normally. Request validation
selects the variant using the same media selection, including bound client
headers. `az/example` generates through the relevant schema and checks the
generated request against the media type it actually selects. Ordinary JSON
and other media types keep their existing schemas and encoding.

## Descriptor evidence

The [pinned App Configuration TypeSpec](https://github.com/Azure/azure-rest-api-specs/blob/a50b71d881f890a11d80dd7d6a7c64891c20c216/specification/appconfiguration/data-plane/AppConfiguration/routes.tsp#L501-L519)
declares two media types on `updateSnapshot` and uses an ordinary
[`SnapshotUpdateParameters` model](https://github.com/Azure/azure-rest-api-specs/blob/a50b71d881f890a11d80dd7d6a7c64891c20c216/specification/appconfiguration/data-plane/AppConfiguration/models.tsp#L543-L547).
The checked-in `2026-04-01` golden retains
both types in order and records `status` as optional but not nullable. This
is why a nullable TypeRef alone cannot signal null deletion. TypeSpec's
[merge-patch transform](https://github.com/microsoft/typespec/blob/413a91510c421a5b12e131acf019e5c9ce4a45c1/packages/http/src/merge-patch.ts#L296-L369)
makes update properties optional by default, adds a `null` variant for
erasable optional/defaulted properties, and treats array item models as
replacement values. The emitter retains the projected property types and
emits a constant `Content-Type` for an operation using `MergePatchUpdate<T>`
as its body. Neither a transform marker nor any emitter or descriptor
contract change is needed for the media-type-based decision.

App Configuration snapshot transitions are the only operation in the pinned
pilot descriptors declaring this media type. Its body exposes only `status`,
not tags; it exercises sending explicit null to the service, not a successful
member deletion. The positive deletion semantics are covered at the wire
boundary; a live positive deletion case needs a service operation that
exposes a deletable member under this media type.

## Azure SDK precedents

| SDK | How it distinguishes deletion from omission |
|---|---|
| .NET | Azure.Core dynamic data writes tracked changes; [a removal is serialized as null](https://github.com/Azure/azure-sdk-for-net/blob/22003a439840c01df87b4072e1ad08628bfa42d5/sdk/core/Azure.Core/src/DynamicData/MutableJsonElement.WriteTo.MergePatch.cs#L177-L194). System.ClientModel [JsonPatch distinguishes `Remove` and `SetNull`](https://github.com/Azure/azure-sdk-for-net/blob/22003a439840c01df87b4072e1ad08628bfa42d5/sdk/core/System.ClientModel/src/docs/JsonPatch.md#L88-L107) for its edit API; it is not the RFC 7396 wire representation. |
| Java | Generated [dataset merge-patch models track which setters ran](https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/ai/azure-ai-projects/src/main/java/com/azure/ai/projects/models/DatasetVersion.java#L293-L325). An explicitly set null (including a map value) is written; an untouched field is omitted. |
| Python | [`azure.core.serialization.NULL`](https://github.com/Azure/azure-sdk-for-python/blob/4c9a8c4ba6a141a2d95d927c897df5b081ec4495/sdk/core/azure-core/azure/core/serialization.py#L28-L39) explicitly writes null. The [generated model base](https://github.com/Azure/azure-sdk-for-python/blob/4c9a8c4ba6a141a2d95d927c897df5b081ec4495/sdk/ai/azure-ai-projects/azure/ai/projects/_utils/model_base.py#L1498-L1510) removes the key when its attribute is set to `None`. |
| JavaScript | The [dataset serializer copies fields to an object](https://github.com/Azure/azure-sdk-for-js/blob/e73d6bc86b43df1ebe9c8501eafc34d15e34f009/sdk/ai/ai-projects/src/models/models.ts#L6818-L6833): JSON serialization drops `undefined` but preserves `null`. The generated optional string and string-map types in this example do not admit null. |
| Go | [`azcore.NullValue[T]()`](https://github.com/Azure/azure-sdk-for-go/blob/2f922623b90d7d81887d8251cc9f32dd9007396e/sdk/azcore/core.go#L46-L98) is a typed sentinel expressly for sending JSON null, distinct from an omitted `nil` field. |
| Rust | [Generated `Option` fields skip `None`](https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_security_keyvault_secrets/src/generated/models/models.rs#L32-L36); [the SDK discussion](https://github.com/Azure/azure-sdk-for-rust/issues/1649) recommends a raw JSON body or a custom model when the distinction is needed. |

Clojure maps already track presence, so a sentinel, setter tracking or a
separate patch model is unnecessary. Making all `nil` values encode as null
would break ordinary request behavior; requiring nullable TypeRefs would
miss untransformed models such as the pilot snapshot request.

## Review outcome

On 2026-12-14 the user approved this ADR as proposed. The user also required
a live check before merging: a real Azure operation that declares
`application/merge-patch+json` must remove a seeded member when the
descriptor client sends an explicit `nil`, and a read-back must show the
removal and an unchanged omitted sibling. The App Configuration snapshot
rejection does not meet that requirement.

On 2026-12-14 the Azure Load Testing pilot (`services/loadtesting`) met that
requirement. It calls `createOrUpdateTest` (2026-04-01, declared
`application/merge-patch+json`), seeded with `environmentVariables` `KEEP`
and `REMOVE`. Sending `{:environment-variables {"REMOVE" nil}}` produced the
wire body `{"environmentVariables":{"REMOVE":null}}`. The read-back returned
only `KEEP`, with `displayName` unchanged. The run is recorded for playback.

The service also clears `description` on any PATCH that omits it, which
departs from RFC 7396 on the service side. The client sent no
`description` member, and the test records this as an observation.
