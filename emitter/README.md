# @cloazure/typespec-emitter

TypeScript TypeSpec emitter that compiles `.tsp` into cloazure service
descriptor JSON ([`docs/descriptor-spec.md`](../docs/descriptor-spec.md)). It is
built on `@azure-tools/typespec-client-generator-core` (TCGC) and is **not
published to npm** in v0: `cloazure-descriptors` builds it from a pinned commit
of this repository ([`docs/architecture.md`](../docs/architecture.md) §6.1).

It emits every descriptor section: service, auth, clients, operations
(basic, paging, LRO and LRO paging), parameters and types, one descriptor per
api-version. Mapping decisions are recorded in
[ADR 0013](../docs/adr/0013-emitter-mapping.md) and
[ADR 0015](../docs/adr/0015-emitter-paging-lro-versions.md).

```sh
tsp compile . --emit @cloazure/typespec-emitter \
  --option "@cloazure/typespec-emitter.service-id=keyvault.secrets" \
  --option "@cloazure/typespec-emitter.api-version=7.5" \
  --option "@cloazure/typespec-emitter.spec-repo=Azure/azure-rest-api-specs" \
  --option "@cloazure/typespec-emitter.spec-commit=<40-hex sha>" \
  --option "@cloazure/typespec-emitter.spec-directory=specification/keyvault/data-plane/Secrets"
```

| Option | Required | Meaning |
|---|---|---|
| `service-id` | yes | Dotted lower-case id from the descriptors manifest, e.g. `keyvault.secrets`. |
| `api-version` | no | Version to emit, or `all` for one descriptor per declared version. Defaults to the latest version; required for an unversioned service. |
| `spec-repo` | yes | Recorded as `provenance.spec-repo`, e.g. `Azure/azure-rest-api-specs`. |
| `spec-commit` | yes | Recorded as `provenance.spec-commit`; a 40-hex lower-case commit SHA. |
| `spec-directory` | yes | Recorded as `provenance.spec-directory`; the spec's directory in that repository. |
| `overlay-path` | with `overlay-git-blob` | Recorded as `provenance.overlay.path`; the overlay's path in cloazure-descriptors, e.g. `keyvault.secrets/client.tsp`. |
| `overlay-git-blob` | with `overlay-path` | Recorded as `provenance.overlay.git-blob`; the overlay's 40-hex git blob SHA (`git hash-object`). |
| `resource-provider-namespace` | data plane only | Recorded as `service.resource-provider-namespace`, e.g. `Microsoft.KeyVault`. Instead, an ARM service takes it from `@armProviderNamespace`, and a data-plane overlay may declare it with `@@clientOption(<service namespace>, "resource-provider-namespace", "<value>", "clojure")` (suppressing TCGC's `client-option` warning). Exactly one source is required ([ADR 0028](../docs/adr/0028-descriptor-resource-provider-namespace.md)). |

The emitter copies the spec source options into `provenance` verbatim and adds
the compiler, TCGC and emitter versions; it never invents provenance values.

The output is `<service-id>/<api-version>.json` in the emitter output directory, in canonical
form (sorted keys, 2-space indent, trailing newline). Names are kebab-cased by
the descriptor spec section 1 algorithm; fix awkward names with
`@clientName(target, "name", "clojure")` in the service's overlay
`cloazure-descriptors/<service-id>/client.tsp`
([ADR 0014](../docs/adr/0014-client-customization-overlays.md)). Name collisions and
unsupported constructs fail emission with a diagnostic.

To omit an operation from the Clojure descriptor, add a scoped `@clientOption`
in the service overlay:

```typespec
#suppress "@azure-tools/typespec-client-generator-core/client-option" "Cloazure operation exclusion"
@@clientOption(Service.operation, "exclude", true, "clojure");
```

Only a boolean `true` resolved for the `clojure` scope excludes the operation.
The emitter skips it before validating descriptor support or deriving client
parameters from it. This does not suppress TypeSpec or TCGC diagnostics.

TCGC, `@azure-tools/typespec-azure-resource-manager` (for `@armProviderNamespace`),
`@typespec/compiler`, `@typespec/http` and `@typespec/versioning` are peer
dependencies.

Developing the emitter in this repository uses Node.js 24+. The packed emitter
itself supports Node.js 22+ (`engines.node`), the runtime minimum for local
`.tsp` loading ([ADR 0022](../docs/adr/0022-local-typespec-loading.md)).

```sh
npm ci          # or npm install
npm run lint    # eslint + tsc --noEmit
npm run build   # tsc -> dist/
npm test        # fetch pinned specs, then vitest: inline .tsp programs and goldens
```

`npm test` first runs `test/goldens/specs.mjs`, which sparse-checks out the
spec directories pinned in `test/goldens/specs.json` into the gitignored
`test/goldens/.specs/` (a no-op once it is at that commit; needs `git` and
network the first time). The goldens test then compiles each service through
its overlay `test/goldens/<service-id>/client.tsp`, laid out like
cloazure-descriptors (ADR 0014), for every declared api-version. It checks that
two compilations give identical bytes, that the output is schema-valid and
equal to `test/goldens/descriptors/<service-id>/<api-version>.json`, and that
the installed TypeSpec libraries match the versions in the specs repo's
`pnpm-lock.yaml` at the pinned commit. After an intended change, regenerate
with `UPDATE_GOLDENS=1 npx vitest run test/goldens.test.ts` and review the diff.
