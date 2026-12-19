(ns cloazure.client
  "cloazure-client: a generic Azure ServiceClient (docs/architecture.md
  section 7, ADR 0021), in two layers.

  The base layer needs no descriptor. It is an HTTP client with the standard
  Azure pipeline (telemetry, request id, retry, optional redirects, bearer
  auth, logging) and raw requests:

    (def arm (client {:endpoint    \"https://management.azure.com\"
                      :credential  (identity/default-credential)
                      :scopes      [\"https://management.azure.com/.default\"]
                      :api-version \"2022-12-01\"}))
    (request arm {:method :get :path \"/subscriptions\"})  ; => {\"value\" [...]}
    (request-async arm {...})                             ; CompletableFuture

  The descriptor layer adds operations from a TypeSpec service descriptor
  (cloazure.descriptor.load), sent through the same pipeline and request
  path:

    (def kv (client {:descriptor (load/from-resource \"...\")
                     :endpoint   \"https://myvault.vault.azure.net\"
                     :credential (identity/default-credential)}))
    (ops kv)                                            ; => [:get-secret ...]
    (doc kv :get-secret)                                ; => docs as data
    (invoke kv {:op :get-secret :request {:secret-name \"foo\"}})
    (invoke-async kv {:op :get-secret :request {...}})  ; CompletableFuture
    (items kv {:op :get-secrets})                       ; lazy seq of items
    (pages kv {:op :get-secrets})                       ; lazy seq of pages
    @(begin arm {:op :resource-groups-delete :request {...}}) ; LRO result
    (sub-clients kv)                                    ; descendant group names
    (sub-client kv :deleted-secrets)                    ; one operation group
    (defservice kv-ops kv)                              ; kv-ops/get-secret etc.

  Operations are encoded and decoded by cloazure.descriptor.codec. Error
  responses become ex-info from cloazure.core.errors. Paging uses
  cloazure.core.paging (ADR 0023) and LROs cloazure.core.lro (ADR 0024).

  Use `await` to wait on an async API's CompletableFuture and throw any
  original anomaly directly. `-async` denotes a future-returning operation;
  `!` denotes a local state change, e.g. `poll!` advances a poller.

  defservice lives in cloazure.client.defservice (ADR 0026)."
  (:refer-clojure :exclude [await])
  (:require [cloazure.client.defservice :as defservice]
            [cloazure.client.impl.client :as client]
            [cloazure.client.impl.doc :as docs]
            [cloazure.client.impl.invoke :as invoke]
            [cloazure.client.impl.lro :as lro]
            [cloazure.client.impl.paging :as paging]
            [cloazure.core.anomaly :refer [incorrect!]]
            [cloazure.core.future :as future]
            [cloazure.core.lro :as core-lro]
            [cloazure.core.paging :as core-paging])
  (:import (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(defn client?
  "True if x was returned by `client`."
  [x]
  (client/client? x))

(defn client
  "Creates a client. Options:

     :endpoint     base URL string for `request` paths. With a descriptor,
                   endpoint parameter values keyed by parameter name, or a
                   string when the endpoint template has one parameter.
     :api-version  added as the api-version query parameter of `request`s
                   that don't set it, and the default for a descriptor's
                   :api-version client parameter
     :credential   a TokenCredential or a key-credential from
                   cloazure.core.credential; its type selects the scheme
                   when a descriptor supports both. No implicit default.
     :api-key-header overrides a descriptor's API-key header name
     :insecure-allow-credential-with-http? allow clear-text credentials on HTTP
                   (false by default; use only with trusted endpoints)
     :scopes       token scopes; required with a token credential unless the
                   descriptor declares oauth2 scopes
     :tenant-id    tenant passed to the credential
     :pipeline     {:retry     retry-policy options, or false to disable
                    :logging   logging-policy options, or false to disable
                    :redirect  true to follow redirects (off by default)
                    :tracing   {:operation policy :attempt policy}, e.g.
                               from cloazure.otel/tracing (off by default).
                               :attempt fills the :tracing slot; :operation
                               leads the :per-call slot as :tracing-operation
                    :policies  user {:name :position :policy} entries
                    :transport an HttpClient or send function; defaults to a
                               shared cloazure.http.jdk client}
     :opts         default per-call options (see `request` and `invoke`)

   Descriptor layer (optional):
     :descriptor   a descriptor from cloazure.descriptor.load; enables `ops`,
                   `doc`, `invoke` and `invoke-async`. A credential is then
                   required when the descriptor declares auth but not :none.
     :client       the descriptor client (keyword); defaults to the only root
     :params       client parameters keyed by name, e.g. :subscription-id
                   (endpoint parameters are accepted here too). Each request
                   may override any client parameter; unset ones fall back to
                   the descriptor default.

   The pipeline is assembled once (cloazure.core.pipeline/assemble) and
   available via read-only :pipeline lookup. A client is not a map; use
   `with-descriptor`, `with-defaults` or `sub-client` to derive one.
   The caller owns an explicitly supplied transport; clients never close it.
   Invalid options throw an incorrect anomaly."
  [options]
  (client/client options))

(defn with-descriptor
  "Returns client with a descriptor bound, keeping its pipeline (including
   its auth policy and scopes). options are :descriptor (required),
   :client, :endpoint and :params, as for `client`. Without :endpoint, the
   client's base URL fills the descriptor's single endpoint parameter."
  [client options]
  (client/with-descriptor client options))

(defn with-defaults
  "Returns a descriptor client with `params` merged over its current client
   parameter bindings, including endpoint parameters. An explicit nil
   clears a binding (a required endpoint parameter still needs a value or a
   descriptor default). Per-request parameters take precedence. The
   original client, operation scope, pipeline and call options are unchanged."
  [client params]
  (client/with-defaults client params))

(defn sub-client
  "Narrows a descriptor client to one of its sub-clients (a TCGC operation
   group, descriptor spec section 3): `ops`, `doc`, `example`, `invoke` and paging then
   see only that sub-client's operations and its own sub-clients'. The
   result shares the pipeline, client parameters and :opts. client-name is
   a keyword (or string) naming the client itself or a descendant; anything
   else throws an incorrect anomaly listing the candidates.

     (ops (sub-client kv :deleted-secrets))  ; => [:get-deleted-secret]"
  [client client-name]
  (client/sub-client client client-name))

(defn sub-clients
  "The descriptor client's descendant client names, sorted. Does not include
   the client itself; a leaf returns []. See `sub-client`."
  [client]
  (client/check-descriptor-client! client)
  (docs/sub-clients client))

(defn await
  "Waits for a CompletableFuture and returns its result, throwing the
   original ex-info failure directly. Other Java exceptions are reported
   as ex-info with their cause. Use with `invoke-async`, `request-async`,
   `begin-async`, `wait-async`, and `page-async`."
  [pending]
  (when-not (instance? CompletableFuture pending)
    (incorrect! "Expected a CompletableFuture from a client async call"))
  (future/deref-unwrapped pending))

(defmacro defservice
  "Interns one function var per operation of a descriptor client into the
   namespace ns-sym (created when missing), so that

     (defservice kv-ops kv)
     (kv-ops/get-secret {:secret-name \"foo\"})

   is (invoke kv {:op :get-secret :request {:secret-name \"foo\"}}).
   Calling a generated function with no arguments sends an empty request
   map. Paging, LRO and async wrappers go into sibling namespaces, so
   their names can't collide with operation names:

     (kv-ops.async/get-secret {:secret-name \"foo\"})  ; invoke-async
     (kv-ops.items/get-secrets)                       ; items
     ;; also kv-ops.pages, kv-ops.begin and kv-ops.begin-async

   With {:client-arg? true} the functions take the client first:

     (defservice kv-ops kv {:client-arg? true})
     (kv-ops/get-secret other-kv {:secret-name \"foo\"})

   {:wrappers #{:items}} limits which wrapper kinds are generated.

   See cloazure.client.defservice/intern-ops! for details."
  ([ns-sym client-expr]
   `(defservice/intern-ops! '~ns-sym ~client-expr))
  ([ns-sym client-expr options]
   `(defservice/intern-ops! '~ns-sym ~client-expr ~options)))

(defn request-async
  "Sends a raw HTTP request through the client's pipeline and returns a
   CompletableFuture of its result. req is

     {:method  :get (default), :post, ...
      :path    resolved against the client's :endpoint (sent as given, so
               percent-encode path segments yourself), or
      :url     an absolute URL instead
      :query   {\"name\" \"value\" | [\"v1\" \"v2\"]}; numbers and booleans
               become strings. The client's :api-version is added unless set.
      :headers {\"name\" \"value\"}; names are lower-cased
      :body    a map or vector is sent as JSON (content-type
               application/json unless set); bytes, a String, an
               InputStream or a function returning one is sent as-is
      :opts    per-call options, as for `invoke-async` (:keys and :validate
               don't apply)}

   A status below 400 is success. With :return :body (the default) the
   result is the decoded body: JSON with string keys (a map or vector result
   has :cloazure/response {:status :headers} metadata), a String for text
   and XML, a byte array otherwise, or nil when empty. :response and :raw
   work as for operations. A status of 400 or more fails with the
   cloazure.core.errors service error, or with :throw? false returns
   {:status :headers :body :cloazure/error}."
  [client req]
  (invoke/request-async client req))

(defn request
  "Sends a raw HTTP request and waits for its result. See `request-async`."
  [client req]
  (await (request-async client req)))

(defn ops
  "The descriptor client's operation names (its own and its sub-clients'),
   sorted."
  [client]
  (client/check-descriptor-client! client)
  (docs/ops client))

(defn doc
  "Describes an operation as data: its docs, HTTP method and path, request
   parameters (excluding constants, including client parameters and the body
   parameter), responses and error type. Parameter :name is the request map
   key. With cloazure.malli on the classpath, :malli holds
   {:request form :result form}: the Malli forms of the request map and the
   decoded result, keyed in the client's default :keys style (ADR 0025).
   Pass {:schema? false} to omit :malli without loading the optional module.
   {:schema? true} is the default and still works without cloazure.malli."
  ([client op] (doc client op nil))
  ([client op opts]
   (client/check-descriptor-client! client)
   (docs/doc client op opts)))

(defn example
  "Generates a synthetic request map for an operation in the client's scope
   and default :keys style. Requires cloazure.malli and org.clojure/test.check.
   Options: :seed (signed long, default 42) and :size (0 to 100, default 6).
   Some optional fields may appear; bound parameters and descriptor defaults
   are left to the client. No HTTP request is sent. Replace the sample values
   before invoking the operation."
  ([client op] (example client op {}))
  ([client op opts]
   (client/check-descriptor-client! client)
   (docs/example client op opts)))

(defn invoke-async
  "Invokes a descriptor operation asynchronously and returns a
   CompletableFuture of its result. invocation is {:op kw, :request map,
   :opts map}; :opts merge over the client's :opts (with :headers merged):

     :return         :body (default) the decoded result; a map or vector carries
                     :cloazure/headers and :cloazure/response metadata
                     (descriptor spec section 10). :response gives
                     {:status :headers :body <decoded>}. When the operation
                     declares a header collection, this wrapper carries
                     decoded :cloazure/headers even if the body is nil.
                     :raw gives the wire response with its unread InputStream body.
     :throw?         true (default) fails on any status the operation doesn't
                     declare, with cloazure.core.errors/response->ex-info.
                     false returns {:status :headers :body :cloazure/error}
                     instead (body decoded by the operation's error type) and
                     implies :return :response.
     :keys           :kebab (default) or :wire key style for the request and
                     result.
     :validate       nil, :request, :response or :both; needs cloazure.malli.
     :timeout-ms, :try-timeout-ms, :cancel
                     copied into :cloazure/ctx.
     :headers        extra wire headers; they replace encoded headers of the
                     same name.

   The request goes through the same path as `request-async`. Invalid
   invocations and encoding failures fail the future with an incorrect
   anomaly. Cancelling the returned future cancels the call: the pipeline's
   cancel token aborts retries, token fetches and the HTTP request, and the
   future fails with CancellationException."
  [client invocation]
  (invoke/invoke-async client invocation))

(defn invoke-fn
  "An invocation function for cloazure.async/invoke-chan (ADR 0017):
   (fn [request] -> CompletableFuture<result>). request is an invocation map
   plus optional :cloazure/ctx. Its non-nil :cancel token overrides :opts
   :cancel; other context entries are not forwarded. Without a context token,
   invocation/client :opts apply unchanged.

     (async/invoke-chan (az/invoke-fn kv)
                       {:op :get-secret :request {:secret-name \"a\"}
                        :cloazure/ctx {:cancel token}})"
  [client]
  (client/check-descriptor-client! client)
  (fn [request]
    (let [cancel (get-in request [:cloazure/ctx :cancel])]
      (invoke-async client (cond-> (dissoc request :cloazure/ctx)
                             cancel (assoc-in [:opts :cancel] cancel))))))

(defn invoke
  "Invokes a descriptor operation and waits for its result. Takes the same
   invocation map as `invoke-async` and throws its ex-info failures
   directly: an undeclared status throws the service error from
   cloazure.core.errors/response->ex-info, whose ex-data carries the
   Cognitect anomaly category, :status, :error-code and :request-id."
  [client invocation]
  (invoke/invoke client invocation))

(defn exists?
  "Invokes a descriptor HEAD operation that declares bodyless 204 and 404
   responses, such as ARM resource group check-existence. Returns true on 204
   and false on 404; any undeclared status throws. Takes the same invocation
   map as `invoke`, except per-call :return and :throw? are not accepted."
  [client invocation]
  (invoke/exists? client invocation))

(defn begin-async
  "Starts a long-running operation (LRO) and returns a CompletableFuture of
   its poller, once the service accepted it. invocation is one of:

     {:op :request :opts}   an operation with lro metadata (descriptor spec
                            section 7). Its final result decodes as the
                            operation's LRO final-type at its result-path.
     {:op :request :opts :poll {:op :request :pending-statuses}}
                            client-side polling for an operation that isn't
                            an LRO: after the initial request succeeds, the
                            :poll operation is sent until its status is not
                            pending (default #{404}); its decoded response is
                            the result. For example Key Vault's delete-secret
                            polled with get-deleted-secret.
     a raw `request` map    with an optional :lro {:final-state-via kw}; the
                            result is decoded as for `request`.
     {:resume-token s :opts}
                            resumes an operation from `resume-token`, on any
                            client for the same service (an optional :op must
                            match the token's).

   The polling strategy comes from the initial response's headers:
   Operation-Location, then Azure-AsyncOperation, then Location, then the
   resource's provisioningState for PUT and PATCH. Polls are GETs through the
   client pipeline with the :opts context options (:timeout-ms applies to
   each request) and without the initial request's :headers.

   :opts are as for invoke-async except :return and :throw?, which LROs
   reject. The initial request fails with the service error on an undeclared
   status. Use the poller with `wait`, `wait-async`, `poll!`, `poll-async`, `status`,
   `done?`, `result` and `resume-token`."
  [client invocation]
  (lro/begin-async client invocation))

(defn begin
  "Starts a long-running operation and returns its poller once the service
   accepted it. Deref the poller for its result, or use `wait` or
   `wait-async` with polling options. See `begin-async`."
  [client invocation]
  (await (begin-async client invocation)))

(defn wait-async
  "Polls an LRO poller until the operation is done and returns a
   CompletableFuture of its decoded result. Options:

     :interval-ms  delay between polls when the service sends no Retry-After
                   (retry-after-ms, x-ms-retry-after-ms or retry-after); by
                   default the descriptor's polling interval (1000 ms)
     :timeout-ms   stop waiting after this long (unavailable anomaly)
     :cancel       a cloazure.core.cancel token that stops waiting

   A failed or canceled operation fails the future with a fault anomaly
   whose ex-data has :cloazure.lro/status and the service error details.
   Cancelling the future, the token or a timeout stops polling and cancels
   the in-flight request; the operation itself continues on the service, and
   the poller can wait again or be resumed from its token."
  ([poller] (wait-async poller nil))
  ([poller opts] (lro/wait-async poller opts)))

(defn wait
  "Polls an LRO poller until done and returns its decoded result, throwing
   any failure directly. Takes the same options as `wait-async`."
  ([poller] (await (wait-async poller)))
  ([poller opts] (await (wait-async poller opts))))

(defn poll-async
  "Polls an LRO poller once and returns a CompletableFuture of its status
   (see `status`). A done operation does not poll again."
  [poller]
  (core-lro/poll-async poller))

(defn poll!
  "Polls an LRO poller once and returns its status. See `poll-async`."
  [poller]
  (await (poll-async poller)))

(defn status
  "An LRO poller's status: :in-progress, :succeeded, :failed or :canceled."
  [poller]
  (core-lro/status poller))

(defn done?
  "True once an LRO poller's operation has finished, successfully or not."
  [poller]
  (core-lro/done? poller))

(defn result
  "The decoded result of a done LRO poller. Throws the failure of a failed
   or canceled operation, and an incorrect anomaly while it is running."
  [poller]
  (core-lro/result poller))

(defn resume-token
  "An LRO poller's resume token: an EDN string of its polling state (URLs
   and statuses, no credentials or bodies) that `begin` accepts as
   :resume-token, in this or another process."
  [poller]
  (core-lro/resume-token poller))

(defn page-async
  "Fetches one page and returns a CompletableFuture of it. A page is

     {:items        [decoded items]
      :continuation the next page's continuation (a string), or nil on the
                    last page
      :body         the decoded page response}

   with :cloazure/response {:status :headers} metadata.

   invocation is an `invoke` map for a paging operation ({:op :request
   :opts}), or a raw `request` map with an optional :paging spec in
   cloazure.core.paging form (default {:item-path [\"value\"]
   :next-link-path [\"nextLink\"]}), whose pages hold wire JSON. Either may
   carry :continuation to fetch the page at that position instead of the
   first. Next links are fetched with GET and the first request's headers;
   reinjected query parameters take the first request's values, replacing
   any in the link. For an lro-paging operation the first page is the LRO's
   final result (begin, wait, then the page at the LRO result-path); later
   pages are next-link GETs decoded as the LRO final-type.

   :opts are as for invoke-async except :return and :throw?, which paging
   rejects: any undeclared status fails with the service error. Cancelling
   the returned future cancels the request."
  [client invocation]
  (try
    ((paging/page-source client invocation) (:continuation invocation))
    (catch Exception error
      (future/failed error))))

(defn pages
  "A lazy, unchunked seq of pages (see `page-async`), starting at the
   invocation's :continuation (the first page by default). Each page is
   fetched only when the seq is realized that far, so later pages are never
   fetched ahead. Invalid invocations throw right away; request failures
   throw when the failing page is realized."
  [client invocation]
  (core-paging/lazy-pages (paging/page-source client invocation) (:continuation invocation)))

(defn items
  "A lazy seq of decoded items across pages. The next page is fetched only
   after the current page's items are consumed. See `pages`."
  [client invocation]
  (core-paging/lazy-items (pages client invocation)))

(defn pages-reducible
  "Like `pages`, but also supports transduce, into and reduce with an
   initial value. Each traversal fetches pages afresh; reduced stops
   before the next page is fetched."
  [client invocation]
  (core-paging/pages-reducible (paging/page-source client invocation) (:continuation invocation)))

(defn items-reducible
  "Like `items`, but also supports transduce, into and reduce with an
   initial value. Each traversal fetches pages afresh; reduced stops
   as soon as the reducing function has enough items."
  [client invocation]
  (core-paging/items-reducible (pages-reducible client invocation)))

(defn page-fn
  "A page supplier for cloazure.async/items-chan (ADR 0017):
   (fn [request] -> CompletableFuture<page>) that fetches the page at the
   request's :continuation, with its [:cloazure/ctx :cancel] token as the
   :cancel option.

     (async/items-chan (az/page-fn kv {:op :get-secrets}) {})"
  [client invocation]
  (let [source (paging/page-source client invocation)]
    (fn [request]
      (source (:continuation request) (get-in request [:cloazure/ctx :cancel])))))
