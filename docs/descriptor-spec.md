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
  - Examples: `eTag` → `e-tag`, `nextLink` → `next-link`, `x-ms-client-request-id` → `x-ms-client-request-id`, `IPv6Address` → `i-pv6-address`. The last one is ugly but deterministic; fix such names with `@clientName` overrides in a `client.tsp`, not in code.
  - If two properties of one model, or two params of one operation, map to the same `name`, emission fails with an error.
- **Versioning.** `descriptor-version` is `1`. Before cloazure 0.1.0, v1 may change, but every change must update the schema, this doc and the fixtures in the same PR. After release, additive optional fields keep v1 and anything else bumps to 2.
- **Unknown fields.** Runtimes must ignore unknown fields. The schema sets `additionalProperties: false` so the emitter can't drift silently.

## 2. Top level
```json
{
  "descriptor-version": 1,
  "provenance": {
    "spec-repo": "Azure/azure-rest-api-specs",
    "spec-commit": "<40-hex sha>",
    "spec-directory": "specification/keyvault/Security.KeyVault.Secrets",
    "typespec-compiler": "0.x.y", "tcgc": "0.x.y", "emitter": "<version or git sha>"
  },
  "service": {
    "id": "keyvault.secrets",
    "title": "KeyVault.Secrets",
    "api-version": "7.5",
    "api-versions": ["7.4", "7.5"],
    "docs": "…"
  },
  "auth": [ {"type": "oauth2", "scopes": ["https://vault.azure.net/.default"]} ],
  "clients": { "secret-client": Client },
  "operations": { "get-secret": Operation },
  "types": { "SecretBundle": Type }
}
```
- `service.id` is assigned by the manifest (`cloazure-descriptors/manifest.edn`) and passed as an emitter option. It's dotted and lower-case.
- `auth` entries: `{"type":"oauth2","scopes":[…]}`, `{"type":"api-key","in":"header","name":"…"}`, or `{"type":"none"}`. ARM uses the oauth2 scope `https://management.azure.com/.default`.
- `types` keys are the TCGC (cross-language) type names, unchanged (PascalCase); they are identifiers, not data keys.
- The file is the source content; `content-hash` lives in `index.json`, not in the file.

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
  "default": null,
  "constant": null,
  "client-param": false,
  "style": null
}
```
- `in`: `path` | `query` | `header` | `endpoint` | `body-property`. `body-property` is used only for spread bodies; see 5.
- `default` is a JSON value the runtime uses when the caller omits the param; for example, `api-version` uses `service.api-version`.
- `constant`: the param always has this value, isn't settable, and is hidden from the request map. Content-Type/Accept headers are expressed this way.
- `client-param`: true when the value is bound on the client (see 3). Callers may still override it per call.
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
- **`body`** is `null` or:
  ```json
  {"mode": "param", "param": {"name": "parameters", "required": true, "type": TypeRef},
   "content-types": ["application/json"]}
  ```
  - **`mode: "spread"`:** the TypeSpec op spreads a model into the body. The request map then carries the model's properties at top level, and `params` lists them with `"in": "body-property"` and their `wire` names. The runtime assembles the body from those keys. The body shape is `{"mode":"spread","type":TypeRef,"content-types":[…]}`.
  - **Binary bodies:** `content-types` like `application/octet-stream` with `type` `{"kind":"bytes","encoding":"binary"}`. The request value may be bytes, a String or an InputStream.
  - **Request-map rule:** for `mode: "param"`, the request key is the param `name`, e.g. `:parameters`.
- **`responses`** is ordered and contains success responses only:
  ```json
  {"status": [200, 201], "type": TypeRef | null, "content-types": ["application/json"],
   "headers": [ {"name": "e-tag", "wire": "ETag", "type": TypeRef} ]}
  ```
- **`error`**: the type for non-success bodies. `null` means the generic Azure error shape (`{"error":{"code","message","target","details","innererror"}}`).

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
- **Paths:** arrays of **wire** names, applied to the decoded-but-not-key-mapped JSON. This lets the paging engine in core work without the model codec.
- **Next link:**
  - `next-link-op` null means GET the next link as-is, carrying the same headers.
  - Otherwise it names the operation that fetches the next page.
- **`next-link-reinject`:** param names whose values are re-added to the next-link query if missing (TCGC `nextLinkReInjectedParameters`, e.g. `api-version`).
- **`continuation`** (token-based paging, instead of a next link):
  ```json
  {"request-param": "max-page-token",
   "response": {"in": "header" | "body", "path": ["@nextToken"], "header": "x-ms-continuation"}}
  ```

## 7. LRO
```json
{
  "final-state-via": "operation-location",
  "final-type": TypeRef | null,
  "result-path": null,
  "polling": {"default-interval-ms": 1000}
}
```
- `final-state-via`: `operation-location` | `azure-async-operation` | `location` | `original-uri` | `custom-link` | `custom-operation-reference`. Values follow TCGC/Azure LRO semantics.
- `result-path`: wire path into the final body when the logical result is nested (TCGC `resultSegments`).
- The runtime chooses the polling strategy from response headers, in this order: `Operation-Location`, then `Azure-AsyncOperation`, then `Location`, then status on the resource. `final-state-via` decides where the final result comes from. Terminal statuses (case-insensitive) are `succeeded`, `failed` and `canceled`/`cancelled`.
- For `lro-paging` ops, `paging` describes the final result.

## 8. TypeRef
A TypeRef is a JSON object with a `kind`:

| kind | fields | Clojure value |
|---|---|---|
| `string` | `format?`: `uri`, `uuid`, `url`, `eTag`, `armId` | String |
| `boolean` | | Boolean |
| `int32`, `int64`, `safeint` | | Long |
| `float32`, `float64` | | Double |
| `decimal` | | BigDecimal |
| `bytes` | `encoding`: `base64`, `base64url`, `binary` | byte[] (binary: InputStream on responses) |
| `datetime` | `encoding`: `rfc3339`, `rfc7231`, `unix-timestamp` | `java.time.Instant` |
| `date` | | `java.time.LocalDate` |
| `time` | | `java.time.LocalTime` |
| `duration` | `encoding`: `iso8601`, `seconds`, `milliseconds` | `java.time.Duration` |
| `array` | `items`: TypeRef | vector |
| `dict` | `values`: TypeRef | map, **string keys, not converted** |
| `ref` | `name`: key in `types` | per referenced Type |
| `union` | `variants`: [TypeRef] | first variant that decodes; unions of string literals are an `enum` instead |
| `constant` | `value` | the literal |
| `nullable` | `type`: TypeRef | value or nil |
| `unknown` | | decoded JSON, **string keys, not converted** |

The `java.time` mappings are what the codec (W3.4) produces. In `.cljc` code, these conversions sit behind reader conditionals.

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
  - ARM `properties` envelopes are **not flattened**: `{:properties {:provisioning-state "Succeeded"}}`. TCGC/`x-ms-client-flatten` is ignored in v0.
- **Enum:**
  ```json
  {"kind": "enum", "name": "DeletionRecoveryLevel", "value-type": "string",
   "extensible": true, "values": [{"name": "purgeable", "value": "Purgeable", "docs": "…"}]}
  ```
  Values are passed through as wire values (strings or numbers). `extensible: false` lets the malli layer validate membership.

## 10. Request and result maps (runtime view)
- **Request map keys** are the `name`s of non-constant operation params, client params (as overrides), and, for `mode: "param"` bodies, the body param name. With spread bodies, the model property names are top-level keys. Path, query and header values are serialized from TypeRefs: datetimes per encoding, arrays per `style`, booleans as `true`/`false`.
- **Result:**
  - The decoded body of the matched response, key-mapped per its type.
  - Declared response headers are available in `(meta result)` under `:cloazure/headers`, keyed by header `name`.
  - The full `{:status :headers}` response is available in `(meta result)` under `:cloazure/response`.
  - Non-map results (strings, byte arrays, streams) carry no metadata. Use `:return :response` to get the full response.

## 11. Fixtures (WC.2 deliverable)
Hand-written, schema-valid descriptors under `spec/descriptor/fixtures/`. Runtime work items use these before the emitter exists; the emitter's golden outputs must later produce the same constructs.

| Fixture | Covers |
|---|---|
| `kv-secrets-mini.json` | endpoint template, path/query params, `mode: param` body, response headers, error type, `api-version` client param |
| `paging-next-link.json` | next-link paging with reinjected `api-version` |
| `paging-continuation.json` | header continuation token |
| `lro-operation-location.json` | LRO with `final-state-via: operation-location`, `result-path` |
| `arm-resource-group-mini.json` | ARM: `subscription-id` client param, `allow-reserved` path param, `location`/`azure-async-operation` LRO, `properties` envelope, `dict` tags |
| `polymorphic.json` | discriminator, subtypes, inherited properties |
| `codec-edge-cases.json` | `additional-properties`, unknown props, `nullable`, every datetime/bytes/duration encoding, spread body, binary body, naming like `e-tag` |

Each fixture has a companion `*.examples.edn` with request map → expected wire HTTP request, and wire HTTP response → expected result. The codec and client tests are table-driven from these, so the two sides agree byte for byte.
