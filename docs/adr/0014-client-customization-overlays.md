# ADR 0014: Client customization overlays in cloazure-descriptors

- Status: accepted (reviewed by the user on 2026-12-11; see "Review outcome")
- Date: 2026-12-11
- Work items: [W3.2](https://github.com/jeremymeng/cloazure/issues/27),
  [W3b.1](https://github.com/jeremymeng/cloazure/issues/33),
  [W3.6](https://github.com/jeremymeng/cloazure/issues/31),
  [W5.4](https://github.com/jeremymeng/cloazure/issues/40),
  [W6.1](https://github.com/jeremymeng/cloazure/issues/42)
- Contracts: architecture section 6, [descriptor spec](../descriptor-spec.md)
  sections 1-2, [ADR 0013](0013-emitter-mapping.md) (TCGC scope `clojure`)

## Context

The usual place for client customizations is the spec's `client.tsp` in
`Azure/azure-rest-api-specs`, using TCGC decorators such as `@@clientName` with
a language scope ([TCGC setup][tcgc-setup], [renaming][tcgc-rename]). Azure SDK
teams own those files, and cloazure is not a supported Azure SDK language, so we
can't expect `"clojure"`-scoped decorators to be accepted there. The question is
where cloazure's own customizations live instead.

W3.1 already passes the TCGC emitter name `@cloazure/typespec-clojure`, so TCGC
resolves decorators scoped to `"clojure"` ([ADR 0013](0013-emitter-mapping.md)
decision 2). TCGC picks a scoped value first, then honours negated scopes, then
falls back to the unscoped value ([TCGC `listScopedDecoratorData`][tcgc-scope]).

### How other Azure SDK languages customize outside the spec repo

All of them recommend `client.tsp` first and keep a code-level escape hatch in
the SDK repo. None of them keeps a TypeSpec overlay outside the spec repo; the
SDK-repo mechanisms all act on generated code.

| Language | Mechanism outside the spec repo | Checked against the spec? |
|---|---|---|
| .NET | Hand-written `partial` classes in the SDK (`src/Custom`). The generator compiles them with Roslyn ([`SourceInputModel`][net-sim]) and merges them by name, using `CodeGenType`, `CodeGenMember`, `CodeGenSuppress` and `CodeGenSerialization` ([attributes][net-attr]). The doc says to try `client.tsp` first ([C# customization][net-doc]). Example: [`src/Custom`][net-ex]. | Only indirectly. Attribute targets match generated names, so a stale one breaks the C# build or stops applying. |
| Java | A `Customization` subclass edits the generated Java source after emission ([`Customization`][java-cust]). It is named by the `customization-class` emitter option ([options][java-opt]) in the spec's `tspconfig.yaml`. Example: [`AgentsCustomizations`][java-ex]. | Only partly. A missing package throws ([`getPackage`][java-lib]); other edits are not validated against the spec. |
| Python | `_patch.py` files that the generator never overwrites. Names listed in `__all__` replace or extend generated ones ([how-to][py-doc]). The doc again prefers `client.tsp`. | No. Breakage shows up at import time or in tests. |
| JS/TS (`typespec-ts`) | Three-way merge of hand-edited `src/` with regenerated `generated/` via `dev-tool customization` ([guide][js-doc], [`apply-v2`][js-apply]). | No. Conflicts show up as merge conflicts. |
| Go (`typespec-go`) | The `go-generate` option runs a post-codegen transform. The doc calls it a last resort because a text rewrite "silently breaks when the generated code changes shape", unlike `client.tsp` decorators, which are "validated by the compiler" ([Go post-codegen][go-doc]). | No. |

Cloazure has no per-service generated code (architecture section 1, rule 3),
so there is nothing to patch after emission except descriptor JSON. TypeSpec
`client.tsp` decorators are the only one of these mechanisms that the compiler
checks against the spec.

## Decisions

1. **Customizations live in cloazure-descriptors, never in the spec repo.**
   Each service has `cloazure-descriptors/<service-id>/client.tsp`, the
   *overlay*. It imports the spec's `client.tsp` (or `main.tsp` if the spec has
   no `client.tsp`) and adds TCGC augment decorators scoped to `"clojure"`:

   ```typespec
   // cloazure-descriptors/keyvault.secrets/client.tsp
   import "../.specs/specification/keyvault/data-plane/Secrets/client.tsp";
   import "@azure-tools/typespec-client-generator-core";

   using Azure.ClientGenerator.Core;

   @@clientName(KeyVault.getSecrets, "list-secrets", "clojure");
   @@access(KeyVault.purgeDeletedSecret, Access.internal, "clojure");
   ```

   The overlay imports TCGC itself, because a spec without `client.tsp` may not
   load TCGC. Any TCGC decorator that takes a scope can be used, for example
   `@@clientName`, `@@access`, `@@scope`, `@@clientLocation` and `@@override`
   ([decorators][tcgc-decs]). The descriptor naming algorithm (descriptor spec
   section 1) still runs on the resulting client name.

2. **Compile only from cloazure-descriptors; every service has an overlay.**
   The overlay is always the compile entrypoint, even when it is just the
   import line. This gives:
   - a single compile path;
   - explicit onboarding, because a service exists only once it has an overlay;
   - small diffs when a service starts needing customizations;
   - provenance for both the spec commit and the descriptors side (decision 7).

   The onboarding tool (W3b.1) writes the manifest entry and the stub overlay.
   The stub imports `client.tsp` when the spec directory has one at the pinned
   commit, and `main.tsp` otherwise.

3. **Precedence and staleness.** Unscoped customizations in the spec still
   apply. Ones scoped to other languages don't (for example the
   `"java"`/`"csharp"`/`"go"` renames in the [Key Vault Secrets
   `client.tsp`][kv-client]). A `"clojure"`-scoped decorator in the overlay
   wins over an unscoped one in the spec ([TCGC renaming][tcgc-rename]).
   Overlays are TypeSpec, so the compiler checks them: an overlay that refers
   to a renamed or removed type or operation fails compilation instead of
   silently doing nothing.

4. **Layout, toolchain and import resolution.** The TypeSpec compiler
   resolves a relative `import` against the directory of the importing file.
   It resolves a library import (`@azure-tools/...`) with Node package lookup,
   walking up from the importing file's real path
   ([`loadScriptImports`][tsp-imports],
   [`resolveTypeSpecLibrary`][tsp-resolve-lib],
   [`resolveModule` realpath][tsp-realpath]). It also resolves
   `@typespec/compiler` and the emitter from the entrypoint's directory
   ([`compile`][tsp-basedir], [version check][tsp-version]).

   cloazure-descriptors therefore pins its own TypeSpec toolchain, the way
   the Azure SDK repos do. Each SDK repo (.NET, Java, Python, JS, Go) checks
   in `eng/emitter-package.json` and `eng/emitter-package-lock.json`, for
   example [JS][js-emitter-pkg]. `tsp-client` sparse-checks out the spec
   directory (plus any `additionalDirectories`), copies those two files in as
   `package.json` and `package-lock.json`, runs `npm ci` and compiles
   ([`sync`][tsp-client-sync], [`generate`][tsp-client-gen]). The spec repo's
   own lockfile and `node_modules` are never used. The layout below is the
   **initial approach**. W3b.1 validates it in CI before it becomes a
   requirement, and may change details by amending this ADR:

   ```
   cloazure-descriptors/
     manifest.edn
     package.json              ; pinned toolchain: compiler, http, rest, versioning, azure-core, TCGC, ...
     package-lock.json
     tspconfig.yaml            ; shared, emitter-agnostic settings only
     keyvault.secrets/client.tsp
     node_modules/             ; gitignored: npm ci from the lockfile above
     .specs/                   ; gitignored: sparse checkout of the spec directory at the service's pinned commit
   ```

   - Overlays import `../.specs/<spec-directory>/{client,main}.tsp`. The
     generator makes `.specs/` a sparse, blobless checkout (`git sparse-checkout
     set --cone <spec-directory>`, `git fetch --depth 1 --filter=blob:none`) of
     each service's pinned commit, so services are generated one at a time.
     For Key Vault Secrets this is 288 files (about 1.2 MB) and took about
     4 seconds. Most specs import only files inside their own directory plus
     libraries. A spec whose relative imports leave its directory fails to
     compile with a missing-file error; W3b.1 then adds that directory to the
     sparse set (like `tsp-client`'s `additionalDirectories`, for example from
     an optional manifest field).
   - `npm ci` at the repo root installs one `node_modules`. Library imports
     from the overlay and from every file under `.specs/` walk up to it, so
     each library loads once, and no link or install inside `.specs/` is
     needed. The generator never installs into `.specs/` and fails if
     `.specs/node_modules` exists, because it would shadow the root copy.
   - The emitter comes from the commit pinned in `toolchain/emitter.edn`. CI
     builds it and installs the packed tarball into the root `node_modules`,
     where its TCGC and compiler peers resolve to the pinned copies. npm
     fails on a peer-range mismatch, so an incompatible toolchain bump fails
     at install. W3b.1 decides whether the tarball is a `file:` entry in the
     lockfile or installed after `npm ci`.
   - Trade-off: library versions are ours, not those of each spec commit. A
     spec that needs a newer library fails to compile (for example on an
     unknown decorator), and the fix is a toolchain bump PR that regenerates
     every service. Every Azure SDK repo makes the same trade-off. If two
     different versions of one library are loaded anyway, the compiler
     reports `incompatible-library` ([`validateLoadedLibraries`][tsp-libs]).
   - The specs repo's own toolchain (a pnpm workspace with
     [`pnpm-lock.yaml`][specs-lock]) is not used, so neither pnpm nor the
     specs repo's tooling packages are needed.
   - Local development uses the same layout (`npm ci`, then sparse-check out
     a spec into `.specs/`), so editors and `tsp compile` see what CI sees.

5. **Which `tspconfig.yaml` and options apply.** The compiler looks for
   `tspconfig.yaml` from the entrypoint's directory upward
   ([`resolveCompilerOptions`][tsp-config], [`findTypeSpecConfigPath`][tsp-find]).
   The spec's `tspconfig.yaml` is not an ancestor of the overlay, so it is
   never read. Its per-language emitter options, linter and `imports` don't
   apply to cloazure.
   - cloazure-descriptors has one root `tspconfig.yaml` with shared,
     emitter-agnostic settings. Per-service `tspconfig.yaml` files are not
     allowed.
   - The generator passes it with `--config`, so no stray ancestor config can
     be picked up.
   - All emitter options (`service-id`, `api-version`, `spec-repo`,
     `spec-commit`, `spec-directory`) are passed by the generator from
     `manifest.edn` with `--option`.

6. **Overlays complement `manifest.edn`.** `manifest.edn` stays the index of
   services: id, spec repo, commit, directory and api-versions. The overlay
   holds only TypeSpec. The overlay path is not configurable: it is always
   `<id>/client.tsp`. The generator fails when:
   - a manifest entry has no overlay, or an overlay directory has no manifest
     entry;
   - an overlay's `.specs` import is not exactly one file,
     `<spec-directory>/client.tsp` or `<spec-directory>/main.tsp`.

7. **Provenance of the descriptors side.** Descriptor provenance (descriptor
   spec section 2) records the spec repo, commit and directory, but nothing
   from cloazure-descriptors. This ADR does not change `v1.schema.json`, whose
   `provenance` has `additionalProperties: false`. A descriptor can't contain
   the commit that adds it, and recording the generating commit would change
   every descriptor on every unrelated commit. That breaks W3b.1's "no-op
   regeneration produces no diff". So:
   - Each descriptor records its overlay's content identity: the path and
     the git blob SHA (`git hash-object`), which `git log --find-object` maps
     back to commits.
   - The descriptors commit is not written into descriptors. It comes from
     the release tag (or SHA) at which the runtime resolves `index.json` and
     the descriptor (architecture section 6.2). Descriptors whose spec,
     overlay and emitter didn't change stay byte-identical across commits.
   - Follow-up for [W3.2](https://github.com/jeremymeng/cloazure/issues/27):
     an optional provenance field (for example `"overlay": {"path": …,
     "git-blob": …}`) and the emitter options to fill it. This is a contract
     change, so it needs the schema, descriptor spec and fixtures in one PR.
   - Follow-up for [W3b.1](https://github.com/jeremymeng/cloazure/issues/33):
     the generator computes and passes the values.

8. **Spec entrypoint drift is a CI warning.** An overlay that imports
   `main.tsp` won't notice when the spec later adds `client.tsp`. Many specs'
   `main.tsp` imports `client.tsp` (the TCGC layout, as in [Key Vault
   Secrets][kv-main]), but not all of them do. On every generation and in the
   scheduled bump check, W3b.1 warns when an overlay imports `main.tsp` and
   `<spec-directory>/client.tsp` exists at the pinned commit. The fix is to
   switch the import line. This stays a warning, not an error.

9. **User runtime overrides are a separate layer.** Per-application aliases,
   hidden operations and default parameters are Clojure data applied at
   runtime. They don't change descriptors. They belong with W5.4
   `with-defaults` and W6.1 `defservice`, and complement overlays: overlays fix
   the shared API surface for everyone, and runtime overrides tailor it for one
   app.

10. **Rejected: post-emit patching of descriptor JSON.** Edits to the emitted
    JSON (for example a JSON Patch per service) are not validated against the
    spec. When the spec changes, they break silently or patch the wrong node.
    This is the same weakness that the Go docs give for text transforms
    ([Go post-codegen][go-doc]).

## Consequences

- No dependency on the spec repo accepting `"clojure"` decorators. Spec
  changes that invalidate an overlay fail compilation in cloazure-descriptors
  CI.
- Every onboarded service needs an overlay file, even a one-line one.
- The generator owns the `.specs/` checkout, the root `npm ci` and emitter
  installation. Compiling a spec directly, without that layout, gives a
  descriptor without overlay customizations.
- TypeSpec library versions change only through toolchain bump PRs in
  cloazure-descriptors, which regenerate every service, as with
  `toolchain/emitter.edn`.
- Direct `.tsp` loading (architecture section 6.3, W3.6) compiles the entrypoint
  it is given as-is and never looks up an overlay itself. Users who want
  released naming point it at an overlay inside a cloazure-descriptors
  checkout. A spec directory alone doesn't get it.
- Direct loading uses the same pinned toolchain: it fetches this repo's
  `package.json` and lockfile into a cached toolchain directory, runs
  `npm ci` there, and places (or copies) the spec under that directory so
  library imports resolve to it. An overlay inside a cloazure-descriptors
  checkout compiles in place with that checkout's root install. Details are
  in architecture section 6.3 and plan W3.6.

## Review outcome (2026-12-11)

The user reviewed the proposed decisions and marked this ADR accepted:

- Accepted decisions 1-3, 5, 6, 9 and 10 as written.
- Decision 4: the `.specs/` checkout and the pinned root toolchain are the
  initial approach. W3b.1 validates them in CI before they become a
  requirement.
- Decision 7: record the overlay's path and git blob SHA per descriptor. The
  descriptors commit stays with the release tag and index, so unchanged
  descriptors remain byte-identical. No schema change in this ADR; the field
  is a W3.2 contract change and W3b.1 fills it.
- Decision 8: entrypoint drift stays warning-only.
- Follow-ups from review (decision 4): `.specs/` is a sparse, blobless
  checkout of the service's spec directory, not a full clone. The toolchain
  is pinned by cloazure-descriptors' own `package.json` and lockfile, like the
  SDK repos' `eng/emitter-package.json`, instead of installing the specs
  repo's lockfile into `.specs/` and linking `node_modules` to it.
- Direct `.tsp` loading stays explicit: no automatic overlay lookup.
- Fixed stale docs: the specs repo's npm lockfile no longer exists (it uses a
  pnpm workspace), and Key Vault Secrets lives in
  `specification/keyvault/data-plane/Secrets`.
- Status at review: H1 ([#5](https://github.com/jeremymeng/cloazure/issues/5))
  is done and `jeremymeng/cloazure-descriptors` is public. W3b.1
  ([#33](https://github.com/jeremymeng/cloazure/issues/33)) still depends on
  W3.2 ([#27](https://github.com/jeremymeng/cloazure/issues/27)).

[tcgc-setup]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/website/src/content/docs/docs/howtos/Generate%20client%20libraries/01setup.mdx#L25-L52
[tcgc-rename]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/website/src/content/docs/docs/howtos/Generate%20client%20libraries/09renaming.mdx#L114-L120
[tcgc-scope]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/internal-utils.ts#L143-L166
[tcgc-decs]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/lib/decorators.tsp
[kv-client]: https://github.com/Azure/azure-rest-api-specs/blob/99aa1b09f5ef59e56dedd40d56a1c76c756afcb5/specification/keyvault/data-plane/Secrets/client.tsp#L1-L25
[specs-lock]: https://github.com/Azure/azure-rest-api-specs/blob/99aa1b09f5ef59e56dedd40d56a1c76c756afcb5/pnpm-lock.yaml
[js-emitter-pkg]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/eng/emitter-package.json
[tsp-client-sync]: https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/commands.ts#L368-L416
[tsp-client-gen]: https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/tsp-client/src/commands.ts#L466-L500
[kv-main]: https://github.com/Azure/azure-rest-api-specs/blob/99aa1b09f5ef59e56dedd40d56a1c76c756afcb5/specification/keyvault/data-plane/Secrets/main.tsp#L1-L6
[tsp-imports]: https://github.com/microsoft/typespec/blob/e06f6b34fdad9d7f49bfc084a598b03c60684e9a/packages/compiler/src/core/source-loader.ts#L196-L236
[tsp-resolve-lib]: https://github.com/microsoft/typespec/blob/e06f6b34fdad9d7f49bfc084a598b03c60684e9a/packages/compiler/src/core/source-loader.ts#L303-L330
[tsp-realpath]: https://github.com/microsoft/typespec/blob/e06f6b34fdad9d7f49bfc084a598b03c60684e9a/packages/compiler/src/module-resolver/module-resolver.ts#L92-L98
[tsp-basedir]: https://github.com/microsoft/typespec/blob/e06f6b34fdad9d7f49bfc084a598b03c60684e9a/packages/compiler/src/core/program.ts#L406-L414
[tsp-version]: https://github.com/microsoft/typespec/blob/e06f6b34fdad9d7f49bfc084a598b03c60684e9a/packages/compiler/src/core/program.ts#L942-L990
[tsp-libs]: https://github.com/microsoft/typespec/blob/e06f6b34fdad9d7f49bfc084a598b03c60684e9a/packages/compiler/src/core/program.ts#L528-L578
[tsp-config]: https://github.com/microsoft/typespec/blob/e06f6b34fdad9d7f49bfc084a598b03c60684e9a/packages/compiler/src/config/config-to-options.ts#L54-L68
[tsp-find]: https://github.com/microsoft/typespec/blob/e06f6b34fdad9d7f49bfc084a598b03c60684e9a/packages/compiler/src/config/config-loader.ts#L29-L81
[net-sim]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator/src/SourceInput/SourceInputModel.cs#L13-L40
[net-attr]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator/src/SourceInput/CodeGenAttributes.cs#L12-L20
[net-doc]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/.tspd/docs/customization.md#L1-L7
[net-ex]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/ai/Azure.AI.Extensions.OpenAI/src/Custom/AgentReference.cs
[java-cust]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/generator/http-client-generator-core/src/main/java/com/microsoft/typespec/http/client/generator/core/customization/Customization.java#L10-L33
[java-lib]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/generator/http-client-generator-core/src/main/java/com/microsoft/typespec/http/client/generator/core/customization/LibraryCustomization.java#L22-L27
[java-opt]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-java/src/options.ts#L34
[java-ex]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/ai/azure-ai-agents/customizations/src/main/java/AgentsCustomizations.java
[py-doc]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/doc/dev/customize_code/how-to-patch-sdk-code.md#L1-L40
[js-doc]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/documentation/modular-customization.md#L1-L17
[js-apply]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/common/tools/dev-tool/src/commands/customization/apply-v2.ts
[go-doc]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/website/src/content/docs/docs/emitters/clients/typespec-go/post-codegen-customization.md#L5-L35
