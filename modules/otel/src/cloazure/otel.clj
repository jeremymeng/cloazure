(ns cloazure.otel
  "OpenTelemetry tracing for cloazure clients (docs/architecture.md §9, ADR 0027).

     (az/client {... :pipeline {:tracing (otel/tracing {:namespace \"Microsoft.KeyVault\"})}})

   adds an INTERNAL span per operation call, named <client>.<op> from the
   descriptor (e.g. secret-client.get-secret), and a CLIENT span per HTTP
   attempt, named by its HTTP method, as its child. Each attempt carries a W3C
   traceparent header. Only the OpenTelemetry API is used: without an
   OpenTelemetry SDK (or with GlobalOpenTelemetry unset) spans are no-ops and
   no header is sent."
  (:require [cloazure.core.policies.logging :as logging]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (io.opentelemetry.api GlobalOpenTelemetry OpenTelemetry)
           (io.opentelemetry.api.common AttributeKey)
           (io.opentelemetry.api.trace Span SpanBuilder SpanKind StatusCode Tracer)
           (io.opentelemetry.api.trace.propagation W3CTraceContextPropagator)
           (io.opentelemetry.context Context ContextKey Scope)
           (io.opentelemetry.context.propagation TextMapPropagator TextMapSetter)
           (java.io InputStream)
           (java.net URI)
           (java.util HashMap Locale Map Properties)
           (java.util.concurrent CompletableFuture CompletionException ExecutionException)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(def instrumentation-scope
  "The OpenTelemetry instrumentation scope (tracer) name."
  "cloazure")

(def ^:private version
  (delay
    (or (when-let [resource (io/resource "META-INF/maven/io.github.jeremymeng/cloazure-otel/pom.properties")]
          (try
            (with-open [in (io/input-stream resource)]
              (.getProperty (doto (Properties.) (.load ^InputStream in)) "version"))
            (catch Exception _ nil)))
        "dev")))

(def ^:private resource-provider-namespace (AttributeKey/stringKey "azure.resource_provider.namespace"))
(def ^:private client-request-id-key (AttributeKey/stringKey "azure.client.request.id"))
(def ^:private service-request-id-key (AttributeKey/stringKey "azure.service.request.id"))
(def ^:private http-method (AttributeKey/stringKey "http.request.method"))
(def ^:private http-status (AttributeKey/longKey "http.response.status_code"))
(def ^:private resend-count (AttributeKey/longKey "http.request.resend_count"))
(def ^:private url-full (AttributeKey/stringKey "url.full"))
(def ^:private server-address (AttributeKey/stringKey "server.address"))
(def ^:private server-port (AttributeKey/longKey "server.port"))
(def ^:private user-agent (AttributeKey/stringKey "user_agent.original"))
(def ^:private error-type (AttributeKey/stringKey "error.type"))

(def ^:private operation-key
  "Marks a Context inside a cloazure operation span, to suppress nested ones."
  (ContextKey/named "cloazure-operation"))

(def ^:private header-setter
  (reify TextMapSetter
    (set [_ carrier k v]
      (when carrier
        (.put ^Map carrier (.toLowerCase ^String k Locale/ROOT) v)))))

(defn- unwrap
  [^Throwable error]
  (if (and (or (instance? CompletionException error) (instance? ExecutionException error))
           (.getCause error))
    (recur (.getCause error))
    error))

(defn- exception-type
  "error.type for a failure: the anomaly category when there is one (e.g.
   cognitect.anomalies/unavailable), otherwise the exception class name."
  [error]
  (let [error (unwrap error)]
    (if-let [category (:cognitect.anomalies/category (ex-data error))]
      (subs (str category) 1)
      (.getName (class error)))))

(defn- put-string
  ^SpanBuilder [^SpanBuilder builder ^AttributeKey k v]
  (if (string? v) (.setAttribute builder k v) builder))

(defn- end-span!
  "Ends span when result completes: a response sets its status code and
   x-ms-request-id, and a status of 400 or more, like a failure, marks the
   span as an error with error.type."
  ^CompletableFuture [^Span span ^CompletableFuture result response-attributes?]
  (.whenComplete result
                 (reify BiConsumer
                   (accept [_ response error]
                     (try
                       (if error
                         (let [kind (exception-type error)]
                           (.setAttribute span ^AttributeKey error-type kind)
                           (.setStatus span StatusCode/ERROR kind))
                         (let [status (:status response)]
                           (when (and response-attributes? (integer? status))
                             (.setAttribute span ^AttributeKey http-status (Long/valueOf (long status)))
                             (when-let [id (get-in response [:headers "x-ms-request-id"])]
                               (.setAttribute span ^AttributeKey service-request-id-key ^String id)))
                           (when (and (integer? status) (>= (long status) 400))
                             (.setAttribute span ^AttributeKey error-type (str status))
                             (.setStatus span StatusCode/ERROR))))
                       (finally (.end span)))))))

(defn- traced
  "Runs (next request) and returns a future that completes like its result
   once span has ended, so the span is exported before the caller sees the
   outcome. A synchronous throw ends the span as an error and is rethrown."
  [^Span span next request response-attributes?]
  (let [result (try (next request)
                    (catch Throwable t
                      (end-span! span (CompletableFuture/failedFuture t) false)
                      (throw t)))]
    (if (instance? CompletableFuture result)
      (let [out (CompletableFuture.)]
        (.whenComplete (end-span! span result response-attributes?)
                       (reify BiConsumer
                         (accept [_ response error]
                           (if error
                             (.completeExceptionally out (unwrap error))
                             (.complete out response)))))
        out)
      (do (.end span) result))))

(defn- check-options
  [{:keys [open-telemetry propagator additional-allowed-query-params] :as options}]
  (when-not (and (map? options)
                 (or (nil? open-telemetry) (instance? OpenTelemetry open-telemetry))
                 (or (nil? propagator) (instance? TextMapPropagator propagator))
                 (or (nil? (:namespace options)) (string? (:namespace options)))
                 (every? string? additional-allowed-query-params))
    (throw (ex-info "Tracing options need an OpenTelemetry :open-telemetry, a TextMapPropagator :propagator, a string :namespace and strings for :additional-allowed-query-params"
                    {:cognitect.anomalies/category :cognitect.anomalies/incorrect
                     :cognitect.anomalies/message "Invalid tracing options"})))
  options)

(defn- tracer-fn
  [open-telemetry]
  (if open-telemetry
    (let [tracer (.getTracer ^OpenTelemetry open-telemetry instrumentation-scope ^String @version)]
      (constantly tracer))
    #(.getTracer (GlobalOpenTelemetry/get) instrumentation-scope ^String @version)))

(defn- parent-context
  ^Context [request]
  (let [ctx (get-in request [:cloazure/ctx :trace-ctx])]
    (if (instance? Context ctx) ctx (Context/current))))

(defn operation-policy
  "Middleware for the client's :tracing-operation entry (the front of the
   :per-call slot). For a request whose [:cloazure/ctx :operation] names a
   descriptor operation ({:service :client :op}, set by cloazure.client), it
   starts an INTERNAL span <client>.<op> with
   azure.resource_provider.namespace (the :namespace option, else the
   descriptor's service resource-provider-namespace, ADR 0028) and
   azure.client.request.id, parented to [:cloazure/ctx :trace-ctx] or the
   current Context. The span's Context is passed on in :trace-ctx, so attempt
   spans on retry threads are its children. Requests without an operation
   (raw `request`s), and operations called inside another cloazure operation
   span, pass through without one. Options are as for `tracing`."
  ([] (operation-policy {}))
  ([options]
   (let [{:keys [open-telemetry] ns-value :namespace} (check-options options)
         tracer (tracer-fn open-telemetry)]
     (fn [next]
       (fn [request]
         (if-let [{:keys [client op] :as operation} (when-not (.get (parent-context request) ^ContextKey operation-key)
                                                      (get-in request [:cloazure/ctx :operation]))]
           (let [parent (parent-context request)
                 span-name (if client (str (name client) "." (name op)) (name op))
                 span (-> (.spanBuilder ^Tracer (tracer) span-name)
                          (.setParent parent)
                          (.setSpanKind SpanKind/INTERNAL)
                          (put-string resource-provider-namespace
                                      (or ns-value (:resource-provider-namespace operation)))
                          (put-string client-request-id-key (get-in request [:headers "x-ms-client-request-id"]))
                          (.startSpan))
                 ctx (.with (.with parent span) ^ContextKey operation-key true)]
             (with-open [_ ^Scope (.makeCurrent ctx)]
               (traced span next (assoc-in request [:cloazure/ctx :trace-ctx] ctx) false)))
           (next request)))))))

(defn- default-port
  [^URI uri]
  (if (not= -1 (.getPort uri))
    (.getPort uri)
    (case (some-> (.getScheme uri) (.toLowerCase Locale/ROOT))
      "https" 443
      "http" 80
      nil)))

(defn attempt-policy
  "Middleware for the :tracing SDK slot (inside retry, after auth). Each HTTP
   attempt gets a CLIENT span named by its method, parented to
   [:cloazure/ctx :trace-ctx] or the current Context, with
   http.request.method, url.full (query values outside the logging
   allow-list redacted), server.address, server.port, azure.client.request.id,
   user_agent.original and, from the second attempt, http.request.resend_count;
   the response adds http.response.status_code and azure.service.request.id.
   A status of 400 or more or a failure sets error.type and ERROR status.
   The propagator (W3C trace context by default) injects traceparent into the
   request headers, replacing any already there. Options are as for `tracing`."
  ([] (attempt-policy {}))
  ([options]
   (let [{:keys [open-telemetry propagator additional-allowed-query-params]} (check-options options)
         tracer (tracer-fn open-telemetry)
         ^TextMapPropagator propagator (or propagator (W3CTraceContextPropagator/getInstance))
         query-allowed (into logging/default-allowed-query-params
                             (map #(str/lower-case %)) additional-allowed-query-params)]
     (fn [next]
       (fn [request]
         (let [parent (parent-context request)
               method (str/upper-case (name (:method request)))
               uri (try (URI. ^String (:url request)) (catch Exception _ nil))
               attempt (get-in request [:cloazure/ctx :attempt])
               port (some-> uri default-port long)
               span (-> (.spanBuilder ^Tracer (tracer) method)
                        (.setParent parent)
                        (.setSpanKind SpanKind/CLIENT)
                        (.setAttribute ^AttributeKey http-method method)
                        (.setAttribute ^AttributeKey url-full (logging/sanitized-url request query-allowed))
                        (put-string server-address (when uri (.getHost ^URI uri)))
                        (put-string client-request-id-key (get-in request [:headers "x-ms-client-request-id"]))
                        (put-string user-agent (get-in request [:headers "user-agent"])))
               _ (when port (.setAttribute span ^AttributeKey server-port (Long/valueOf (long port))))
               _ (when (and (integer? attempt) (> (long attempt) 1))
                   (.setAttribute span ^AttributeKey resend-count (Long/valueOf (dec (long attempt)))))
               span (.startSpan span)
               ctx (.with parent span)
               carrier (HashMap.)]
           (.inject propagator ctx carrier header-setter)
           (traced span next
                   (cond-> request
                     (seq carrier) (update :headers merge (into {} carrier)))
                   true)))))))

(defn tracing
  "The client :pipeline :tracing value: {:operation (operation-policy options)
   :attempt (attempt-policy options)}. Options:

     :open-telemetry  an io.opentelemetry.api.OpenTelemetry; default
                      GlobalOpenTelemetry, looked up on every call
     :namespace       the service's resource provider namespace for the
                      operation spans' azure.resource_provider.namespace,
                      e.g. \"Microsoft.KeyVault\". Defaults to the
                      descriptor's service resource-provider-namespace;
                      when given, it overrides that (ADR 0028)
     :propagator      a TextMapPropagator; default W3C trace context
                      (traceparent and tracestate)
     :additional-allowed-query-params
                      query parameter names, besides api-version, whose
                      values url.full keeps"
  ([] (tracing {}))
  ([options]
   {:operation (operation-policy options)
    :attempt (attempt-policy options)}))
