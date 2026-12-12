# ADR 0029: App Configuration pilot (Entra ID only)

- Status: proposed (needs review; see "Review questions")
- Date: 2026-12-12
- Work item: [W5.3](https://github.com/jeremymeng/cloazure/issues/39)
- Contracts: [architecture section 10](../architecture.md#10-testing-strategy--live-first),
  [ADR 0020](0020-test-proxy.md) (test-proxy; proposed amendment),
  [ADR 0021](0021-generic-client.md) (generic client),
  [ADR 0023](0023-paging-engine.md) (paging), [ADR 0024](0024-lro-engine.md) (LRO)

## Context

W5.3 proves the descriptor → codec → pipeline → Azure chain against App
Configuration with Entra ID only: key-value CRUD, listing with paging, and
snapshots (the service's only LRO). It follows the Key Vault pilot (W5.2,
#88): one `^:live` scenario on a freshly deployed resource, a coverage guard
over `live-coverage.edn`, a recording made from that scenario, `^:recorded`
playback in PR CI, and a sanitizer test over the committed recording. The
root Kaocha service discovery, pinned proxy install and playback CI from W5.2
are reused unchanged.

ADR 0028 is reserved for the W87 namespace work, so this is ADR 0029.

## Pinned comparisons

Sources: azure-sdk-for-net `e4526217`, azure-sdk-for-java `706d0c8d`,
azure-sdk-for-python `e5345c9d`, azure-sdk-for-js `52eb93e0`,
azure-sdk-for-go `ebcf913f`, azure-sdk-for-rust `fc8cef42` (the pins of
ADR 0020, 0023 and 0024). Rust has no App Configuration data-plane crate at
that commit.

| Topic | .NET | Java | Python | JS | Go |
|---|---|---|---|---|---|
| Snapshot create | `CreateSnapshotAsync(WaitUntil…)` LRO ([N1]) | `beginCreateSnapshot` poller ([J1]) | `begin_create_snapshot` poller ([P1]) | `beginCreateSnapshot` poller ([T1]) | `BeginCreateSnapshot` poller ([G1]) |
| Sync-Token | `SyncTokenPolicy` ([N2]) | `SyncTokenPolicy` ([J2]) | `SyncTokenPolicy` ([P2]) | `syncTokenPolicy` ([T2]) | `synctoken.Policy` ([G2]) |
| Central sanitizers removed in tests | framework-wide incl. 2030, 3447, 3490, 3493 ([N3]) | 3447, 3493 ([J3]) | 3447, 3490, 3493, 4001 ([P3]) | 2021, 2030, 3447, 3490, 3493 ([T3]) | 2030, 3447, 3490, 3493 + host-only Operation-Location rule ([G3]) |
| Entra RBAC propagation | not handled in tests | not handled in tests | session fixture retries 403 for 15 min ([P4]) | not handled in tests | not handled in tests |

## Decisions

1. **Scope: the whole 2026-04-01 descriptor.** `live-coverage.edn` lists all
   21 operations of the pinned golden
   (`emitter/test/goldens/descriptors/appconfig/2026-04-01.json`), the latest
   stable version there: key-value CRUD and locks, the HEAD `check-*`
   operations, keys, labels, revisions, snapshots and operation details. The
   coverage unit test fails if the set differs from the descriptor or if any
   listed op does not appear as `:op` inside the `^:live` test. The live run
   confirmed that Azure serves 2026-04-01.
2. **Entra ID only.** `test-resources.bicep` deploys a Standard store with
   `disableLocalAuth: true` (no access keys or connection strings) and grants
   the test principal *App Configuration Data Owner* on that store only. The
   client authenticates with the descriptor's oauth2 scope
   `https://azconfig.io/.default`; the descriptor's api-key scheme is never
   used (HMAC is post-v0, architecture section 11). Role assignments take time
   to reach the data plane, so the fixture probes `get-key-values` and retries
   403 with capped backoff for up to 15 minutes, as Python's fixture does
   ([P4]). The probe uses a separate client before the recording starts, so it
   is never recorded.
3. **Dedicated resources, verified cleanup.** Each run creates a new
   `cloazure-test-appconfig-<id>` group and `cloazureac<id>` store and refuses
   to reuse an existing group. In `finally` it deletes the group, confirms the
   soft-deleted store's ID belongs to that group, purges it and waits until it
   is gone. Soft delete is set to one day without purge protection. Cleanup
   failures fail the run (or are attached as suppressed to the original
   failure). Errors are rethrown without request headers or bodies.
4. **Paging.** App Configuration has no page-size parameter and returns at
   most 100 items per page, so the scenario writes 101 key-values under the
   `pilot-page` label and asserts that `get-key-values` and `get-keys` span
   multiple pages via `@nextLink` and end without a continuation. This is
   what makes the recording large (141 entries, about 276 KB).
5. **Snapshots use the descriptor LRO.** `create-snapshot` goes through
   `az/begin`/`az/wait`: the 201 carries `Operation-Location`, the engine polls
   the status monitor and then re-reads the original URI
   (`final-state-via: original-uri`), like every SDK's `begin…` API.
   `get-operation-details` is then called directly. The scenario archives and
   recovers the snapshot with merge-patch and checks that a snapshot keeps a
   key-value deleted after it was taken.
6. **Optimistic concurrency.** Etags are sent quoted in `If-Match` and
   `If-None-Match`. The scenario checks create-only writes and stale writes
   (412), a locked key-value (409), and a conditional read (304). The
   descriptor declares only 200 for `get-key-value`, so 304 surfaces through
   `:throw? false` as an error response with status 304. .NET instead models
   it as a successful "not modified" response; changing that is out of scope.
7. **No Sync-Token policy.** All five SDKs cache `Sync-Token` response headers
   and send them back for read-your-writes consistency across replicas. The
   generic client has no such policy and the pilot does not add one: a single
   replica store passed the full scenario, and revisions (indexed
   asynchronously) are re-listed for a bounded time instead. A reusable
   policy belongs with service customizations, not this pilot. Recorded
   `Sync-Token` headers are opaque consistency tokens, not credentials.
8. **Recording safety needs an ADR 0020 amendment (proposed).** With only the
   mandatory defaults and an additive host sanitizer, playback fails at the
   first conditional write, and could not reach the snapshot LRO: the central
   rules turn the body etag used for `If-Match` into `Sanitized`, the snapshot
   `Operation-Location` into `https://example.com`, and the asserted key and
   name fields into `Sanitized` (see the amendment in ADR 0020). Rather than a
   new named profile in `cloazure.test`, the amendment adds a per-service
   `:remove-sanitizers` option. `cloazure.appconfig.sanitizers` uses it to
   remove `AZSDK2030`, `AZSDK3447`, `AZSDK3490` and `AZSDK3493` and keeps
   those fields only for synthetic `pilot` values on the redacted
   `sanitized-store` host. With it, the same 63 assertions pass in
   live, record and playback runs without changing any assertion; playback
   only expects `Sanitized` for `value`, as ADR 0020 decision 4 requires. The
   sanitizer test checks the committed recording for the store name, the
   synthetic value, non-zero GUIDs, unredacted credentials, unexpected hosts,
   non-synthetic keys or names and non-opaque etags.

## Review questions

1. Approve the per-service `:remove-sanitizers` option and its guardrails in
   the ADR 0020 amendment, with App Configuration removing `AZSDK2030`,
   `AZSDK3447`, `AZSDK3490` and `AZSDK3493` replaced by the allow-lists above?
   Without an exception, the recorded tier cannot replay App Configuration and
   W5.3's playback acceptance is blocked.
2. Accept a 276 KB recording to cover real multi-page listing (decision 4)?
3. Defer a Sync-Token policy beyond the pilot (decision 7)?

## Review progress (2026-12-12)

- Question 1: the user asked for per-service sanitizer configuration instead
  of a named `:app-configuration` profile, with the Key Vault profile moved in
  a follow-up. The amendment was revised accordingly and awaits approval of
  its final wording.
- Question 2: the user accepted the recording size. There is no page-size
  parameter in 2026-04-01 (only the `After` continuation token), so 101 items
  are the minimum for a real second page.
- Question 3: the user agreed to defer the Sync-Token policy.

This ADR stays proposed until the amendment is approved.

[N1]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/appconfiguration/Azure.Data.AppConfiguration/src/ConfigurationClient.cs#L950
[N2]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/appconfiguration/Azure.Data.AppConfiguration/src/SyncTokenPolicy.cs#L14
[N3]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core.TestFramework/src/RecordedTestBase.cs#L123-L148
[J1]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/appconfiguration/azure-data-appconfiguration/src/main/java/com/azure/data/appconfiguration/ConfigurationClient.java#L1350
[J2]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/appconfiguration/azure-data-appconfiguration/src/main/java/com/azure/data/appconfiguration/implementation/SyncTokenPolicy.java#L21
[J3]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/appconfiguration/azure-data-appconfiguration/src/test/java/com/azure/data/appconfiguration/ConfigurationClientTestBase.java#L53-L54
[P1]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/appconfiguration/azure-appconfiguration/azure/appconfiguration/_azure_appconfiguration_client.py#L681
[P2]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/appconfiguration/azure-appconfiguration/azure/appconfiguration/_sync_token.py#L62
[P3]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/appconfiguration/azure-appconfiguration/tests/conftest.py#L98-L105
[P4]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/appconfiguration/azure-appconfiguration/tests/conftest.py#L44-L86
[T1]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/appconfiguration/app-configuration/src/appConfigurationClient.ts#L941
[T2]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/appconfiguration/app-configuration/src/internal/syncTokenPolicy.ts#L24
[T3]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/appconfiguration/app-configuration/test/public/utils/testHelpers.ts#L35-L40
[G1]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/data/azappconfig/client.go#L464
[G2]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/data/azappconfig/internal/synctoken/policy.go#L21
[G3]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/data/azappconfig/utils_test.go#L53-L65
