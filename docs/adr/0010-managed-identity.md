# ADR 0010: Managed identity sources and safe token acquisition

- Status: accepted (reviewed by the user on 2026-12-11)
- Date: 2026-12-11
- Work item: [W2.3](https://github.com/jeremymeng/cloazure/issues/22)
- Contracts: architecture section 5, ADRs 0004-0007

## Context and cross-SDK comparison

The credential must implement core's TokenCredential without a token cache.
The source-specific HTTP flow must preserve cancellation and overall deadlines,
including Azure Arc's challenge-file read and second HTTP request. Live
verification needs an Azure VM, App Service, or Arc host; an Azure subscription
alone is insufficient.

The following comparison concerns these three sources, not every managed
identity environment. Sources were read on 2026-12-11 at the revisions linked
below. Several Azure SDKs now delegate acquisition to MSAL; their wrapper and
MSAL policies can both participate.

| SDK | Detection among supported sources | IMDS reachability/retries | Arc / refresh differences |
|---|---|---|---|
| .NET / MSAL.NET | App Service, Arc, IMDS; Arc can also use an installed-agent file | Chained credential probes without Metadata, initially 1s; MSAL retries 404/408/410/429/all 5xx, normally 3 retries; 410 gets 7 retries 10s apart | Validates agent token directory, `.key`, <=4096 bytes; user-assigned selectors require echoed identity verification. Refresh derivation was not traced. |
| Java / MSAL4J | App Service, Arc from environment, IMDS | MSAL has IMDS-specific 404/410/429 retries, with slow 10s retries for 410; wrapper probe behavior and exact retry counts were not traced | Challenge validation checks a directory prefix (we instead require exact canonical parent); verifies echoed user-assigned identity; derives halfway refresh for lifetime >2h |
| Python | App Service, Arc from environment, IMDS | Chained IMDS probe uses 1s and no retries; 5 IMDS retries for 404/410/429/5xx, larger backoff for 410 | Exact directory, `.key`, <=4096 bytes, echoed identity verification; passes MSAL's `refresh_on` through (its derivation was not traced) |
| JS / MSAL Node | App Service, Arc, IMDS; installed-agent Arc fallback | Optional chain probe: 1s, no retries; MSAL IMDS: 3 exponential retries, 410: 7 x 10s; Azure wrapper also adds 404/410 retry behavior | Directory/extension/4096-byte checks, echoed identity verification; derives halfway refresh for lifetime >2h |
| Go / MSAL Go | App Service, Arc, IMDS; installed-agent Arc fallback | Default-chain probe: 1s, no retries; Azure wrapper: 6 retries for 404/410/429/5xx with 2s base and 25s cap | Exact directory/extension/4096-byte checks, echoed identity verification; derives halfway refresh for lifetime >2h |
| Rust | App Service, Arc, IMDS; installed-agent Arc fallback | No separate probe; 6 retries, 1340ms initial delay, 72s elapsed limit; 404/410/429 and broad 5xx list | Canonicalizes token directory/file; `.key`, <=4096 bytes. Rejects Arc user-assigned identities and App Service resource-id selectors. Cache refresh derivation was not traced. |

Five implementations use App Service `2019-08-01`, Arc `2020-06-01`, IMDS
`2018-02-01`. Rust uses `2021-02-01` for Arc and `2019-08-01` for IMDS.
Selectors are `client_id`, `object_id`, and `msi_res_id` for IMDS/Arc;
App Service uses `mi_res_id` for the resource ID. App Service also documents
`principal_id`, with `object_id` as its alias. Using the latter matches MSAL
and avoids a source-specific spelling for object IDs.

### Source references

- .NET: [credential/probe wrapper](https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/ImdsManagedIdentityProbeSource.cs);
  MSAL.NET [detection](https://github.com/AzureAD/microsoft-authentication-library-for-dotnet/blob/6889c674c0f9afe7650cccb5899b07edcd2d06a0/src/client/Microsoft.Identity.Client/ManagedIdentity/ManagedIdentityClient.cs),
  [Arc and identity verification](https://github.com/AzureAD/microsoft-authentication-library-for-dotnet/blob/6889c674c0f9afe7650cccb5899b07edcd2d06a0/src/client/Microsoft.Identity.Client/ManagedIdentity/AzureArcManagedIdentitySource.cs),
  [IMDS retry](https://github.com/AzureAD/microsoft-authentication-library-for-dotnet/blob/6889c674c0f9afe7650cccb5899b07edcd2d06a0/src/client/Microsoft.Identity.Client/Http/Retry/ImdsRetryPolicy.cs).
- Java/MSAL4J: [detection](https://github.com/AzureAD/microsoft-authentication-library-for-java/blob/56bd9e9dc74e93941c85cdb49e88390eec2f311f/msal4j-sdk/src/main/java/com/microsoft/aad/msal4j/ManagedIdentityClient.java),
  [Arc](https://github.com/AzureAD/microsoft-authentication-library-for-java/blob/56bd9e9dc74e93941c85cdb49e88390eec2f311f/msal4j-sdk/src/main/java/com/microsoft/aad/msal4j/AzureArcManagedIdentitySource.java),
  [retry](https://github.com/AzureAD/microsoft-authentication-library-for-java/blob/56bd9e9dc74e93941c85cdb49e88390eec2f311f/msal4j-sdk/src/main/java/com/microsoft/aad/msal4j/IMDSRetryPolicy.java),
  [refresh](https://github.com/AzureAD/microsoft-authentication-library-for-java/blob/56bd9e9dc74e93941c85cdb49e88390eec2f311f/msal4j-sdk/src/main/java/com/microsoft/aad/msal4j/AcquireTokenByManagedIdentitySupplier.java).
- Python: [detection](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/managed_identity.py),
  [Arc](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/azure_arc.py),
  [probe/retry](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/imds.py),
  [refresh passthrough](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_internal/msal_managed_identity_client.py).
- JS: [Azure wrapper](https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/credentials/managedIdentityCredential/index.ts);
  MSAL Node [detection](https://github.com/AzureAD/microsoft-authentication-library-for-js/blob/e8baec9968e02f598da6ecf155a399880c9bc3d0/lib/msal-node/src/client/ManagedIdentityClient.ts),
  [Arc](https://github.com/AzureAD/microsoft-authentication-library-for-js/blob/e8baec9968e02f598da6ecf155a399880c9bc3d0/lib/msal-node/src/client/ManagedIdentitySources/AzureArc.ts),
  [retry](https://github.com/AzureAD/microsoft-authentication-library-for-js/blob/e8baec9968e02f598da6ecf155a399880c9bc3d0/lib/msal-node/src/retry/ImdsRetryPolicy.ts),
  [refresh](https://github.com/AzureAD/microsoft-authentication-library-for-js/blob/e8baec9968e02f598da6ecf155a399880c9bc3d0/lib/msal-node/src/client/ManagedIdentitySources/BaseManagedIdentitySource.ts).
- Go: [Azure wrapper](https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/managed_identity_client.go),
  [MSAL detection, Arc, selectors and refresh](https://github.com/AzureAD/microsoft-authentication-library-for-go/blob/2f73061fb8047164b536a428639351bc171103c3/apps/managedidentity/managedidentity.go).
- Rust: [detection/restrictions](https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/identity/azure_identity/src/managed_identity_credential.rs),
  [Arc](https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/identity/azure_identity/src/azure_arc_credential.rs),
  [IMDS](https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/identity/azure_identity/src/virtual_machine_managed_identity_credential.rs).
- Documented wire contracts: [App Service REST reference](https://learn.microsoft.com/azure/app-service/overview-managed-identity#rest-endpoint-reference),
  [IMDS token request and errors](https://learn.microsoft.com/entra/identity/managed-identities-azure-resources/how-to-use-vm-token),
  [Arc authentication](https://learn.microsoft.com/azure/azure-arc/servers/managed-identity-authentication).

## Decisions

1. **Detection and versions.** App Service requires IDENTITY_ENDPOINT and
   IDENTITY_HEADER; Arc requires IDENTITY_ENDPOINT and IMDS_ENDPOINT; otherwise
   use IMDS. Use the five-SDK majority's versions above. Like Python/Java,
   do not inspect an installed-agent executable. Partial configurations and
   unsupported MSI_ENDPOINT/Service Fabric environments fail explicitly, not
   by silently trying an unrelated source. IMDS_ENDPOINT is an Arc marker,
   not the token URL; IDENTITY_ENDPOINT is the documented token URL.
2. **Selectors.** Exactly one nonblank client-id, object-id or resource-id;
   omit all for system-assigned identity. Wire names follow the table above.
   Arc user-assigned identity is allowed only if its response echoes the
   requested ID (case-insensitive). Resource echo accepts msi_res_id, falling
   back to mi_res_id, as MSAL does. Missing/mismatched echoes fail as unsupported,
   never return a system-assigned token for a user-assigned request.
3. **Scope and token fields.** Require exactly one scope, strip only a trailing
   `/.default`, accept a bare resource, reject claims/tenant overrides instead
   of silently ignoring them. Decode numeric/string epoch expires_on, ISO
   offset dates and the older App Service offset date format; fall back to
   expires_in when expires_on is absent. Reject expired/malformed responses.
   Derive refresh-on halfway through the remaining lifetime only if >2h,
   following Go/JS/Java; otherwise omit it and let W2.1's cache apply its window.
4. **Probe, retry and timeouts.** A standalone credential does not probe.
   The explicit `:probe-imds? true` option lets W2.5's chain use a 1s no-retry
   request without Metadata, like .NET/Python/JS/Go. Any HTTP response establishes
   reachability. Normal requests use Metadata:true on IMDS/Arc. Use 3 exponential
   retries starting at 800ms for 408/429/500/502/503/504 and unavailable transport
   failures; IMDS additionally retries 404/410/all 5xx. IMDS 410 gets at most
   7 retries, 10s apart, following MSAL.NET/JS. The first valid `retry-after-ms`,
   `x-ms-retry-after-ms`, or `Retry-After` header overrides the delay, capped at
   60s. Unlike core's general retry, this narrow loop needs
   source-specific 404/410 classification without changing ADR 0005 or its API.
   One cancellation-aware pipeline wraps the entire acquisition, including
   body decoding and the Arc exchange. Default overall/attempt bounds are
   90s/10s (JDK connect/read bounds 1s/10s); caller context can override the
   pipeline/attempt timeouts.
   Pending sleeps fail on cancellation and never send a subsequent attempt.
5. **Arc challenge file.** Accept only Basic realm with an absolute path.
   Canonical parent must equal the canonical agent token directory:
   `%ProgramData%\AzureConnectedMachineAgent\Tokens` on Windows, or
   `/var/opt/azcmagent/tokens` on Linux. Require a regular `.key` file and
   read at most 4097 bytes, accepting 1-4096 bytes without CR/LF. Canonicalizing
   prevents symlink escapes, opening with NOFOLLOW_LINKS guards replacement of
   the final component; the agent directory itself must remain trusted.
   Read the small file off HTTP completion threads. Send exactly one
   challenge response with `Authorization: Basic <contents>`; a second 401 is
   an authentication failure, not another file-read loop.
6. **Errors and secrets.** No logging policy is installed. On HTTP errors,
   use response->ex-info for the status/anomaly mapping on a response with
   headers/body/request removed. Never retain token bodies, challenge paths,
   identity headers, Arc secrets, arbitrary transport messages or parser causes
   in acquisition exceptions. This intentionally trades service error detail
   for secret safety. Preserve safe status/category fields; IMDS 400/404 means
   unavailable, as in other credential implementations. No source being
   reachable is unavailable, not an empty/successful token.
7. **Packaging and cache.** Add only the existing http-jdk module as an identity
   dependency for its default transport (no new third-party dependencies).
   Use merged W1.6's string-keyed JSON codec. Implement a plain TokenCredential:
   W2.1's cache or W2.5's chain owns caching/single-flight. Do not edit their
   files or introduce a second cache.
8. **IMDS authority override.** For legacy AKS pod identity and IMDS mocks
   (including VNet and Docker Compose), `AZURE_POD_IDENTITY_AUTHORITY_HOST`
   replaces only the IMDS base URL. Accept an absolute HTTP(S) URL with an
   optional port and trailing slash, but no credentials, non-root path, query,
   or fragment. Unset or blank uses `http://169.254.169.254`; invalid
   nonblank settings fail as `incorrect` without echoing the value. Keep
   `/metadata/identity/oauth2/token`, `api-version=2018-02-01`, resource and
   selector query unchanged. Apply the same URL to the optional IMDS probe
   and token acquisition. Do not change source precedence or probe policy.

### IMDS authority override across SDKs

- **.NET:** [MSAL.NET IMDS acquisition](https://github.com/AzureAD/microsoft-authentication-library-for-dotnet/blob/6889c674c0f9afe7650cccb5899b07edcd2d06a0/src/client/Microsoft.Identity.Client/ManagedIdentity/ImdsManagedIdentitySource.cs)
  and the [Azure SDK probe](https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Identity/ImdsManagedIdentityProbeSource.cs)
  read the override and set the standard path on a URI builder.
- **Python:** [Azure SDK IMDS](https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/identity/azure-identity/azure/identity/_credentials/imds.py)
  and [MSAL Python](https://github.com/AzureAD/microsoft-authentication-library-for-python/blob/58efb896bd5d332d0afc5c74230a1682187a4087/msal/managed_identity.py)
  strip trailing slashes before appending the token path. The SDK skips its
  chain probe when the override is present.
- **JS:** [MSAL Node IMDS](https://github.com/AzureAD/microsoft-authentication-library-for-js/blob/e8baec9968e02f598da6ecf155a399880c9bc3d0/lib/msal-node/src/client/ManagedIdentitySources/Imds.ts)
  appends the token path to the configured value. The
  [Azure SDK IMDS wrapper](https://github.com/Azure/azure-sdk-for-js/blob/c84a3ae3481ad501bf3c1c13a5898b7ce71e907c/sdk/identity/identity/src/credentials/managedIdentityCredential/imdsMsi.ts)
  resolves the path against that base and skips its probe when the override is set.
- **Go:** [MSAL Go declares the variable](https://github.com/AzureAD/microsoft-authentication-library-for-go/blob/2f73061fb8047164b536a428639351bc171103c3/apps/managedidentity/managedidentity.go#L95-L102)
  but its current [IMDS request builder](https://github.com/AzureAD/microsoft-authentication-library-for-go/blob/2f73061fb8047164b536a428639351bc171103c3/apps/managedidentity/managedidentity.go#L809-L840)
  still uses the constant endpoint, as does the [Azure SDK's probe](https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azidentity/managed_identity_client.go).
- **Java:** The [Azure SDK probe](https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/identity/azure-identity/src/main/java/com/azure/identity/implementation/IdentityClient.java#L956-L978)
  strips trailing slashes, but [MSAL4J acquisition](https://github.com/AzureAD/microsoft-authentication-library-for-java/blob/56bd9e9dc74e93941c85cdb49e88390eec2f311f/msal4j-sdk/src/main/java/com/microsoft/aad/msal4j/IMDSManagedIdentitySource.java)
  appends the path directly. Cloazure constructs one URL for both.
- **Rust:** The [VM source](https://github.com/Azure/azure-sdk-for-rust/blob/5163901a0845f5a8202ff42c76e686d9d5d2e721/sdk/identity/azure_identity/src/virtual_machine_managed_identity_credential.rs)
  uses a fixed endpoint and does not read this override.

## Review outcome

On 2026-12-11 the user accepted the ADR as written and requested the additional
IMDS authority override recorded above. The live Azure acceptance gate is
unchanged.

## Verification boundary

Stub tests cover each source/selector, the IMDS authority override, Arc file
bounds and identity verification, token parsing/refresh, retry schedules,
deadlines/cancellation and secret-free errors. The live test is gated by
`CLOAZURE_LIVE_MANAGED_IDENTITY=1`; it requests an ARM-scoped token only and
does not enumerate subscriptions or create resources. Until run on an Azure
host, service compatibility remains unverified.
