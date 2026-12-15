# ADR 0034: API-key credential and policy

- Status: accepted (reviewed by the user on 2026-12-14; see "Review outcome")
- Date: 2026-12-14
- Work item: [#109](https://github.com/jeremymeng/cloazure/issues/109), split
  out of [#81](https://github.com/jeremymeng/cloazure/issues/81)
- Related: [ADR 0004](0004-pipeline-and-redirects.md),
  [ADR 0006](0006-logging-and-redaction.md),
  [ADR 0009](0009-token-cache-and-bearer-policy.md) (including the
  2026-12-12 HTTP opt-in amendment), [ADR 0020](0020-test-proxy.md),
  [ADR 0021](0021-generic-client.md)

## Context

Descriptor v1 already models `{"type":"api-key","in":"header","name":…}`,
but the generic client only wires bearer tokens. An api-key-only descriptor
fails with `unsupported` (ADR 0021 decision 9). That blocks key-authenticated
services such as Azure OpenAI and AI Search (`api-key`), Maps
(`subscription-key`) and Cognitive Services (`Ocp-Apim-Subscription-Key`).

Main and open PRs were checked before choosing this number. ADR 0033 is the
latest one on main, and no open PR adds 0034.

## Cross-SDK comparison

Pinned sources:
.NET [`7b0f239`](https://github.com/Azure/azure-sdk-for-net/tree/7b0f239bce1d91cbb6056c99c13bfe7fee10584b),
Java [`706d0c8`](https://github.com/Azure/azure-sdk-for-java/tree/706d0c8d43a513f1a19d07f3dd40b580afbd2d65),
Python [`e5345c9`](https://github.com/Azure/azure-sdk-for-python/tree/e5345c9da5382ac718401360bd48bda350e3e3c3),
JS [`f06c5b1`](https://github.com/Azure/azure-sdk-for-js/tree/f06c5b1f21c349c9ef41de9f0d8cfd7946f63f78),
Go [`2f92262`](https://github.com/Azure/azure-sdk-for-go/tree/2f922623b90d7d81887d8251cc9f32dd9007396e),
Rust [`3002879`](https://github.com/Azure/azure-sdk-for-rust/tree/3002879b4fd51411bd4d6664ce78baa40de779b7).
Search is used as the example client because every language ships one with both credential types.

| Question | .NET | Java | Python | JS | Go | Rust |
|---|---|---|---|---|---|---|
| Credential type | [`AzureKeyCredential`][net-cred] : `ApiKeyCredential` | [`KeyCredential`][java-cred] (`AzureKeyCredential` extends it) | [`AzureKeyCredential`][py-cred] | [`AzureKeyCredential`][js-cred] implements `KeyCredential` | [`KeyCredential`][go-cred] | None in `azure_core`; only [`Secret`][rust-secret] and [bearer auth][rust-auth] |
| Rotation | `Update` on the base type; the policy reads `Key` per request | [`update`][java-cred] on a `volatile` field | [`update`][py-cred] | [`update`][js-cred] | [`Update`][go-cred] on an `atomic.Value` | n/a |
| Generic policy | [`AzureKeyCredentialPolicy`][net-policy] | [`KeyCredentialPolicy`][java-policy] | [`AzureKeyCredentialPolicy`][py-policy] | None in core; per package, e.g. [Search][js-policy] | [`KeyCredentialPolicy`][go-policy] | n/a |
| Header write | `SetValue` (replace) | `set` (replace) | assignment (replace) | set **only if absent** | `Header.Add` (append) | n/a |
| Header name | constructor argument, from the client | constructor argument | constructor argument | hard-coded per package | constructor argument | n/a |
| Prefix option | yes | yes | yes | no | yes | n/a |
| HTTPS | not in the policy; Search [asserts HTTPS on the endpoint][net-https] | [required][java-https], no opt-out | not checked (`_enforce_https` is bearer-only) | not checked | [required][go-https] unless `InsecureAllowCredentialWithHTTP` | n/a |
| Placement | per-retry ([Search][net-place]) | after retry ([Search builder][java-place]) | after `retry_policy` ([Search][py-place]) | no phase, i.e. before retry ([pipeline phases][js-place]) | caller's choice | n/a |
| Key or token on one client | ctor overloads | `credential(KeyCredential)` or `credential(TokenCredential)` | inferred from the credential type ([Search config][py-infer]) | [`isTokenCredential`][js-infer] | separate constructors | n/a |
| Cross-origin redirect | no key-specific handling | no | no | no | no | n/a |

## Decisions

1. **Credential: `cloazure.core.credential/key-credential`.** An opaque
   `KeyCredential` deftype holding the key in an atom, with
   `update-key!` for atomic rotation (as in every SDK that has one). Passing
   anything but a `KeyCredential` to `update-key!` is an `:incorrect` anomaly. The
   policy reads the key on every attempt, so a rotation also reaches
   retries. Its `toString` (and therefore `pr-str`) never shows the key.
   Keys must be non-empty visible ASCII, so a key can't inject header
   lines. It's a concrete type rather than a protocol: no SDK abstracts
   key retrieval, and SAS or named-key credentials would be separate types.
2. **Policy: `cloazure.core.policies.api-key/api-key-policy`** in the `:auth`
   SDK slot, so it runs per retry inside the redirect policy, like the
   bearer policy (.NET, Java, Python). It *replaces* the named header
   (.NET, Java, Python), so a caller-supplied value can't override or
   duplicate the key. Header names are case-insensitive and stored
   lower-case, per the wire contract. **No prefix option** for now: no
   descriptor declares one, and it can be added without a breaking change.
3. **HTTPS-only, with the ADR 0009 opt-in.** A non-HTTPS request fails with
   `incorrect` before anything is sent, unless
   `:insecure-allow-credential-with-http? true`, which allows HTTP (never
   other schemes). This is Go's rule and the same option name and
   behavior as the accepted bearer amendment (#62). Java has no opt-out;
   Python and JS don't check.
4. **No key to a different origin.** The redirect policy carries the original
   scheme, host and port at `[:cloazure/ctx :origin]` across redirect hops.
   That's the same rule as the bearer policy, in the shared
   internal helper `cloazure.core.policies.auth/origin-check`. A request to
   any other origin in that call has the key header removed and is never
   HTTPS-checked. No other SDK does this for keys. We do it for parity with
   our bearer policy and because a key, unlike a token, never expires.
5. **The key stays out of logs, errors and recordings.**
   - Logging: the key header isn't on the logging allow-list, so its value is
     logged as `REDACTED` (ADR 0006).
   - Responses: the policy removes the header from the response's
     `:request` copy, so `:return :raw` and `:cloazure/response` never carry
     it. It also redacts any echo of the key from response header values.
   - Error bodies: a redactor attached to the response (internal metadata,
     `errors/with-error-body-redactor`) removes the key from the body
     bytes before `response->ex-info` and `:throw? false` decode them.
   - Transport and downstream failures are rebuilt as a new anomaly with the
     same category and a redacted message, and without the original cause or
     ex-data, which can hold the authenticated request.
   - Redaction replaces the exact current key, so it can't catch
     transformed echoes such as base64.
   - Recordings: the mandatory `cloazure.test` defaults already sanitize
     `api-key`, `x-api-key` and `ocp-apim-subscription-key`. Any other header
     name needs a per-service header sanitizer (ADR 0020).
6. **Client wiring and precedence.** `:credential` accepts a
   `TokenCredential` or a key credential, and **its type selects the
   scheme**, as in .NET, Java, Python and JS. With a key credential:
   - the header comes from the descriptor's header `api-key` entry, or
     from the new `:api-key-header` override;
   - several header entries need `:api-key-header`;
   - `:scopes` or `:tenant-id` is `incorrect`.

   With a token credential, an api-key-only descriptor is now `incorrect`
   (before, it built a bearer pipeline the service would reject), and
   `:api-key-header` is `incorrect`. With no credential, a descriptor that
   declares auth without `none` is `incorrect` and names the credential
   types it accepts. `:insecure-allow-credential-with-http?` on `client`
   passes through to either policy. This supersedes "api-key-only
   descriptors are `unsupported`" in ADR 0021 decision 9.
7. **Header only; query and cookie are `unsupported`.** None of the
   generic SDK key policies above supports anything but a header, and the
   v1 schema already rejects other locations. The client still fails with
   `unsupported` if a descriptor built some other way declares one.
8. **Live acceptance on Azure AI Content Safety with a test-only
   descriptor** (user decision in review, instead of AI Search). The
   catalog has no key-authenticated service yet, and onboarding one belongs
   in cloazure-descriptors, so
   `services/contentsafety/test-descriptor.json` is a hand-written,
   `analyzeText`-only subset. It follows the
   [Content Safety TypeSpec][cs-spec] at `8513d2f` and declares both of its
   schemes, so a unit test also covers precedence. The live test:
   - deploys a disposable F0 account (`S0` by override);
   - reads both keys in-process;
   - calls `analyzeText` with key1, rotates to an invalid key (401, with
     the key absent from the error) and then to key2 (200) on the same client;
   - deletes the group and purges the account in `finally`.

   Recording adds only an account-host sanitizer. No central sanitizer is
   removed, and a sanitizer test scans the committed recording.

## Consequences

- New public API: `key-credential`, `key-credential?`, `update-key!`,
  `api-key-policy`, and the `:api-key-header` and
  `:insecure-allow-credential-with-http?` client options.
- `TokenCredential`, the wire maps and the policy shape are unchanged.
  `cloazure.core.errors` gains one internal, `^:no-doc` metadata hook.
- The bearer policy now uses the shared origin helper, with the same
  behavior and tests.
- Follow-ups: a published key-authenticated descriptor (cloazure-descriptors,
  e.g. Content Safety or Azure OpenAI), a prefix option if a descriptor needs
  one, and SAS or named-key credentials (plan §post-v0).

## Questions for review

1. Should the credential type select the scheme (decision 6), or should an
   explicit `:auth` option choose when both are declared?
2. Should the cross-origin key stripping (decision 4) stay, given that no
   other SDK does it?
3. Is it acceptable to omit a prefix option until a descriptor needs one
   (decision 2)?
4. Should a token credential on an api-key-only descriptor be rejected
   (decision 6, a behavior change), or still build a bearer pipeline?
5. Can a test-only descriptor live under `services/contentsafety/` until a
   published descriptor exists (decision 8)?

## Review outcome (2026-12-14)

The user accepted this ADR as written, with no changes:

1. The credential type selects the scheme; `:api-key-header` overrides the
   header name: accepted.
2. Cross-origin key stripping stays: accepted.
3. No prefix option until a descriptor needs one: accepted.
4. A token credential on an api-key-only descriptor fails as `incorrect`
   (behavior change): accepted.
5. The test-only Content Safety descriptor lives under
   `services/contentsafety/` until a published descriptor exists: accepted.

[net-cred]: https://github.com/Azure/azure-sdk-for-net/blob/7b0f239bce1d91cbb6056c99c13bfe7fee10584b/sdk/core/Azure.Core/src/AzureKeyCredential.cs#L13-L43
[net-policy]: https://github.com/Azure/azure-sdk-for-net/blob/7b0f239bce1d91cbb6056c99c13bfe7fee10584b/sdk/core/Azure.Core/src/Shared/AzureKeyCredentialPolicy.cs#L44-L48
[net-https]: https://github.com/Azure/azure-sdk-for-net/blob/7b0f239bce1d91cbb6056c99c13bfe7fee10584b/sdk/search/Azure.Search.Documents/src/Indexes/SearchIndexClient.cs#L96
[net-place]: https://github.com/Azure/azure-sdk-for-net/blob/7b0f239bce1d91cbb6056c99c13bfe7fee10584b/sdk/search/Azure.Search.Documents/src/Indexes/SearchIndexClient.cs#L183-L191
[java-cred]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/credential/KeyCredential.java#L13-L51
[java-policy]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/policy/KeyCredentialPolicy.java#L47-L120
[java-https]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/http/policy/KeyCredentialPolicy.java#L97-L104
[java-place]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/search/azure-search-documents/src/main/java/com/azure/search/documents/indexes/SearchIndexClientBuilder.java#L333-L339
[py-cred]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/credentials.py#L149-L180
[py-policy]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/pipeline/policies/_authentication.py#L279-L315
[py-infer]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/search/azure-search-documents/azure/search/documents/indexes/_configuration.py#L58
[py-place]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/search/azure-search-documents/azure/search/documents/indexes/_client.py#L64-L65
[js-cred]: https://github.com/Azure/azure-sdk-for-js/blob/f06c5b1f21c349c9ef41de9f0d8cfd7946f63f78/sdk/core/core-auth/src/azureKeyCredential.ts#L10-L44
[js-policy]: https://github.com/Azure/azure-sdk-for-js/blob/f06c5b1f21c349c9ef41de9f0d8cfd7946f63f78/sdk/search/search-documents/src/searchApiKeyCredentialPolicy.ts#L19-L25
[js-infer]: https://github.com/Azure/azure-sdk-for-js/blob/f06c5b1f21c349c9ef41de9f0d8cfd7946f63f78/sdk/search/search-documents/src/searchIndexClient.ts#L286-L295
[js-place]: https://github.com/Azure/azure-sdk-for-js/blob/f06c5b1f21c349c9ef41de9f0d8cfd7946f63f78/sdk/core/core-rest-pipeline/src/pipeline.ts#L8-L14
[go-cred]: https://github.com/Azure/azure-sdk-for-go/blob/2f922623b90d7d81887d8251cc9f32dd9007396e/sdk/azcore/internal/exported/exported.go#L125-L177
[go-policy]: https://github.com/Azure/azure-sdk-for-go/blob/2f922623b90d7d81887d8251cc9f32dd9007396e/sdk/azcore/runtime/policy_key_credential.go#L36-L63
[go-https]: https://github.com/Azure/azure-sdk-for-go/blob/2f922623b90d7d81887d8251cc9f32dd9007396e/sdk/azcore/runtime/policy_bearer_token.go#L183-L186
[rust-secret]: https://github.com/Azure/azure-sdk-for-rust/blob/3002879b4fd51411bd4d6664ce78baa40de779b7/sdk/core/azure_core/src/credentials.rs#L15-L66
[rust-auth]: https://github.com/Azure/azure-sdk-for-rust/blob/3002879b4fd51411bd4d6664ce78baa40de779b7/sdk/core/azure_core/src/http/policies/auth/mod.rs#L6-L11
[cs-spec]: https://github.com/Azure/azure-rest-api-specs/blob/8513d2f7c2be555109b859088648d16db59b5a6d/specification/cognitiveservices/data-plane/ContentSafety/main.tsp
