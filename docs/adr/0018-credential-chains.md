# ADR 0018: Credential chains and default-credential

- Status: accepted (reviewed by the user on 2026-12-12)
- Date: 2026-12-12
- Sources: [W2.5](https://github.com/jeremymeng/cloazure/issues/24),
  [W2.4](https://github.com/jeremymeng/cloazure/issues/23),
  [architecture section 5](../architecture.md), [ADR 0009](0009-token-cache-and-bearer-policy.md),
  [ADR 0010](0010-managed-identity.md), [ADR 0011](0011-cli-credentials.md),
  [ADR 0012](0012-identity-java-bridge.md)

## Context

W2.5 adds `chained-credential`, `default-credential` and the
`cloazure.identity` facade. The plan defines credential-unavailable as an
anomaly category plus a `:cloazure/credential-unavailable true` marker: it
moves on to the next credential, while other failures stop the chain.
Architecture section 5 orders `default` as workload-identity →
managed-identity → azure-cli → azure-developer-cli. Workload identity (W2.4)
is blocked on H3, and the user chose to ship W2.5 first, leaving a slot.

### Cross-SDK comparison

Sources are pinned to the revisions used by ADRs 0010 and 0011
(inspected 2026-12-12). "Inferred" means read from code structure, not run.

| | .NET [N1] [N2] | Java [J1] [J2] | Python [P1] [P2] | JS [S1] [S2] | Go [G1] [G2] | Rust [R1] |
|---|---|---|---|---|---|---|
| Default order (subset we ship) | Env, WI, MI, …, CLI, …, azd | Env, WI, MI, …, CLI, …, azd | Env, WI, MI, …, CLI, …, azd | Env, WI, MI, …, CLI, …, azd | Env, WI, MI, CLI, azd, PS | no default; `DeveloperToolsCredential` = CLI, azd |
| Continues on | `CredentialUnavailableException` only | same | `CredentialUnavailableError` only | unavailable or `AuthenticationRequiredError` | `credentialUnavailable` errors only | every error |
| Other errors | wrapped, stop | wrapped, stop | stop, aggregated | rethrown, stop | stop, aggregated | n/a |
| CLI/azd failures in default | all → unavailable (claims challenge excepted) [N3] | all → unavailable [J3] | all → unavailable [P3] | always unavailable [S3] | all → unavailable [G3] | all continue |
| MI in default | probe miss, 400, timeouts → unavailable [N4] | probe miss, "unavailable" MSAL errors [J4] | probe miss, 400 [P4] | everything → unavailable [S4] | 400 (system-assigned), probe miss [G4] | n/a |
| Aggregate error | `CredentialUnavailableException`, "… failed to retrieve a token from the included credentials." + `- <msg>` lines, inner `AggregateException` | `CredentialUnavailableException`, concatenated messages, no causes | `ClientAuthenticationError`, "Attempted credentials:\n\t<Cred>: <err>", text only | `AggregateAuthenticationError` with `.errors` | "failed to acquire a token.\nAttempted credentials:\n\t<cred>: <msg>"; type follows last error | text of every error |
| Plain chain remembers success | no | no (flag) | no | no | yes unless `RetrySources` | yes |
| Default remembers success | yes [N5] | yes [J5] | yes [P5] | no | yes | yes |
| IMDS probe | chained only, 1s, not retried; any HTTP answer = reachable, probed once | chained only, 1s, one attempt | chained, 1s, 0 retries, remembered | default MI, 1s, no retries | default only, 1s, no retries, cleared after an answer | not verified |
| `AZURE_TOKEN_CREDENTIALS` (dev/prod/name) | yes | yes | yes | yes | yes | not found |
| WI configured but failing | stops (inferred) | stops (inferred) | stops (inferred) | stops (inferred) | stops (inferred) | n/a |

No SDK warns about unmarked failures; marking is per credential. JS's
default MI also uses the workload client ID when `AZURE_FEDERATED_TOKEN_FILE`
is set [S5], so AKS behavior relies on workload identity being first.

## Decisions

1. **Continue only on the marker.** `credential-unavailable?` requires
   category `unavailable` **and** `:cloazure/credential-unavailable true`.
   The category alone also describes transient network failures (ADR 0002),
   which must stop a chain, as in every SDK except Rust. Any other failure,
   including an ex-info without a category or a non-ex-info exception, stops.
2. **Align existing credentials.** Add the marker where a credential is not
   usable in this environment, leaving other categories unchanged:
   - Azure CLI / azd (ADR 0011): executable missing (including a process that
     cannot start) and the signed-out diagnostics. Timeouts stay unmarked.
   - Managed identity (ADR 0010): no probe response, IMDS 400/404 after
     retries (no assigned identity), and an incomplete source environment.
     Only two static messages survive sanitizing, so transport text cannot
     leak through the marker path.
   - The Java bridge (ADR 0012) already marks Java unavailable exceptions.
   The CLI and azd constructors gain `toString` (no options are printed).
3. **Chain semantics.** `chained-credential` takes a nonempty sequence of
   credentials and tries them in order, passing each the unchanged request
   (including `[:cloazure/ctx :cancel]`). Cancellation, or cancelling the
   returned future, stops the chain and cancels the pending credential's
   future. No retries, timeouts, caching or logging are added; wrap a chain
   in core's token cache/bearer policy (ADR 0009, whose shared-cache
   cancellation boundary is unchanged).
4. **Aggregated errors (Go/Python shape).** On failure, the ex-info lists every
   attempt as `:cloazure/credential-errors [{:credential :category :message
   :status?}]` and in the message:
   `"<chain> failed: no credential was available.\nAttempted credentials:\n  <name>: <message>"`,
   or `"<chain> stopped: <name> failed with an error that is not credential-unavailable."`
   followed by the same list. An exhausted chain is itself marked
   credential-unavailable, so chains nest (as .NET/Java/Go). A stopped chain
   takes the stopping credential's category and HTTP status. Causes and other
   ex-data are dropped (ADRs 0006/0011/0012); a non-ex-info exception is
   summarized as `fault` with only its class name. Names come from the
   `cloazure.core.credential/NamedCredential` protocol (including
   metadata implementations), otherwise `credential-<index>`.
5. **Remembering success.** `chained-credential` re-walks the list each call
   by default (.NET/Java/Python/JS); `{:sticky? true}` opts in to Go's
   behavior. `default-credential` is sticky (.NET/Java/Python/Go/Rust): after
   the first token, only that credential is called, and its later failures
   are reported without trying others. A race on the first call keeps the
   first winner.
6. **`default-credential` order and conversions.**
   1. `workload-identity`: reserved slot (decision 7).
   2. `managed-identity` with `:probe-imds? true` (ADR 0010's 1s no-retry
      probe). The probe now stops once IMDS answers with any HTTP response,
      as in .NET/Python/Go. Without an explicit selector, `AZURE_CLIENT_ID`
      selects a user-assigned identity (all five SDKs). Unsupported requests
      (claims, tenant overrides, an Arc identity that can't be verified) and
      an unsupported or incomplete MI environment become credential-unavailable,
      so developer credentials can serve them. Other MI failures, such as a
      403 or exhausted 5xx retries after IMDS answered, stop the chain.
   3. `azure-cli` and 4. `azure-developer-cli`: every failure except
      cancellation becomes credential-unavailable (.NET/Java/Python/Go). Unlike
      .NET, a CLI claims rejection continues to azd, which supports claims.
   Options: `:tenant-id`, `:additionally-allowed-tenants`, `:process-timeout-ms`
   for both CLIs; `:managed-identity` (MI options); `:http-client`;
   `:environment` (a snapshot; defaults to `System/getenv`). Invalid options
   fail at construction. `AZURE_TOKEN_CREDENTIALS`, the environment credential
   and the other developer credentials are deferred (architecture section 5).
7. **Workload identity slot and guard (until W2.4).** The first entry is a
   placeholder. If `AZURE_FEDERATED_TOKEN_FILE` is unset or blank, it is
   credential-unavailable ("not configured"), matching how SDKs treat an
   unconfigured workload identity. If set, it **stops** the chain with
   `unsupported` (not credential-unavailable) and a message that workload
   identity isn't supported yet, naming the variable but not its path.
   Otherwise, on AKS, the IMDS probe could succeed and managed identity would
   silently authenticate as the node's identity instead of the pod's. Failing
   at `get-token` rather than at construction keeps the chain's shape and
   error aggregation as they will be once W2.4 fills the slot. W2.4 replaces
   the placeholder in `cloazure.identity.default` and removes the guard.
8. **Facade.** `cloazure.identity` exposes `default-credential`,
   `chained-credential`, `azure-cli-credential`,
   `azure-developer-cli-credential`, `managed-identity-credential` and
   `credential-unavailable?`, delegating to the implementation namespaces.
   It doesn't load the optional identity-java module.

## Verification

Unit tests with fake credentials cover ordering, continue/stop rules for
each failure kind, aggregated messages and data, nesting, secret-free
summaries, stickiness, cancellation and construction errors. Default-chain
tests use core's scripted transport and fake CLI runners: probe miss →
signed-out az → azd; IMDS 400 → az; MI success with a single probe;
MI 403 stops; claims reach azd; exhaustion lists all four; the
`AZURE_FEDERATED_TOKEN_FILE` guard makes no HTTP or process call;
`AZURE_CLIENT_ID` and explicit selectors. A `^:live` test lists ARM
subscriptions through the bearer-token policy with `default-credential`,
falling back to a signed-in Azure CLI; the tenant comes from the environment.

## Review outcome

On 2026-12-12, the user accepted ADR 0018 as written, including all six
choices below, with no changes to the implementation:

1. Default converts MI `unsupported` (claims/tenant/unverified Arc identity)
   to credential-unavailable.
2. All CLI failures continue in default, including claims (differs from .NET).
3. Guard is a stopping `unsupported` failure at `get-token`, not a
   construction error.
4. `chained-credential` is non-sticky by default with `:sticky?` opt-in.
5. Aggregated errors keep messages and statuses but no causes.
6. IMDS 400/404 continues even for a user-assigned selector (Go stops there).

[N1]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/Credentials/ChainedTokenCredential.cs#L103-L136
[N2]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/DefaultAzureCredentialFactory.cs#L104-L163
[N3]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/Credentials/AzureCliCredential.cs#L141-L206
[N4]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/ImdsManagedIdentityProbeSource.cs#L112-L190
[N5]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/Credentials/DefaultAzureCredential.cs#L166-L231
[J1]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/identity/azure-identity/src/main/java/com/azure/identity/ChainedTokenCredential.java#L99-L190
[J2]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/identity/azure-identity/src/main/java/com/azure/identity/DefaultAzureCredentialBuilder.java#L324-L394
[J3]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/identity/azure-identity/src/main/java/com/azure/identity/AzureCliCredential.java#L91-L112
[J4]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/identity/azure-identity/src/main/java/com/azure/identity/implementation/IdentityClient.java#L965-L993
[J5]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/identity/azure-identity/src/main/java/com/azure/identity/DefaultAzureCredential.java#L92-L100
[P1]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/chained.py#L111-L159
[P2]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/default.py#L263-L313
[P3]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/azure_cli.py#L195-L203
[P4]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/imds.py#L107-L151
[P5]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/default.py#L338-L382
[S1]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/credentials/chainedTokenCredential.ts#L65-L113
[S2]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/credentials/defaultAzureCredential.ts#L115-L183
[S3]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/credentials/azureCliCredential.ts#L217-L226
[S4]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/credentials/managedIdentityCredential/index.ts#L253-L311
[S5]: https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/credentials/defaultAzureCredentialFunctions.ts#L57-L113
[G1]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/chained_token_credential.go#L68-L143
[G2]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/default_azure_credential.go#L62-L257
[G3]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/developer_credential_util.go#L71-L79
[G4]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/managed_identity_client.go#L204-L259
[R1]: https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/identity/azure_identity/src/developer_tools_credential.rs#L37-L143
