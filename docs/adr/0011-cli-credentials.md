# ADR 0011: Azure CLI and Azure Developer CLI credentials

- Status: accepted (reviewed by the user on 2026-12-11)
- Date: 2026-12-11
- Sources: [W2.2](https://github.com/jeremymeng/cloazure/issues/21),
  [architecture section 5](../architecture.md), [ADR 0004](0004-pipeline-and-redirects.md),
  [ADR 0006](0006-logging-and-redaction.md), [ADR 0007](0007-service-errors.md),
  [ADR 0009](0009-token-cache-and-bearer-policy.md)

## Context and cross-SDK comparison

The credentials implement core's `TokenCredential`, return futures of
`{:token String :expires-on Instant}`, and leave caching to W2.1.
The six SDKs were compared before choosing the command and process behavior.
Sources below are pinned to the revisions inspected on 2026-12-11.

| SDK | Commands and selection | Validation and Windows execution | Timeout and expiration |
|---|---|---|---|
| [.NET][net-cli], [azd][net-azd] | az: `account get-access-token --output json --resource R`; tenant wins over subscription, never both. azd: `auth token --output json --no-prompt`, repeated `--scope`, `--tenant-id`, base64 `--claims`. | ASCII scope/tenant checks; quoted subscription. Absolute System32 `cmd.exe /d /c`, safe working directory. Additional tenants need opt-in. | 13 seconds, cancellation token. az prefers epoch `expires_on`, falls back to local `expiresOn`; azd parses offset-aware `expiresOn`. |
| [Java][java-client], [process][java-base] | Same resource conversion and azd flags as .NET, but sends az tenant and subscription together. | Scope and tenant allow-lists; `cmd.exe /c`, System32 working directory. Subscription validation was not established in this comparison. | 10 seconds configured; source reads output before timed wait, so a hung reader can defeat it. Epoch/local fallback for az; azd interpreted as UTC. |
| [Python az][py-cli], [azd][py-azd] | Same commands; az sends tenant and subscription together. | ASCII scope/tenant/subscription checks. argv-based subprocess, resolves `az.cmd` on Windows, safe working directory, null stdin. | 10 seconds via subprocess timeout. Epoch/local fallback for az; strict UTC azd timestamp. |
| [JS az][js-cli], [azd][js-azd] | Same commands; az sends tenant and subscription together. | ASCII checks for all three inputs. `execFile`, hardened batch-file handling via core-process, safe working directory. | Optional process timeout, no default. Epoch/local fallback for az; JS Date for azd. |
| [Go az][go-cli], [azd][go-azd], [runner][go-run] | Same commands (`-o json`); exactly one az scope; sends tenant and subscription together. | ASCII checks for scopes/tenant/subscription, quotes subscription. Windows `cmd.exe /c`, SystemRoot working directory. | 10 seconds if context has no deadline; kills on cancellation, bounded inherited-pipe wait. Epoch/local fallback for az; UTC azd timestamp. |
| [Rust az][rust-cli], [azd][rust-azd], [runner][rust-run] | az uses `--scope`, not resource conversion; azd uses repeated scopes and `--no-prompt`. Tenant/subscription options; per-request tenant/claims not used. | Scope/tenant/subscription allow-lists (Unicode alphanumerics also allowed). `cmd /C`, changes to SystemRoot. | No built-in process timeout in inspected executors. Requires az `expires_on`; RFC3339 azd `expiresOn`. |

Common scope allow-list: ASCII letters/digits plus `-_.:/`.
Tenant: letters/digits plus `.-`. Subscription: letters/digits plus `-_. `
(space). The .NET/Java/Python/JS/Go az path strips a terminal `/.default`
and passes the remaining resource; azd keeps the scopes unchanged.

Missing executables and a normal "run az login"/"azd auth login" diagnostic
are credential-unavailable in .NET, Java, Python and JS. .NET and Python avoid
classifying an AADSTS failure as merely signed out. Go normally treats other
failures as authentication failures (unavailable within DAC); Rust has a
single credential-error kind; JS broadly uses unavailable.
Go and Rust extract azd JSON stderr, including `{"error":...}` and older
`{"type":"consoleMessage","data":{"message":...}}` shapes.

The comparison did not establish reliable kill-on-cancel behavior for every
SDK, nor all builders' validation paths. Cloazure's process-tree behavior is
therefore tested directly rather than inferred from another implementation.

## Decisions

1. **API and ownership.** `cloazure.identity.cli/azure-cli-credential` and
   `cloazure.identity.azd/azure-developer-cli-credential` accept an optional
   options map. These are plain, uncached credentials. The first constructor
   preserves the name resolved by W2.1's bearer-policy live test. Shared
   implementation stays in `cli.clj`, within W2.2's owned paths; `azd.clj`
   is a small adapter. No facade changes or new dependencies.
2. **Commands.** Follow the five-SDK resource-conversion majority for az,
   accepting exactly one scope. azd accepts multiple `--scope` flags,
   `--tenant-id`, base64 `--claims` and `--no-prompt`. az claims fail with
   `unsupported`, explaining that an interactive `az login --claims-challenge`
   or another credential is required. No login is ever started by the SDK.
3. **Tenant/subscription conflict.** Support `:subscription` (name or ID) for
   az only. Reject an effective tenant plus subscription with `incorrect`,
   including a per-request tenant combined with a configured subscription.
   The installed Azure CLI rejected the two flags together in a live check.
   Unlike .NET, do not silently prefer tenant; unlike the other SDKs, do not
   forward a combination the CLI rejects. The live tests exercise the two
   selectors separately.
4. **Validation and tenant boundaries.** Use the ASCII allow-lists above,
   reject empty values and leading `-` (no flag injection), before spawning.
   A configured tenant may be overridden only if explicitly listed in
   `:additionally-allowed-tenants`, or that list contains `"*"`.
   With no configured tenant, a validated request tenant is allowed.
   This follows the mainstream additional-tenant model without changing core.
5. **Process lifetime.** Default `:process-timeout-ms` is **10000**
   (Python/Go/Java), configurable to a positive integer. No Unix shell;
   Windows uses absolute System32 `cmd.exe /d /c` for batch-file support.
   Only fixed executables and validated arguments reach the shell.
   cwd is System32 or `/bin`, stdin is closed, color is disabled. Read stdout
   and stderr concurrently with separate 1 MiB limits. A daemon executor
   keeps blocking I/O off the caller and future-completion pool.
   Kill descendants before the parent on cancellation or timeout, including
   Windows's cmd/az child relationship.

   The built-in runner creates its daemon worker pool and deadline scheduler
   lazily. Both CLI credential constructors accept a caller-owned
   `:executor` for the process task; the pipe readers stay on the SDK's
   worker pool so they can drain both streams even with a single-threaded
   caller executor. On JDK 21+, applications can pass an executor created by
   `Executors/newVirtualThreadPerTaskExecutor` and close it after pending
   requests finish. The SDK keeps the same default on JDK 17 and 21: the
   factory is unavailable on JDK 17, and the existing opt-in avoids SDK-side
   reflection or a runtime-specific implementation with no demonstrated
   benefit for CLI token acquisition.
6. **Cancellation boundary.** Cancelling the returned credential future kills
   that invocation. A direct request may additionally carry a cancel token at
   `[:cloazure/ctx :cancel]`, following ADR 0004's existing context convention;
   no protocol signature or core file changes. Timeouts use `unavailable`;
   caller cancellation keeps its anomaly reason (normally `interrupted`).
   W2.1 intentionally does **not** forward individual caller cancellation
   through its shared cache (accepted ADR 0009). Consequently cancelling a
   pipeline call stops its wait, not the shared CLI process; that process
   remains bounded by this credential's own timeout.
7. **Expiry.** Prefer az `expires_on` (integer or decimal integer string, UTC
   epoch seconds), even when a local fallback is present. Otherwise parse
   `expiresOn` in the JVM default zone with optional fractional seconds, as
   the legacy CLI does. This fallback inherits local DST ambiguity; upgrading
   the CLI avoids it. azd `expiresOn` uses RFC3339 with offsets/fractions.
   Missing/invalid token or expiration and already-expired tokens fail with
   `fault`; there is no invented expiration or refresh time.
8. **Errors and secrets.** Never log subprocess output or retain it in
   exceptions, causes, suppressed exceptions or ex-data. Parse stderr into
   **static actionable messages**, optionally preserving only `AADSTS` plus
   digits. Missing executable and ordinary signed-out diagnostics are
   `unavailable`; other nonzero exits are `forbidden`; malformed output is
   `fault`; invalid arguments are `incorrect`. This is intentionally stricter
   than SDKs that redact then include arbitrary stderr: an unexpected token
   format must not leak via a parser exception or diagnostic. Both azd JSON
   stderr shapes above and plain text are recognized. Users should run CLI
   diagnostics themselves if the safe summary is insufficient.

## Verification and live configuration

Fake process runners exercise commands, validation, tenant opt-in, expiry,
claims, stderr classification and secret-free failures. Local child-JVM
tests cover working directory, color-disabling environment variables, closed
stdin, concurrent pipe draining, missing executables, timeout and cancellation
(through cmd on Windows, checking the child's process handle).
The injectable `:process-runner` receives
`{:command :directory :timeout-ms :cancel}` and returns a future of
`{:exit integer :out String :err String}`; a custom runner must honor the
deadline and cancellation contract.

Explicit `^:live` tests get ARM tokens using optional `AZURE_TENANT_ID` and
`AZURE_SUBSCRIPTION_ID` environment values, separately. Set
`CLOAZURE_AZD_LIVE=true` only when azd is installed and signed in; otherwise
that test is reported pending, not passed. W2.1's existing live test also
becomes runnable and lists subscriptions through its bearer policy.
Assertions inspect only booleans, so they cannot dump a token on failure.
No subscription identifiers, account identities or tokens are committed.

## Review outcome

On 2026-12-11, the user accepted ADR 0011 as written, with no changes to
the implementation:

1. Keep uncached constructors and the documented CLI commands and claims behavior.
2. Reject combined tenant and subscription selection for Azure CLI.
3. Validate arguments and require opt-in to override a configured tenant.
4. Default to a 10-second process timeout and kill the process tree on direct
   cancellation or timeout. Keep W2.1's shared-cache cancellation boundary.
5. Prefer Azure CLI's epoch expiration with the legacy local-time fallback;
   parse Azure Developer CLI expiration as RFC3339.
6. Return static, actionable diagnostics without exposing raw CLI output.

[net-cli]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/Credentials/AzureCliCredential.cs
[net-azd]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/Credentials/AzureDeveloperCliCredential.cs
[java-client]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/identity/azure-identity/src/main/java/com/azure/identity/implementation/IdentityClient.java
[java-base]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/identity/azure-identity/src/main/java/com/azure/identity/implementation/IdentityClientBase.java
[py-cli]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/azure_cli.py
[py-azd]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/azd_cli.py
[js-cli]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/credentials/azureCliCredential.ts
[js-azd]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/credentials/azureDeveloperCliCredential.ts
[go-cli]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/azure_cli_credential.go
[go-azd]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/azure_developer_cli_credential.go
[go-run]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/developer_credential_util.go
[rust-cli]: https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/identity/azure_identity/src/azure_cli_credential.rs
[rust-azd]: https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/identity/azure_identity/src/azure_developer_cli_credential.rs
[rust-run]: https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/identity/azure_identity/src/process/mod.rs
