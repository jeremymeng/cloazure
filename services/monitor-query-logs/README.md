# Monitor Logs Query pilot

For usage, see the [Logs Query guide](../../docs/services/monitor-query-logs.md).
This pilot uses the released `monitor.query-logs` descriptor (API `v1`). The
scenario covers the operations declared in
[`live-coverage.edn`](live-coverage.edn): a workspace query with statistics
and a timespan, resource-centric queries with and without the ARM ID's
leading slash, a batch with a failing member, and a KQL error. It queries
with `print`, so results don't depend on ingestion lag.

Run from the repository root with Azure CLI, Bicep and an Azure login:

```shell
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.monitor-query-logs.pilot-test --focus cloazure.monitor-query-logs.guide-test --focus-meta :live
```

The fixture deploys a disposable Log Analytics workspace in a new
`cloazure-test-monitor-logs-*` resource group and assigns the logged-in
principal **Log Analytics Reader** on it. The principal must be able to
create and delete the group, deploy the workspace and assign the role. The
fixture uses `AZURE_SUBSCRIPTION_ID` or the current CLI subscription,
`AZURE_TENANT_ID` if set, and `CLOAZURE_TEST_LOCATION` (default `westus2`).
It waits until the workspace answers queries, then force-deletes the
workspace (so no soft-deleted workspace is left) and the group, and verifies
the group is gone.

To regenerate the recording, install the pinned proxy (requires .NET 10
SDK), record the live scenario, then play it back without Azure credentials:

```shell
clojure -M:dev -e '(require (quote cloazure.test)) (cloazure.test/install-proxy!)'
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.monitor-query-logs.pilot-test --focus-meta :live
CLOAZURE_TEST_MODE=playback clojure -M:test --focus cloazure.monitor-query-logs.pilot-test --focus cloazure.monitor-query-logs.recording-test --focus cloazure.monitor-query-logs.coverage-test
```

In PowerShell, set `$env:CLOAZURE_TEST_MODE` before running each command.
The proxy redacts GUIDs (workspace and subscription IDs), the resource group
and workspace names and credential headers. Review the generated JSON before
committing it; never hand-edit or synthesize recordings.
