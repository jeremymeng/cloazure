# Azure Load Testing pilot

> Looking for how to use this service from Clojure? See the usage guide,
> [`docs/services/loadtesting.md`](../../docs/services/loadtesting.md). This README is for
> contributors: live and recorded tests and their Azure resources.

The pilot is the live acceptance test for JSON Merge Patch (issue #106,
[ADR 0033](../../docs/adr/0033-json-merge-patch.md)). Through the generic client
with Malli validation (`:validate :both`) and Entra ID only, it:

1. Creates a test whose `environmentVariables` holds `KEEP` and `REMOVE`.
2. Calls `create-or-update-test` (`PATCH /tests/{testId}`, declared
   `application/merge-patch+json`) with `{:environment-variables {"REMOVE" nil}}`.
3. Asserts that the wire body is exactly `{"environmentVariables":{"REMOVE":null}}`.
4. Reads the test back and asserts that only `REMOVE` was removed, while
   `KEEP` and `displayName` are unchanged.
5. Deletes the test.

The service also clears `description` on any PATCH that omits it. This isn't
merge-patch semantics, so the test records it as an observation and doesn't
treat it as part of the gate.

`live-coverage.edn` declares the operations used; the unit guard checks them
against the descriptor and the `^:live` test.

The descriptor, Load Testing 2026-04-01, is loaded at runtime from the
cloazure-descriptors release `2026.12.3` (`fixture/descriptor-ref`). The
project's global default descriptor ref is unchanged.

Run from the repository root with JDK 17+ and Clojure CLI:

```shell
# Against Azure; requires az, Bicep and az login to the test subscription.
CLOAZURE_TEST_MODE=live clojure -M:test --focus cloazure.loadtesting.pilot-test --focus-meta :live

# Record (needs the pinned test proxy; see services/appconfig/README.md).
CLOAZURE_TEST_MODE=record clojure -M:test --focus cloazure.loadtesting.pilot-test --focus-meta :live

# Play back without Azure credentials.
CLOAZURE_TEST_MODE=playback clojure -M:test
```

The fixture requires `AZURE_TENANT_ID` and `AZURE_SUBSCRIPTION_ID` in the
environment; it has no fallback. `CLOAZURE_TEST_LOCATION` defaults to
`westus2`.

The fixture always creates a new resource group and Load Testing resource with
the subscription-scope `test-resources.bicep`, which declares the group and
deploys `load-test.bicep` into it. That module gives the test principal Load
Test Contributor on the resource. The fixture then waits up to 15 minutes for
data-plane access before the scenario starts. Cleanup runs in `finally`: it
deletes the group and the subscription deployment record and verifies both are
gone. Load Testing has no soft delete. A cleanup failure fails the run and
names the test group.

Recording and playback use `cloazure.loadtesting.sanitizers/recording-options`.
These add to the central sanitizers and remove none. They sanitize the
data-plane host and the `createdBy`/`lastModifiedBy` principal fields.
`recording_test.clj` checks the committed recording.
