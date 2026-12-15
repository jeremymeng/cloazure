# ADR 0028: Resource provider namespace in descriptors

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-12
- Work item: [#87](https://github.com/jeremymeng/cloazure/issues/87)
- Contracts: [descriptor spec §2](../descriptor-spec.md) (service),
  [architecture §6.1, §6.3, §9](../architecture.md),
  [ADR 0014](0014-client-customization-overlays.md) (manifest and overlays),
  [ADR 0016](0016-descriptor-loader-index.md) (loader projection),
  [ADR 0021](0021-generic-client.md) (generic client),
  [ADR 0025](0025-malli-schemas.md) (descriptor-derived schemas),
  [ADR 0027](0027-otel-tracing.md) (tracing)

## Context

`cloazure.otel` (ADR 0027) sets the operation span's
`azure.resource_provider.namespace` only from the per-client `:namespace`
tracing option, because descriptors don't record the service's Azure
resource provider namespace (`Microsoft.KeyVault`). ADR 0027 decision 1
deferred adding it to the descriptor to #87, which proposes: ARM services
take it from `@armProviderNamespace`; data-plane services from a
cloazure-descriptors manifest entry.

## Pinned upstream comparisons

No Azure SDK generator derives the tracing namespace for data-plane
services; every language hard-codes it per package. ARM is generator- or
runtime-derived in some languages.

| SDK | Where the namespace is set | Source of the value |
|---|---|---|
| .NET | `[assembly: AzureResourceProviderNamespace]` read by `ClientDiagnostics` ([N1], [N2]) | Handwritten in `AssemblyInfo.cs` for data plane ([N3]) and ARM ([N4]); the mgmt generator only emits a lookup of it ([N5]) |
| Java | `createTracer(..., namespace)` / `LibraryTelemetryOptions` ([J1]) | Handwritten constants, e.g. Key Vault ([J2]), App Configuration ([J3]) |
| Python | Per-package trace constants ([P1]) | Handwritten; `distributed_trace` takes generic attributes only ([P2]) |
| JS/TS | `createTracingClient({namespace})` ([T1]) | Handwritten, e.g. Key Vault ([T2]); `typespec-ts` has no option for it |
| Go | `TracingOptions.Namespace` ([G1]) | Data plane handwritten ([G2]); ARM parsed at runtime from the request URL's `/providers/<ns>/` ([G3]) |
| Rust | `#[tracing::new("…")]` ([R1]) | Generated from TCGC's cross-language id ([R2]): ARM gives `Microsoft.KeyVault` ([R3]), data plane gives `KeyVault`, not the provider ([R4]) |

TypeSpec: `@armProviderNamespace` takes an optional string, and without
one stores the TypeSpec namespace's full name; it doesn't validate the
format ([A1], [A2]). `getArmProviderNamespace` walks up parent namespaces
([A3]). Newer TCGC exposes ARM-only `metadata.resourceProviders` ([A4]),
but the pinned TCGC 0.74 doesn't. Data-plane tspconfig files have no
provider namespace option; their `namespace` options are code namespaces
([S1]).

## Decisions

1. **Field.** `service.resource-provider-namespace`: a string in the
   `service` object, named after the OTel attribute it feeds and distinct
   from TypeSpec and Clojure namespaces. It describes the service, so it
   doesn't belong in `provenance`, which records build inputs. The loader
   keeps it as `[:service :resource-provider-namespace]`, unchanged.
2. **Exactly one source, enforced by the emitter.** An ARM service takes
   it from `getArmProviderNamespace` on the service namespace, and so uses
   the TypeSpec namespace when the decorator has no argument. A data-plane
   service takes it from one of:
   - the new `resource-provider-namespace` emitter option, which
     cloazure-descriptors fills from the manifest entry's
     `:resource-provider-namespace`; or
   - TCGC's `@clientOption` scoped to `"clojure"` on the service namespace,
     declared in TypeSpec, typically in the overlay:

     ```typespec
     #suppress "@azure-tools/typespec-client-generator-core/client-option" "cloazure resource provider namespace"
     @@clientOption(KeyVault, "resource-provider-namespace", "Microsoft.KeyVault", "clojure");
     ```

     `@clientOption` is TCGC's mechanism for language-scoped emitter
     options ([C1]); its warning must be suppressed. The emitter reads it
     with `getClientOptionValue` ([C2]), which honours the scope, so a value
     scoped to another language is ignored. TCGC keeps one `@clientOption`
     per target and scope, so the service namespace can carry only this
     clojure-scoped option. A cloazure-owned decorator would avoid that,
     but would make the emitter ship a TypeSpec library, which its packed
     tarball doesn't include today.

   More than one source (even with equal values) or none fails emission
   with the
   `@cloazure/typespec-emitter/resource-provider-namespace` diagnostic, so
   new descriptors always carry it. cloazure-descriptors doesn't need to
   classify services as ARM by path. The emitter now has a peer dependency
   on `@azure-tools/typespec-azure-resource-manager` for
   `getArmProviderNamespace`.
3. **Format.** `^[A-Za-z][A-Za-z0-9]*(\.[A-Za-z][A-Za-z0-9]*)+$`: two or
   more dot-separated segments of letters and digits, each starting with a
   letter. It is checked by the schema, the emitter (for every source), the
   loader and `cloazure.descriptor.typespec/load-descriptor`. There's no `Microsoft.`
   prefix requirement (third-party providers such as
   `Dynatrace.Observability` are valid), and lower-case segments such as
   `microsoft.insights` are accepted. No upstream generator validates the
   value, so this rule is ours.
4. **Optional for compatibility.** The field is optional in v1. Descriptors
   emitted before it, and handwritten fixtures, still load; older
   runtimes ignore it (ADR 0016 projection). When present, the loader
   rejects a malformed value with reason `:resource-provider-namespace` at
   `[:service :resource-provider-namespace]`.
5. **Local TypeSpec loading.** An overlay in a cloazure-descriptors
   checkout takes the namespace from its manifest entry, or from its own
   `@clientOption`. A new `:resource-provider-namespace` option covers other
   data-plane `:path` and `:spec` sources; it is part of the compile cache
   key. Without any source, a data-plane spec fails to compile with the
   emitter's diagnostic.
6. **Tracing.** The client adds the descriptor's value to
   `[:cloazure/ctx :operation]` as `:resource-provider-namespace`.
   `cloazure.otel` sets `azure.resource_provider.namespace` from the
   `:namespace` option if given, else from that value, so the option
   remains an override. Only `azure.resource_provider.namespace` is
   emitted; deprecated `az.namespace` is not reintroduced (ADR 0027).

## Consequences

- cloazure-descriptors adds `:resource-provider-namespace` to the
  data-plane manifest entries (`appconfig` → `Microsoft.AppConfiguration`,
  `keyvault.secrets` → `Microsoft.KeyVault`). Its manifest
  reading/writing, `generate` emitter options and verification are
  updated, and it re-pins `toolchain/emitter.edn` to this emitter.
  `arm.resources` has no manifest value and derives `Microsoft.Resources`.
- Onboarding a data-plane service now requires its provider namespace.
- Goldens and spec fixtures record the field; the ARM golden pins the
  derived value.

## Review outcome (2026-12-12)

The user reviewed the proposed decisions and marked this ADR accepted as
written, after answering the two open questions:

1. **Format.** Lower-case segments are fine, so decision 3 accepts
   `microsoft.insights`.
2. **TypeSpec declaration.** Data-plane services may also declare the
   namespace in TypeSpec, which decision 2 adds as the clojure-scoped
   `@clientOption`.

[N1]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/ClientDiagnostics.cs#L57-L71
[N2]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/DiagnosticScopeFactory.cs#L74-L77
[N3]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.Security.KeyVault.Secrets/src/Properties/AssemblyInfo.cs#L7
[N4]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/keyvault/Azure.ResourceManager.KeyVault/src/Properties/AssemblyInfo.cs#L6
[N5]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/eng/packages/http-client-csharp-mgmt/generator/Azure.Generator.Management/src/Providers/ProviderConstantsProvider.cs#L15-L35
[J1]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/util/LibraryTelemetryOptions.java#L44-L51
[J2]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/keyvault/azure-security-keyvault-secrets/src/main/java/com/azure/security/keyvault/secrets/SecretClientBuilder.java#L115-L117
[J3]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/appconfiguration/azure-data-appconfiguration/src/main/java/com/azure/data/appconfiguration/implementation/ClientConstants.java#L14-L16
[P1]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/eventhub/azure-eventhub/azure/eventhub/_tracing.py#L41-L42
[P2]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/tracing/decorator.py#L59-L96
[T1]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-tracing/src/tracingClient.ts#L23-L44
[T2]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/src/tracing.ts#L8
[G1]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/pipeline.go#L40-L44
[G2]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/security/keyvault/azsecrets/custom_client.go#L37-L46
[G3]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/arm/runtime/policy_trace_namespace.go#L15-L27
[R1]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core_macros/src/tracing_new.rs#L33-L46
[R2]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/tcgcadapter/adapter.ts#L1782-L1783
[R3]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_resourcemanager_keyvault/src/generated/clients/key_vault_client.rs#L65
[R4]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_security_keyvault_secrets/src/clients.rs#L52
[A1]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-azure-resource-manager/src/namespace.ts#L136-L141
[A2]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-azure-resource-manager/src/namespace.ts#L180-L186
[A3]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-azure-resource-manager/src/namespace.ts#L260-L285
[A4]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/package.ts#L97-L160
[S1]: https://github.com/Azure/azure-rest-api-specs/blob/99aa1b09f5ef59e56dedd40d56a1c76c756afcb5/specification/keyvault/data-plane/Secrets/tspconfig.yaml#L21-L64
[C1]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/lib/decorators.tsp#L1299-L1344
[C2]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-client-generator-core/src/decorators.ts#L2278-L2311
