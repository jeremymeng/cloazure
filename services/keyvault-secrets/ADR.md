# Decision: live-first Key Vault Secrets pilot and PR playback

Status: implemented for [W5.2](https://github.com/jeremymeng/cloazure/issues/38).
This applies [architecture §10](../../docs/architecture.md#10-testing-strategy--live-first)
and the approved Key Vault amendment to [ADR 0020](../../docs/adr/0020-test-proxy.md).

- Use the full 7.6 golden and one lifecycle scenario for live and recorded
  tests. Real runs get a new vault from Bicep; playback uses a synthetic
  endpoint and token and cannot deploy or contact Azure. Key Vault describes
  delete and recover as basic operations, so readiness is checked through the
  generic client's client-side poller (ADR 0024). After purge, Key Vault can
  report the deleted secret absent before it releases the name. The scenario
  retries the observed restore conflict for a bounded interval.
- Force multiple pages for active secrets and versions. List deleted secrets
  with the service's default page size: with a size of one, Azure can return
  empty intermediate pages, and mandatory cursor masking collapses consecutive
  tokens to the same value. The deleted list must still return both secrets.
- Use W5.1's mandatory sanitizers in both record and playback. Key Vault's
  versioned IDs are preserved only under the sanitized hostname and with
  synthetic `pilot-` names by the per-service options in
  `cloazure.keyvault-secrets.sanitizers`, which replace the central `AZSDK3430`. The
  encrypted backup is a secret even though it is generated from synthetic
  data. For backup and restore only, the `value` replacement must be valid
  base64url so playback can decode and then send it through the same codec.
  An additional URI-scoped sanitizer uses `AA` (one zero byte); the original
  backup is never committed. Remove the `x-ms-keyvault-network-info` header
  because it contains client network metadata.
- The root `tests.edn` opts into discovery of `services/*/test` in the
  existing Kaocha plugin so each pilot can add tests without editing the
  workflow. The existing module paths and default unit plus recorded tier
  selection remain. PR CI provisions .NET 10, installs the same pinned
  proxy through `cloazure.test/install-proxy!`, and sets
  `CLOAZURE_TEST_MODE=playback`. It needs no Azure login or resources.
