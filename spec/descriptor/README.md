# spec/descriptor

The service descriptor contract: `v1.schema.json` and the fixtures
`fixtures/*.json` with their `*.examples.edn` companions
([`docs/descriptor-spec.md`](../../docs/descriptor-spec.md) §11).

## Contract checks

Run from this directory (Node 20+, Clojure CLI, JDK 11+):

```shell
npm ci
npm test
clojure -M:test
```

The Node checks use Ajv's 2020-12 implementation. The JVM checks use networknt
and parse every EDN companion with explicit tagged-literal readers. Both run
all seven valid descriptors and the same invalid mutations in
`invalid-cases.json`; the Node checks also check canonical fixture formatting,
construct coverage and reference consistency, including nearest-first
client-param resolution when a sub-client shadows an ancestor's param. The JVM checks verify every
operation has an example, JSON bodies parse and wire requests satisfy WC.1.
They also check base64url goldens against the JDK encoder/decoder: requests
emit unpadded values, responses cover padded and unpadded input, and standard
base64 retains padding. These checks validate fixture expectations, not a
cloazure codec implementation.
The parameter `default`/`constant` null rules (descriptor spec §4) are
enforced by the schema itself, so both validators check them through the shared
invalid mutations.
These are standalone test manifests; their dependencies are not published or
included in runtime modules. They do not run as part of the root test alias.
Root CI runs Ajv on Node 22 and networknt on JDK 11, 17 and 21.

The `*.examples.edn` files are golden inputs/outputs for future codec and client
tests, **not an implementation of those components**. See descriptor spec
section 11 for the record format and literal readers. Exchanges are before
pipeline policies (no authorization, retry or user-agent additions). Synthetic
provenance uses a zero SHA and `handwritten-v1`, not a claim of generated Azure
API compatibility.

Contract clarifications, including why the custom LRO final-state values are
excluded from v1, are recorded
in the accepted [ADR 0003](../../docs/adr/0003-descriptor-v1.md).
