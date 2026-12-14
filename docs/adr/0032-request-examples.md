# ADR 0032: Synthetic operation request examples

- Status: accepted
- Date: 2026-12-14
- Work item: [#104](https://github.com/jeremymeng/cloazure/issues/104)
- Contracts: [ADR 0025](0025-malli-schemas.md),
  [architecture section 8](../architecture.md#8-validation-cloazuremalli)

## Review outcome (2026-12-14)

All three decisions were approved without changes. The review also requested
a display-only `az/example` call in the ARM section of the REPL demo.

## Context

`az/doc` describes a request and result as schema forms. That is useful
reference data, but a concrete value is quicker to read for nested request
models. A REPL example should help users see the Clojure request shape without
calling Azure or maintaining sample code per operation.

## Precedents

| Source | How it shows the request |
|---|---|
| [Azure SDK for .NET](https://github.com/Azure/azure-sdk-for-net/blob/5e966f259a0321076c7cc361fbc688c01bccecac/sdk/keyvault/Azure.Security.KeyVault.Secrets/README.md#examples) | The README calls `SetSecret` and `SetSecretAsync` with authored name and value strings. |
| [Azure SDK for Java](https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/README.md#examples) | The README uses named `setSecret` snippets with literal placeholders. |
| [Azure SDK for Python](https://github.com/Azure/azure-sdk-for-python/blob/4c9a8c4ba6a141a2d95d927c897df5b081ec4495/sdk/keyvault/azure-keyvault-secrets/README.md#examples) | Sync and async examples demonstrate `set_secret` with authored inputs. |
| [Azure SDK for JS](https://github.com/Azure/azure-sdk-for-js/blob/7296c282f2ac0b9f8a48b09db0f90715a5f8413e/sdk/keyvault/keyvault-secrets/README.md#examples) | The TypeScript README snippet demonstrates `await client.setSecret(...)` with an authored value. |
| [Azure SDK for Go](https://github.com/Azure/azure-sdk-for-go/blob/2f922623b90d7d81887d8251cc9f32dd9007396e/sdk/security/keyvault/azsecrets/example_test.go) | `ExampleClient_SetSecret` demonstrates a concrete `SetSecretParameters` struct in a Go example function. |
| [Azure SDK for Rust](https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_security_keyvault_secrets/README.md#examples) | The `set_secret` snippet constructs a `SetSecretParameters` model and converts it to the request body. |
| [TypeSpec examples](https://github.com/microsoft/typespec/blob/51136355be46e75b2e3e0a1d6b96b98994cd4ba7/website/src/content/docs/docs/standard-library/examples.md) and [Azure REST Set Secret example](https://github.com/Azure/azure-rest-api-specs/blob/b66984c5e1fdd628d8a7c576e18143c9f869b713/specification/keyvault/data-plane/Secrets/examples/7.6/SetSecret-example.json) | `@example` and `@opExample` attach authored values to types and operations. The REST fixture pairs wire parameters with a response. These illustrate a specific scenario, not an arbitrary schema value. |
| [Cognitect aws-api](https://github.com/cognitect-labs/aws-api/blob/1012ba936c5ce4dab72fc890536b525d3b842897/src/cognitect/aws/client/api.clj) and [Clojure spec](https://github.com/clojure/spec.alpha/blob/6b698eed1787c14907082c86de3410dd51e816b4/src/main/clojure/clojure/spec/alpha.clj) | `aws/doc` prints request, required keys, response and referenced shapes. Spec's `gen` and `exercise` are separate ways to produce concrete values from a schema. |

The Azure samples demonstrate real usage with curated values. Preserve that
distinction: the helper is for discovering request shape, not for teaching
an end-to-end Azure scenario.

## Decisions

1. **Request only.** `(az/example client op)` returns an invocation
   `:request` map, not wire parameters, a full invocation, or a result.
   `az/doc` remains the reference for result schemas. A result example
   would need to choose a status/body variant without a corresponding
   service outcome; defer that separate use case.
2. **Generate from the request schema.** Resolve `cloazure.malli` on demand
   and generate using `malli.generator` with `org.clojure/test.check`.
   Neither is a hard client dependency. Missing dependencies and unknown
   out-of-scope operations are `incorrect`. Generation uses the client's
   default key style and validates and encodes each candidate locally.
   A bounded search accounts for relationships enforced by the codec but
   not the schema. Exhaustion is a `fault`, not a returned invalid map.
3. **Compact and repeatable by default.** Use seed `42` and size `6`;
   callers can vary either. Reproducibility is for a fixed descriptor,
   client configuration, and generator version. Size is a hint, not a
   maximum on every value. Preserve Malli's sampling of optional fields
   rather than adding an inclusion policy or a separate flag. Do not
   invent overrides for parameters already bound on the client or supplied
   by descriptor defaults. Curated examples are not consumed by this API;
   supporting them later would require selecting a scenario and mapping
   its wire data into the Clojure invocation shape.

An encodable example is not necessarily a service-accepted request. Replace
sample values before invocation, especially resource identifiers and values
subject to service-level constraints not present in the descriptor.
