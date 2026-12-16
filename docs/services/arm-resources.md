# Azure Resource Manager: Resources with cloazure

The [Azure Resource Manager](https://learn.microsoft.com/azure/azure-resource-manager/management/overview)
Resources API manages resource groups and any resource by its type and ID.
cloazure calls it through the generic client and the `arm.resources`
descriptor; there is no separate management library.

The scenarios mirror the examples in the .NET
[Azure.ResourceManager README](https://github.com/Azure/azure-sdk-for-net/blob/70446d4e6d05002296d9ff8d0658364e4cda9501/sdk/resourcemanager/Azure.ResourceManager/README.md#examples):
managing resource groups, generic resources, and rehydrating a long-running
operation.

- [Setup](#setup)
- [Create, list and update a resource group](#create-list-and-update-a-resource-group)
- [Create and read a generic resource](#create-and-read-a-generic-resource)
- [List the resources in a group](#list-the-resources-in-a-group)
- [Delete a resource group and resume the operation](#delete-a-resource-group-and-resume-the-operation)
- [Handle errors](#handle-errors)
- [Async calls](#async-calls)

Every code block in this guide runs, in order, in
[`guide_test.clj`](../../services/arm-resources/test/cloazure/arm_resources/guide_test.clj)
against a disposable resource group.

## Setup

Add `cloazure-client` and `cloazure-identity` to your dependencies (see the
[root README](../../README.md#install)). The signed-in principal needs the
**Contributor** role on the subscription, or on the resource groups you
manage.

ARM operations take the subscription as a client parameter.
`az/with-defaults` binds it once, and `az/sub-client` narrows the client to
one operation group, such as `:resource-groups` or `:resources`. Clients are
immutable values, so these return new clients that share one HTTP pipeline.
The endpoint defaults to `https://management.azure.com`.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])

(def subscription-id "00000000-0000-0000-0000-000000000000")

(def arm
  (-> (az/client {:descriptor (descriptor/load-descriptor {:service "arm.resources" :api-version "2025-04-01"})
                  :credential (identity/default-credential)})
      (az/with-defaults {:subscription-id subscription-id})))

(def groups (az/sub-client arm :resource-groups))
(def resources (az/sub-client arm :resources))

(az/ops groups)
;; => [:resource-groups-check-existence :resource-groups-create-or-update :resource-groups-delete :resource-groups-export-template :resource-groups-get :resource-groups-list :resource-groups-update]
```

## Create, list and update a resource group

```clojure
(def group
  (az/invoke groups {:op :resource-groups-create-or-update
                     :request {:resource-group-name "my-resource-group"
                               :parameters {:location "westus2" :tags {"env" "dev"}}}}))

(get-in group [:properties :provisioning-state])
;; => "Succeeded"
```

List groups, filtered by tag. `az/items` pages lazily, so `some` stops
fetching as soon as it finds a match:

```clojure
(->> (az/items groups {:op :resource-groups-list
                       :request {:filter "tagName eq 'env' and tagValue eq 'dev'"}})
     (some #(= "my-resource-group" (:name %))))
;; => true
```

`resource-groups-update` patches the group; here it replaces the tags:

```clojure
(:tags (az/invoke groups {:op :resource-groups-update
                          :request {:resource-group-name "my-resource-group"
                                    :parameters {:tags {"env" "test" "owner" "platform"}}}}))
;; => {"env" "test", "owner" "platform"}
```

## Create and read a generic resource

The `resources` operations work with any resource type, given its
provider's API version. This creates a user-assigned managed identity, which
the service finishes in the initial response, so `az/invoke` returns it
(`az/begin` would fail on this operation's `Location` header; see
[#110](https://github.com/jeremymeng/cloazure/issues/110)). The
`{resource-id}` path parameter excludes the ID's leading slash.

```clojure
(def identity-id
  (str "/subscriptions/" subscription-id "/resourceGroups/my-resource-group"
       "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/my-identity"))

(def identity-resource
  (az/invoke resources {:op :resources-create-or-update-by-id
                        :request {:resource-id (subs identity-id 1)
                                  :api-version "2023-01-31"
                                  :parameters {:location "westus2"}}}))

(:name identity-resource)
;; => "my-identity"

(:type (az/invoke resources {:op :resources-get-by-id
                             :request {:resource-id (subs identity-id 1) :api-version "2023-01-31"}}))
;; => "Microsoft.ManagedIdentity/userAssignedIdentities"
```

Check whether a group exists without reading it. `az/exists?` returns `true`
on 204 and `false` on a declared 404. Undeclared responses, such as 403 or
500, still throw. Use a descriptor that includes 404 in the operation's
`responses`; descriptors generated with older emitters need to be regenerated.

```clojure
(az/exists? groups {:op :resource-groups-check-existence
                    :request {:resource-group-name "my-resource-group"}})
;; => true
```

## List the resources in a group

```clojure
(mapv (juxt :name :type)
      (az/items resources {:op :resources-list-by-resource-group
                           :request {:resource-group-name "my-resource-group"}}))
;; => [["my-identity" "Microsoft.ManagedIdentity/userAssignedIdentities"]]
```

## Delete a resource group and resume the operation

Deleting a group deletes its resources and takes a while. The poller's
resume token is a string you can store and pick up later, in this process or
another one, on any client for the same service:

```clojure
(def deleting
  (az/begin groups {:op :resource-groups-delete
                    :request {:resource-group-name "my-resource-group"}}))

(az/status deleting)
;; => :in-progress

(def token (az/resume-token deleting))

;; Later, perhaps in another process:
(def resumed (az/begin groups {:resume-token token}))

(az/wait resumed {:timeout-ms 1800000})

(az/status resumed)
;; => :succeeded

(az/exists? groups {:op :resource-groups-check-existence
                    :request {:resource-group-name "my-resource-group"}})
;; => false
```

## Handle errors

```clojure
(try
  (az/invoke groups {:op :resource-groups-get :request {:resource-group-name "my-resource-group"}})
  (catch clojure.lang.ExceptionInfo e
    (select-keys (ex-data e) [:status :error-code :cognitect.anomalies/category])))
;; => {:status 404, :error-code "ResourceGroupNotFound", :cognitect.anomalies/category :cognitect.anomalies/not-found}
```

## Async calls

`az/invoke-async` returns a `CompletableFuture`, so independent requests run
concurrently. Here two resource providers are read at the same time:

```clojure
(let [providers (az/sub-client arm :providers)]
  (->> ["Microsoft.Resources" "Microsoft.ManagedIdentity"]
       (mapv #(az/invoke-async providers {:op :providers-get
                                          :request {:resource-provider-namespace %}}))
       (mapv (comp (juxt :namespace :registration-state) deref))))
;; => [["Microsoft.Resources" "Registered"] ["Microsoft.ManagedIdentity" "Registered"]]
```

`az/begin-async` and `az/page-async` work the same way for long-running and
paged operations.

See the [`cloazure.client` docstrings](../../modules/client/src/cloazure/client.clj)
for every option, and [`docs/demo.clj`](../demo.clj) for the descriptor-free
`az/request` layer.
