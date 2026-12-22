# Data Lake Storage recording sanitizer

Per [ADR 0020](../../docs/adr/0020-test-proxy.md), the pilot replaces
`AZSDK3493` (`$..name`) only for its own recording session. The default rule
erases filesystem and path names in DFS JSON listings, so playback cannot
check which entries the continuation returned. The replacement allows only
`pilot-alpha`, `pilot-beta`, `folder`, and `folder/renamed.bin`, the synthetic
names expected by the pilot. All other JSON `name` values remain sanitized.

The account host, nonempty continuation tokens, credentials, and principal
identifiers are still sanitized. Record only on the disposable HNS account
created by the fixture.
