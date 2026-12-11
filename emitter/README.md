# @cloazure/typespec-emitter

TypeScript TypeSpec emitter that compiles `.tsp` into cloazure service
descriptor JSON ([`docs/descriptor-spec.md`](../docs/descriptor-spec.md)). It is
built on `@azure-tools/typespec-client-generator-core` (TCGC) and is **not
published to npm** in v0: `cloazure-descriptors` builds it from a pinned commit
of this repository ([`docs/architecture.md`](../docs/architecture.md) §6.1).

This directory is a Phase 0 scaffold. Work items W3.1 and W3.2 in
[`docs/plan.md`](../docs/plan.md) add the emitter itself.

```sh
npm ci          # or npm install
npm run lint    # eslint + tsc --noEmit
npm run build   # tsc -> dist/
npm test        # vitest
```
