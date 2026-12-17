# App Configuration pilot

> Looking for how to use this service from Clojure? See the usage guide,
> [`docs/services/appconfig.md`](../../docs/services/appconfig.md). This README is for
> contributors: live and recorded tests and their Azure resources.

The pilot exercises all 21 operations in the pinned 2026-04-01 golden
descriptor through the generic client with Malli validation, using Entra ID
only. It covers key-value create, read, update and delete with etag
conditions, locks, paging over key-values and keys, labels, revisions, the
`check-*` HEAD operations, and the snapshot lifecycle: create (LRO), read,
list, archive and recover. `live-coverage.edn` declares the scope; the unit
guard checks the `:op` references in the `^:live` test itself.

Run from the repository root with JDK 17+ and Clojure CLI:

```shell
# Run against Azure (requires az, Bicep, and az login to the test subscription).
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.appconfig.pilot-test --focus-meta :live

# Install the pinned proxy in the private W5.1 tool directory (requires .NET 10 SDK).
clojure -M:dev -e '(require (quote cloazure.test)) (cloazure.test/install-proxy!)'

# Fetch fresh responses from Azure and record them; review the resulting JSON.
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.appconfig.pilot-test --focus-meta :live

# Verify the recording and play it back without Azure credentials.
CLOAZURE_TEST_MODE=playback clojure -M:test
```

In PowerShell, set the mode first (for example `$env:CLOAZURE_TEST_MODE = 'live'`)
and run the `clojure` command separately.

The separate `app-configuration-merge-patch-null` live test requires both
`AZURE_SUBSCRIPTION_ID` and `AZURE_TENANT_ID` in the environment. It sends an
explicit null for the snapshot status and checks that the service rejects the
removal. It does not modify the existing lifecycle recording; the snapshot
PATCH does not expose a deletable member for a positive live removal test.

The fixture uses `AZURE_SUBSCRIPTION_ID` or the Azure CLI's current test
subscription, and `CLOAZURE_TEST_LOCATION` (default `westus2`). Its Azure CLI
credential requests tokens for `AZURE_TENANT_ID` when set, otherwise for the
subscription (the credential accepts one or the other). It always
deploys a new group and store from `test-resources.bicep`; it never uses an
existing store. The store disables access keys, and the test principal gets
App Configuration Data Owner on it, so the principal must be able to deploy,
create role assignments in and delete the test group and purge its
soft-deleted store. The fixture waits up to 15 minutes for the role assignment
to reach the data plane before the scenario starts. Cleanup runs in `finally`
and verifies the soft-deleted store belongs to the test group before purging.
A cleanup failure fails the run and reports the test group.

Recording and playback use `cloazure.appconfig.sanitizers/recording-options`,
which removes four central sanitizers with the per-service `:remove-sanitizers`
option from the ADR 0020 amendment. Use only
synthetic test data, review generated recordings and run the sanitizer test
before committing them. Regenerate recordings from Azure, not by editing
their contents. See [ADR 0029](../../docs/adr/0029-appconfig-pilot.md) for the
design decisions and SDK comparisons.
