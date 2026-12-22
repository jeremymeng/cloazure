# cloazure — Service Descriptor Spec v1

Status: draft · Owner work item: **WC.2** · Consumers: emitter (W3.1/W3.2), loader (W3.3), codec (W3.4), client (W3.5), paging/LRO (W4.x), malli (W3.7)

This is the contract between the TypeScript emitter and the Clojure runtime. Both sides must be buildable from this document, `spec/descriptor/v1.schema.json`, and the fixtures alone.

## 1. Rules
- **Format.** UTF-8 JSON, one file per service per api-version. All descriptor *keys* are kebab-case strings, so Clojure keywordizes them directly (`"api-version"` → `:api-version`). Wire names appear only as *values* (in `"wire"` fields and in `http.path`).
- **Source of truth.** `spec/descriptor/v1.schema.json` (JSON Schema 2020-12) is normative for structure. This document is normative for semantics. If they disagree, fix both in one PR.
- **Determinism.** Object keys sorted, arrays in declaration order, no timestamps, 2-space indent, trailing newline.
- **Naming.** The emitter computes every `name` and is the only place kebab conversion happens; the runtime never converts case itself. The input is the TCGC client name (so `@clientName` applies), and the algorithm is:
  1. Split on `_`, `-`, `.`, spaces.
  2. Split lower→upper boundaries (`displayName` → `display`,`Name`).
  3. Split acronym→word boundaries (`HTTPProxy` → `HTTP`,`Proxy`).
  4. Lower-case everything and join with `-`.
  - Examples: `eTag` → `e-tag`, `nextLink` → `next-link`, `x-ms-client-request-id` → `x-ms-client-request-id`, `IPv6Address` → `i-pv6-address`. The last one is ugly but deterministic; fix such names with `@clientName(..., "clojure")` overrides in the service's `cloazure-descriptors` overlay (`<service-id>/client.tsp`, [ADR 0014](adr/0014-client-customization-overlays.md)), not in code. Unscoped `@clientName` in the spec's own `client.tsp` also applies; ones scoped to other languages don't.
  - If two properties of one model, or two params of one operation, map to the same `name`, emission fails with an error.
- **Versioning.** `descriptor-version` is `1`. Before cloazure 0.1.0, v1 may change, but every change must update the schema, this doc and the fixtures in the same PR. After release, additive optional fields keep v1 and anything else bumps to 2.
- **Unknown fields.** Runtimes must ignore unknown fields. The schema sets `additionalProperties: false` so the emitter can't drift silently.
- **Presence.** Fields shown in this spec are required, except `docs`, string TypeRef `format`, and parameter `default`/`constant`. Other nullable fields are present as JSON null when unused. An absent `default`/`constant` means none is declared; emitters omit the key and never write JSON null to mean "none". See 4 for the null rules.
- **Validation boundary.** JSON Schema checks structure. Emitters/loaders must separately check map-key/name agreement, unique property/parameter names, references (including client hierarchy cycles), flattened inheritance, placeholders, and that `service.api-version` is in `api-versions`. A schema-valid file alone does not establish those semantics. See [ADR 0003](adr/0003-descriptor-v1.md) for WC.2 decisions proposed for H5 review.

## 2. Top level
```json
{
  "descriptor-version": 1,
  "provenance": {
    "spec-repo": "Azure/azure-rest-api-specs",
    "spec-commit": "<40-hex sha>",
    "spec-directory": "specification/keyvault/data-plane/Secrets",
    "typespec-compiler": "0.x.y", "tcgc": "0.x.y", "emitter": "<version or git sha>"
  },
  "service": {
    "id": "keyvault.secrets",
    "title": "KeyVault.Secrets",
    "api-version": "7.5",
    "api-versions": ["7.4", "7.5"],
    "resource-provider-namespace": "Microsoft.KeyVault",
    "docs": "…"
  },
  "auth": [ {"type": "oauth2", "scopes": ["https://vault.azure.net/.default"]} ],
  "clients": { "secret-client": Client },
  "operations": { "get-secret": Operation },
  "types": { "SecretBundle": Type }
}
```
- `service.id` is assigned by the manifest (`cloazure-descriptors/manifest.edn`) and passed as an emitter option. It's dotted and lower-case. The compile entrypoint is that service's overlay `cloazure-descriptors/<service-id>/client.tsp`, not a file in the specs repo; `provenance.spec-directory` still names the spec directory the overlay imports ([ADR 0014](adr/0014-client-customization-overlays.md)).
- `service.resource-provider-namespace` is the service's Azure resource provider namespace, e.g. `Microsoft.KeyVault`, and matches `^[A-Za-z][A-Za-z0-9]*(\.[A-Za-z][A-Za-z0-9]*)+$` (no `Microsoft.` prefix is required, and segments may be lower-case: `Dynatrace.Observability` and `microsoft.insights` are valid). The emitter takes it from exactly one source: `@armProviderNamespace` on an ARM service; for a data-plane service, either `@@clientOption(<service namespace>, "resource-provider-namespace", "<value>", "clojure")` in the overlay or the `resource-provider-namespace` emitter option, which cloazure-descriptors fills from the manifest entry's `:resource-provider-namespace`. More than one source, or none, is an emitter error, so the emitter always writes it. The field is optional in the schema and loader so that descriptors emitted before it still load; tracing uses it for `azure.resource_provider.namespace` unless the client's `:namespace` tracing option overrides it ([ADR 0028](adr/0028-descriptor-resource-provider-namespace.md)).
- `auth` entries: `{"type":"oauth2","scopes":[…]}`, `{"type":"api-key","in":"header","name":"…"}`, or `{"type":"none"}`. ARM uses the oauth2 scope `https://management.azure.com/.default`. The client picks the scheme from the credential's type ([ADR 0034](adr/0034-api-key-auth-policy.md)).
- `types` keys are the TCGC (cross-language) type names, unchanged (PascalCase); they are identifiers, not data keys.
- The file is the source content; `content-hash` lives in `index.json`, not in the file.
- `provenance.overlay` is optional: `{"path": "keyvault.secrets/client.tsp", "git-blob": "<40-hex sha>"}`. It records the cloazure-descriptors overlay the descriptor was compiled from: its repository-relative path (`/`-separated, no `.` or `..` segments) and its git blob SHA (`git hash-object`), which `git log --find-object` maps back to commits. The descriptors commit itself is never recorded; it comes from the release tag or SHA the runtime resolves, so unchanged descriptors stay byte-identical across commits ([ADR 0014](adr/0014-client-customization-overlays.md) decision 7).

## 3. Client
```json
{
  "name": "secret-client",
  "parent": null,
  "docs": "…",
  "endpoint": {
    "template": "{vaultBaseUrl}",
    "params": [ Param ]
  },
  "params": [ Param ],
  "operations": ["get-secret", "set-secret"]
}
```
- `endpoint.template` uses wire names as placeholders. `endpoint.params` have `"in": "endpoint"`.
- `params` are client-level parameters bound once at client construction, such as `api-version` and ARM `subscription-id`. Operations reference them by `name` and do not repeat them.
- An operation's client-parameter reference is exactly `{"name":"api-version","client-param":true}`. Resolve its full Param definition in the owning client's `params`, then its ancestors' `params`, nearest first (own client, parent, grandparent, …); the first client declaring that `name` wins. A sub-client may therefore shadow an ancestor's client param of the same `name`. This is valid, but the emitter must emit a warning (not an error) naming both clients. All other operation parameters use the complete Param shape below.
- Sub-clients (TCGC operation groups) have `parent` set to the parent client name. `operations` lists the client's own ops only.

## 4. Param
```json
{
  "name": "secret-name",
  "wire": "secret-name",
  "in": "path",
  "required": true,
  "type": TypeRef,
  "docs": "…",
  "client-param": false,
  "style": null
}
```
- `in`: `path` | `query` | `header` | `endpoint` | `body-property`. `body-property` is used only for spread bodies; see 5.
- `default` is a JSON value the runtime uses when the caller omits the param; for example, `api-version` uses `service.api-version`.
- `constant`: the param always has this value, isn't settable, and is hidden from the request map. Content-Type/Accept headers are expressed this way.
- `default` and `constant` are optional. An absent key means none is declared; emitters omit the key rather than writing `null`.
  - `"default": null` is a declared nil default. It is allowed only when the param `type` has `kind: "nullable"`; the schema rejects it otherwise.
  - `constant` must be non-null; the schema rejects `"constant": null`. A param that is always null is not meaningful.
  - The loader preserves the distinction when keywordizing: a missing `:default` key means no default, while `:default nil` means a declared nil default. The client checks `(find param :default)`, not `(get param :default)`. This matches the Clojure/Malli convention: an optional (missing) key differs from a present key whose value is `[:maybe T]` nil.
- `client-param`: true when the value is bound on the client (see 3). Callers may still override it per call.
- `header-prefix` is optional on dictionary header parameters and response headers. Each dictionary entry is a separate header whose name is the prefix plus the key (e.g. `x-ms-meta-owner`), not a serialized value of `wire`. Header names and decoded suffixes are lower-case; duplicate keys after case-folding are invalid.
- `style` applies to arrays only:
  - `{"collection": "csv" | "ssv" | "tsv" | "pipes" | "multi"}`.
  - Path params also allow `{"allow-reserved": true}` (do not percent-encode `/`, used by ARM `{resourceId}` / `{scope}`).

## 5. Operation
```json
{
  "name": "get-secret",
  "wire": "getSecret",
  "client": "secret-client",
  "kind": "basic",
  "docs": "…",
  "deprecated": false,
  "http": { "method": "get", "path": "/secrets/{secret-name}/{secret-version}" },
  "params": [ Param ],
  "body": null,
  "responses": [ Response ],
  "error": { "type": TypeRef },
  "paging": null,
  "lro": null
}
```
- `kind`: `basic` | `paging` | `lro` | `lro-paging`.
- `http.path` is relative to the endpoint and uses wire names as placeholders. `method` is lower-case.
- An empty `http.path` uses the endpoint as-is, without appending `/`. This preserves the resource URI for query-only routes and for operations without their own route: the emitter writes a bare TypeSpec `/` route as `""`, matching upstream `omitSlashFromEmptyRoute` and the Rust emitter, so an endpoint that is already a resource URL (e.g. a Storage blob) is addressed unchanged.
- Fixed query parts in TypeSpec routes (e.g. `?comp=list&restype=container`) are represented as constant query parameters, not in `http.path`. A client API-version binding can be a header (`wire: "x-ms-version"`) instead of a query parameter.
- `kind` and metadata agree: `basic` has null paging/LRO, `paging` has non-null paging only, `lro` has non-null LRO only, and `lro-paging` has both.
- **`body`** is `null` or:
  ```json
  {"mode": "param", "param": {"name": "parameters", "required": true, "type": TypeRef},
   "content-types": ["application/json"]}
  ```
  - **`mode: "spread"`:** the TypeSpec op spreads a model into the body. The request map then carries the model's properties at top level, and `params` lists them with `"in": "body-property"` and their `wire` names. The runtime assembles the body from those keys. The body shape is `{"mode":"spread","type":TypeRef,"content-types":[…]}`.
  - **Binary bodies:** `content-types` like `application/octet-stream` with `type` `{"kind":"bytes","encoding":"binary"}`. The request value may be bytes, a String or an InputStream.
  - **XML model bodies:** `application/xml`, `text/xml` and their supported `+xml` variants use the mappings in §9. On responses the actual `Content-Type` selects the codec; the single declared XML type is used if the header is absent.
  - **Request-map rule:** for `mode: "param"`, the request key is the param `name`, e.g. `:parameters`.
  - The selected request content type supplies the `content-type` header when a body is present; fixtures use the first (and only) entry unless a constant header declares it.
- **`responses`** is ordered and contains the operation's declared normal responses. `status` lists exact HTTP status codes (100-599), including non-2xx outcomes the spec declares as normal (for example ARM `checkExistence`'s 404). TypeSpec error responses do not appear in this list. Codes that share a body, content types and headers can share an entry:
  ```json
  {"status": [200, 201], "type": TypeRef | null, "content-types": ["application/json"],
   "headers": [ {"name": "e-tag", "wire": "ETag", "type": TypeRef} ]}
  ```
- **`error`**: the type for bodies of statuses outside the operation's `responses`. `null` means the generic Azure error shape (`{"error":{"code","message","target","details","innererror"}}`).

## 6. Paging
```json
{
  "item-path": ["value"],
  "next-link-path": ["nextLink"],
  "next-link-op": null,
  "next-link-reinject": ["api-version"],
  "continuation": null
}
```
- **Paths:** arrays of canonical **wire** names. JSON supplies them directly; the descriptor codec projects XML element/attribute names into the same wire keys before paging extracts the collection and marker. Paths do not include the XML root or array item tags.
- **Next link:**
  - `next-link-op` null means GET the next link as-is, carrying the same headers.
  - Otherwise it names the operation that fetches the next page.
- **`next-link-reinject`:** param names whose first-request values are sent with the next-link request, replacing any value of the same name in the link (TCGC `nextLinkReInjectedParameters`, e.g. `api-version`; [ADR 0023](adr/0023-paging-engine.md)).
- **`continuation`** (token-based paging, instead of a next link):
  ```json
  {"request-param": "max-page-token",
   "response": {"in": "header", "header": "x-ms-continuation"}}
  ```
  Body continuation instead uses `{"in":"body","path":["@nextToken"]}`. Only the selected response shape's fields appear. Token paging has null `next-link-path` and `next-link-op`, and an empty `next-link-reinject`. Next-link paging has a non-null `next-link-path` and null `continuation`; the two mechanisms cannot be combined.
- **Emitter mapping** ([ADR 0015](adr/0015-emitter-paging-lro-versions.md)): paths come from TCGC `pageItemsSegments`, `nextLinkSegments` and `continuationToken*Segments`, using JSON wire names. `next-link-reinject` lists only what TCGC reports (`Azure.Core.Legacy.parameterizedNextLink`); a plain `@nextLink` has none, so `api-version` is not added implicitly. A paging operation with neither a next link nor a continuation token, a next link in a response header, a `POST` next link, or both mechanisms at once fails emission.

## 7. LRO
```json
{
  "final-state-via": "operation-location",
  "final-type": TypeRef | null,
  "result-path": null,
  "polling": {"default-interval-ms": 1000}
}
```
- `final-state-via`: `operation-location` | `azure-async-operation` | `location` | `original-uri`. Values follow TCGC/Azure LRO semantics.
- `result-path`: wire path into the final body when the logical result is nested (TCGC `resultSegments`).
- `final-type` is the logical result (TCGC `finalResponse.result`, after `result-path`), or null when the operation has no final result.
- `polling.default-interval-ms`: TypeSpec and TCGC carry no polling interval, so the emitter always writes `1000`; a `Retry-After` response header takes precedence at runtime.
- The runtime chooses the polling strategy from response headers, in this order: `Operation-Location`, then `Azure-AsyncOperation`, then `Location`, then status on the resource. `final-state-via` decides where the final result comes from. Terminal statuses (case-insensitive) are `succeeded`, `failed` and `canceled`/`cancelled`. Runtime details (final GET rules, `Retry-After`, resume tokens) are in [ADR 0024](adr/0024-lro-engine.md).
- For `lro-paging` ops, `paging` describes the final result.
- TypeSpec Azure core's `custom-link` and `custom-operation-reference` final-state values are not part of v1. The emitter maps `custom-operation-reference` to `operation-location` and emits a warning naming the operation. It fails emission with a clear diagnostic naming the operation on `custom-link`. Supporting `custom-link` (a final-result link in a response-body field) needs a future contract extension. See [ADR 0003](adr/0003-descriptor-v1.md).

## 8. TypeRef
A TypeRef is a JSON object with a `kind`:

| kind | fields | Clojure value |
|---|---|---|
| `string` | `format?`: `uri`, `uuid`, `url`, `eTag`, `armId` | String |
| `boolean` | | Boolean |
| `int32`, `int64`, `safeint` | | Long |
| `uint64` | | Long when ≤ `Long/MAX_VALUE`, otherwise `clojure.lang.BigInt`; range 0..2^64-1 |
| `integer` | | Long when it fits, otherwise `clojure.lang.BigInt`; unbounded |
| `float32`, `float64` | | Double |
| `decimal` | | BigDecimal |
| `bytes` | `encoding`: `base64`, `base64url`, `binary` | byte[] (binary: InputStream on responses) |
| `datetime` | `encoding`: `rfc3339`, `rfc3339-fixed-width`, `rfc7231`, `unix-timestamp`; `wire-type`: `integer` (only with `unix-timestamp`, required there) | `java.time.Instant` |
| `date` | | `java.time.LocalDate` |
| `time` | | `java.time.LocalTime` |
| `duration` | `encoding`: `iso8601`, `seconds`, `milliseconds`; `wire-type`: `integer`, `float` (only with `seconds`/`milliseconds`, required there) | `java.time.Duration` |
| `array` | `items`: TypeRef | vector |
| `dict` | `values`: TypeRef | map, **string keys, not converted** |
| `ref` | `name`: key in `types` | per referenced Type |
| `union` | `variants`: [TypeRef] | first variant that decodes; unions of string literals are an `enum` instead |
| `constant` | `value`: string, number or boolean (never null; use `nullable` around a constant for "literal or null") | the literal |
| `nullable` | `type`: TypeRef | value or nil |
| `unknown` | | decoded JSON, **string keys, not converted** |

The `java.time` mappings are what the codec (W3.4) produces.

JSON `null` decodes to nil, with one exception: in a model, `null` for an optional property whose type is not nullable (`nullable`, `unknown`, or a union containing either) is dropped, so the key is absent from the result. This mirrors ordinary request encoding, where nil for such a property omits it. A `null` for a required property stays nil, so validation can report it ([ADR 0019](adr/0019-model-codec.md), amended 2026-12-12).

When the operation selects `application/merge-patch+json`, a present nil object member encodes as JSON `null` to request removal. This applies to model properties, dictionaries and additional properties, including nested objects; arrays are whole replacement values. Select the media type through the operation's declared `Content-Type` parameter or body media type, not through a transport header override. See proposed [ADR 0033](adr/0033-json-merge-patch.md).

Integer kinds and their ranges. TypeSpec's `uint8`, `uint16`, `int8` and
`int16` are `int32`; `uint32` is `int64` because it fits a signed 64-bit
value. `uint64` and the unbounded TypeSpec `integer` keep their own kinds
because a JVM `long` is signed and cannot hold every value. All are JSON
numbers on the wire, written with every digit (never as floats or strings).

| kind | valid range |
|---|---|
| `int32` | -2^31..2^31-1 |
| `int64` | -2^63..2^63-1 |
| `safeint` | -(2^53-1)..2^53-1 |
| `uint64` | 0..2^64-1 |
| `integer` | unbounded |

- **Codec (W3.4).** Decoding `uint64` or `integer` yields a Long when the value
  is within `Long/MIN_VALUE..Long/MAX_VALUE` and a `clojure.lang.BigInt`
  otherwise. jsonista/Jackson already decodes over-range integers as
  `java.math.BigInteger`; the codec normalizes that to `BigInt` (`bigint`).
  Encoding accepts Long, Integer, `BigInt` and `BigInteger` and writes the exact
  integer. For `uint64` it rejects negative values and values above 2^64-1
  instead of wrapping; other integer kinds reject values outside their range.
  Never coerce through `long` or `double`.
- **Malli (W3.7).** Use `integer?`-based schemas (Long and `BigInt`/`BigInteger`),
  not malli's `:int`, which is `int?` (fixed precision only). `uint64` is
  `[:and integer? [:>= 0] [:<= 18446744073709551615N]]`; `integer` is
  `integer?`. Generators must produce values on both sides of the Long boundary.
  `cloazure.malli` names these schemas `:cloazure/uint64`, `:cloazure/integer`
  and so on, one per kind ([ADR 0025](adr/0025-malli-schemas.md)).

For bytes with `encoding: "base64url"`, encoders emit the RFC 4648 URL-safe
alphabet without `=` padding. Decoders accept both padded and unpadded input.
Standard `base64` encoding retains padding.

Numeric encodings carry the JSON number family of the TCGC `wireType` in
`wire-type`, so the runtime never guesses whether a service expects an integer:
- `duration` with `seconds` or `milliseconds`: `integer` when the TypeSpec
  `@encode` type is an integer type (`int8` to `int64`, `uint*`, `safeint`,
  `integer`), `float` otherwise (`float32`, `float64`, `float`, `decimal*`,
  `numeric`). Integer encoders write a whole number and truncate any fraction
  toward zero (`PT36.25S` is `36`); float encoders write the exact value
  (`1.5`). Decoders accept either family.
- `datetime` with `unix-timestamp`: always `integer`, because TypeSpec only
  allows integer types for `unixTimestamp`. Encoders write whole seconds,
  floored.
- Other encodings never have `wire-type`. See [ADR 0008](adr/0008-wire-serde.md).
- `rfc3339-fixed-width` writes UTC with exactly seven fractional digits, truncating finer precision. Reads accept the same inputs as `rfc3339`.

## 9. Type
- **Model:**
  ```json
  {"kind": "model", "name": "SecretBundle", "docs": "…",
   "properties": [ {"name": "content-type", "wire": "contentType", "type": TypeRef,
                    "required": false, "read-only": false, "docs": "…"} ],
   "additional-properties": TypeRef | null,
   "base": "BaseName" | null,
   "discriminator": {"property": "kind"} | null,
   "discriminator-value": "…" | null,
   "subtypes": {"<wire value>": "TypeName"}}
  ```
  - `properties` includes inherited properties, flattened by the emitter, so the codec never walks `base`.
  - `discriminator.property` is a property `name`; the codec reads its `wire` from `properties`. Polymorphic decode: read the wire discriminator, then look up `subtypes`, falling back to this type.
  - `additional-properties`: extra wire keys not in `properties` are kept with **string keys** and decoded per this TypeRef. When it is null, unknown keys are still kept as string keys, decoded as `unknown`.
  - XML bodies can specify `xml: {"name": "RootElement"}` on a model; otherwise the model name is used at the document root. A property can specify `xml: {"name": "Element", "attribute": true}`; by default it is a child element named by `wire`. Attribute values are scalar.
  - Array properties use a wrapper element by default. `item-name` overrides the item element name; otherwise it comes from the item model's XML/model name, or `item` for scalars. With `unwrapped: true`, the item elements appear directly as siblings, named by `item-name` or the property XML name. Dictionaries use a wrapper with child elements named by their string keys. Dictionary keys must be valid XML names.
  - A scalar property with `xml: {"unwrapped": true}` supplies the model element's text instead of a child element. A model can have one such property alongside scalar attributes, but no child elements. For example, `<Prefix Encoded="true">%20</Prefix>` projects to `{"encoded": "true", "content": "%20"}` before scalar conversion. An empty element supplies an empty string; omitting the element omits the enclosing property. The codec does not interpret the `Encoded` flag or percent-decode the text.
  - XML metadata does not change JSON keys, `:keys :wire`, or Malli forms. See [ADR 0039](adr/0039-storage-xml.md) for scope and limits.
  - ARM `properties` envelopes are **not flattened**: `{:properties {:provisioning-state "Succeeded"}}`. TCGC/`x-ms-client-flatten` is ignored in v0.
- **Enum:**
  ```json
  {"kind": "enum", "name": "DeletionRecoveryLevel", "value-type": "string",
   "extensible": true, "values": [{"name": "purgeable", "value": "Purgeable", "docs": "…"}]}
  ```
  Values are passed through as wire values (strings or numbers). `extensible: false` lets the malli layer validate membership.
  `value-type` is `string` or `number`; each value must match that JSON wire family.

## 10. Request and result maps (runtime view)
- **Request map keys** are the `name`s of non-constant operation params, client params (as overrides), and, for `mode: "param"` bodies, the body param name. With spread bodies, the model property names are top-level keys. Path, query and header values are serialized from TypeRefs: datetimes per encoding, arrays per `style`, booleans as `true`/`false`.
- **Result:**
  - The decoded body of the matched response, key-mapped per its type.
  - Declared response headers are available in `(meta result)` under `:cloazure/headers`, keyed by header `name`.
  - The full `{:status :headers}` response is available in `(meta result)` under `:cloazure/response`.
  - Metadata is attached when the result supports it, including maps and vectors. Strings, byte arrays and streams carry no metadata; use `:return :response` to get the full response.
  - When the operation declares a header collection, `:return :response` also carries decoded `:cloazure/headers` metadata on the response wrapper, including for bodyless responses.

## 11. Fixtures (WC.2 deliverable)
Hand-written, schema-valid descriptors under `spec/descriptor/fixtures/`. Runtime work items use these before the emitter exists; the emitter's golden outputs must later produce the same constructs.

| Fixture | Covers |
|---|---|
| `kv-secrets-mini.json` | endpoint template, path/query params, `mode: param` body, response headers, error type, `api-version` client param, `provenance.overlay` |
| `paging-next-link.json` | next-link paging with reinjected `api-version` |
| `paging-continuation.json` | header continuation token |
| `lro-operation-location.json` | LRO with `final-state-via: operation-location`, `result-path` |
| `arm-resource-group-mini.json` | ARM: `subscription-id` client param, `allow-reserved` path param, `location`/`azure-async-operation` LRO, `properties` envelope, `dict` tags |
| `polymorphic.json` | discriminator, subtypes, inherited properties |
| `codec-edge-cases.json` | `additional-properties`, unknown props, `nullable`, every datetime/bytes/duration encoding and `wire-type`, spread body, binary body, naming like `e-tag` |
| `storage-xml.json` | XML element/attribute mappings, wrapped and unwrapped arrays, metadata dictionaries, fixed-width datetimes, `x-ms-version`, constant query, XML body continuation |

Each fixture has a companion `*.examples.edn` with request map → expected wire HTTP request, and wire HTTP response → expected result. The codec and client tests are table-driven from these, so the two sides agree byte for byte.

### Example record format

```clojure
{:descriptor "kv-secrets-mini.json"
 :examples [{:name "Get a secret"
             :operation "get-secret"
             :client-params {:vault-base-url "https://myvault.vault.azure.net"}
             :request {:secret-name "foo"}
             :wire-request {:method :get
                            :url "https://myvault.vault.azure.net/secrets/foo/"
                            :query {"api-version" "7.5"}
                            :headers {"accept" "application/json"}}
             :wire-response {:status 200
                             :headers {"content-type" "application/json"}
                             :body "{\"value\":\"hello\"}"}
             :result {:value "hello"}}]}
```

Every example includes these seven fields; optional `:result-meta` holds
`:cloazure/headers` and `:cloazure/response` expectations separately from the result.
Wire exchanges follow architecture section 4.1 and ADR 0002, before pipeline
policies add auth or other headers. `:query` is separate from the URL. JSON bodies
are exact UTF-8 strings (sorted keys, compact, no trailing newline); adapters turn
response strings into bytes/streams for transports. Descriptor formatting rules
still apply to the descriptor JSON files themselves, not these body strings.
LRO examples show the initiating exchange's decoded response, not the eventual
polling result or an LRO handle. Paging examples show one decoded page.

EDN readers for future test adapters:

| Tag | Payload | Runtime value |
|---|---|---|
| `cloazure/bytes` | vector of unsigned octets | byte array (compare by contents) |
| `cloazure/instant` | ISO instant string | `java.time.Instant` |
| `cloazure/date` | ISO date string | `java.time.LocalDate` |
| `cloazure/time` | ISO time string | `java.time.LocalTime` |
| `cloazure/duration` | ISO duration string | `java.time.Duration` |

Decimal EDN literals use `M`. The base64url fixtures encode `[251 255]` as `-_8`
and decode both `-_8` and `-_8=` to those bytes; RFC 7231 datetimes use IMF-fixdate
in GMT. Dictionary, unknown and additional-property keys stay strings even when
nested. Synthetic fixtures use `cloazure/handwritten` provenance and a zero
commit SHA.

The standalone [contract checks](../spec/descriptor/README.md) validate schema,
references/coverage, example readability and WC.1 wire shapes, without pretending
to implement the later codec/client/paging/LRO work items.
