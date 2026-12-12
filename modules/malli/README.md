# cloazure-malli

Optional Malli schemas derived from service descriptors, and the
`:validate` option of `cloazure.client`. The client finds this module with
`requiring-resolve`; it is not a dependency of the client. See
[ADR 0025](../../docs/adr/0025-malli-schemas.md).

```clojure
(require '[cloazure.client :as az]
         '[cloazure.malli :as cm]
         '[malli.core :as m]
         '[malli.generator :as mg])   ; needs org.clojure/test.check

(def kv (az/client {:descriptor d :endpoint "https://myvault.vault.azure.net"
                    :credential credential
                    :opts {:validate :both}}))   ; check every request and result

(:malli (az/doc kv :set-secret))   ; => {:request <form> :result <form>}

(let [{:keys [request result]} (cm/operation-schemas d :set-secret)]
  (m/validate request {:secret-name "s" :parameters {:value "v"}})   ; => true
  (mg/generate result))                                            ; test data
```

## Provider contract

`(cm/operation-schemas descriptor op opts)` returns
`{:request <Schema> :result <Schema>}`. `op` is an operation keyword (or
string); `opts` is `{:keys :kebab|:wire}`, default `:kebab`, as for the
codec. `request-schema`, `result-schema` and `type-schema` return the parts.

- The values are compiled `malli.core` Schema instances with their options,
  so they work with `m/validate`, `m/explain`, `malli.generator` and as
  `:malli/schema` metadata without registry setup. They are cached per
  descriptor.
- `:request` is the `invoke` request map: a closed `:map` keyed as the codec
  keys it. Client parameters, endpoint parameters and parameters with a
  default are optional; constants are left out. A spread body also accepts
  string keys (additional properties).
- `:result` is the decoded body under the default `:return :body`: a
  declared response type, `[:or ...]` over several, `:nil` without a body.
  Response metadata is not part of it.
- `m/form` is plain data. Descriptor types are in a local registry,
  `[:schema {:registry {:<service-id>/<TypeName> ...}} root]`, referenced as
  `[:ref :<service-id>/<TypeName>]`; scalars are `:cloazure/*` value schemas
  (`cm/schemas`). Re-parse a form with `{:registry cm/registry}`.

Request schemas follow what the codec encodes: read-only and required
constant properties are optional, and dictionary and `unknown` keys may be
strings or unqualified keywords. Result schemas follow what it decodes from
a conforming service: required properties are required and those keys are
strings. `nil` is valid only for `nullable` and `unknown` types.

## Validation

`(cm/validate! descriptor op direction value opts)` returns `value` or
throws. `direction` is `:request` or `:response`. An invalid request is
`:cognitect.anomalies/incorrect`, an invalid result
`:cognitect.anomalies/fault`. The ex-data carries `:cloazure.malli/op`,
`:cloazure.malli/direction`, `:cloazure.malli/service` and
`:cloazure.malli/errors` (`[{:in path :message text}]`), never the
offending values.

Generated values round-trip through the codec for every type of the
fixture and golden descriptors. A result that fails validation against a
real service points at a bug in the emitter, the codec or the spec; report
it rather than loosening the schema.
