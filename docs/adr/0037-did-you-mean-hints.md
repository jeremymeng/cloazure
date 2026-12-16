# ADR 0037: "Did you mean?" hints for unknown names

**Status:** Accepted. Extends the unknown-key rule of [ADR 0019](0019-model-codec.md).

## Context

cloazure rejects unknown operations, parameters and model properties
(ADR 0019), but with plain maps and keyword operations there is no compiler
to catch a typo, so the error is the only feedback
([#137](https://github.com/jeremymeng/cloazure/issues/137)). The generated
Azure SDKs for .NET, Java, Go and Rust get this from the compiler or IDE. The
Python and JS/TS SDKs accept loose keyword arguments or option bags and do not
suggest names for them. Dynamic tools do: Python's `difflib.get_close_matches`
(similarity ratio of at least 0.6) backs the Azure CLI's "most similar choice"
hint, and CPython 3.10+ suggests names for `NameError` and `AttributeError`
using a bounded edit distance.

## Decision

- `cloazure.core.suggest/suggestions` compares names case-insensitively by
  their `name` with the optimal string alignment distance (Levenshtein plus
  adjacent transpositions, so `:get-secrte` is one edit from `:get-secret`).
- A candidate is close when its distance is at most max(1, ⌊n/3⌋), where n is
  the length of the unknown name. Only the candidates at the smallest distance
  are returned, sorted by name, at most three. A far-off name gets none rather
  than a misleading guess.
- When there are suggestions, the message ends with
  `; did you mean :a or :b?` and `ex-data` carries `:cloazure/suggestions`, a
  vector of the suggested names. The key is absent otherwise. Category,
  `:cloazure.codec/reason`, path and the existing ex-data keys don't change.
- Sites: unknown operations (codec, client and Malli), request parameters,
  model properties (kebab names, or wire-name keywords with `:keys :wire`),
  `:client`, client and endpoint parameters, sub-clients, and option maps
  checked by `check-keys!`.
- Suggestions are computed only when an error is thrown. Nothing is
  auto-corrected or accepted.

## Consequences

Typos get an actionable message without changing what is accepted. Callers
that match on messages see a longer message; callers that match on ex-data are
unaffected.
