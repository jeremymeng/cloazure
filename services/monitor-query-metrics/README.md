# Monitor Metrics Query pilot

For usage, see the [Metrics Query guide](../../docs/services/monitor-query-metrics.md).
This pilot uses the released `monitor.query-metrics` descriptor (API
`2024-02-01`). The scenario covers the operation declared in
[`live-coverage.edn`](live-coverage.edn): it queries a storage account's
`Transactions` and `Ingress` platform metrics over the last three whole hours
through the regional endpoint, and an unknown metric namespace error. Metrics
arrive with a delay, so it asserts on the result's structure (resource, units,
time grain and data points inside the window), not on metric values.

Run from the repository root with Azure CLI, Bicep and an Azure login:

```shell
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.monitor-query-metrics.pilot-test --focus cloazure.monitor-query-metrics.guide-test --focus-meta :live
```

The fixture deploys a disposable Entra-only storage account in a new
`cloazure-test-monitor-metrics-*` resource group and assigns the logged-in
principal **Monitoring Reader** on it. The principal must be able to create
and delete the group, deploy the account and assign the role. The fixture
uses `AZURE_SUBSCRIPTION_ID` or the current CLI subscription,
`AZURE_TENANT_ID` if set, and `CLOAZURE_TEST_LOCATION` (default `westus2`),
which also selects the regional Metrics endpoint. It waits until the
account's metrics can be queried and verifies that the group is gone
afterward.

To regenerate the recording, install the pinned proxy (requires .NET 10
SDK), record the live scenario, then play it back without Azure credentials:

```shell
clojure -M:dev -e '(require (quote cloazure.test)) (cloazure.test/install-proxy!)'
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.monitor-query-metrics.pilot-test --focus-meta :live
CLOAZURE_TEST_MODE=playback clojure -M:test --focus cloazure.monitor-query-metrics.pilot-test --focus cloazure.monitor-query-metrics.recording-test --focus cloazure.monitor-query-metrics.coverage-test
```

In PowerShell, set `$env:CLOAZURE_TEST_MODE` before running each command.
The proxy redacts the region, GUIDs (subscription IDs), the resource group
and account names, the query window and credential headers; playback sends
the fixed window in `sanitizers.clj`. The default sanitizers also redact JSON
`value` strings, so the scenario reads metric names from `localizedValue`.
Review the generated JSON before committing it; never hand-edit or
synthesize recordings.
