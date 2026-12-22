# Azure Data Lake Storage pilot

See the [service guide](../../docs/services/storage-datalake.md). The pilot
uses `storage.datalake` API `2026-06-06`. The operations under test are in
`live-coverage.edn`.

Use `az login` and select a disposable test subscription. The caller needs
permission to create and delete a resource group, deploy a storage account,
and assign **Storage Blob Data Owner** for the ACL scenario. The fixture
enables hierarchical namespace, disables shared keys, waits for Entra ID
permissions, and verifies resource group deletion. Override defaults with
`AZURE_SUBSCRIPTION_ID`, `AZURE_TENANT_ID`, or `CLOAZURE_TEST_LOCATION`.

```shell
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.storage-datalake.pilot-test --focus cloazure.storage-datalake.guide-test --focus-meta :live
```

Install the [pinned test proxy](../../modules/test/README.md) before recording
or playing back the lifecycle. Record only against the disposable fixture.
See the [sanitizer decision](ADR.md) for the recording's JSON name allow-list.

```shell
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.storage-datalake.pilot-test --focus-meta :live
clojure -M:test --focus cloazure.storage-datalake.pilot-test --focus cloazure.storage-datalake.recording-test --focus cloazure.storage-datalake.coverage-test
```

In PowerShell, set `$env:CLOAZURE_TEST_MODE` before running `clojure`.
