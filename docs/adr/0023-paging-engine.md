# ADR 0023: Paging engine and client pages/items

**Amendment:** [ADR 0039](0039-storage-xml.md) adds XML body continuation.
The descriptor client supplies logical wire data from XML before the engine
extracts the existing wire paths.

- Status: accepted (reviewed by the user on 2026-12-12)
- Date: 2026-12-12
- Work item: [W4.1](https://github.com/jeremymeng/cloazure/issues/35)
- Contracts: [descriptor spec §6](../descriptor-spec.md),
  [architecture §4.7](../architecture.md),
  [ADR 0015](0015-emitter-paging-lro-versions.md) (paging metadata),
  [ADR 0017](0017-core-async-adapters.md) (page suppliers),
  [ADR 0019](0019-model-codec.md) (codec),
  [ADR 0021](0021-generic-client.md) (generic client)

## Context

W4.1 adds next-link paging (with reinjection and `next-link-op`) and
continuation-token paging, lazy item and page seqs, and an async per-page
variant. Architecture §4.7 puts the engine in core, working on wire requests
and responses only, and has the client decode pages. ADR 0017's
`items-chan` takes a page supplier `(page-fn request) ->
CompletableFuture<{:items :continuation}>` and left this module as the
integration point. LRO paging (`lro-paging`) is W4.2.

## Pinned Azure SDK comparisons

Sources: azure-sdk-for-net `e4526217`, azure-sdk-for-java `706d0c8d`,
azure-sdk-for-python `e5345c9d`, azure-sdk-for-js `52eb93e0`,
azure-sdk-for-go `ebcf913f`, azure-sdk-for-rust `fc8cef42`, generators in
microsoft/typespec `64ff7c6b`, Azure/typespec-azure `8f4fc2f3` and
Azure/typespec-rust `fdafd981`. Full links are at the end.

| Topic | .NET | Java | Python | JS/TS | Go | Rust |
|---|---|---|---|---|---|---|
| Next-link request | GET; relative links resolved against the endpoint ([N3]) | Separate next-page method with the link ([J4]) | GET, link's own query rebuilt; headers reused ([P4]) | `pathUnchecked(link).get()`; no first-request headers ([T1]) | GET; relative links joined to the endpoint ([G2], [G3]) | `first_url.join(next_link)` ([R3]) |
| Reinjected params / api-version | Replace ([N4]) | Copy TCGC reinjected params ([J4]) | Replace api-version ([P4]) | Add api-version only if missing ([T2]) | Replace via api-version policy ([G4]); headers never reinjected ([G5]) | Replace (`set_pair`) ([R3]) |
| Continuation token | Header or body token into the request ([N5]) | Header or query ([J5]) | Header or body path ([P5]) | Not supported ([T1]) | Copied into options ([G6]) | Query or header ([R3], [R1]) |
| End of paging | Null or empty ([N5]) | Null only ([J1]) | `None`; generator maps `""` to `None` ([P1]) | Falsy link ([T1]) | Nil or empty ([G7]) | Empty is done ([R3]) |
| Loop guard | None | None | None | None | None | None |
| Items / pages / resume | Lazy; `AsPages(token)` ([N1]) | Lazy `byPage(token)` ([J3]) | Lazy; `by_page(token)` ([P1]) | Lazy; `byPage({continuationToken})` ([T4]) | Page-only `NextPage(ctx)` ([G1]) | Lazy items and pages; `continuation` option ([R2]) |
| Mid-stream error | Throws; resume from the last token | Terminates the Flux | Re-raised with the failed page's `continuation_token` ([P1]) | Ends the generator | Latched, terminal ([G1]) | `Done` after `Err` ([R2]) |

## Decisions

1. **Core engine on wire data, with resolved locations.**
   `cloazure.core.paging` takes `send-fn`, a paging spec and the first wire
   request. The spec is descriptor §6 with parameter names resolved to wire
   locations: `:next-link-reinject` holds wire query names, and
   `:continuation :request` is `{:in :query|:header :wire name}`. An optional
   `:next-link-request (fn [request link] wire-request)` implements
   `next-link-op`. Resolution happens in `cloazure.client.paging`, so core
   still knows nothing about descriptors or the codec. Core reads each body
   into bytes, parses JSON once to find items and the next link, and keeps the
   bytes on the page so the client decodes them with the codec.
2. **The continuation is a string.** It is the next link for next-link
   paging, otherwise the token. It is `nil` for the first and after the last
   page. Like .NET, Python and JS, where the next link is the continuation
   token, it is serializable and resumes paging: every client paging function
   accepts `:continuation` in the invocation. Pages are
   `{:items :continuation :body}`. This is ADR 0017's page shape plus the
   decoded page body, with `:cloazure/response {:status :headers}`
   metadata.
3. **Next-link requests.** The next link is fetched with GET and the first
   request's headers (minus `content-type`/`content-length`). The pipeline
   adds auth, request-id and telemetry again. Relative links resolve against
   the first request URL, as in .NET, Go, Python and Rust. Reinjected query
   parameters **replace** any value the link carries: the link's parameter
   of that name is removed and the first request's value is sent, as in
   .NET, Python, Go and Rust (JS only adds a missing `api-version`). This
   keeps the client's `api-version` authoritative across pages. Nothing is
   reinjected unless the descriptor lists it (ADR 0015, decision 4).
   Page-size parameters are not carried; the services embed them in their
   next links (verified live with Key Vault `maxresults`).
4. **`next-link-op`.** Later pages use the named operation, with the caller's
   request keys that it accepts and the link bound to its one required
   caller-supplied parameter, preferring a `url`-format string. Its declared
   statuses and response type decode those pages; the item path is the paged
   operation's. TCGC never sets `nextLinkOperation` today, so only the fixture
   exercises this path.
5. **Termination.** Paging ends on a null, missing or blank link or token,
   like every SDK except Java's default predicate. Empty pages with a
   continuation are followed, so Key Vault's empty `maxresults` pages work.
   **Deviation:** a continuation equal to the one that fetched the page fails
   with a `fault` anomaly. No SDK guards against this, but the guard costs
   nothing and turns a silent infinite loop into an error.
6. **Lazy, unchunked seqs.** `pages` is a `lazy-seq` that fetches one page
   per step. `items` concatenates items lazily and realizes the next page
   only after the current page's items are consumed. No page is prefetched,
   unlike `mapcat`/`apply concat`, which realize ahead.
7. **Async per page.** `page-async` returns a `CompletableFuture` of one
   page, the first or the one at `:continuation`. Callers chain on
   `:continuation`, as Go's `NextPage` does. Cancelling the future cancels
   the in-flight request. `page-fn` adapts an invocation to ADR 0017's
   supplier: it reads `:continuation` and the `[:cloazure/ctx :cancel]` token
   from the supplier request, so `(async/items-chan (az/page-fn kv inv) {})`
   works without changing `modules/async`.
8. **Errors.** Any status the operation does not declare throws the
   `cloazure.core.errors` service error when that page is realized (or fails
   that future). Paging rejects per-call `:return` and `:throw?` and ignores
   client-level defaults for them; a page is always decoded data. Like
   Python, the error's ex-data carries `:cloazure.paging/continuation`, the
   failed page's position, so callers can retry with `:continuation`.
9. **Raw paging.** Without `:op`, `pages`/`items` take a raw `request` map
   plus an optional `:paging` spec in core form. The default is
   `{:item-path ["value"] :next-link-path ["nextLink"]}`. Pages hold wire
   JSON, which covers ARM-style lists without a descriptor.
10. **Not in W4.1.** `lro-paging` operations fail with an `unsupported`
    anomaly until W4.2. `defservice`/sub-client wrappers are W6.1.

## Consequences

- The client API gains `pages`, `items`, `page-async` and `page-fn`. These
  replace architecture §4.7's `pages-async` name, because one future is one
  page.
- Each page body is parsed twice: once in core as plain JSON, and once by the
  codec. Pages are small, and this keeps core codec-free.
- Acceptance: stub-transport tests over `paging-next-link` and
  `paging-continuation`, plus a `^:live` Key Vault `get-secrets` over
  `maxresults=1` pages, sync and async.

## Review outcome (2026-12-12)

The user reviewed the two open questions:

1. Reinjection: **replace**, matching .NET, Go, Python and Rust. Reinjected
   first-request query parameters such as `api-version` overwrite any value
   in the next link (decision 3; descriptor spec §6 updated to match).
2. The repeated-continuation guard (decision 5) is **kept**.

All other decisions were accepted as written.

[N1]: https://github.com/Azure/azure-sdk-for-net/blob/e4526217a579687eec756dd651844792da7e1b2d/sdk/core/Azure.Core/src/Shared/PageableHelpers.cs#L281-L292
[N3]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator.ClientModel/src/Providers/RestClientProvider.cs#L316-L370
[N4]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator.ClientModel/src/Providers/RestClientProvider.cs#L410-L431
[N5]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-csharp/generator/Microsoft.TypeSpec.Generator.ClientModel/src/Providers/CollectionResultDefinition.cs#L500-L531
[J1]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/util/paging/ContinuablePagedFlux.java#L33-L45
[J3]: https://github.com/Azure/azure-sdk-for-java/blob/706d0c8d43a513f1a19d07f3dd40b580afbd2d65/sdk/core/azure-core/src/main/java/com/azure/core/util/paging/ContinuablePagedFluxCore.java#L198-L228
[J4]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/generator/http-client-generator-core/src/main/java/com/microsoft/typespec/http/client/generator/core/template/ClientMethodTemplate.java#L1422-L1446
[J5]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-java/generator/http-client-generator-core/src/main/java/com/microsoft/typespec/http/client/generator/core/template/ClientMethodTemplate.java#L1024-L1056
[P1]: https://github.com/Azure/azure-sdk-for-python/blob/e5345c9da5382ac718401360bd48bda350e3e3c3/sdk/core/azure-core/azure/core/paging.py#L71-L119
[P4]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/generator/pygen/codegen/serializers/builder_serializer.py#L1597-L1652
[P5]: https://github.com/microsoft/typespec/blob/64ff7c6b9ac1463bbf0e6c1667fa4ae928b206ab/packages/http-client-python/generator/pygen/codegen/serializers/builder_serializer.py#L1745-L1782
[T1]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/static/static-helpers/pagingHelpers.ts#L176-L221
[T2]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-ts/static/static-helpers/pagingHelpers.ts#L251-L264
[T4]: https://github.com/Azure/azure-sdk-for-js/blob/52eb93e0e8bebf8b90e12c5ce6d59aa925291e6f/sdk/core/core-paging/src/getPagedAsyncIterator.ts#L28-L39
[G1]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/pager.go#L58-L106
[G2]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/pager.go#L135-L167
[G3]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/request.go#L44-L53
[G4]: https://github.com/Azure/azure-sdk-for-go/blob/ebcf913f7a0f90c1a3d0e1520c2752041c6c2695/sdk/azcore/runtime/policy_api_version.go#L56-L75
[G5]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/codegen/core/request-handler.ts#L305-L368
[G6]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/codegen/core/operations.ts#L812-L869
[G7]: https://github.com/Azure/typespec-azure/blob/8f4fc2f3b13f1e534ec76a42011e9f43025ec752/packages/typespec-go/src/codegen/core/operations.ts#L766-L798
[R1]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/pager.rs#L34-L62
[R2]: https://github.com/Azure/azure-sdk-for-rust/blob/fc8cef4207d1e2cbfb04094a102999d5cf3d8000/sdk/core/azure_core/src/http/pager.rs#L512-L574
[R3]: https://github.com/Azure/typespec-rust/blob/fdafd98114a2886ac7efe4427c3bdb4cd55b0481/packages/typespec-rust/src/codegen/clients.ts#L1565-L1616
