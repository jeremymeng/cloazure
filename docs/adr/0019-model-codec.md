# ADR 0019: Descriptor-driven model codec

**Amendment:** [ADR 0039](0039-storage-xml.md) adds XML model bodies while
retaining the existing logical wire keys.

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome";
  amended 2026-12-12, see "Amendment")
- Date: 2026-12-12
- Work item: [W3.4](https://github.com/jeremymeng/cloazure/issues/29)
- Sources: [architecture section 4.6](../architecture.md#46-serialization),
  [descriptor spec sections 4, 5 and 8 to 10](../descriptor-spec.md),
  [ADR 0008](0008-wire-serde.md), [ADR 0013](0013-emitter-mapping.md),
  [ADR 0016](0016-descriptor-loader-index.md)

## Context

W3.4 maps request maps to wire parts and wire responses to results, using a
loaded descriptor (ADR 0016) and the core scalar/JSON codecs (ADR 0008). The
descriptor spec already fixes key mapping, string keys for dictionaries and
unknown data, union and discriminator decoding, `uint64`/`integer` ranges, the
nil-default rule and the result metadata. The fixture examples also fix some
choices: an omitted body property with `"default": null` is sent as `null`,
optional constants are not filled in, a required path parameter defaults to
`""`, and csv array path items are joined with a literal comma.

The spec does not say what to do with read-only properties in requests, nil
for non-nullable values, unknown keys, required constants, path escaping or
`:keys :wire` collisions. Generated Azure SDKs were compared, mostly through
their Key Vault Secrets clients. Links are pinned to the default-branch heads
on 2026-12-12.

| Question | .NET | Java | Python | JS/TS | Go | Rust |
|---|---|---|---|---|---|---|
| Read-only properties in request bodies | dropped ([`Format != "W"`][net-ro]) | dropped ([`toJson`][java-ro]) | dropped ([`exclude_readonly`][py-ro]) | dropped ([serializer][js-ro]) | written ([`MarshalJSON`][go-ro]) | dropped ([`skip_serializing`][rust-ro]) |
| Unset vs null | unset omitted ([`Optional.IsDefined`][net-ro]) | nulls not written ([`toJson`][java-null]) | `None` omitted; `NULL` sentinel writes null ([serialization.py][py-null]) | `undefined` omitted, `null` written ([models.ts][js-null]) | nil omitted, `NullValue` writes null ([`populate`][go-null]) | `None` omitted ([emitter][rust-null]) |
| Unknown response properties | kept ([additional data][net-unknown]) | dropped ([`skipChildren`][java-unknown]) | kept ([`_data`][py-unknown]) | dropped ([deserializer][js-ro]) | dropped unless declared ([unmarshal][go-unknown]) | kept only when declared ([emitter][rust-unknown]) |
| Unknown discriminator | unknown subtype ([MRW][net-disc]) | not checked | base class ([`__mapping__`][py-disc]) | raw object ([emitter][js-disc]) | root type ([emitter][go-disc]) | not checked |
| Path value escaping | everything but unreserved ([`EscapeDataString`][net-path]) | keeps sub-delims, `:` and `@` ([`PATH_ESCAPER`][java-path]) | everything but unreserved ([`quote(safe="")`][py-path]) | RFC 6570, items escaped then joined with `,` ([urlTemplate.ts][js-path]) | `PathEscape` per item, then joined ([emitter][go-path]) | not escaped ([client][rust-path]) |
| allow-reserved | escaping off | `encoded=true` | `skip_quote` (still escapes `{}`) | RFC 6570 `+` | not checked | n/a |

## Decisions

1. **Layering and API.** `cloazure.descriptor.codec` (`.clj`, because it
   reads JSON with jsonista) has `encode-request`, `decode-response`,
   `encode-value`, `decode-value` and `decode-body`. `encode-request` returns
   `{:method :endpoint :path :query :headers :body?}`: the endpoint and path
   templates are expanded, path values are percent-encoded, and query values
   are left unencoded for the transport (ADR 0002). Joining endpoint and path
   into `:url` (handling a trailing slash on the endpoint, as every SDK
   does), sending, and handling non-success responses stay with the client
   (W3.5). `decode-response` picks the declared response by status and
   attaches section 10 metadata. A status the operation doesn't declare is
   rejected with `incorrect`.
2. **Errors without values.** Encoding errors are `incorrect`, malformed wire
   data is `fault`, and requesting an unsupported media type is
   `unsupported`. Each carries `:cloazure.codec/reason` and
   `:cloazure.codec/path` but never the value, because values may be
   secrets (ADR 0006).
3. **Parameter sources and serialization.** Each parameter comes from the
   request map, then `client-params` (for client parameters, keyed by
   parameter name in either key style), then its declared default. Defaults
   and constants are JSON wire values, so they are decoded through the
   parameter's TypeRef and encoded again. Constants are always sent and
   cannot be set. A missing required parameter is rejected. Scalars use the
   TypeRef encoding and `scalar/wire-string`. Arrays follow `style`: csv is
   the default, `multi` gives a query vector, and headers always use csv.
   Path values follow RFC 6570 like the TypeSpec templates: each item is
   UTF-8 percent-encoded except unreserved characters, then items are joined
   with the delimiter (a literal comma for csv). `allow-reserved` keeps
   reserved characters and existing `%XX` triplets. Endpoint values are
   substituted raw, as Python does for `{vaultBaseUrl}`. Header names are
   lower-case. JSON bodies are compact sorted strings. Form,
   `text/*` (string type) and binary bodies are supported; other media types,
   including multipart and XML, are rejected for now. When no header
   parameter supplies a `content-type`, the first declared body content type
   is used.
4. **Read-only properties are not sent.** Encoding a request body drops them
   silently, as .NET, Java, Python, JS and Rust do. This lets a decoded
   result be modified and sent back (get, modify, put) without sending
   server-owned fields. Go sends them. Accepted in review.
5. **nil means absent unless the type is nullable.** In a model, nil for a
   non-nullable property omits it, which matches unset fields in every SDK
   and Clojure's nil punning. For a nullable property it is written as JSON
   `null`, which is the explicit-null case that Go's `NullValue` and
   Python's `NULL` sentinel need extra machinery for. For a non-nullable
   parameter, nil falls through to the next source. nil inside arrays and
   dictionaries is rejected unless the item type is nullable. Absent keys
   are never sent unless they are required constants or have parameter
   defaults. Accepted in review.
6. **Strict keys on encode, lenient data on decode.** An unknown keyword key
   in a model or request map is rejected: Clojure has no compile-time type
   check, and silently dropping a typo (JS and Python behaviour) would lose
   data. String keys in a model map are additional properties, encoded with
   `additional-properties` or as JSON data. A string key that equals a
   declared wire name is rejected as ambiguous, so a decoded result
   round-trips. Dictionary and unknown-data keys may be strings or
   unqualified keywords, written by name; they decode as strings. On decode,
   undeclared wire keys are kept with string keys (descriptor spec section
   9, like .NET and Python), JSON `null` decodes to nil for any type (but
   see the 2026-12-12 amendment for optional non-nullable properties), and
   required properties are not checked (Malli's `:validate`, W3.7, does
   that). Accepted in review.
7. **Constants and discriminators.** A required, writable model constant
   that the caller omits is filled in, so a subtype's discriminator never
   has to be repeated (Go writes constants the same way). Optional constants
   are written only when supplied, per the fixtures. A supplied constant must
   equal the declared value. Encoding and decoding follow the discriminator
   to a subtype, repeatedly for nested hierarchies, and fall back to the
   declaring model for unknown values, as Python and Go do. Accepted in review.
8. **Numbers stay exact.** Integer kinds accept only Long, Integer, Short,
   Byte, BigInt and BigInteger, never floating-point values, decimals or
   strings, and check the kind's range before writing a Long or BigInteger.
   Decoding gives Long or BigInt (descriptor spec section 8) and accepts
   whole decimals such as `2.0`. JSON is read with `{:bigdecimals? true}`
   (ADR 0008), so `decimal` and numeric durations are exact; `float32` and
   `float64` become Double. Undeclared and `unknown` data becomes plain
   JSON data: Long or BigInt integers and Double floats, like the dynamic
   SDKs.
9. **Strings are numbers only in headers.** Number and boolean kinds accept
   strings only when decoding header values. In bodies, a JSON string never
   decodes as a number, so a `[int32, string]` union keeps `"7"` as a
   string. Unions use the first variant that encodes or decodes. Response
   header arrays are split on commas. Accepted in review.
10. **`:keys :wire`.** Model properties, request parameters and response
    headers use `(keyword wire)` (declared spelling, so `:ETag`). A
    whole-body parameter keeps its name, because it has no wire name, and
    `client-params` stays keyed by parameter name. Two parameters with the
    same wire name in different locations cannot be addressed by wire key;
    using that key is rejected as ambiguous.

## Consequences

- W3.5 builds `:url` from `:endpoint` and `:path`, decides when to call
  `decode-response`, and uses `decode-body` for error and LRO/paging bodies.
- The live Key Vault round-trip in W3.4's acceptance criteria needs W3.5's
  client and a provisioned vault. It is deferred to W3.5 (#30). The golden
  tests run the same `set-secret`/`get-secret` values (dictionary tags,
  `content-type`, unix-timestamp attributes) offline.
- W3.7 should validate required properties and enum membership; the codec
  only rejects values it cannot encode.

## Review outcome (2026-12-12)

The user accepted all five review items as written:

4. Read-only properties are dropped silently from request bodies.
5. nil omits a non-nullable property and is written as JSON `null` for a
   nullable one.
6. Unknown keyword keys are rejected; keyword dictionary keys are accepted
   and written by name.
7. Required constants, including subtype discriminators, are filled in
   when omitted.
9. A JSON string in a body never decodes as a number; strings are read as
   numbers or booleans only in response headers.

## Amendment (2026-12-12): JSON null for optional non-nullable properties

Found by W3.7's live `:validate :both` run
([#83](https://github.com/jeremymeng/cloazure/issues/83)): Key Vault sends
`"nextLink": null` on the last `get-secrets` page, but the descriptor
declares `nextLink` as an optional, non-nullable string. Decision 6 decoded
that as `{:next-link nil}`, which ADR 0025's result schemas reject.

The user decided (in the ADR 0025 review) that decoding a model drops JSON
`null` for an optional property whose type is not nullable (`nullable`,
`unknown`, or a union containing either), so the key is absent. This
mirrors decision 5, where nil for such a property omits it on encode, and
matches generated .NET models, which skip `null` for these properties
([`JsonValueKind.Null` … `continue`][net-skip-null]). Python, Java and Go
models don't distinguish absent from `null` for such fields. JSON `null`
for a required property, for a nullable or unknown one, and inside arrays
and dictionaries still decodes to nil. The Malli schemas stay strict, so a
required property that comes back `null` is still reported. The
`codec-edge-cases` fixture has an example for this.

[net-skip-null]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/generator/TestProjects/Local/Sample-TypeSpec/src/Generated/Models/RoundTripModel.Serialization.cs#L414-L421

[net-ro]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/Generated/Models/SecretBundle.Serialization.cs#L84-L128
[net-unknown]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/Generated/Models/SecretBundle.Serialization.cs#L252-L255
[net-path]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/Generated/Internal/ClientUriBuilder.cs#L38-L48
[net-disc]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator.ClientModel/src/Providers/MrwSerializationTypeDefinition.cs#L891-L910
[java-ro]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/implementation/models/SecretBundle.java#L166-L174
[java-null]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/implementation/models/SecretSetParameters.java#L136-L141
[java-unknown]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/implementation/models/SecretBundle.java#L207
[java-path]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/implementation/http/rest/UrlEscapers.java#L11-L17
[py-ro]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_utils/model_base.py#L153-L181
[py-null]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/serialization.py#L28-L38
[py-unknown]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_utils/model_base.py#L422-L443
[py-disc]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_utils/model_base.py#L1082
[py-path]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_utils/serialization.py#L700-L723
[js-ro]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/models/models.ts#L44-L58
[js-null]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/models/models.ts#L18-L27
[js-path]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/static-helpers/urlTemplate.ts#L37-L42
[js-disc]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/serialization/build-deserializer-function.ts#L209-L214
[go-ro]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/models_serde.go#L288-L298
[go-null]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/models_serde.go#L486-L494
[go-unknown]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/models_serde.go#L306-L325
[go-disc]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/codegen/core/polymorphics.ts#L137-L143
[go-path]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/codegen/core/path-expansion.ts#L89-L100
[rust-ro]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_security_keyvault_secrets/src/generated/models/models.rs#L246-L250
[rust-null]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/codegen/models.ts#L212-L213
[rust-unknown]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/codegen/models.ts#L170-L173
[rust-path]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_security_keyvault_secrets/src/generated/clients/secret_client.rs#L246-L252
