# cloazure.test

Test-only Azure SDK test-proxy fixtures and pipeline middleware. Requires JDK
17+ and a test-proxy executable; installation additionally requires .NET 10.
No Azure credentials or resources are needed for the module's integration test.

## Install or locate the proxy

From a REPL with this module on the classpath:

```clojure
(require '[cloazure.test :as ct])
(ct/install-proxy!)
```

Installation is explicit, pins `Azure.Sdk.Tools.TestProxy` to
`1.0.0-dev.20260521.2`, and uses `~/.cloazure/test-proxy`, not global tools.
It does not update an existing installation. Alternatively, supply
`:executable` to `start-proxy!` / `proxy-fixture`, set
`CLOAZURE_TEST_PROXY_EXE` to an executable path, or put `test-proxy` on PATH.
Lookup order is explicit path, environment variable, private install, then PATH.
Call `stop-proxy!` on a
manually started handle. The fixture owns and stops only the process it starts.

The proxy binds an OS-assigned loopback HTTP port; upstream HTTPS validation
remains enabled. No developer certificate or JVM trust-store change is needed.
Only route test traffic through it: authentication still happens before the
proxy policy. Its memory contains unsanitized test traffic until sanitization.
Use a private working environment, not a shared/untrusted proxy.
Process output is drained without being persisted, and proxy error bodies are
not included in exceptions because they can echo secrets.

## Record, replay, or run live

`CLOAZURE_TEST_MODE` selects `record`, `playback` (default), or `live`.
Invalid values fail instead of silently making live requests. Each session can
override this with `:mode`. Live mode does not start a proxy or alter requests.

```clojure
(require '[clojure.test :refer [deftest is use-fixtures]]
         '[cloazure.core.pipeline :as pipeline]
         '[cloazure.http.jdk :as jdk]
         '[cloazure.test :as ct])

(use-fixtures :once (ct/proxy-fixture {:storage-root "."}))

(deftest ^:recorded get-secret
  (ct/call-with-recording
   ct/*proxy*
   {:recording-file "services/keyvault/recordings/get-secret.json"
    ;; Always supply the corresponding synthetic literals in playback.
    :secrets ["synthetic-secret-used-by-this-example"]}
   (fn [session]
     (let [send (pipeline/build-pipeline
                 [(ct/policy-entry session)]
                 (jdk/http-client))
           response (.join ^java.util.concurrent.CompletableFuture
                           (send {:method :get
                                  :url "https://sanitized-vault.vault.azure.net/secrets/demo"
                                  :headers {} :cloazure/ctx {}}))]
       (with-open [_body ^java.io.InputStream (:body response)]
         (is (= 200 (:status response))))))))
```

The example shows wiring, not a complete authenticated service test; install
auth and service policies for that. In an assembled SDK pipeline,
append `policy-entry` **last among `:before-transport` entries**, after auth
and logging, on every attempt. It keeps the original path, escaped query,
separate `:query`, body, and cancellation context. Stale Host/recording headers
are removed before adding the proxy protocol headers. Live mode is identity.
No changes to the core middleware/cancellation contract are required.

Recordings use slash-separated paths relative to `:storage-root`; absolute
paths and traversal are rejected. Keep the storage root private and do not
place symlinks/junctions that escape it. Sessions are independent and
sanitizers are scoped by recording ID, so concurrent tests do not reset or
modify one another's sanitizers. Call `start-recording!` / `stop-recording!`
directly if a framework needs explicit lifecycle control.

Both handles also support `with-open`. Open the proxy first, then the
session, so the session stops before the proxy. The session's `close` saves
recordings even when the body throws; use `call-with-recording` instead
when a thrown failure should discard the recording.

`call-with-recording` stops sessions in `finally` and discards recordings on
thrown failures. `with-proxy` and `with-recording` are binding-form macros
for `call-with-proxy` and `call-with-recording` that avoid nested callbacks:

```clojure
(ct/with-proxy [proxy {:mode mode}]
  (ct/with-recording [session proxy {:recording-file "services/x/recordings/y.json"}]
    (run-scenario session)))
```

The jar exports clj-kondo hooks for both macros (import them with
`clj-kondo --dependencies --copy-configs`).

`clojure.test` failed assertions do not throw, so neither form discards a
recording for them: review the run and recording before committing, or
explicitly stop with `{:save? false}`.
Never persist secret-bearing variables: this API intentionally does not store
proxy variables. Playback mismatches/missing files and admin failures fail
explicitly; they never fall through to a live upstream request.

## Sanitization boundary

By default, sessions keep upstream proxy defaults. Every session adds mandatory
defaults for:

- credential/cookie/API-key headers, including repeated Set-Cookie values;
- GUIDs (including subscription IDs), vault DNS names in public/sovereign
  Azure URLs, and JSON `vaultName` / `vault_name` fields;
- bearer tokens and credential query/form parameters;
- JSON `value`, secret/password, OAuth token and common camelCase token fields.

Replacing every scalar JSON `value` is deliberately conservative, including
non-secret App Configuration values. Tests should expect sanitized values
during playback. Default patterns cannot recognize arbitrary opaque data.
**Declare all test-created secrets and bare resource names with `:secrets`**,
especially when they occur in unrelated JSON fields, URLs or text.
Literal replacement also covers JSON-escaped and URL/form-encoded variants.
Use the same sanitizer configuration for recording and playback.

Additional proxy descriptors can be supplied through `:sanitizers`. Build them
with the typed `cloazure.test` builders rather than raw `{:Name :Body}` maps:
`general-regex-sanitizer`, `header-regex-sanitizer`, `body-key-sanitizer`,
`general-string-sanitizer` and `remove-header-sanitizer`. Each takes a map of
kebab-case options (`:regex`, `:key`, `:json-path`, `:target`, `:headers`,
`:value` defaulting to `"Sanitized"`, `:group-for-replace` and
`:condition {:uri-regex "..."}`) and rejects unknown or mistyped options.
`allow-only-regex` builds a `:regex` that redacts any value not wholly matching
an allowed (synthetic) pattern. For example:

```clojure
{:sanitizers [(ct/header-regex-sanitizer {:key "x-custom-token"})
              (ct/body-key-sanitizer {:json-path "$..id"
                                      :regex (ct/allow-only-regex "pilot-[a-z0-9-]+")})]}
```

This is not a general-purpose data-loss-prevention system. Binary bodies,
compressed/encoded payloads, and arbitrary repeated custom headers require
service-specific sanitizers or must not be recorded. Never use real secrets as
test data. Inspect generated recordings before committing. Do not remove
defaults to make a test pass; add a narrowly scoped service sanitizer instead.
Exceptions are explicit and per session, each justified by an ADR 0020
amendment. Use the same options for recording and playback.

- `:remove-sanitizers ["AZSDKnnnn" ...]` removes those central sanitizers
  for that session after `:sanitizers`
  installs narrower replacements, and requires the proxy to confirm each
  removal. Each service declares its own removals, justifies each ID in its
  ADR and commits a sanitizer test over its recordings. For example, Key
  Vault's options live in `cloazure.keyvault-secrets.sanitizers` and App
  Configuration's in `cloazure.appconfig.sanitizers`.

Sanitizers run inside the proxy before persistence and during playback
matching; recordings are never hand-edited or post-processed.

## Local integration acceptance

After locating/installing the proxy, from the repository root:

```powershell
clojure -M:test --focus cloazure.test-proxy-integration-test --focus-meta :integration
```

The test starts a local HTTP server and a real proxy, records a synthetic
request, checks the persisted JSON for synthetic secrets, stops the upstream,
and replays the response from the proxy. Its temporary recordings are deleted.
The default unit/recorded suite does not require the external executable.
Service live tests and the H3/OIDC nightly workflow belong to W5.2-W5.5, not
this infrastructure item. See [ADR 0020](../../docs/adr/0020-test-proxy.md).
