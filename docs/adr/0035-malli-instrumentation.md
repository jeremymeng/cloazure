# ADR 0035: Malli instrumentation and operation docs

- Status: proposed
- Date: 2026-12-16
- Work item: [#125](https://github.com/jeremymeng/cloazure/issues/125)
- Related: [ADR 0025](0025-malli-schemas.md),
  [ADR 0026](0026-defservice-and-sub-client.md)

`defservice` already attaches a compiled function schema to each generated
var, including the sibling wrappers. `az/doc` already exposes request and
result forms when the optional Malli module is available. These describe
different things: an operation's data is independent of the chosen wrapper
and of how its client is passed.

Add `cloazure.malli/instrument!` and `cloazure.malli/unstrument!` for one
existing namespace at a time. Both use the current generated vars' schemas
directly, without registering functions globally or touching handwritten
vars. Wrapper namespaces are explicit so enabling instrumentation on one
namespace does not change others. The helpers delegate wrapping and
restoration to Malli.

Add `{:schema? boolean}` to `az/doc`, defaulting to `true` to preserve the
existing map and navigation behavior. `false` skips optional module
resolution and schema work entirely. Without the module, docs omit `:malli`
even when schemas are requested. The client does not take a Malli dependency.
