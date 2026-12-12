# JDK HTTP transport

`cloazure.http.jdk/http-client` implements
`cloazure.core.protocols/HttpClient` using JDK 17+ `sendAsync`.

```clojure
(require '[cloazure.http.jdk :as jdk]
         '[cloazure.core.protocols :as http]
         '[cloazure.core.future :as future])

(def transport
  (jdk/http-client {:connect-timeout-ms 5000
                    :read-timeout-ms 30000
                    :version :http-2}))

(with-open [body (:body (future/deref-unwrapped
                        (http/send! transport
                                    {:method :get
                                     :url "https://example.com"
                                     :cloazure/ctx {:try-timeout-ms 60000}})))]
  (slurp body))
```

Request bodies can be nil, byte arrays, UTF-8 strings, InputStreams, or a
zero-arg function returning an InputStream. The transport calls the function
once per send, which lets the retry and redirect policies resend the body.
Responses contain status, lower-case headers (multiple values joined with
`, `), a streaming InputStream, and the original request. HTTP/2 pseudo-headers
(names starting with `:`) are excluded; the status is available as `:status`.
Non-2xx statuses are returned as data. The optional query map is percent-encoded
and appended to any query already present in the URL.

HTTP/2 is preferred by default, with the JDK's HTTP/1.1 fallback;
`:version :http-1.1` forces HTTP/1.1. The JDK default proxy selector and JVM
proxy settings apply. Redirects are disabled: use the pipeline redirect
policy instead.

Timeouts are optional positive millisecond integers:

- `:connect-timeout-ms` limits connection establishment.
- `:read-timeout-ms` limits waiting for response headers and each blocking
  response-body read. It does not impose a deadline while the caller is
  idle between reads.
- Request context `:try-timeout-ms` limits the entire attempt, including
  streamed body consumption. Overall `:timeout-ms` belongs to the pipeline.

The transport watches the context `:cancel` token before sending and until
the response body is closed or reaches EOF. Cancellation aborts the JDK
request and closes any response stream. It preserves the token's anomaly
reason (`interrupted` for cancellation, `unavailable` for overall timeout).
Transport timeouts and connection failures use `unavailable`; failures
before headers complete the future exceptionally, and body-read failures
throw anomaly-bearing `ex-info` from the stream.

Cancellation and timeouts abort the underlying exchange even while it is
still waiting for response headers, so the connection is released promptly.
This relies on JDK 17+ (`sendAsync` cancellation was fixed in JDK 16 by
JDK-8245462 / JDK-8252515), which is cloazure's minimum runtime.

Always close response bodies, even when ignoring an HTTP error response.
Closing or reaching EOF releases timers and cancellation listeners.
