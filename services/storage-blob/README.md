# Azure Blob Storage pilot

See the [service guide](../../docs/services/storage-blob.md). The pilot uses
the released `storage.blob` descriptor with API `2026-06-06`. The operations
under test are in `live-coverage.edn`.

Use `az login` and select a disposable test subscription. The caller needs
permission to create and delete a resource group, deploy a storage account,
and assign **Storage Blob Data Contributor** on the account. The fixture
disables shared-key access, waits for Entra data-plane permissions to take
effect, and removes the resource group on exit. Set `AZURE_SUBSCRIPTION_ID`,
`AZURE_TENANT_ID`, or `CLOAZURE_TEST_LOCATION` to override the defaults.

```shell
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.storage-blob.pilot-test --focus cloazure.storage-blob.guide-test --focus-meta :live
```

For recording and playback, install the [pinned test proxy](../../modules/test/README.md).
Record only against the disposable fixture and run playback and sanitization
checks before committing the recording.

```shell
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.storage-blob.pilot-test --focus-meta :live
clojure -M:test --focus cloazure.storage-blob.pilot-test --focus cloazure.storage-blob.recording-test --focus cloazure.storage-blob.coverage-test
```
