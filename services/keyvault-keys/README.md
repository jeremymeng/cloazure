# Key Vault Keys pilot

See the runnable [usage guide](../../docs/services/keyvault-keys.md). The
`2026-04-01` pinned descriptor drives create, versioned get, multi-page
key/version listing, RS256 sign/verify, and delete. Managed HSM, key release,
backup/restore and other algorithms are outside this pilot.

The fixture deploys a disposable standard vault and assigns **Key Vault
Crypto Officer** on that vault only. The CLI principal must be able to
deploy and delete resource groups, assign roles, and purge deleted vaults.
It uses `AZURE_SUBSCRIPTION_ID` or the current CLI subscription and
`CLOAZURE_TEST_LOCATION` (default `westus2`). The Secrets fixture's
ownership check also guards Keys vault cleanup. RBAC readiness is checked
before recording begins.

```shell
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.keyvault-keys.pilot-test --focus cloazure.keyvault-keys.guide-test --focus-meta :live
clojure -M:dev -e '(require (quote cloazure.test)) (cloazure.test/install-proxy!)'
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.keyvault-keys.pilot-test --focus-meta :live
clojure -M:test --focus cloazure.keyvault-keys.pilot-test --focus cloazure.keyvault-keys.recording-test
```

In PowerShell, set `$env:CLOAZURE_TEST_MODE` before running the command.
Record only against a disposable vault and regenerate the recording from
Azure, never by editing the JSON. The proxy keeps only synthetic key IDs,
redacts credentials and vault/network metadata, and replaces digest and
signature bytes with a replayable base64url placeholder.
