# Document Intelligence pilot

See the [usage guide](../../docs/services/document-intelligence.md). The
pilot sends the committed one-page synthetic PDF to `prebuilt-read` as raw
binary and waits for extracted text. The executable guide also tests a JSON
`base64Source` submission; an offline contract test checks `urlSource`,
query serialization, the Entra scope, and decoding a multi-megabyte terminal
poll result with nested pages and words.

Run from the repository root with Azure CLI, Bicep, and an Azure login:

```shell
clojure -M:test --focus cloazure.document-intelligence.pilot-test --focus cloazure.document-intelligence.guide-test --focus-meta :live
```

The fixture creates a Document Intelligence account (`FormRecognizer`, S0)
in a dedicated `cloazure-test-document-intelligence-*` resource group with
local key auth disabled. The signed-in principal needs permission to create
and delete the group and account, assign **Cognitive Services User**, and
purge the soft-deleted account after the test. The fixture uses
`AZURE_SUBSCRIPTION_ID` or the current CLI subscription,
`AZURE_TENANT_ID` if set, and `CLOAZURE_TEST_LOCATION` (default `westus2`).

To record the one-page pilot, install the pinned proxy (requires .NET 10 SDK),
then capture and replay the response:

```shell
clojure -M:dev -e '(require (quote cloazure.test)) (cloazure.test/install-proxy!)'
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.document-intelligence.pilot-test --focus-meta :live
clojure -M:test --focus cloazure.document-intelligence.pilot-test --focus-meta :recorded
```

In PowerShell, set `$env:CLOAZURE_TEST_MODE` before the recording command.
Review the generated JSON before committing it; never hand-edit or synthesize
recordings.

The recording uses only the committed sample. See [the recording ADR](ADR.md)
for how the proxy preserves the sanitized poll URL.
