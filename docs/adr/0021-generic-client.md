# ADR 0021: Generic client (base layer and descriptor layer)

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-12
- Work item: [W3.5](https://github.com/jeremymeng/cloazure/issues/30)
- Sources: [architecture section 7](../architecture.md#7-cloazureclient--the-generic-serviceclient),
  [descriptor spec sections 3 to 5 and 10](../descriptor-spec.md),
  [ADR 0004](0004-pipeline-and-redirects.md), [ADR 0007](0007-service-errors.md),
  [ADR 0009](0009-token-cache-and-bearer-policy.md),
  [ADR 0016](0016-descriptor-loader-index.md), [ADR 0019](0019-model-codec.md)

## Context

W3.5 delivers `cloazure.client`. The user asked for "a very generic
ServiceClient that is a REST/HTTP wrapper with request policies similar to
most of our http request pipeline policies in other Azure SDK languages",
with TypeSpec descriptors loaded dynamically to "augment the generic client
dynamically with operation methods". A descriptor is therefore optional.

The descriptor layer reuses the loader/index (ADR 0016) and the codec
(ADR 0019): the codec expands the endpoint and path, encodes path, query,
header and body values (including `allow-reserved`) and decodes responses
with section 10 metadata. The client joins the URL, sends the request,
decides which statuses are errors and builds errors with
`cloazure.core.errors/response->ex-info` (ADR 0007).

The other Azure SDKs were compared at their default-branch heads on
2026-12-12 (SHAs at the end), mostly through Key Vault Secrets. Raw request
APIs:

| Language | Raw request API | Status handling | Relative path join | api-version |
|---|---|---|---|---|
| .NET | [`HttpPipeline.SendRequest`][net-send]; protocol methods with [`RequestContext`][net-ctx] and [`RequestContent`][net-content] (bytes/streams), [`Response.Content`][net-response] is `BinaryData` | `SendRequest` never throws; protocol methods throw when [`IsErrorResponse`][net-classifier] (status 4xx/5xx) unless [`ErrorOptions.NoThrow`][net-process] | generated code, [`AppendPath`][net-path] | generated code |
| Java | [`HttpPipeline.send`][java-send]; protocol methods with [`RequestOptions`][java-options] returning [`Response<BinaryData>`][java-protocol] | `send` never throws; protocol methods throw on status >= 400 ([`< 400` expected][java-expected]) unless `NO_THROW` | `UrlBuilder` in [`SwaggerMethodParser`][java-host] | generated code |
| Python | [`PipelineClient.send_request`][py-send] with `HttpRequest(json=...)` ([JSON encoding][py-request]) | "Does not do error handling"; caller calls [`raise_for_status`][py-raise] (>= 400) | [`format_url`][py-join] | generated code |
| JS | [`getClient(...).path(...).get()`][js-getclient] ([runtime][js-runtime]) | [`sendRequest`][js-sendrequest] never throws on status; body [parsed by content type][js-json] | [`buildRequestUrl`][js-url] (one slash) | [`apiVersionPolicy`][js-apiversion] adds it when absent ([default pipeline][js-pipeline]) |
| Go | [`azcore.NewClient`][go-client] + [`Pipeline.Do`][go-do] | caller uses [`HasStatusCode`][go-hasstatus] / [`NewResponseError`][go-newerror] | [`JoinPaths`][go-join]; `NewRequest` needs an absolute URL | [`APIVersion` policy][go-apiversion] replaces it when set |
| Rust | [`Pipeline::send`][rust-send] with [`CheckSuccessOptions`][rust-check] | throws outside 2xx unless `skip_checks`; an explicit list is exact | [`append_path`][rust-join]; [`set_json`][rust-json] for bodies | generated code |

Generated operations, the descriptor layer's analogue:

| Question | .NET | Java | Python | JS | Go | Rust |
|---|---|---|---|---|---|---|
| Success statuses | declared only ([classifier][net-op-classifier], [throw][net-op-throw]) | declared only ([`@ExpectedResponses`][java-op-expected], [throw][java-op-throw]) | declared only ([`not in [200]`][py-op-status]) | declared only ([`expectedStatuses`][js-op-status], [emitter][js-op-emitter]) | declared only ([`HasStatusCode`][go-op-status]) | declared only ([`success_codes`][rust-op-status], [check][rust-op-check]) |
| Path escaping / reserved | [escape flag][net-path] | [`encoded=true`][java-encoded] | `skip_quote` ([ops][py-path]) | [`allowReserved`][js-reserved] | [`PathEscape`][go-path] | unverified |
| api-version and endpoint | fixed at construction ([options][net-version], [client][net-client]) | fixed ([builder][java-version]) | fixed ([config][py-version]) | client option; a URL value wins ([context][js-version]) | client option ([policy][go-apiversion-doc]) | fixed ([client][rust-version]) |
| Result metadata | [`Response<T>`][net-fromvalue] | [`Response<T>`][java-response] | `cls` callback ([ops][py-cls]) | bare model + [`onResponse`][js-onresponse] | per-op struct ([responses.go][go-response]) | [`Response<T>`][rust-response] |
| Cancellation | [`CancellationToken`][net-cancel] | Reactor dispose (unverified) | asyncio cancel (unverified) | [`abortSignal`][js-abort] | [`context.Context`][go-ctx] | future drop (unverified) |
| Credential | required ([ctor][net-credential]) | required ([builder][java-credential]) | required ([config][py-version]) | required ([context][js-credential]) | required ([NewClient][go-credential]) | required ([new][rust-credential]) |
| Default pipeline | [retry, logging, redirect, telemetry][net-defaults] | [user agent, retry, logging][java-defaults] | [retry, redirect, logging][py-defaults] | [retry, redirect, logging][js-defaults] | [retry, logging, telemetry][go-defaults] | [retry, telemetry][rust-defaults] |

## Decisions

1. **Two layers, one request path.** `client` builds a base client from
   `:endpoint` (a base URL), optional `:credential` with `:scopes` and
   `:tenant-id`, `:api-version`, `:pipeline` and default `:opts`; the
   pipeline is assembled once (ADR 0004). `request` / `request-async`
   send raw requests. With `:descriptor` (or `with-descriptor` on a base
   client, which keeps its pipeline) the client also has `ops`, `doc`,
   `invoke` and `invoke-async`. Operations go through the same internal
   send path as raw requests; only status matching and decoding differ.
   Public names: `client`, `client?`, `with-descriptor`, `request`,
   `request-async`, `ops`, `doc`, `invoke`, `invoke-async`. `request`
   matches JS's verb-neutral `path(...).get()` and Python's
   `send_request` better than `send`, which already names the transport
   protocol method.
2. **Raw requests.** `{:method :path|:url :query :headers :body :opts}`.
   `:path` is sent as given (the caller percent-encodes it) and joined to
   the endpoint with exactly one slash, like JS `buildRequestUrl` and
   Python `format_url`; `:url` is absolute. Query and header names may be
   strings or keywords; header names are lower-cased; numbers and
   booleans in query values become strings. The client's `:api-version`
   is added only when the request has none (JS behaviour; Go replaces).
   A map or vector body is JSON with string keys and `content-type:
   application/json` unless set (Python `json=`, Rust `set_json`); bytes,
   Strings, InputStreams and stream functions are sent as-is.
3. **Raw status handling.** A status below 400 is success; 400 and above
   throws the ADR 0007 ex-info, or with `:throw? false` returns it. This
   matches .NET/Java protocol methods and Python's `raise_for_status`.
   JS and Go never throw at this level, and Rust treats 3xx as an error;
   throwing by default keeps one error model across both layers (A§4.4).
   Successful bodies decode by content type: JSON with string keys (no
   schema, so no kebab mapping), text and XML to a String, anything else
   to a byte array; map and vector results carry
   `:cloazure/response {:status :headers}` metadata.
4. **Operation status matching.** An operation succeeds only on a status
   in its declared `responses`; any other status, including an undeclared
   2xx or 3xx, throws `response->ex-info` (category `fault` for 2xx). All
   six SDKs do this in generated code. The descriptor only declares 2xx
   responses (descriptor spec section 5).
5. **URL building.** The codec percent-encodes path values per RFC 6570
   and keeps reserved characters for `allow-reserved` (ADR 0019); the
   client joins the expanded endpoint and path with exactly one slash.
   Query values are left unencoded for the transport (ADR 0002).
6. **Client parameter precedence.** Request map, then `:params` /
   `:endpoint` (or `:api-version` for an `:api-version` client param),
   then the descriptor default. Unlike every generated SDK, which fixes
   the api-version and endpoint at construction, a request may override
   any client parameter; descriptor spec section 4 already allows it, and
   it costs nothing in a data API. Required endpoint parameters without a
   default must be bound at construction; other client parameters (such
   as ARM `subscription-id`) are checked per call, so `with-defaults`
   (W5.4) can bind them later. Unknown keys fail.
7. **Result metadata.** `:return :body` (default) gives the decoded value
   with section 10 metadata, `:response` gives
   `{:status :headers :body}`, `:raw` the wire response with an unread
   stream. `:throw? false` implies `:response` and, for an error status,
   returns `{:status :headers :body :cloazure/error}`: `:body` is decoded
   by the operation's error type (the generic shape becomes
   `{:error <kebab-cased error>}`; raw requests keep string-keyed JSON)
   and `:cloazure/error` is the ex-data that would have been thrown,
   without `:cloazure/response`. This mirrors .NET `Response<T>` and Java
   `Response<T>` (value plus status and headers) without a wrapper type.
8. **Async and cancellation.** `invoke-async` and `request-async` return a
   `CompletableFuture` and never throw: invalid input fails the future.
   Cancelling the returned future cancels the pipeline future and so the
   call's cancel token, aborting retries, token fetches and the HTTP
   request (A§4.5); the future fails with `CancellationException`. A
   `:cancel` token fails it as `interrupted`, `:timeout-ms` as
   `unavailable`. Bodies are decoded in the completion callback, on the
   transport's executor (ADR 0007). Sync functions use
   `future/deref-unwrapped`. No core.async dependency (W6.3, ADR 0017).
9. **Defaults versus explicit options.** No implicit credential, as in
   every SDK: an oauth2-only descriptor needs `:credential`, and the base
   layer needs `:scopes` with a credential. Descriptor scopes are used
   when present. api-key-only descriptors are `unsupported` for now
   (superseded by [ADR 0034](0034-api-key-auth-policy.md): a key credential
   selects header API-key auth). The
   pipeline has defaults like every SDK: user agent
   (`azsdk-clj-<service-id or client>/<version>`), request id, retry and
   logging on, redirects off (A§4.3), and one lazily created JDK
   transport shared by clients. `:pipeline` takes `:retry` / `:logging`
   options or `false`, `:redirect true`, `:policies` and `:transport`.
10. **`doc` returns data.** `doc` describes an operation as a map (params,
    responses, error type), so it can be inspected and tested; W3.7 can
    add Malli schemas. `:validate` resolves `cloazure.malli/validate!`
    with `(validate! descriptor op direction value {:keys ...})` and is
    `unsupported` until W3.7 provides it.

## Consequences

- `docs/architecture.md` section 7 describes both layers and the opts.
- `services/keyvault-secrets/test-resources.bicep` deploys a vault with
  an access policy for the test principal (no role-assignment rights
  needed). `cloazure.client-live-test` deploys it into
  `cloazure-test-kvsecrets-<id>` unless `KEYVAULT_URL` is set, and always
  deletes the group and purges the vault. It round-trips tags,
  content-type and unix-timestamp attributes through the 7.6 golden and
  checks the not-found error. A second live test lists ARM subscriptions
  with no descriptor and `default-credential`.
- Deferred: paging (`pages`, `items`, W4.1) and LRO (`begin`, `wait`,
  W4.2) build on `invoke-async`'s request path; `defservice` and
  `sub-client` (W6.1); `with-defaults` (W5.4); core.async wrappers (W6.3);
  tracing (W6.2); api-key auth.

## Review outcome (2026-12-12)

The user reviewed the proposed decisions and marked this ADR accepted. All
six review choices were accepted as written:

1. Raw requests throw on status >= 400 by default, like .NET and Java
   protocol methods (decision 3).
2. Operations succeed only on declared statuses; an undeclared 2xx is a
   `fault` error, as in all six SDKs (decision 4).
3. A call may override any client parameter, including endpoint and
   api-version (decision 6).
4. `:throw? false` returns errors as
   `{:status :headers :body :cloazure/error}` (decision 7).
5. No implicit credential, and a base-layer credential needs explicit
   `:scopes`; the pipeline keeps its defaults (retry and logging on,
   redirects off, shared JDK transport) (decision 9).
6. Naming and shape: `request` / `request-async` rather than `send`, and
   `with-descriptor` (decision 1); `doc` returns data, and the `:validate`
   hook resolves `cloazure.malli/validate!`, which W3.7 provides
   (decision 10).

Repository heads: Azure/azure-sdk-for-net `e4526217a579687eec756dd651844792da7e1b2d`,
Azure/azure-sdk-for-java `706d0c8d43a513f1a19d07f3dd40b580afbd2d65`,
Azure/azure-sdk-for-python `e5345c9da5382ac718401360bd48bda350e3e3c3`,
Azure/azure-sdk-for-js `52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f`,
Azure/azure-sdk-for-go `ebcf913f7a0f90c1a3d0e1520c2752041c6c2695`,
Azure/azure-sdk-for-rust `fc8cef4207d1e2cbfb04094a102999d5cf3d8000`,
Azure/typespec-azure `8f4fc2f3b13f1e534ec76a42011e9f43025ec752`.

[net-send]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Pipeline/HttpPipeline.cs#L271-L289
[net-process]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/HttpPipelineExtensions.cs#L14-L34
[net-classifier]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/ResponseClassifier.cs#L55-L62
[net-ctx]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/RequestContext.cs#L15-L48
[net-content]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/RequestContent.cs#L22-L62
[net-response]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Response.cs#L50-L70
[net-path]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/Generated/KeyVaultSecretsClient.RestClient.cs#L23-L40
[net-op-classifier]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/Generated/KeyVaultSecretsClient.RestClient.cs#L16-L21
[net-op-throw]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/StatusCodeClassifier.cs#L47-L63
[net-version]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/Generated/KeyVaultSecretsClientOptions.cs#L18-L34
[net-client]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/Generated/KeyVaultSecretsClient.cs#L40-L57
[net-fromvalue]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/Generated/KeyVaultSecretsClient.cs#L136-L140
[net-cancel]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Pipeline/HttpPipeline.cs#L152-L156
[net-credential]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/SecretClient.cs#L45-L56
[net-defaults]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Pipeline/HttpPipelineBuilder.cs#L142-L184
[java-send]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/HttpPipeline.java#L96-L98
[java-options]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/rest/RequestOptions.java#L123-L127
[java-protocol]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/implementation/SecretClientImpl.java#L613-L615
[java-expected]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/implementation/http/rest/SwaggerMethodParser.java#L460-L463
[java-host]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/implementation/http/rest/SwaggerMethodParser.java#L317-L329
[java-op-expected]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/implementation/SecretClientImpl.java#L160-L168
[java-op-throw]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/implementation/http/rest/SyncRestProxy.java#L111-L136
[java-encoded]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/implementation/http/rest/SwaggerMethodParser.java#L218-L229
[java-version]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/SecretClientBuilder.java#L194-L201
[java-response]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/rest/Response.java#L14-L42
[java-credential]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/SecretClientBuilder.java#L194-L216
[java-defaults]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/SecretClientBuilder.java#L218-L249
[py-send]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/_pipeline_client.py#L182-L201
[py-raise]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/rest/_http_response_impl.py#L342-L348
[py-request]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/rest/_rest_py3.py#L59-L118
[py-join]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/pipeline/transport/_base.py#L651-L673
[py-op-status]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_operations/_operations.py#L503-L514
[py-path]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_operations/_operations.py#L488-L493
[py-version]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_configuration.py#L36-L64
[py-cls]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_operations/_operations.py#L516-L524
[py-defaults]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_client.py#L44-L65
[js-getclient]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-client-rest/src/getClient.ts#L1-L30
[js-runtime]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/ts-http-runtime/src/client/getClient.ts#L25-L46
[js-sendrequest]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/ts-http-runtime/src/client/sendRequest.ts#L31-L69
[js-json]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/ts-http-runtime/src/client/sendRequest.ts#L212-L252
[js-url]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/ts-http-runtime/src/client/urlHelpers.ts#L55-L108
[js-apiversion]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-client-rest/src/apiVersionPolicy.ts#L14-L28
[js-pipeline]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-client-rest/src/clientHelpers.ts#L64-L73
[js-op-status]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/api/operations.ts#L612-L621
[js-op-emitter]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/src/modular/helpers/operation-helpers.ts#L1419-L1440
[js-reserved]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/api/operations.ts#L591-L600
[js-version]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/api/keyVaultContext.ts#L45-L63
[js-onresponse]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/ts-http-runtime/src/client/operationOptionHelpers.ts#L11-L20
[js-abort]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/ts-http-runtime/src/client/common.ts#L74-L77
[js-credential]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/api/keyVaultContext.ts#L26-L45
[js-defaults]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-rest-pipeline/src/createPipelineFromOptions.ts#L83-L115
[go-client]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/core.go#L125-L157
[go-do]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/internal/exported/pipeline.go#L78-L87
[go-hasstatus]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/response.go#L28-L30
[go-newerror]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/errors.go#L14-L18
[go-join]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/internal/exported/request.go#L288-L312
[go-apiversion]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/policy_api_version.go#L35-L75
[go-apiversion-doc]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/policy/policy.go#L31-L34
[go-op-status]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/client.go#L651-L661
[go-path]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/client.go#L631-L642
[go-response]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/responses.go#L66-L70
[go-ctx]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/client.go#L612-L626
[go-credential]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/custom_client.go#L27-L50
[go-defaults]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/pipeline.go#L72-L96
[rust-send]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/pipeline.rs#L202-L215
[rust-check]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/error/error_response.rs#L148-L185
[rust-join]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/typespec_client_core/src/http/mod.rs#L107-L132
[rust-json]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/typespec_client_core/src/http/request/mod.rs#L217-L230
[rust-op-status]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_security_keyvault_secrets/src/generated/clients/secret_client.rs#L650-L665
[rust-op-check]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/pipeline.rs#L202-L214
[rust-version]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_security_keyvault_secrets/src/clients.rs#L23-L38
[rust-response]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/typespec_client_core/src/http/response.rs#L96-L148
[rust-credential]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_security_keyvault_secrets/src/clients.rs#L53-L85
[rust-defaults]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/pipeline.rs#L155-L185

## Amendment: `invoke` stays map-only (2026-12-15)

Residual of [#115](https://github.com/jeremymeng/cloazure/issues/115)
recommendation 3, tracked in
[#126](https://github.com/jeremymeng/cloazure/issues/126). The suggestion was
to add positional overloads such as `(invoke client op request opts)`
alongside the invocation map. The user decided to keep `invoke` map-only.

Rationale:

- One shape for every operation entry point. `invoke`, `invoke-async`,
  `pages`, `items`, the reducible variants, `page-async`, `begin`,
  `begin-async` and `invoke-fn` all take `{:op :request :opts}`, plus
  `:continuation` or `:poll` where they apply. A positional form on `invoke`
  alone would give it two calling styles. Adding it everywhere would need
  arities that the extra keys don't fit.
- The map is data. It can be built, stored, logged, passed to
  `cloazure.async/invoke-chan` or merged before the call, without
  converting between two forms. This follows Cognitect's aws-api
  (`(aws/invoke client {:op :ListBuckets})`), whose shape this API adopted.
- Positional calls already exist where they help. `defservice` (ADR 0026)
  generates `(kv-ops/get-secret request opts)` and the wrapper namespaces
  `kv-ops.async`, `kv-ops.items` and so on, with docstrings and Malli
  schemas. That is closer to the other Azure SDKs' generated methods than
  `(invoke client :get-secret ...)` would be.
- A positional keyword in the second argument would make
  `(invoke client {...})` and `(invoke client :op)` differ only in the
  argument's type, which complicates error messages for a mistyped
  invocation.
