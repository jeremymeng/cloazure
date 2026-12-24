# ADR 0020: Test-proxy integration and recording safety

- Status: accepted (reviewed by the user on 2026-12-12; see "Review outcome")
- Date: 2026-12-12
- Work item: [W5.1](https://github.com/jeremymeng/cloazure/issues/37)
- Contracts: [ADR 0004](0004-pipeline-and-redirects.md),
  [architecture section 10](../architecture.md#10-testing-strategy--live-first)

## Context

Recorded service tests need a real Azure SDK test-proxy rather than a local
HTTP mock masquerading as playback. This item delivers infrastructure only.
Its acceptance is a record/replay round trip against a local HTTP server, not
proof that a service client works against Azure. W5.2-W5.4 own those live
tests; W5.5 owns H3/OIDC nightly automation. No cloud resources or credentials
are introduced here.

Main and open PR files were checked before choosing this number: ADR 0017 is
the accepted W6.3 core.async decision; PR #75 uses 0018 for W2.5 and PR #74
uses 0019 for W3.4. None is modified.

## Pinned comparisons

Inspected source snapshots (not moving default-branch links):

| SDK / source | Integration approach |
|---|---|
| [.NET TestFramework](https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core.TestFramework/README.md#recorded-tests) | NUnit recorded fixtures support live/record/playback; the framework starts the out-of-process proxy and instruments clients. Sanitization and matching are customizable. |
| [Java azure-core-test](https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core-test/README.md) | TestProxyTestBase owns lifecycle; InterceptorManager tracks sessions, with a record policy and a playback HTTP client. Can reuse an existing proxy or install locally. |
| [Python testing guide](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/doc/dev/tests.md#start-the-test-proxy-server) | A session-scoped pytest fixture starts the proxy; recorded_by_proxy wraps individual tests and client creation instruments traffic. AZURE_TEST_RUN_LIVE and AZURE_SKIP_LIVE_RECORDING select behavior; playback is the default. |
| [JS recorder](https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/test-utils/recorder/README.md) | Recorder.start/stop and configureClientOptions install a routing policy; TEST_MODE selects record/playback/live. Test-created secrets require sanitization. Asset sync is a separate workflow. |
| [Go recording](https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/internal/recording/README.md) | TestMain starts/stops a proxy; each test starts/stops its recording. AZURE_RECORD_MODE selects three modes; a policy uses ReplaceAuthority. Sanitizer helpers configure the proxy. |
| [Rust azure_core_test](https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core_test/README.md) | A recorded test attribute supplies context and Recording; instrument hooks client options into the proxy. AZURE_TEST_MODE defaults to playback; Recording provides sanitizers, test variables, and deterministic random data. |

The common wire protocol, lifecycle, sanitizer scoping, and tool installation
are documented in the pinned
[test-proxy README](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/test-proxy/Azure.Sdk.Tools.TestProxy/README.md).
The chosen package version is that snapshot's
[official target version](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/eng/common/testproxy/target_version.txt):
`1.0.0-dev.20260521.2`.

## Decisions

### 1. Explicit, private dotnet installation; owned process lifecycle

Offer `install-proxy!` using the pinned dotnet tool, not an implicit global
install or Docker dependency. Normal startup only locates a supplied/env/private/
PATH executable and reports missing software. .NET 10 is required for tool
installation/execution; Clojure consumers remain JDK 17+.

Bind a loopback-only OS-assigned HTTP port, parse the announced address, and
probe readiness with bounded startup/admin waits. Drain output without
persisting potentially sensitive logs. Stop only the process this fixture
created, including on exceptions. The test owns its storage root. No TLS
certificate bypass is enabled: HTTPS from the proxy to Azure stays validated.
Local HTTP between JVM and proxy avoids developer certificate setup, at the
cost of requiring a trusted local machine/process environment.

### 2. Clojure middleware at the final before-transport slot

Use the ADR 0004 middleware and policy entry shape unchanged. Install after
auth/logging on every attempt; rewrite only the origin, drop stale Host and
recording headers, and attach upstream origin, recording ID, and mode headers.
Preserve raw escaped path/query and the separate query map, body, and context
(especially cancellation). Return the next future unchanged. No alternate
transport or changes to identity, async, descriptor, or observability modules.

Use `CLOAZURE_TEST_MODE=record|playback|live`, default playback, reject typos.
Live mode is transparent and requires no proxy. Each started recording gets
its own sanitizer configuration; no global reset or shared matcher changes.
An exception discards a recording. Assertion failures that do not throw
require test-run review; the framework must not silently treat them as success.

### 3. Mandatory conservative defaults plus declared opaque literals

Keep proxy defaults, add explicit credential/cookie header sanitizers, GUID
and vault host redaction across URI/headers/text, credential query/form
redaction, and JSON token/secret/value/vault-name field redaction. Default
`value` sanitization intentionally sacrifices non-secret string and numeric
values for safety. JSON booleans remain typed so results such as Key Vault
signature verification replay correctly. Additional sanitizers are additive
and recording-scoped.

For arbitrary test-created secret literals and resource names use `:secrets`.
Replace raw, JSON-escaped, and URL/form-encoded representations with a stable
placeholder during recording and playback. Do not persist variables or include
proxy error response bodies in exceptions. Setup must complete before exposing
the session; sanitizer setup failure discards it.

This is not automatic classification of arbitrary data. Binary/compressed
bodies and arbitrary repeated custom headers need service-specific sanitizer
configuration or must not be recorded. Never pass real secrets as test data.
Review generated files before committing; do not hand-edit recordings.
These limits follow the proxy's
[general literal sanitizer](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/test-proxy/Azure.Sdk.Tools.TestProxy/Sanitizers/GeneralStringSanitizer.cs)
and [JSON key sanitizer](https://github.com/Azure/azure-sdk-tools/blob/6fefca4868935b2c4b4ef90b91d784f5286acb50/tools/test-proxy/Azure.Sdk.Tools.TestProxy/Sanitizers/BodyKeySanitizer.cs),
not a blanket DLP guarantee.

### 4. Local acceptance now, Azure live acceptance in the pilot items

Use a real proxy integration test: record synthetic traffic against a local
HTTP server, inspect saved JSON for tokens/subscription IDs/vault names/secret
values, stop the upstream server, and replay the response. Also cover discard,
middleware transparency, cancellation context, invalid modes/paths, and
exception-safe process/session cleanup. Temporary recordings do not become
checked-in service recordings. Integration tests opt into the existing
`:integration` tier and require the executable.

No asset-sync repository, live credential plumbing, cloud deployment, or CI
nightly workflow is added. No new JVM dependency is needed: reuse core JSON
and JDK process/HTTP APIs. Future pilot tests must still pass their real Azure
live gates; a local round trip is only this infrastructure item's acceptance.

## Review outcome (2026-12-12)

The user accepted this ADR as written, with no changes:

1. Explicit, private installation of the pinned proxy `1.0.0-dev.20260521.2`:
   accepted.
2. Final `:before-transport` placement of the recording middleware: accepted.
3. Loopback-only HTTP trust boundary to the proxy: accepted.
4. Conservative sanitization of scalar `value` fields: accepted.
5. Opaque/binary payloads and arbitrary repeated custom headers requiring
   declared literals or service-specific sanitizers: accepted.

## Amendment (2026-12-12): Key Vault secret IDs

Approved for W5.2 ([#38](https://github.com/jeremymeng/cloazure/issues/38)).
Key Vault response IDs carry the version used in later requests. Test-proxy's
central `AZSDK3430` replaces every `$..id` with the same string, making
versioned reads and listing impossible to replay. Azure's
[JavaScript][kv-js] and [Python][kv-py] tests both remove this rule for Key
Vault and sanitize the hostname separately.

(The profile was later replaced by per-service options; see the last amendment.)

The explicit `:sanitizer-profile :key-vault-secrets` installs a replacement
`$..id` sanitizer after the mandatory defaults. It preserves only IDs under
`https://sanitized-vault.vault.azure.net` (optionally port 443) for synthetic
`pilot-` secret names, with an optional 32-hex version, and redacts other IDs.
Setup then removes only `AZSDK3430` for that recording ID and requires the
proxy to confirm the removal. If setup fails, discard the session before it can
receive test traffic. Apply the same profile to record and playback. All
other defaults and ordinary sessions are unchanged; there is no general
sanitizer removal option.

[kv-js]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/keyvault/keyvault-secrets/test/public/utils/testAuthentication.ts#L25-L60
[kv-py]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/keyvault/azure-keyvault-secrets/tests/conftest.py#L45-L63

## Amendment (2026-12-12): per-service sanitizer removal

Approved for W5.3 ([#39](https://github.com/jeremymeng/cloazure/issues/39));
see [ADR 0029](0029-appconfig-pilot.md) for the evidence.
In review, the user chose per-service configuration over adding a named
profile to `cloazure.test` for each service. This replaces the Key Vault
amendment's "there is no general sanitizer removal option".

`start-recording!` accepts `:remove-sanitizers ["AZSDKnnnn" ...]`. After the
mandatory defaults, the declared secrets and the session's `:sanitizers` are
installed, setup removes exactly those central IDs for that recording ID and
requires the proxy to confirm every one; otherwise the session is discarded
before it receives traffic. Values that are not a sequence of `AZSDK` plus four
digits are rejected, even in live mode. Each service declares its options in
its own test code and uses them for both record and playback. This matches the
other SDKs, where each package's tests remove central sanitizers themselves
([.NET][ac-net], [JS][ac-js], [Python][ac-py], [Java][ac-java], [Go][ac-go]).

Guardrails:

- The upstream defaults remain the baseline. Every removed ID must be
  justified in the service's ADR, with the narrower replacement sanitizers
  that keep only synthetic values.
- A service that removes any central sanitizer must commit a sanitizer test
  that scans its recordings for the service's resource names, synthetic
  secrets, non-zero GUIDs, credentials and any value the removed rules
  would have redacted.
- Ordinary sessions and all other defaults are unchanged. JSON `value`, IDs,
  GUIDs and credentials stay redacted unless an approved ADR says otherwise.

The Key Vault replacement moved to these options in
[#94](https://github.com/jeremymeng/cloazure/issues/94); see the follow-up
below.

### First use: App Configuration

Four central rules break App Configuration playback: `AZSDK2030` replaces the
snapshot `Operation-Location` with `https://example.com`, so the LRO engine
polls a URL that was never recorded; `AZSDK3490` (`$..etag`) turns the etag
sent in `If-Match` into `Sanitized`, so the first conditional write no longer
matches; `AZSDK3447` (`$.key`) and `AZSDK3493` (`$..name`) erase the
key-value, key, label and snapshot names the scenario asserts. The .NET test
framework and the JS, Python, Java and Go App Configuration tests all remove
some or all of these (links above).

`cloazure.appconfig.sanitizers/recording-options` removes those four IDs.
It first redacts `*.azconfig.io` hosts to `sanitized-store`, then installs
narrower replacements:

- `Operation-Location` is kept only as
  `https://sanitized-store.azconfig.io/operations?snapshot=pilot-…&api-version=…`;
  anything else becomes `Sanitized`;
- `$.key` is kept only for `pilot/…` keys, `$..name` only for `pilot…` names,
  and `$..etag` only for 1–64 character `[A-Za-z0-9_-]` tokens.
[ac-net]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core.TestFramework/src/RecordedTestBase.cs#L123-L148
[ac-js]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/appconfiguration/app-configuration/test/public/utils/testHelpers.ts#L35-L40
[ac-py]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/appconfiguration/azure-appconfiguration/tests/conftest.py#L98-L105
[ac-java]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/appconfiguration/azure-data-appconfiguration/src/test/java/com/azure/data/appconfiguration/ConfigurationClientTestBase.java#L53-L54
[ac-go]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/data/azappconfig/utils_test.go#L53-L65

## Amendment (2026-12-12): Key Vault per-service options and typed builders

Chosen by the user in review of [#91](https://github.com/jeremymeng/cloazure/pull/91); implemented for [#94](https://github.com/jeremymeng/cloazure/issues/94).
`:sanitizer-profile` is removed from `cloazure.test`. The Key Vault Secrets
pilot declares the same replacement in its own test code
(`cloazure.keyvault-secrets.sanitizers`) as `:sanitizers` plus
`:remove-sanitizers ["AZSDK3430"]`, with the same `$..id` allow-list,
installation order and confirmed removal, so its committed recording replays
unchanged. `cloazure.test` exposes typed builders for the proxy sanitizer
types service tests need (general regex, header regex, body key, general
string and header removal) plus `allow-only-regex`. They validate their
kebab-case options and reject unknown keys, so services no longer construct
raw `{:Name :Body}` descriptors or duplicate helpers.