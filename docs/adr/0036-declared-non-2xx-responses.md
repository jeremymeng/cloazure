# ADR 0036: Preserve declared non-2xx responses

**Status:** Accepted. Supersedes decision 9 of [ADR 0015](0015-emitter-paging-lro-versions.md).

## Context

ARM `checkExistence` uses 204 for an existing resource and 404 for a missing
one. Dropping the declared 404 forced callers to catch a normal result as an
exception or disable throwing, which made it easy to mistake a 403 or 500
for absence ([#134](https://github.com/jeremymeng/cloazure/issues/134)).
The ARM SDKs for Go, Java, Python, JS/TS and .NET all accept both statuses
and expose a boolean, directly or in a response object. They do not treat
unrelated service errors as absence.

## Decision

- Keep exact status codes from TypeSpec's normal responses in descriptor v1
  `responses`, regardless of HTTP status class. TypeSpec exceptions remain
  separate. The existing list already expresses which statuses are expected;
  no extra flag is necessary. Status ranges are still unsupported.
- `az/invoke` uses the descriptor's list, so a declared 404 decodes normally
  and an undeclared status still throws by default. `:throw? false` still lets
  callers handle undeclared errors as data. Raw requests remain unchanged.
- Add `az/exists?` for ordinary HEAD operations with exactly the bodyless
  204/404 response contract. It returns `true` for 204 and `false` for the
  declared 404, and throws for undeclared statuses regardless of client
  defaults. It does not accept per-call `:return` or `:throw?` overrides.
  Keeping this separate avoids changing the meaning of `az/invoke`'s body
  and response modes or guessing that every bodyless response is a boolean.

Existing descriptors still load unchanged, but `az/exists?` requires a
descriptor generated with the updated emitter. Consumers using published
descriptors need the corresponding `cloazure-descriptors` release, `2026.12.4`
or later, which is the default ref.
