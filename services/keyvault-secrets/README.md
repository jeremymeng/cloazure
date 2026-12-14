# Key Vault Secrets pilot

> Looking for how to use this service from Clojure? See the usage guide,
> [`docs/services/keyvault-secrets.md`](../../docs/services/keyvault-secrets.md). This README is for
> contributors: live and recorded tests and their Azure resources.

The pilot exercises all 12 operations in the pinned 7.6 golden descriptor
through the generic client with Malli validation. It covers secret creation,
versioned reads and updates, paging over active, versioned and deleted secrets,
delete and recovery polling, purge, and backup and restore.
`live-coverage.edn` declares the scope; the unit guard checks the `:op` references
in the `^:live` test itself.

Run from the repository root with JDK 17+ and Clojure CLI:

```shell
# Run against Azure (requires az, Bicep, and az login to the test subscription).
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.keyvault-secrets.pilot-test --focus-meta :live

# Install the pinned proxy in the private W5.1 tool directory (requires .NET 10 SDK).
clojure -M:dev -e '(require (quote cloazure.test)) (cloazure.test/install-proxy!)'

# Fetch fresh responses from Azure and record them; review the resulting JSON.
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.keyvault-secrets.pilot-test --focus-meta :live

# Verify the recording and play it back without Azure credentials.
CLOAZURE_TEST_MODE=playback clojure -M:test
```

In PowerShell, set the mode first (for example `$env:CLOAZURE_TEST_MODE = 'live'`)
and run the `clojure` command separately. The live tier defaults to `live` when
explicitly selected without a mode; the recorded tier always uses playback.

The fixture uses `AZURE_SUBSCRIPTION_ID` or the Azure CLI's current test
subscription and `CLOAZURE_TEST_LOCATION` (default `westus2`). It always
deploys a new group and vault from `test-resources.bicep`; it never uses an
existing vault. The principal must be able to deploy and delete the test group
and purge its soft-deleted vault. Cleanup runs in `finally` and verifies the
soft-deleted vault belongs to the test group before purging. A cleanup failure
fails the run and reports the test group.

Use a private local proxy and only synthetic test data. Review generated
recordings and run the sanitizer test before committing them. Regenerate
recordings from Azure, not by editing their contents. See [the pilot decision
record](ADR.md) for recording and CI details.
