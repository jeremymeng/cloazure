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

## Static operation facades (alpha)

`cloazure.descriptor.facade.alpha` is an experimental, opt-in tool you run in
your own project. Following the `.alpha` convention of `clojure.spec.alpha`
and `tools.deps.alpha`, the namespace, its options and its output may change
or be removed; a stable version would get a new namespace.

It writes ordinary Clojure wrapper functions for the services and API
versions you pin, so editors get completion, docstrings, go-to-definition and
clj-kondo arity checks. You commit the generated source to your repository
and regenerate it when you change the pin. cloazure does not publish or
maintain generated facades for any service.

### Running the tool

Add a tool alias to your `deps.edn`, using the `cloazure-descriptor` version
that provides `cloazure.descriptor.facade.alpha`:

```edn
:facade {:deps {io.github.jeremymeng/cloazure-descriptor {:mvn/version "<version>"}}
         :ns-default cloazure.descriptor.facade.alpha}
```

Then generate one namespace per service/version:

```sh
clojure -T:facade generate :service '"keyvault.secrets"' :api-version '"7.6"' \
  :ref '"2026.12.4"' :namespace myapp.keyvault.secrets.v7-6 :source-root '"src"'
```

| Input | Meaning |
| --- | --- |
| `:service`, `:api-version` | The descriptor to generate from, as in `prefetch`. |
| `:ref` | Required pinned descriptors release tag or commit. |
| `:namespace` | Base namespace for the output. Use a distinct one per service/version. |
| `:source-root` | A source directory already on your classpath, such as `src`. |
| `:descriptors-repo`, `:mirror-url`, `:cache-dir` | Optional; the same resolver options as `prefetch`. |

The tool resolves `:ref` to a commit, then checks the descriptor against that
release's `index.json` SHA-256 and the expected service and API version, like
`prefetch`. Any mismatch fails before anything is written. It writes
`<namespace>.clj`, plus `.items` and `.pages` siblings when the descriptor
declares paging. Unchanged files are left untouched, and regenerating from the
same pin gives byte-identical output.

### Using the generated namespaces

```edn
(require '[myapp.keyvault.secrets.v7-6 :as secrets]
         '[myapp.keyvault.secrets.v7-6.items :as secret-items])

(secrets/get-secret kv {:secret-name "my-secret"})
(secret-items/get-secrets kv)
```

`kv` is any compatible client with the operation in scope, including clients
from `with-defaults` or `sub-client`. Each wrapper takes `[client]`,
`[client request]` or `[client request opts]` and forwards the request map and
options unchanged. Requiring the namespace does not resolve a descriptor, make
a network request or construct a client. For async and polling, use the
client API directly.

### Docstrings

Generated docstrings show request and response shapes, so editor hover
(for example clojure-lsp) shows what to pass and what comes back, in the
default `:kebab` key style:

- The service docs, HTTP method and path, and the required and optional
  top-level request keys.
- Request shapes: for each top-level key holding a model, such as
  `set-secret`'s `:parameters`, its keys and types, marking the ones you must
  supply. Read-only properties are left out, since the client drops them.
  Nested models are expanded two levels deep; deeper or recursive models
  appear by name.
- The result: the success body's model and its top-level keys and types, or
  `nil` for responses without a body. `.items` wrappers describe each item,
  and `.pages` wrappers describe each page and its item type.
- Types read as `string`, `boolean`, `date-time`, `seq of X`, `map of X`,
  model names, or enum values (up to six).

Each section is capped at 20 lines. The client still encodes and validates
the request, and `(cloazure.client/doc client :op)` describes every
parameter, with full Malli schemas when `cloazure.malli` is on the classpath.
While the tool is alpha, the docstring layout may change.

### Output format

Each file starts with a do-not-edit line, then an EDN provenance map:
`:service`, `:api-version`, `:descriptors-repo`, `:commit`, `:sha256` and
`:format-version`. The format version tells you which output format a file
uses. While the tool is alpha, the format and the generator may change between
cloazure releases, including the wrapper arities and metadata; regenerate
after upgrading and review the diff. The wrappers call only the public
`invoke`, `items` and `pages` APIs. See
[ADR 0040](../../docs/adr/0040-static-operation-facades.md).
