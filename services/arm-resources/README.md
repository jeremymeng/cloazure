# ARM Resources pilot

> Looking for how to use this service from Clojure? See the usage guide,
> [`docs/services/arm-resources.md`](../../docs/services/arm-resources.md). This README is for
> contributors: live and recorded tests and their Azure resources.

The pilot uses the pinned `arm.resources` 2025-04-01 descriptor with Entra ID
and binds the subscription once with `cloazure.client/with-defaults`.
`live-coverage.edn` declares the resource group CRUD, check and list
operations plus generic resources list by group. The live test exercises a
real continuation over two Bicep-deployed resources and a Location-based
resource group deletion LRO. Resource group export and unrelated ARM
operation groups are outside the pilot.

Run from the repository root with JDK 17+ and Clojure CLI:

```shell
# Requires Azure CLI with Bicep and az login to the test subscription.
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.arm-resources.pilot-test --focus-meta :live

# If the pinned proxy is not installed yet, install it with the .NET 10 SDK.
clojure -M:dev -e '(require (quote cloazure.test)) (cloazure.test/install-proxy!)'

# Capture responses from Azure, then check sanitization and replay without Azure.
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.arm-resources.pilot-test --focus-meta :live
clojure -M:test --focus cloazure.arm-resources.pilot-test --focus cloazure.arm-resources.recording-test --focus-meta :recorded
```

In PowerShell, set the mode first (for example
`$env:CLOAZURE_TEST_MODE = 'live'`) and run `clojure` separately.

The fixture uses `AZURE_SUBSCRIPTION_ID` or the Azure CLI's current
subscription. It uses `westus2` so record and playback send the same location.
The principal needs permission to create, tag, list and delete resource
groups, deploy a group-scoped ARM template, and create two unprivileged
user-assigned managed identities (`Microsoft.ManagedIdentity`). It never
reuses existing groups; it deletes only groups that carry the run's
ownership tag. No roles are assigned to the managed identities.

The default PR test workflow discovers the recorded tier. Commit only
recordings captured from successful live runs and checked by the sanitizer
test. See [the recording decision](ADR.md) for the polling and paging
redactions.
