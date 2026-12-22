# Queue Storage pilot

For usage, see the [Queue Storage guide](../../docs/services/storage-queue.md).
This pilot uses the released `storage.queue` descriptor (`2026.12.5`, API
`2026-04-06`). The lifecycle covers the core queue and message operations
declared in [`live-coverage.edn`](live-coverage.edn), including multiple list
pages, metadata headers, XML message bodies, and a missing-queue XML error.
Service properties and statistics, user delegation keys, and queue access
policies are outside the pilot.

Run from the repository root with Azure CLI, Bicep and an Azure login:

```shell
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.storage-queue.pilot-test --focus cloazure.storage-queue.guide-test --focus-meta :live
```

The fixture deploys a disposable storage account in a new
`cloazure-test-storage-queue-*` resource group. Shared Key access is disabled.
The logged-in principal must be able to create and delete the group, deploy
the account, and assign itself Storage Queue Data Contributor. The fixture
uses `AZURE_SUBSCRIPTION_ID` or the current CLI subscription,
`AZURE_TENANT_ID` if set, and `CLOAZURE_TEST_LOCATION` (default `westus2`).
It waits for the data-plane role before running any tests and verifies that
the group is gone afterward.

To regenerate the recording from Azure, install the pinned proxy (requires
.NET 10 SDK), record the live lifecycle, then play it back without Azure
credentials. Playback still needs the released descriptor, fetched from
GitHub on first use:

```shell
clojure -M:dev -e '(require (quote cloazure.test)) (cloazure.test/install-proxy!)'
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.storage-queue.pilot-test --focus-meta :live
CLOAZURE_TEST_MODE=playback clojure -M:test --focus cloazure.storage-queue.pilot-test --focus cloazure.storage-queue.recording-test --focus cloazure.storage-queue.coverage-test
```

In PowerShell, set `$env:CLOAZURE_TEST_MODE` before running each command.
The proxy redacts the account host, GUIDs, pop receipts and credential
headers. Use synthetic metadata and message text only. Review the generated
JSON before committing it; never hand-edit or synthesize recordings.
