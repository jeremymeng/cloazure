# ADR 0026: `defservice` function namespaces and `sub-client`

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-12
- Work item: [W6.1](https://github.com/jeremymeng/cloazure/issues/42)
- Contracts: [descriptor spec §3](../descriptor-spec.md) (clients),
  [architecture §7](../architecture.md) (optional function namespaces,
  client hierarchy), [ADR 0021](0021-generic-client.md) (generic client),
  [ADR 0025](0025-malli-schemas.md) (Malli schema provider, W3.7)

## Context

W6.1 adds two conveniences over the generic client. `defservice` interns
one var per operation, with a docstring from the operation's `:docs` and
`:malli/schema` metadata when Malli is available. `sub-client` narrows a
client to one TCGC operation group. Operations and clients are only known
once a descriptor is loaded at runtime, so both features work on a client
value, not on code generated ahead of time.

W3.7 (PR #84, not yet merged) defines the schema provider:
`(cloazure.malli/operation-schemas descriptor op {:keys :kebab|:wire})`
returns `{:request <Schema> :result <Schema>}`. The values are compiled
Malli schemas, cached per descriptor.

## Pinned Azure SDK comparisons

| SDK | How a group or sub-client is obtained | Shared with the parent | Extra init params |
|---|---|---|---|
| Python | An attribute per operation group, built in the client constructor ([P1]) | `_client`, config and serializers | None in generated groups |
| .NET | A cached `GetXxxClient()` factory on the parent ([N1]) | Pipeline, diagnostics, endpoint, api-version | Sub-clients may take other sub-clients |
| Java | `buildXxxClient()` per client on one `@ServiceClientBuilder` ([J1], [J2]) | The builder's inner client | Some builder methods take arguments ([J3]) |
| JS/TS | A readonly property per group, built from the shared context ([T1]) | One client context and pipeline | None |
| Go | `ClientFactory.NewXxxClient()` copying `internal` ([G1], [G2]) | `*arm.Client` (pipeline, credential, endpoint) | None beyond the factory's |

Every SDK generates its group methods statically, so IDEs see them and
their doc comments.

## Decisions

1. **`sub-client` narrows, it doesn't rebuild.** `(az/sub-client client
   name)` returns the same client record with `:client-name` set to
   `name` and `:operations` set to that client's own operations plus its
   descendants'. That matches what `ops` already returns for a root client.
   The pipeline, credential, client parameters and `:opts` are shared, as in
   every SDK above. The endpoint is re-expanded from the sub-client's own
   template when it has one. `name` must be the client itself or one of its
   descendants. Siblings, ancestors and unknown names are `incorrect`, and
   the ex-data lists the candidates. A sub-client takes no extra parameters.
   `client` already accepts the parameters of every client in its subtree,
   and `(az/client {:client :x ...})` still binds a sub-client directly.
   `(az/sub-clients client)` lists all descendant names in sorted order,
   excluding the given client itself.
2. **`defservice` interns into a namespace named by a symbol.** `(az/defservice
   kv-ops kv)` creates namespace `kv-ops` when it's missing, then interns
   one var per operation (`kv-ops/get-secret`). Each var is named after its
   operation keyword, which is already kebab case. The macro only quotes the
   symbol. The work is done by the function `cloazure.client.defservice/intern-ops!`,
   which also serves dynamic namespace names. The client expression is
   evaluated once at load time, and the vars close over its value.
   `cloazure.client.defservice` relies on the internal client implementation,
   so `cloazure.client` can require it without a cycle or macro-expansion I/O.
3. **Vars are thin wrappers around `invoke`.** Their arities are `(f
   request)` and `(f request opts)`, equal to `(az/invoke client {:op op
   :request request :opts opts})`. Calling `(f)` sends `{}` and uses the
   same validation and defaults as `(f {})`. Paging, LRO and async
   wrappers go into sibling namespaces; see "Amendment: wrapper
   namespaces". `(az/defservice kv-ops kv {:client-arg? true})` generates stateless vars
   instead, `(f client)`, `(f client request)` and `(f client request opts)`,
   for applications that pass clients around (multi-tenant or dependency
   injection). `kv` then only supplies the operations, docs and the Malli
   `:keys` style; `invoke` rejects a client whose scope lacks the operation.
4. **Var metadata:**
   - `:doc` holds the operation's `:docs` (or `Invokes :op.`), then `METHOD
     path`, a deprecation note, and the `invoke`/`doc` equivalents.
   - `:arglists` is `([] [request] [request opts])`, or `([client] [client
     request] [client request opts])` with `:client-arg?`.
   - `:cloazure.client/op` holds the operation keyword, and
     `:cloazure.client/wrapper` the wrapper kind (`:invoke`, `:async`,
     `:pages`, `:items`, `:begin` or `:begin-async`).
   - `:deprecated true` is set when the descriptor marks the operation
     deprecated, so clj-kondo and IDEs flag calls to it.
5. **`:malli/schema` comes from an optional provider.** `defservice` calls
   `requiring-resolve` on `cloazure.malli/operation-schemas` and
   `malli.core/schema`. When both resolve, it attaches
   `[:function [:=> :cat result] [:=> [:cat request] result] [:=> [:cat request :map] :any]]`,
   compiled once per var with the client's default `:keys` style (each arity
   takes a leading `:any` client with `:client-arg?`). Wrapper vars other
   than `:invoke` keep the request schemas but return `:any`: a future, a
   lazy seq or a poller. The opts
   arity's result is `:any` because `:return` and `:throw?` change its
   shape. A per-call `:keys` override that differs from the client default
   is outside that schema, so instrumentation flags it. Set `:keys` on the
   client instead. Without the provider the metadata is omitted, and
   cloazure-client keeps no hard Malli dependency (architecture §3).
6. **Re-running is safe at the REPL.** Running `defservice` again on the
   same namespace replaces the vars it created, which carry
   `:cloazure.client/op`. It also unmaps generated vars whose operation is
   gone. It throws `incorrect` rather than replace any other var or
   mapping, such as a `clojure.core` refer in an existing namespace.

## Consequences

- Function namespaces exist only at runtime. Static completion needs AOT
  static namespaces (plan, deferred), which would call `operation-schemas`
  at load time rather than embedding schema forms.
- clj-kondo can't see the generated vars. The exported kondo hook lints
  `(defservice kv-ops ...)` as requiring `kv-ops` and its five wrapper
  namespaces, so calls into them don't report unresolved namespaces.
- Per-application aliases and hidden operations (architecture §7,
  customization layers) can later become `defservice` options without
  changing the generated vars' shape.

## Review outcome (2026-12-12)

Approved as written by the user; all Decisions 1–6 accepted, no changes.
The decisions above reflect the subsequent API updates in
[#115](https://github.com/jeremymeng/cloazure/issues/115).

## Amendment: wrapper namespaces (2026-12-15)

Residual of [#115](https://github.com/jeremymeng/cloazure/issues/115)
recommendation 7, tracked in
[#126](https://github.com/jeremymeng/cloazure/issues/126). The user asked
for paging, LRO and async wrappers, named so that they can't collide with
operation names, and working with both the bound-client and
`{:client-arg? true}` forms.

**Decision.** `defservice` puts each wrapper kind in its own sibling
namespace, named `<ns-sym>.<suffix>`. Vars keep the operation's name,
arities and docs:

| Namespace | Wraps | Operations |
|---|---|---|
| `kv-ops` | `invoke` | all |
| `kv-ops.async` | `invoke-async` | all |
| `kv-ops.pages` | `pages` | `paging`, `lro-paging` |
| `kv-ops.items` | `items` | `paging`, `lro-paging` |
| `kv-ops.begin` | `begin` | `lro`, `lro-paging` |
| `kv-ops.begin-async` | `begin-async` | `lro`, `lro-paging` |

- Operation names are only unique within a namespace, so another
  namespace can't collide with them. An operation named `async`
  (`kv-ops/async`) and the `kv-ops.async` namespace are unrelated.
- A wrapper namespace is created only when it gets a var.
  `(cloazure.client.defservice/wrapper-ns-sym 'kv-ops :pages)` names it
  for code that builds names dynamically.
- `{:client-arg? true}` applies to every wrapper, e.g.
  `(kv-ops.items/list-secrets kv {})`.
- `{:wrappers #{:items}}` limits generation to those kinds; the default is
  all five. The `invoke` vars are always generated. Re-running with fewer
  kinds unmaps the others' vars.
- Conflict checks (decision 6) cover every target namespace before any var
  is interned, so a conflict in `kv-ops.async` leaves `kv-ops` untouched.
- Each var's `(f request opts)` sends `:opts`. For `:continuation` or
  `:poll`, call `az/pages` or `az/begin` directly. `page-async`, the
  reducible variants and `wait` aren't wrapped: they take a continuation or
  a poller rather than an operation.

**Alternatives considered.**

- *Name suffixes* such as `get-secret-async` or `list-secrets-items`. A
  descriptor may already have an operation with that name, and TypeSpec
  operation names often end in a noun like `items`, so collisions would
  need a rename rule.
- *Prefixes* such as `async-get-secret` or `begin-delete-secret` have the
  same problem (`begin-*` LRO names are common) and break alphabetical
  grouping in completion.
- *A mode option on one var*, e.g. `(kv-ops/list-secrets req {:mode
  :items})`. The return type would depend on an argument, and the Malli
  schema and docs couldn't describe it.
- *A map of functions per operation*, e.g. `((:items kv-ops/list-secrets)
  req)`. It's collision-free, but vars would no longer be callable
  directly, and docstrings and arglists wouldn't apply.
- *Nested namespaces under the operation*, e.g. `kv-ops.list-secrets/items`.
  This would mean one namespace per operation, and it can't express "all
  async functions" as one alias.

## Links

[P1]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/storagemover/azure-mgmt-storagemover/azure/mgmt/storagemover/_client.py#L127-L134
[N1]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/ai/Azure.AI.Agents.Persistent/src/Custom/PersistentAgentsAdministrationClient.cs#L115-L153
[J1]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/ai/azure-ai-agents/src/main/java/com/azure/ai/agents/AgentsClientBuilder.java#L68
[J2]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/ai/azure-ai-agents/src/main/java/com/azure/ai/agents/AgentsClientBuilder.java#L561-L562
[J3]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/ai/azure-ai-agents/src/main/java/com/azure/ai/agents/AgentsClientBuilder.java#L463
[T1]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/storagemover/arm-storagemover/src/storageMoverClient.ts#L27-L46
[G1]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/resourcemanager/msi/armmsi/client_factory.go#L16-L46
[G2]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/resourcemanager/msi/armmsi/operations_client.go#L24-L25

- [P1] Python: operation-group attributes built from the shared client.
- [N1] .NET: cached `GetXxxClient()` sub-client factories.
- [J1], [J2], [J3] Java: `@ServiceClientBuilder`, `buildAgentsClient()`, and a builder method with an argument.
- [T1] JS/TS: operation-group properties on the modular client.
- [G1], [G2] Go: `ClientFactory.NewXxxClient()` and a sub-client sharing `internal`.
