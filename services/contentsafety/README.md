# Azure AI Content Safety API-key test

This directory is the live acceptance test for header API-key authentication
([#109](https://github.com/jeremymeng/cloazure/issues/109),
[ADR 0034](../../docs/adr/0034-api-key-auth-policy.md)). It calls
`analyzeText` through the generic descriptor client with a
`cloazure.core.credential/key-credential`, rotates the key in place to an
invalid value (401) and then to the account's second key (200).

**`test-descriptor.json` is test-only.** It is a hand-written `analyzeText`
subset of the Content Safety data plane, faithful to the TypeSpec in
[`specification/cognitiveservices/data-plane/ContentSafety`](https://github.com/Azure/azure-rest-api-specs/tree/8513d2f7c2be555109b859088648d16db59b5a6d/specification/cognitiveservices/data-plane/ContentSafety)
at `8513d2f7c2be555109b859088648d16db59b5a6d` (API version `2024-09-01`). It
declares both of the service's schemes, the `Ocp-Apim-Subscription-Key` header
API key and oauth2. It is not a `cloazure-descriptors` entry and must not be used
outside these tests.

Run from the repository root with JDK 17+ and Clojure CLI:

```shell
# Against Azure (requires az, Bicep and az login to the test subscription).
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.contentsafety.pilot-test --focus-meta :live

# Re-record (review the JSON before committing), then play back offline.
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.contentsafety.pilot-test --focus-meta :live
CLOAZURE_TEST_MODE=playback clojure -M:test
```

In PowerShell, set the mode first (for example `$env:CLOAZURE_TEST_MODE = 'live'`)
and run the `clojure` command separately.

The fixture uses `AZURE_SUBSCRIPTION_ID` or the Azure CLI's current
subscription, `CLOAZURE_CONTENT_SAFETY_LOCATION` (default `westus2`) and
`CLOAZURE_CONTENT_SAFETY_SKU` (default `F0`; use `S0` if the subscription
already has its free Content Safety account). It always deploys a new resource
group and account from `test-resources.bicep`, reads the keys in-process with
`az cognitiveservices account keys list` (never printing them or exposing them
as deployment outputs), and waits up to 10 minutes for the key to reach the
data plane before recording. In `finally` it deletes the group, checks the
soft-deleted account belongs to that group, purges it and verifies that the
group and the deleted account are gone. A cleanup failure fails the run.

Recording uses `cloazure.contentsafety.sanitizers/recording-options`. The
mandatory `cloazure.test` defaults already redact `Ocp-Apim-Subscription-Key`;
the options add the account host, the keys and account name are also declared
as `:secrets`, and no central sanitizer is removed. `recording_test.clj`
scans the committed recording for the key, account name, host and GUIDs.
