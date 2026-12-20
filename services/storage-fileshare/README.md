# Azure File Share Storage pilot

See the [service guide](../../docs/services/storage-fileshare.md) for usage.
The pilot uses the released `storage.file-share` descriptor and FileREST API
`2026-06-06`. The core operations under test are in `live-coverage.edn`.

## Live and recording runs

Use `az login` and select a disposable test subscription. The caller needs
permission to create and delete a resource group, deploy a storage account
and file share, and assign roles on the account. The pilot also exercises
FileREST Create Share: the caller needs
`Microsoft.Storage/storageAccounts/fileServices/shares/write`, the same
permission Bicep uses to create the fixture share.

The fixture deploys an Entra-only account and a small SMB share so it can
wait for data RBAC on the share's root before running tests. The lifecycle
also creates a second share through FileREST, without backup intent. The
fixture deletes the entire resource group, including both shares.
Set `AZURE_SUBSCRIPTION_ID`, `AZURE_TENANT_ID`, or
`CLOAZURE_TEST_LOCATION` to override the defaults if needed.

```shell
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.storage-fileshare.pilot-test --focus cloazure.storage-fileshare.guide-test --focus-meta :live
```

For recording and playback, install the [pinned test proxy](../../modules/test/README.md).
Record only against the disposable fixture, then run playback and the
sanitization checks before committing the recording.

```shell
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.storage-fileshare.pilot-test --focus-meta :live
CLOAZURE_TEST_MODE=playback clojure -M:test --focus cloazure.storage-fileshare.pilot-test --focus cloazure.storage-fileshare.recording-test --focus cloazure.storage-fileshare.coverage-test
```
