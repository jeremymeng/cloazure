# @cloazure/typespec-emitter

TypeScript TypeSpec emitter that compiles `.tsp` into cloazure service
descriptor JSON ([`docs/descriptor-spec.md`](../docs/descriptor-spec.md)). It is
built on `@azure-tools/typespec-client-generator-core` (TCGC) and is **not
published to npm** in v0: `cloazure-descriptors` builds it from a pinned commit
of this repository ([`docs/architecture.md`](../docs/architecture.md) §6.1).

W3.1 emits descriptor sections 2-5 and 8-9: service, auth, clients, basic
operations, parameters and types. Paging, LRO, multi-version output, deriving
provenance from a specs checkout, and goldens are W3.2. Mapping decisions are
recorded in [ADR 0013](../docs/adr/0013-emitter-mapping.md).

```sh
tsp compile . --emit @cloazure/typespec-emitter \
  --option "@cloazure/typespec-emitter.service-id=keyvault.secrets" \
  --option "@cloazure/typespec-emitter.api-version=7.5" \
  --option "@cloazure/typespec-emitter.spec-repo=Azure/azure-rest-api-specs" \
  --option "@cloazure/typespec-emitter.spec-commit=<40-hex sha>" \
  --option "@cloazure/typespec-emitter.spec-directory=specification/keyvault/Security.KeyVault.Secrets"
```

| Option | Required | Meaning |
|---|---|---|
| `service-id` | yes | Dotted lower-case id from the descriptors manifest, e.g. `keyvault.secrets`. |
| `api-version` | no | Version to emit. Defaults to the latest version; required for an unversioned service. |
| `spec-repo` | yes | Recorded as `provenance.spec-repo`, e.g. `Azure/azure-rest-api-specs`. |
| `spec-commit` | yes | Recorded as `provenance.spec-commit`; a 40-hex lower-case commit SHA. |
| `spec-directory` | yes | Recorded as `provenance.spec-directory`; the spec's directory in that repository. |

The emitter copies the spec source options into `provenance` verbatim and adds
the compiler, TCGC and emitter versions; it never invents provenance values.

The output is `<service-id>.json` in the emitter output directory, in canonical
form (sorted keys, 2-space indent, trailing newline). Names are kebab-cased by
the descriptor spec section 1 algorithm; fix awkward names with
`@clientName(target, "name", "clojure")` in the service's overlay
`cloazure-descriptors/<service-id>/client.tsp`
([ADR 0014](../docs/adr/0014-client-customization-overlays.md)). Name collisions and
unsupported constructs fail emission with a diagnostic.

TCGC, `@typespec/compiler`, `@typespec/http` and `@typespec/versioning` are peer
dependencies.

```sh
npm ci          # or npm install
npm run lint    # eslint + tsc --noEmit
npm run build   # tsc -> dist/
npm test        # vitest: inline .tsp programs, output validated against v1.schema.json
```
