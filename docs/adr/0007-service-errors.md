# ADR 0007: Service errors and Azure error body parsing

**Amendment:** [ADR 0039](0039-storage-xml.md) adds Storage XML `<Error>`
parsing. The `x-ms-error-code` header remains authoritative.

- Status: accepted (reviewed by the user on 2026-12-11)
- Date: 2026-12-11
- Sources: [W1.5](https://github.com/jeremymeng/cloazure/issues/18),
  [architecture §4.4](../architecture.md), [ADR 0002](0002-core-contracts.md),
  [ADR 0005](0005-retry-policy.md)

## Context

W1.5 turns a non-success wire response into the `ex-info` described in
architecture §4.4. The plan asks for `{"error":…}`, OData `{"odata.error":…}`,
ARM nested `details` and non-JSON bodies; `:error-code`,
`:cognitect.anomalies/message`, a kebab-cased `:error` and `:request-id`; and
fixtures for Key Vault, App Configuration and ARM. It leaves open where the
error code comes from when the `x-ms-error-code` header and the body disagree,
what the exception message looks like, how App Configuration's errors are
read, and what happens with empty, non-JSON or unreadable bodies. The
Phase 1 exit also expects a Key Vault 401 to carry a parsed
`www-authenticate`. ADR 0005 asks W1.5 to keep `:cloazure/retry-skipped`.

### How the other Azure SDKs do it

Core libraries only, read on 2026-12-11 at the commits linked below.
Service-specific parsers (Storage, Tables, …) can differ.

| | Error code | Body shapes | Exception message | Non-JSON / empty body |
|---|---|---|---|---|
| .NET `RequestFailedException` | Body only | `{"error":{…}}`, else top-level; no `odata.error` | Message, `Status: 404 (Not Found)`, `ErrorCode:`, content, sanitized headers | Must start with `{`; otherwise `"Service request failed."` and the text under `Content:` |
| Java `HttpResponseException` / `ManagementException` | Body only | `ManagementError`: `{"error":{…}}` or top-level, `details`, `additionalInfo`; `innererror` skipped | `Status code 404, "<body>"`; ARM appends `: <message>` | Raw body in the message; `(empty body)` |
| Python `HttpResponseError` + `ODataV4Format` / `ARMErrorFormat` | Body only | `error` if present, else flat; `details`, `innererror`; ARM adds `additionalInfo` | `(code) message` plus `Code:`, `Message:`, details | `Operation returned an invalid status '<reason>'` plus the body (≤ 2048 chars) |
| JS `RestError` | Body only | `body.error ?? body`; only `code`/`message` | Body `message`, else body text or `Unexpected status code: N` | Raw text; JSON parse failure → `PARSE_ERROR` |
| Go `ResponseError` | **Header first**, then body | Code only: `error`, `odata.error` or top-level `code`; XML `<Code>` | Multi-line: request line, `RESPONSE 404`, `ERROR CODE`, body | Body dumped; `Response contained no body` |
| Rust `azure_core` | **Header first**, then body | `{"error":{code,message}}` only; typed `ErrorResponse` on demand | Body `message`, else the status | `"<status>: <body>"`; empty → status |

None of them exposes `x-ms-request-id` as a field on the error; it is reached
through the response headers (.NET prints it in the message's header dump).
None of the core libraries reads RFC 7807 `title`/`detail`, which App
Configuration returns. Key casing: .NET, Java, JS and Go keep wire names,
Python maps to snake_case attributes, and Rust maps known fields and keeps
unknown ones with wire names. `odata.error` is handled only by Go's core (code
only) and by the Tables SDKs' own parsers in .NET, Python and JS.

Citations:

- .NET: [`RequestFailedException.cs`](https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/RequestFailedException.cs)
  (buffering, message builder) and [`DefaultRequestFailedDetailsParser.cs#L17-L49`](https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Pipeline/Internal/DefaultRequestFailedDetailsParser.cs#L17-L49);
  Tables: [`TablesRequestFailedDetailsParser.cs`](https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/tables/Azure.Data.Tables/src/TablesRequestFailedDetailsParser.cs).
- Java: [`RestProxyBase.java#L408-L468`](https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/implementation/http/rest/RestProxyBase.java#L408-L468),
  [`ManagementError.java#L156-L198`](https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core-management/src/main/java/com/azure/core/management/exception/ManagementError.java#L156-L198).
- Python: [`exceptions.py#L166-L444`](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/exceptions.py#L166-L444),
  [`azure-mgmt-core exceptions.py#L37-L85`](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-mgmt-core/azure/mgmt/core/exceptions.py#L37-L85).
- JS: [`deserializationPolicy.ts#L226-L323`](https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/core/core-client/src/deserializationPolicy.ts#L226-L323),
  [`ts-http-runtime client/restError.ts#L17-L42`](https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/core/ts-http-runtime/src/client/restError.ts#L17-L42).
- Go: [`response_error.go#L20-L178`](https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/internal/exported/response_error.go#L20-L178).
- Rust: [`error_response.rs#L193-L250`](https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/core/azure_core/src/error/error_response.rs#L193-L250).
- App Configuration error format: [`rest-api-key-value.md`](https://github.com/MicrosoftDocs/azure-docs/blob/main/articles/azure-app-configuration/rest-api-key-value.md)
  and [`rest-api-throttling.md`](https://github.com/MicrosoftDocs/azure-docs/blob/0c6b14fad2f8cd445a303f561f695337a2940cfd/articles/azure-app-configuration/rest-api-throttling.md).

## Decisions

- **API.** `cloazure.core.errors/response->ex-info` takes a wire response and
  returns (doesn't throw) the `ex-info`. Deciding which statuses are errors and
  honouring `:throw?` stay with the client (W3.5). `parse-error` (decoded JSON
  → `{:error :code :message}`), `parse-www-authenticate` and `request-id` are
  public for reuse.
- **Body reading.** An `InputStream` body is read fully and closed, like
  .NET's and Go's buffering. byte arrays and Strings are used as they are. The
  charset comes from `content-type` (UTF-8 by default) and a leading BOM is
  dropped. A read failure doesn't hide the service error: the body is treated
  as absent and the `IOException` is added as a suppressed exception.
  `:cloazure/response` keeps the response (and its metadata) with `:body`
  replaced by the bytes read, so the raw form stays available.
- **`:body`.** A body whose trimmed text starts with `{` or `[` and parses as
  JSON becomes JSON with string keys (wire names, no case conversion). Any
  other non-blank body, including invalid JSON, HTML and XML, is kept as text.
  Blank bodies leave `:body` out. Content type isn't required, because some
  services label JSON errors loosely (as .NET's `{` check does).
- **Shapes, first match wins.**
  1. `{"error": {…}}` (Azure REST, ARM, OData v4): `code`, `message`, and the
     whole object, including `target`, `details`, `innererror` and
     `additionalInfo`, recursively.
  2. `{"odata.error": {…}}` (OData v3, e.g. Tables): `message` may be
     `{"lang", "value"}`; the `value` is used.
  3. `{"error": "<code>", "error_description": …}` (OAuth 2.0 / Entra token
     endpoints, for identity work later).
  4. A top-level object with a string `code` (ARM deployment errors are often
     unwrapped; .NET, Java and Python fall back the same way).
  5. RFC 7807 problem details (`type` or `status`, plus `title` or `detail`),
     which App Configuration returns. **Beyond the other SDKs:** the message is
     `"<title>: <detail>"` (or whichever is present) and there's no
     `:error-code`, since `type` is a URI. The full object is in `:error`.
  JSON that matches none of these keeps `:body` but has no `:error` or
  `:error-code`. XML bodies (Storage) aren't parsed yet; the header code still
  covers them.
- **`:error-code`: `x-ms-error-code` header first, then the body code**
  (Go and Rust). The header is the service's own code, it's the only code on
  HEAD and empty-body responses, and Storage puts its code there. The body
  code is still visible at `[:error :code]` when they differ. .NET, Java,
  Python and JS core read only the body.
- **`:error`** is the matched error object with every string key kebab-cased
  recursively, values unchanged, using the descriptor spec §1 algorithm
  (`additionalInfo` → `:additional-info`, `innererror` → `:innererror`). This
  is the only generic case conversion in the runtime (plan W1.5).
- **Messages.** `:cognitect.anomalies/message` is the service's message, or
  `"Service request failed."` (.NET's default) when there is none. The
  `ex-message` is one line: `"HTTP <status> <error-code>: <message>"`, without
  the code when there is none. Unlike .NET, Python and Go, it doesn't include
  the body or headers: those are in ex-data, and keeping them out of the
  message keeps logs short and avoids leaking response content.
- **`:category`** is `anomaly/status->category` (ADR 0002; 408 →
  `unavailable`). A 2xx or invalid status, which only reaches here when a
  caller decides it's unexpected, gets `fault`, so every error has a category.
- **`:request-id`** is `x-ms-request-id`, falling back to the echoed
  `x-ms-client-request-id`. The server id is the one support asks for. Both
  headers stay in `:headers`.
- **`:www-authenticate`** (additive to §4.4): the `www-authenticate` header
  parsed per RFC 9110 §11.6.1 into `[{:scheme "Bearer" :params {"resource"
  "…"}}]`. Param names are lower-cased strings; quoted values are unescaped;
  a token68 is kept as `:token68`. Parsing stops at the first malformed part.
  This meets the Phase 1 exit's "parsed `www-authenticate`" and is reusable by
  the bearer-token policy (W2.1) for CAE challenges.
- **`:cloazure/retry-skipped`** is copied from the response metadata
  (ADR 0005) into ex-data, and also stays on `:cloazure/response`'s metadata.
- Optional keys (`:body`, `:error`, `:error-code`, `:request-id`,
  `:www-authenticate`, `:cloazure/retry-skipped`) are present only with a
  value.

## Consequences

- Architecture §4.4 gains `:www-authenticate` and `:cloazure/retry-skipped`
  and states the `:body` and message rules. Both additions are additive.
- `response->ex-info` reads the body synchronously. Error bodies are small and
  already arriving, but async callers (W3.5 `invoke-async`) should call it in a
  `then` callback, not inside a policy.
- Fixtures under `modules/core/test/cloazure/core/errors_fixtures/` come from
  SDK recordings, SDK docs and tests, Azure docs, and one unauthenticated ARM
  call (no subscription). Sources are listed in `errors_test.clj`. No live
  test is added: the namespace doesn't send requests. The Phase 1 exit's live
  Key Vault 401 check belongs to the phase exit.

## Review outcome

On 2026-12-11 the user approved all five choices below as written, and the
deferral of XML (Storage) error-body parsing.

1. Header-first error code (Go/Rust) rather than body-only (.NET/Java/Python/JS).
2. Reading RFC 7807 `title`/`detail` for App Configuration, with no
   `:error-code`. An alternative is the last segment of `type`
   (`key-locked`) as the code.
3. A one-line `ex-message` without the body, versus .NET/Python-style
   messages that include the response content.
4. Parsing `www-authenticate` here rather than in W2.1.
5. Recognising OAuth 2.0 `{"error": "<code>"}` bodies in core.
