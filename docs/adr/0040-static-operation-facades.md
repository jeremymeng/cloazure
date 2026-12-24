# ADR 0040: Generate static operation facades over dynamic clients

**Status:** Experimental

## Context

`invoke` names operations with keywords, and `defservice` interns vars at
runtime. Neither exposes operation-specific definitions to static editors
([#103](https://github.com/jeremymeng/cloazure/issues/103)). We want IDE
completion, docstrings, go-to-definition and arity checks without generating
another SDK implementation.

Azure SDKs for [Java](https://github.com/Azure/azure-sdk-for-java/tree/main/sdk/keyvault/azure-security-keyvault-secrets),
[.NET](https://github.com/Azure/azure-sdk-for-net/tree/main/sdk/keyvault/Azure.Security.KeyVault.Secrets),
[JavaScript](https://github.com/Azure/azure-sdk-for-js/tree/main/sdk/keyvault/keyvault-secrets),
[Python](https://github.com/Azure/azure-sdk-for-python/tree/main/sdk/keyvault/azure-keyvault-secrets),
and [Go](https://github.com/Azure/azure-sdk-for-go/tree/main/sdk/security/keyvault/azsecrets)
give IDEs source-level declarations through shipped SDK code that uses generated
code, sometimes behind a handwritten convenience layer. In Clojure,
[Cognitect aws-api](https://github.com/cognitect-labs/aws-api) instead offers
data-driven `invoke` plus `ops` and `doc` at runtime. [Martian](https://github.com/oliyh/martian)
similarly derives named routes from a description and exposes them through
runtime `explore` and request functions.

## Decision

Generate source-level declarations only, with an experimental, opt-in `-T`
tool, `cloazure.descriptor.facade.alpha`, that customers run in their own
projects for the services and API versions they pin. Following the `.alpha`
convention of `clojure.spec.alpha` and `tools.deps.alpha`, the namespace, its
options and its output may change or be removed while we learn from use; a
stable version would get a new namespace rather than change this one in
place. It stays in `cloazure-descriptor` rather than a separate artifact.
Customers commit the generated source to their repositories and regenerate it
when the pin changes. cloazure does not publish, ship in any jar, or maintain
generated facades for any service.

The tool reads a pinned descriptor with the same index and SHA-256
verification as `prefetch`, and also checks the descriptor's service and API
version. It writes ordinary client-first `defn`s with operation metadata and
docstrings derived from the descriptor at generation time. Docstrings list
the required and optional top-level request keys, the keys and types of
model-valued request keys, expanded to a bounded depth with read-only
properties omitted, and a summary of the success result: the model's
top-level keys, the item type for `.items` and `.pages`, or `nil` for
bodiless responses. Sections are capped and point to `doc` for full shapes,
so hover stays readable for large models. Output is
deterministic, so regenerating from the same pin is byte-identical.

Each file records its service, API version, descriptor repository and commit,
SHA-256, and an output `:format-version`, so users can tell which format a
file uses. While the tool is alpha this is not a compatibility promise: the
format and generator, including wrapper arities and metadata, may change
between releases, and users regenerate after upgrading. Generated wrappers
call only the public `invoke`, `items`, and `pages` APIs, with the last two
emitted only for declared paging. There are no new generated async or LRO APIs.
Request construction, codecs, policies, paging, and polling remain entirely
runtime responsibilities.

The repository tests the tool against a golden fixture generated from the
local Key Vault Secrets 7.6 test descriptor. The fixture covers byte-stable
regeneration, clj-kondo arity checking, and parity with `invoke` over a mock
transport; it is test data, not a published example. Loading the wrappers
does not load a descriptor or instantiate a client. They do not attach
`:malli/schema`: doing so via `operation-schemas` would need a descriptor at
namespace load, and embedding schema forms would duplicate the runtime
contract. Runtime Malli support remains available through the client.

## Alternatives and trade-offs

| Alternative | Why not use it for the pilot? |
| --- | --- |
| Extend the clj-kondo `defservice` hook | The existing hook still suppresses false unresolved warnings. Deriving individual vars would require supplying descriptors to tooling and would not expose real source definitions to other editors. |
| Add keyword completion or clj-kondo type specs for `invoke` | Useful for the generic API, but the valid operation and request keys depend on the particular runtime client. This would not provide per-operation vars, docs, or navigation. |
| Export Malli function schemas to clj-kondo | Useful for additional type linting, but still needs descriptor-derived input and tool-specific setup; it does not produce portable Clojure definitions. |
| Generate a full static SDK or use AOT | Full generation duplicates behavior; AOT does not give editors plain source to index. Neither is required for IDE discoverability. |

Regenerate when the pinned operation surface changes, and use wrappers with a
compatible client. The recorded pin documents what the editor sees; it is
not a runtime lock. Dynamic `defservice`, `ops`, and `doc` remain supported.
