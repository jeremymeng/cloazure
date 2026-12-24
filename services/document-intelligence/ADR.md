# Decision: preserve sanitized Document Intelligence polling links

The raw PDF pilot follows `Operation-Location` through `az/wait`. The
central test-proxy sanitizer `AZSDK2030` replaces that header with
`https://example.com`, so playback would poll a URL it did not record.

Following [ADR 0020](../../docs/adr/0020-test-proxy.md), remove only
`AZSDK2030` for this pilot. Keep the service's `prebuilt-read` result path
only after the account host and result GUID have been replaced. The link
must use the fixed playback host, the all-zero result ID, and API version
`2024-11-30`; any other value is redacted. The remaining central sanitizers
and credential redaction stay enabled. The playback test checks these
invariants before replaying the capture without Azure credentials.
