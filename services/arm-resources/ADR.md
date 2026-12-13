# ARM Resources pilot recording

- Status: Proposed (pending user review)

The ARM pilot applies the per-service test-proxy options from
[ADR 0020](../../docs/adr/0020-test-proxy.md#amendment-2026-12-12-per-service-sanitizer-removal).
It keeps group lists restricted to the run's unique ownership tag and
generic resource lists restricted to the disposable Bicep resource group.
Setup and fallback cleanup are not recorded.

## Proposed decision: Replace AZSDK2003 for this pilot

The proxy's [`AZSDK2003` rule][location-rule] replaces `Location` with
`https://example.com`.
The resource group delete poller follows `Location`, so that replacement
cannot match a recorded ARM poll. The pilot removes only `AZSDK2003` for
its own session. The [pinned ARM delete example][delete-example] shows the
subscription `operationresults` route, but the live response can point to
a regional Azure host with an opaque path segment and a signed query.
The pilot maps the entire poll URL to a single synthetic management URL in
both `Location` and recorded requests. All other `Location` values are
redacted. It sets recorded `Retry-After` to zero so CI can replay the polls
without Azure's wall-clock delay; live polling still uses the service delay.
Opaque `$skiptoken` values are replaced in both response links and request
URIs; playback needs only the one continuation for the two-item resource list.
Central redactions for authorization, IDs and names remain enabled.

The sanitizer test checks that the retained `Location` matches a recorded
poll, that a cursor request was recorded, and that credentials, user
principal names, GUIDs and run-specific names were redacted.

**Review requested:** Approve removing `AZSDK2003` only for this recording
session under the ADR 0020 per-service guardrails. The replacement keeps
only the synthetic poll URL; it must never retain the regional host,
original operation token or signed query. Without the replacement, the
poller cannot find its recorded request. The [pinned SDK comparisons in
ADR 0020](../../docs/adr/0020-test-proxy.md#pinned-comparisons) describe the
shared test-proxy pattern; other services' sanitizers are unchanged.

[location-rule]: https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/test-proxy/Azure.Sdk.Tools.TestProxy/Common/SanitizerDictionary.cs#L124-L127
[delete-example]: https://github.com/Azure/azure-rest-api-specs/blob/99aa1b09f5ef59e56dedd40d56a1c76c756afcb5/specification/resources/resource-manager/Microsoft.Resources/resources/examples/2025-04-01/ForceDeleteVMsInResourceGroup.json
