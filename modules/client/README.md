# cloazure-client

`cloazure.client` provides the descriptor-driven Azure client. See the
[architecture](../../docs/architecture.md#7-cloazureclient--the-generic-serviceclient)
for client construction and invocation.

## Discovering request shapes at the REPL

```clojure
(require '[cloazure.client :as az] '[clojure.pprint :refer [pprint]])

(az/ops kv)
(az/sub-clients kv)
(az/doc kv :set-secret)
(pprint (az/example kv :set-secret))
(pprint (az/example kv :set-secret {:seed 19 :size 4}))
```

`example` returns a synthetic request map for the given operation (a keyword
or string), in the client's `:kebab` or `:wire` key style. It observes
`az/sub-client` scope. The seed defaults to `42`; size defaults to `6` and
accepts integers from `0` to `100`. Size is a generator hint, not a hard
length limit. Optional fields may appear; parameters supplied by the client
or by descriptor defaults are omitted.

Add `io.github.jeremymeng/cloazure-malli` and `org.clojure/test.check` to
your REPL dependencies (`clojure -M:dev` already includes both). Missing
dependencies and unknown operations throw `incorrect` anomalies. The helper
validates the map and checks encoding locally. It does not call Azure or
produce a result example. Replace the synthetic values with real ones before
using the map in `az/invoke`; valid Clojure data may still fail Azure service
rules. See [ADR 0032](../../docs/adr/0032-request-examples.md).

## Waiting for results

`az/wait` blocks on a poller and returns the decoded result. If you
previously dereferenced its return value, drop the deref or switch to
`az/wait-async` to keep the `CompletableFuture`. Use `az/await` with
`az/wait-async`, `az/invoke-async`, or other client futures to rethrow an
`ex-info` failure directly instead of getting an `ExecutionException`.

## API-key authentication

For a descriptor that declares a header API key
(`{"type":"api-key","in":"header","name":"…"}`), pass a key credential:

```clojure
(require '[cloazure.core.credential :as credential])

(def key (credential/key-credential (System/getenv "CONTENT_SAFETY_KEY")))
(def cs (az/client {:descriptor descriptor
                    :endpoint "https://<account>.cognitiveservices.azure.com"
                    :credential key}))

(credential/update-key! key new-key) ; rotate in place; the next attempt uses it
```

- The credential type selects the scheme. When a descriptor declares both
  oauth2 and an API key, pass either a `TokenCredential` or a key credential.
- `:api-key-header` overrides the header name. It's required when a
  descriptor declares more than one API-key header.
- Keys are only sent over HTTPS. `:insecure-allow-credential-with-http? true`
  allows HTTP for trusted endpoints, such as local emulators; the key is then
  sent in clear text.
- The key is never sent to a different origin after a redirect.
- The key is redacted from logs, error messages and data, and from the
  response's request copy. Its credential never prints.
- Query and cookie API keys are `unsupported`.

See [ADR 0034](../../docs/adr/0034-api-key-auth-policy.md).

## Linting with clj-kondo

The jar exports a clj-kondo config with a hook for `az/defservice`, so calls
such as `kv-ops/get-secret` or `kv-ops.async/get-secret` in the namespaces it
creates don't report unresolved namespaces or symbols. Import it once per
project (clojure-lsp does this automatically):

```sh
clj-kondo --lint "$(clojure -Spath)" --dependencies --copy-configs --skip-lint
```

The hook only declares the namespace; it doesn't know a descriptor's
operations, so misspelled operation names are not reported.

## Static operation facades

For completion, go-to-definition and arity checks, generate ordinary Clojure
wrapper functions from a pinned descriptor. The checked-in Key Vault
Secrets 7.6 example uses descriptors release `2026.12.4`.
The repository's `:dev` alias includes the example source root; in clojure-lsp,
enable that alias (or add the source root directly) and type `secrets/get-`
after requiring the namespace to see operation completions:

```clojure
(require '[cloazure.examples.keyvault.secrets.v7-6 :as secrets]
         '[cloazure.examples.keyvault.secrets.v7-6.items :as secret-items])

(secrets/get-secret kv {:secret-name "my-secret"})
(secret-items/get-secrets kv)
```

`kv` is any compatible client with the operation in scope. The wrappers take
`[client]`, `[client request]` or `[client request opts]`, and forward the
request map and options unchanged. The docstrings list the top-level keys
for the default `:kebab` key style; the client still decides how to encode
and validate the request. Requiring the namespace does not resolve a
descriptor, make a network request, or construct a client.

To generate into your project, add a tool alias in `deps.edn` using the
version of `cloazure-descriptor` that provides `cloazure.descriptor.facade`:

```edn
:facade {:deps {io.github.jeremymeng/cloazure-descriptor {:mvn/version "<version>"}}
         :ns-default cloazure.descriptor.facade}
```

Add the output source root to your classpath and use a distinct namespace
for each service/version:

```sh
clojure -T:facade generate :service '"keyvault.secrets"' :api-version '"7.6"' \
  :ref '"2026.12.4"' :namespace myapp.keyvault.secrets.v7-6 :source-root '"src"'
```

To regenerate the checked-in example from this repository, use
`:namespace cloazure.examples.keyvault.secrets.v7-6` and
`:source-root '"examples/keyvault-secrets/src"'`.
The tool emits `.items` and `.pages` only for declared paging. For async
and polling, use the existing client API directly. See
[ADR 0038](../../docs/adr/0038-static-operation-facades.md).
