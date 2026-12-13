# ADR 0030: Descriptor client defaults

- Status: Proposed (pending user review)
- Date: 2026-12-12
- Work item: [W5.4](https://github.com/jeremymeng/cloazure/issues/40)
- Contracts: [architecture §7](../architecture.md#7-cloazureclient--the-generic-serviceclient),
  [descriptor spec §4](../descriptor-spec.md#4-param),
  [ADR 0021](0021-generic-client.md) (generic client),
  [ADR 0026](0026-defservice-and-sub-client.md) (sub-clients)

## Context

The ARM Resources pilot uses one subscription for resource groups and generic
resources. Callers can already bind it at construction with
`:params {:subscription-id id}`. `cloazure.client/with-defaults` lets a caller
derive a scoped client from an existing descriptor client without creating
another HTTP pipeline or putting the subscription ID in each invocation.

## Pinned Azure SDK comparisons

The comparisons cover the ARM Resources client at each pin where available.
Rust's active workspace at this pin has an ARM Key Vault client but no ARM
Resources client; its vault management API is the closest active analogue
([workspace][rust-workspace]). Method defaults below refer to the public
management APIs, not handwritten wrappers or HTTP policies.

| SDK | Subscription binding | Endpoint selection or rebinding | Operation parameters |
|---|---|---|---|
| .NET | `ArmClient` accepts `defaultSubscriptionId` and creates a `SubscriptionResource`; its resource group collection is scoped to that subscription ([constructor][net-client], [collection][net-collection]). | `ArmClientOptions.Environment` supplies the endpoint and auth scope when constructing `ArmClient`. The client does not expose a public endpoint rebinder ([options][net-options], [constructor][net-client]). | `ResourceGroupCollection.GetAllAsync` takes optional `filter` and `top` on the call, not on the client ([list][net-list]). |
| Java | `ResourceManager.withSubscription(id)` on the configurator creates a manager for the selected subscription and reuses the authenticated HTTP pipeline ([manager][java-manager]). | The manager takes the endpoint from the `AzureProfile` environment; the generated builder also takes `endpoint` at build time ([manager][java-manager], [builder][java-builder]). | The generated group client takes the group name and list `filter`/`top` in method signatures, not in the manager configuration ([get][java-get], [list][java-list]). |
| Python | `ResourceManagementClient` requires `subscription_id` and shares its generated config with `resource_groups` ([client][py-client], [groups][py-groups]). | The constructor takes `base_url` or resolves it from the selected cloud; the group operations read the bound URL from client config ([client][py-client], [get][py-get]). | `get` requires `resource_group_name`; `list` has keyword defaults of `None` for `filter` and `top`. There is no public client-wide binding for these kwargs ([get][py-get], [list][py-list]). |
| JavaScript | `ResourceManagementClient(credential, subscriptionId, options)` stores the ID in the context shared by the generated groups ([client][js-client], [context][js-context]). | Context construction selects `options.endpoint`, then the cloud endpoint, then public ARM. The generated client exposes no endpoint rebinder ([context][js-context]). | Resource group listing reads the ID from context but reads `filter` and `top` from its own call options ([list][js-list]). |
| Go | `NewResourceGroupsClient` requires a nonempty `subscriptionID` and stores it in the client ([constructor][go-client]). | `arm.NewClient` resolves the endpoint from the cloud configuration at construction and exposes an `Endpoint()` getter ([endpoint][go-endpoint]). | `NewListPager` takes a list options struct; it only sends `Filter` and `Top` when their pointers are non-nil ([options][go-options], [list][go-list]). |
| Rust | ARM `KeyVaultClient::new` takes `subscription_id` and passes it to the vaults sub-client ([constructor][rust-client], [sub-client][rust-sub-client]). | The constructor resolves a public or custom cloud endpoint and auth audience together. `endpoint()` returns a shared reference, not a rebinder ([constructor][rust-client]). | `list_by_resource_group` requires a group name per call. `top` is `Option<i32>` on that call's options and is omitted when absent ([list][rust-list], [options][rust-options]). |

These APIs separate subscription or client context from operation inputs.
Java's configurator is the closest precedent for deriving subscription scope
while reusing a pipeline. The comparison does not imply that these SDKs offer
immutable rebinding or permit arbitrary per-client defaults for method inputs.

## Proposed decisions

1. **Require a descriptor client and preserve its pipeline.**
   `(az/with-defaults client params)` returns a new client value with the same
   descriptor, operation scope, pipeline, credential and call options. The
   original is unchanged. The typed SDKs get their list of client parameters
   from the generated client; cloazure gets it from the loaded descriptor.
   A raw HTTP client has no such list and fails with an `incorrect` anomaly;
   use `with-descriptor` first.
2. **Bind declared client parameters, not method arguments.** Merge values
   keyed by parameter name over the existing bindings. The selected client's
   subtree and its ancestors are in scope, so a group can bind an inherited
   `:subscription-id` without exposing sibling operations. Endpoint
   parameters count as client parameters. An unknown key or an operation-only
   key such as `:resource-group-name`, `:filter` or `:top` is `incorrect`.
   Like the SDKs' method inputs, these belong in each request. Preserve ADR
   0021 precedence: per-request value, then client binding, then descriptor
   default. Apps that want to fix method arguments can wrap an operation.
3. **Rebind the endpoint through its descriptor template.** Descriptor
   operations resolve their endpoint templates with the new bindings. The
   derived client's base URL for relative raw requests is refreshed when its
   template expands; otherwise that base URL is unchanged. The SDKs above
   pick the endpoint during construction; cloazure instead permits a derived
   value because the template and HTTP pipeline are separate. Rebinding
   does not change the credential, authority or token scopes. Only use a
   trusted endpoint for the existing auth settings; construct a new client
   for a different cloud or token audience.
4. **Use explicit `nil` to clear a binding.** An omitted key leaves the old
   binding alone. `{:api-version nil}` removes the explicit descriptor-client
   version binding so the descriptor default applies when the request does
   not override it; no `nil` is sent on the wire. This follows the distinction
   between a value and an unset input (for example Go `nil`, Rust `None` and
   Python `None`), but clearing on a derived client is specific to cloazure.
   A cleared required non-endpoint binding is checked when an operation needs
   it. A required endpoint parameter without a descriptor default cannot
   be cleared.

## Review requested

Approve or revise decisions 1–4 before treating `with-defaults` as the public
contract. The separate [ARM recording decision][arm-recording] covers the
pilot's per-service `AZSDK2003` exception.

[arm-recording]: ../../services/arm-resources/ADR.md#proposed-decision-replace-azsdk2003-for-this-pilot
[net-client]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/resourcemanager/Azure.ResourceManager/src/ArmClient.cs#L64-L91
[net-collection]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/resourcemanager/Azure.ResourceManager/src/Resources/Generated/SubscriptionResource.cs#L312-L320
[net-options]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/resourcemanager/Azure.ResourceManager/src/ArmClientOptions.cs#L25-L29
[net-list]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/resourcemanager/Azure.ResourceManager/src/Resources/Generated/ResourceGroupCollection.cs#L250-L278
[java-manager]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/resources/azure-resourcemanager-resources/src/main/java/com/azure/resourcemanager/resources/ResourceManager.java#L213-L235
[java-builder]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/resources/azure-resourcemanager-resources/src/main/java/com/azure/resourcemanager/resources/implementation/ResourceManagementClientBuilder.java#L25-L53
[java-get]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/resources/azure-resourcemanager-resources/src/main/java/com/azure/resourcemanager/resources/fluent/ResourceGroupsClient.java#L55-L75
[java-list]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/resources/azure-resourcemanager-resources/src/main/java/com/azure/resourcemanager/resources/fluent/ResourceGroupsClient.java#L393-L441
[py-client]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/resources/azure-mgmt-resource/azure/mgmt/resource/resources/_client.py#L74-L95
[py-groups]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/resources/azure-mgmt-resource/azure/mgmt/resource/resources/_client.py#L116-L125
[py-get]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/resources/azure-mgmt-resource/azure/mgmt/resource/resources/operations/_operations.py#L1263-L1299
[py-list]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/resources/azure-mgmt-resource/azure/mgmt/resource/resources/operations/_operations.py#L1819-L1859
[js-client]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/resources/arm-resources/src/resourceManagementClient.ts#L34-L69
[js-context]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/resources/arm-resources/src/api/resourceManagementContext.ts#L28-L52
[js-list]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/resources/arm-resources/src/api/resourceGroups/operations.ts#L100-L119
[go-client]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/resourcemanager/resources/armresources/resourcegroups_client.go#L24-L46
[go-endpoint]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/arm/client.go#L32-L61
[go-options]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/resourcemanager/resources/armresources/options.go#L217-L225
[go-list]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/resourcemanager/resources/armresources/resourcegroups_client.go#L387-L412
[rust-workspace]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/Cargo.toml#L3-L46
[rust-client]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_resourcemanager_keyvault/src/generated/clients/key_vault_client.rs#L45-L99
[rust-sub-client]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_resourcemanager_keyvault/src/generated/clients/key_vault_client.rs#L232-L241
[rust-list]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_resourcemanager_keyvault/src/generated/clients/key_vault_vaults_client.rs#L510-L551
[rust-options]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/keyvault/azure_resourcemanager_keyvault/src/generated/models/method_options.rs#L599-L607
