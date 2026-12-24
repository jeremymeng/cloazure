# Key Vault Certificates pilot

See the runnable [usage guide](../../docs/services/keyvault-certificates.md).
The `2026-04-01` descriptor drives creation of a self-signed certificate,
pending-status polling, public certificate and version reads, and cleanup.
External issuers, certificate contacts, private-key export, and
backup/restore are outside this pilot.

The shared Key Vault fixture deploys a disposable standard vault and
assigns **Key Vault Certificates Officer** on that vault only. The Azure
CLI principal must be able to deploy and delete resource groups, assign
roles, and purge deleted vaults. The fixture uses `AZURE_SUBSCRIPTION_ID`
or the current CLI subscription and `CLOAZURE_TEST_LOCATION` (default
`westus2`). RBAC readiness is checked before recording begins.

```shell
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.keyvault-certificates.pilot-test --focus cloazure.keyvault-certificates.guide-test --focus-meta :live
clojure -M:dev -e '(require (quote cloazure.test)) (cloazure.test/install-proxy!)'
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.keyvault-certificates.pilot-test --focus-meta :live
clojure -M:test --focus cloazure.keyvault-certificates.pilot-test --focus cloazure.keyvault-certificates.recording-test
```

In PowerShell, set `$env:CLOAZURE_TEST_MODE` before running the command.
Record only against a disposable vault and regenerate the recording from
Azure, never by editing the JSON. The proxy strips network information
and redacts credential data, vault names, certificate signing requests,
and operation diagnostics. A recording-scoped allowlist replaces the
proxy's generic ID redaction so playback can follow only the synthetic
certificate's IDs. The recording retains the synthetic public certificate
so playback can check its self-signature.
