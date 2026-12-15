# ADR 0025: Malli schemas from descriptors and the `:validate` hook

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-12
- Work item: [W3.7](https://github.com/jeremymeng/cloazure/issues/32)
- Contracts: [architecture §7 and §8](../architecture.md),
  [descriptor spec §8–§10](../descriptor-spec.md),
  [ADR 0019](0019-model-codec.md) (codec),
  [ADR 0021](0021-generic-client.md) decision 10 (`doc` data and the
  `cloazure.malli/validate!` hook)
- Consumers: `cloazure.client/doc`, `:validate`, and `defservice`
  ([W6.1](https://github.com/jeremymeng/cloazure/issues/42), `:malli/schema`
  metadata)

## Context

Architecture §8 asks for a Malli registry derived from descriptor `:types`,
request and result schemas per operation, an opt-in `:validate` option and
schemas in `az/doc`. ADR 0021 fixed the hook the client resolves:
`(cloazure.malli/validate! descriptor op direction value {:keys ...})`,
`unsupported` without the module. ADR 0019 left required properties and
closed-enum membership to this layer. W6.1 needs the same schemas as
`:malli/schema` var metadata, so the module must offer one callable
provider with a stable output shape. The client must keep working without
Malli on the classpath (architecture §3).

## Prior art

Sources: cognitect-labs/aws-api `1012ba93`, metosin/malli `0.16.4`
(`bf6d832b`), Azure/azure-sdk `e1863fed`, azure-sdk-for-python `e5345c9d`,
azure-sdk-for-net `e4526217`, azure-sdk-for-go `ebcf913f`,
azure-sdk-for-js `52eb93e0`. Links are at the end.

| | Validation | Schemas | Failure |
|---|---|---|---|
| Cognitect aws-api (Clojure) | Opt-in per client, `(validate-requests client true)`; requests only ([A1]) | clojure.spec specs generated from the service data and registered in the global spec registry; `request-spec-key` / `response-spec-key` name them ([A1]) | `incorrect` anomaly carrying `explain-data`, values included ([A2]) |
| Azure guidelines | Client parameters must be validated, service parameters must not, so the service stays the authority ([Z1]) | | |
| Python | The generated serializer has `client_side_validation`, on by default ([P2]); generated clients turn it off ([P1]) | Model metadata | |
| .NET, Go | Client-side checks only, e.g. empty path parameters ([N1], [G1]) | | Argument exceptions / errors |
| JS | No service-parameter validation in the generated client ([T1]) | | |
| Malli | | Function schemas as `:malli/schema` var metadata ([M1]); local registries with `:ref` for recursion ([M2]); `::m/default` map entries ([M3]); `:gen/schema` / `:gen/fmap` generator properties ([M4]) | |

So validation is opt-in everywhere it exists, and off by default in Azure
SDKs. aws-api is the closest analogue: descriptor-derived schemas, opt-in
request validation and an `incorrect` anomaly. Unlike aws-api, cloazure
also validates responses: architecture §10 uses response validation in the
live suites to catch emitter, codec and spec bugs.

## Decisions

1. **Optional module, one provider.** `cloazure.malli` depends on
   `metosin/malli` and `cloazure-descriptor`; the client resolves it with
   `requiring-resolve`. The provider is

   ```clojure
   (cloazure.malli/operation-schemas descriptor op opts)
   ;; => {:request <malli.core Schema>, :result <malli.core Schema>}
   ```

   with `op` a keyword (or string) and `opts` `{:keys :kebab|:wire}`
   (default `:kebab`). `request-schema`, `result-schema` and `type-schema`
   return the parts. Values are compiled Schema instances that carry their
   own options, so callers can use them with `m/validate`, `m/explain`,
   `malli.generator`, `mi/collect!` or as `:malli/schema` metadata without
   configuring a registry. They are cached by descriptor identity, using weak
   references so equal but distinct descriptors don't share a cache entry.
2. **Forms are data.** `m/form` of a provider schema is plain EDN.
   Descriptor types live in a local registry,
   `[:schema {:registry {:<service-id>/<TypeName> ...}} root]`, sorted by
   key, and are always referenced as `[:ref :<service-id>/<TypeName>]`.
   Malli parses local registry entries eagerly, so every cross-reference,
   recursive or not, has to be a `:ref` ([M2]). Descriptor scalars are named
   value schemas from `cloazure.malli/schemas` (`:cloazure/int32`,
   `:cloazure/instant`, `:cloazure/json`, ...). `cloazure.malli/registry`
   (Malli's defaults plus those) re-parses any form. Only the types an
   operation reaches are included.
3. **Value schemas follow descriptor spec §8.** Integer kinds are
   `integer?` with the kind's range (Long, BigInt or BigInteger), not
   Malli's fixed-precision `:int`; `uint64` is
   `[:and integer? [:>= 0] [:<= 18446744073709551615N]]`. Dates and times are
   `java.time` instances, bytes are byte arrays, `unknown` is JSON data and
   dictionaries are maps. Keys of dictionaries and `unknown` data follow the
   direction: result schemas take string keys only, as the codec decodes
   them (`[:map-of :string V]`, `:cloazure/json`); request schemas also take
   unqualified keywords, which the encoder writes by name
   (`:cloazure/request-key`, `:cloazure/request-json`, rejecting two keys
   with the same name). Where the codec's
   encoder accepts several numeric representations, the schema does too:
   floats take any finite number and decimals a BigDecimal, an integer or a
   finite double. Binary bodies take a byte array, String, InputStream or
   stream function.
4. **Models.** A model is a `:map` of its properties plus a
   `[::m/default [:map-of :cloazure/additional-key V]]` entry ([M3]): string
   keys are additional properties (typed by `additional-properties`, else
   JSON data), and unknown keyword keys are rejected, as the codec rejects
   them. A model with a discriminator and subtypes is a `:multi` dispatching
   on the discriminator key, with each subtype's wire value as a branch and
   the base model as the `::m/default` branch (its discriminator excluding
   the known values), matching the codec's fallback. Enums are `[:enum ...]`
   when closed and `[:or [:enum ...] :string]` (or `number?`) when
   extensible. `nullable` is `[:maybe T]`; `constant` is `[:= v]`.
5. **`nil` means nullable.** `nil` is valid only for `nullable` and
   `unknown` types. The codec is more lenient on requests (a `nil` property
   or parameter counts as absent), but Malli treats an optional key and a
   present `nil` value as different things, as descriptor spec §4 does for
   defaults. On decode, the codec drops JSON `null` for optional
   non-nullable properties (ADR 0019 amendment), so results don't carry
   such `nil`s; a `null` for a required non-nullable property is a spec
   bug to report.
6. **Two directions.** Request schemas describe what the codec encodes:
   read-only properties (dropped on encode) and required constant
   properties (filled on encode) are optional. Result schemas describe what
   it decodes from a conforming service: required properties, read-only
   ones included, are required.
7. **Request maps.** A closed `:map` keyed exactly as the codec keys the
   request (`:name`, or the wire name keyword with `:keys :wire`; the body
   parameter always by name). Constant parameters are excluded. Client
   parameters, endpoint parameters and parameters with a default are
   optional, since the client or the descriptor supplies them. Keys that
   name more than one parameter are left out, because the codec rejects
   them. A spread body's map is open for string keys (additional
   properties).
8. **Results.** The result schema is the decoded body under the default
   `:return :body`: one declared response type, `[:or ...]` over several, and
   `:nil` for a response without a body. It does not cover `:return
   :response`/`:raw`, `:throw? false` error maps or the `:cloazure/headers`
   metadata. Paging validates each decoded page body against the same
   schema.
9. **`validate!`.** `(validate! descriptor op direction value opts)` returns
   `value` or throws. An invalid request is `incorrect` (the caller's input);
   an invalid result is `fault` (service, descriptor or codec disagree). The
   ex-data has `:cloazure.malli/op`, `:direction`, `:service`
   (`{:id :api-version}`) and `:errors`, a vector of
   `{:in path :message text}`. Offending values are left out, as in the
   codec's errors, since they may be secrets; this differs from aws-api,
   whose anomaly carries `explain-data` ([A2]). The message lists the
   first five errors. Unknown keys get a hint that additional properties
   take string keys.
10. **`doc` and `defservice`.** `az/doc` adds
    `:malli {:request <form> :result <form>}` when `cloazure.malli` loads,
    in the client's default `:keys` style, and leaves it out otherwise, so
    `doc` stays data (ADR 0021 decision 10). `defservice` (W6.1) composes
    `:malli/schema` from the provider's Schema instances ([M1]), for example
    `[:=> [:cat request] result]` for `(f request)`; an arity taking
    `:opts` returns `:any`, since `:return` and `:throw?` change the result
    shape. Static code generation should call the provider at load time
    rather than embed forms, which need `cloazure.malli/registry`.
11. **Generators round-trip.** The value schemas' generators produce values
    that every encoding of their kind preserves: whole-second instants and
    durations (RFC 7231, Unix-timestamp and integer-duration encodings
    truncate), finite doubles, and `uint64`/`integer` values on both sides
    of the Long boundary. Generated additional-property keys start with
    `extra-`, so they never collide with a declared wire name. Generators
    need `org.clojure/test.check`, which `malli.generator` requires; it is
    not a module dependency.

## Consequences

- Acceptance: for every type of every fixture and golden descriptor, in
  both key styles, generated values encode, round-trip through JSON text
  and the codec unchanged (read-only properties left out, since the codec
  drops them) and validate. Every fixture example's request and result
  validate. A mutation (sub-second instants) makes the round-trip test
  fail.
- Live: the pilot Key Vault suite (`cloazure.client-live-test`) runs every
  descriptor call with `:validate :both`. A schema failure on a real
  response is filed as an emitter, codec or spec issue rather than relaxed
  here. The first run (2026-12-12) validated set-secret, get-secret (sync
  and async) and the not-found error. It failed `get-secrets` paging on
  the last page: Key Vault sends `"nextLink": null` for an optional
  non-nullable string, which the codec kept as `{:next-link nil}`. This was
  filed as [#83](https://github.com/jeremymeng/cloazure/issues/83) and fixed
  in the codec (review outcome 1). After the fix, the whole suite,
  get-secrets paging included, passes with `:validate :both`.
  Separately, read-only ARM list operations
  through the `arm.resources` 2025-04-01 golden validated with
  `:validate :both`: providers (subscription and tenant), resource groups,
  resources and tag names, about 1,600 items over many pages.
- Error-type bodies (`:throw? false`), response headers and LRO final
  results (W4.2) are not validated yet. `type-schema` covers an LRO
  `final-type` when W4.2 wants it.
- Request validation is stricter than the codec in one place: `nil` for
  non-nullable values (decision 5).

## Review outcome (2026-12-12)

The user decided the six open review questions:

1. **`nil` for non-nullable optional keys.** The schemas stay strict. The
   codec drops JSON `null` for optional non-nullable properties on decode,
   as generated .NET models do, which fixes
   [#83](https://github.com/jeremymeng/cloazure/issues/83). This is recorded
   as an amendment to ADR 0019 and in descriptor spec §8, with a
   `codec-edge-cases` fixture example.
2. **Numeric leniency.** Accepted as proposed: float and decimal schemas
   take the exact numbers the codec encodes.
3. **Dictionary and `unknown` keys.** Split by direction: request schemas
   accept strings or unqualified keywords, as the encoder does; result
   schemas accept strings only (decision 3).
4. **Invalid results.** `fault`; invalid requests stay `incorrect`.
5. **`doc` shape.** `:malli` holds forms, as proposed.
6. **Live validation.** The Key Vault live suite always validates with
   `:validate :both`, as proposed.

[A1]: https://github.com/cognitect-labs/aws-api/blob/1012ba936c5ce4dab72fc890536b525d3b842897/src/cognitect/aws/client/api.clj#L156-L180
[A2]: https://github.com/cognitect-labs/aws-api/blob/1012ba936c5ce4dab72fc890536b525d3b842897/src/cognitect/aws/client/validation.clj#L39-L43
[Z1]: https://github.com/Azure/azure-sdk/blob/e1863fed06a59c14f5b6d38ecef6d6d75e9dbea7/docs/general/implementation.md?plain=1#L58-L64
[P1]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_client.py#L69
[P2]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/azure/keyvault/secrets/_generated/_utils/serialization.py#L543
[N1]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/SecretClient.cs#L147
[G1]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/client.go#L53-L56
[T1]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/index.ts
[M1]: https://github.com/metosin/malli/blob/bf6d832b3138c1d504ee83e2af5a5a2c472ec132/docs/function-schemas.md?plain=1#L512-L524
[M2]: https://github.com/metosin/malli/blob/bf6d832b3138c1d504ee83e2af5a5a2c472ec132/README.md?plain=1#L1927-L1931
[M3]: https://github.com/metosin/malli/blob/bf6d832b3138c1d504ee83e2af5a5a2c472ec132/README.md?plain=1#L386-L410
[M4]: https://github.com/metosin/malli/blob/bf6d832b3138c1d504ee83e2af5a5a2c472ec132/README.md?plain=1#L2029-L2045
