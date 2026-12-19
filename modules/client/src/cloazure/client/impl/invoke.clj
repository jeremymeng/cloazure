(ns cloazure.client.impl.invoke
  (:require [clojure.string :as str]
            [cloazure.client.impl.client :as client]
            [cloazure.client.impl.doc :as docs]
            [cloazure.core.anomaly :as anomaly :refer [check-keys! fail! incorrect!]]
            [cloazure.core.errors :as errors]
            [cloazure.core.future :as future]
            [cloazure.core.http :as core-http]
            [cloazure.core.serde.body :as body]
            [cloazure.core.serde.json :as json]
            [cloazure.core.util :as util]
            [cloazure.descriptor.codec :as codec])
  (:import (clojure.lang ExceptionInfo IObj)
           (java.io InputStream)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(defn- join-url
  "Joins a base URL and path with exactly one slash between them."
  [^String endpoint ^String path]
  (let [slash-end? (str/ends-with? endpoint "/")
        slash-start? (str/starts-with? path "/")]
    (cond
      (= "" path) endpoint
      (and slash-end? slash-start?) (str endpoint (subs path 1))
      (or slash-end? slash-start?) (str endpoint path)
      :else (str endpoint "/" path))))

(defn operation-ctx
  "The [:cloazure/ctx :operation] identity of descriptor operation op, read by
   tracing policies (ADR 0027). It carries the descriptor's
   :resource-provider-namespace, when it has one (ADR 0028)."
  [client op]
  (let [{:keys [descriptor]} client
        rp-namespace (get-in descriptor [:service :resource-provider-namespace])]
    (cond-> {:service (get-in descriptor [:service :id])
             :client (get-in descriptor [:operations op :client])
             :op op}
      rp-namespace (assoc :resource-provider-namespace rp-namespace))))

(defn with-ctx
  "Applies call headers, cancellation, timeouts and tracing identity to a wire request."
  ([wire opts] (with-ctx wire opts nil))
  ([wire opts operation]
   (let [ctx (cond-> (into {} (remove (comp nil? val)) (select-keys opts [:cancel :timeout-ms :try-timeout-ms]))
               operation (assoc :operation operation))]
     (cond-> (update wire :headers merge (:headers opts))
       (seq ctx) (assoc :cloazure/ctx ctx)))))

(defn send-async
  "The single request path: sends a wire request through the client's
   pipeline and completes the returned future with (handle response).
   Cancelling the returned future cancels the pipeline call."
  ([client wire opts handle] (send-async client wire opts nil handle))
  ([client wire opts operation handle]
   (let [^CompletableFuture source (client/dispatch client (with-ctx wire opts operation))
         result (CompletableFuture.)]
     (.whenComplete result
                    (fn [_ _]
                      (when (.isCancelled result)
                        (.cancel source true))))
     (.whenComplete source
                    (fn [response error]
                      (cond
                        error (.completeExceptionally result (future/unwrap error))
                        (.isDone result) (body/discard! response)
                        :else (try
                                (.complete result (handle response))
                                (catch Throwable t
                                  (body/discard! response)
                                  (.completeExceptionally result t))))))
     result)))

(defn- return-mode
  [opts]
  (let [throw? (get opts :throw? true)]
    [throw? (get opts :return (if throw? :body :response))]))

(defn- error-response
  "The :throw? false result for an error status: the response with its body
   decoded by decode-error (a fn of the body bytes and the ex-data, returning
   nil to fall back to the generic decoding), and the ex-data that would have
   been thrown under :cloazure/error."
  [response decode-error]
  (let [bytes (body/->bytes (:body response))
        data (ex-data (errors/response->ex-info (assoc response :body bytes)))
        safe-bytes (get-in data [:cloazure/response :body])]
    {:status (:status response)
     :headers (:headers response)
     :body (or (decode-error safe-bytes data) (:body data))
     :cloazure/error (dissoc data :cloazure/response)}))

(defn- handle
  "Common response handling. success? decides the status; decode turns a
   successful response into a result; decode-error is as in error-response."
  [opts response success? decode decode-error]
  (let [[throw? return] (return-mode opts)]
    (cond
      (not (success? (:status response)))
      (cond
        throw? (throw (errors/response->ex-info response))
        (= :raw return) response
        :else (error-response response decode-error))

      (= :raw return) response

      :else
      (let [result (decode response)]
        (if (= :response return)
          {:status (:status response) :headers (:headers response) :body result}
          result)))))

(def request-keys
  "Keys common to all raw request maps, including requests used by paging and LROs."
  #{:method :path :url :query :headers :body :opts})

(defn- media-type
  [headers]
  (some-> (get headers "content-type") (str/split #";" 2) first str/trim util/lower-case))

(defn- json-media?
  [media]
  (boolean (and media (or (= "application/json" media) (= "text/json" media)
                          (and (str/starts-with? media "application/") (str/ends-with? media "+json"))))))

(defn decode-raw-body
  "JSON bodies decode with string keys, text/* and XML bodies to a String,
   anything else to a byte array. An empty body is nil."
  [{:keys [headers] :as response}]
  (let [media (media-type headers)
        bytes (body/->bytes (:body response))]
    (when (and bytes (pos? (alength ^bytes bytes)))
      (cond
        (json-media? media) (json/decode bytes)
        (and media (or (str/starts-with? media "text/") (str/ends-with? media "xml")))
        (String. ^bytes bytes (core-http/charset headers))
        :else bytes))))

(defn with-response-meta
  "Attaches raw status and headers to a decoded collection."
  [result response]
  (if (and (instance? IObj result) (coll? result))
    (vary-meta result assoc :cloazure/response (select-keys response [:status :headers]))
    result))

(defn- query-value
  [v]
  (cond
    (string? v) v
    (or (number? v) (boolean? v) (keyword? v)) (if (keyword? v) (name v) (str v))
    (sequential? v) (mapv query-value v)
    :else (incorrect! ":query values must be strings, numbers, booleans or vectors of them")))

(defn- json-data
  "Converts keyword map keys to strings, recursively, so JSON object keys
   sort consistently; values are left to the JSON encoder."
  [x]
  (cond
    (map? x) (persistent! (reduce-kv (fn [m k v]
                                       (assoc! m (if (keyword? k) (subs (str k) 1) k) (json-data v)))
                                     (transient {}) x))
    (sequential? x) (mapv json-data x)
    :else x))

(defn raw-wire-request
  "Builds the raw wire request used by regular calls, page fetches and LRO starts."
  [client {:keys [method path url query headers body]}]
  (let [method (or method :get)
        _ (when-not (simple-keyword? method)
            (incorrect! ":method must be an unqualified keyword such as :get"))
        base (:endpoint client)
        url (cond
              url (if (core-http/http-url? url) url (incorrect! ":url must be an absolute http(s) URL"))
              base (join-url base (or path ""))
              :else (incorrect! "This client has no :endpoint; pass an absolute :url"))
        _ (when-not (or (nil? query) (map? query))
            (incorrect! ":query must be a map"))
        query (into {} (map (fn [[k v]] [(client/wire-name k "Query") (query-value v)])) query)
        query (cond-> query
                (and (:api-version client) (not (contains? query "api-version")))
                (assoc "api-version" (:api-version client)))
        headers (client/wire-headers headers)
        json? (or (map? body) (vector? body))]
    (when-not (or (nil? body) json? (bytes? body) (string? body) (instance? InputStream body) (fn? body))
      (incorrect! ":body must be a map or vector (sent as JSON), bytes, a String, an InputStream or a function"))
    (cond-> {:method (keyword (util/lower-case (name method))) :url url :query query :headers headers}
      json? (assoc :body (json/encode-string (json-data body)))
      (and json? (not (contains? headers "content-type"))) (assoc-in [:headers "content-type"] "application/json")
      (and (some? body) (not json?)) (assoc :body body))))

(defn request-async
  "Runs a raw call and applies the selected return mode to the response."
  [client req]
  (try
    (client/check-client! client)
    (check-keys! req request-keys "request")
    (let [opts (client/call-opts client (:opts req))]
      (send-async client (raw-wire-request client req) opts
                  (fn [response]
                    (handle opts response #(< % 400)
                            #(cond-> (decode-raw-body %)
                               (= :body (second (return-mode opts))) (with-response-meta %))
                            (constantly nil)))))
    (catch Exception error
      (future/failed error))))

(defn validate!
  "Validates the request or decoded result when :validate enables that direction."
  [opts direction descriptor op value & [client-params]]
  (let [mode (:validate opts)]
    (when (or (= :both mode) (= direction mode))
      (if-let [f (try (requiring-resolve 'cloazure.malli/validate!) (catch Exception _ nil))]
        (f descriptor op direction value {:keys (get opts :keys :kebab) :client-params client-params})
        (fail! anomaly/unsupported ":validate needs cloazure.malli (io.github.jeremymeng/cloazure-malli) on the classpath" nil)))))

(defn declared-status?
  "Tests whether an operation declares this HTTP status."
  [operation status]
  (boolean (some #(some #{status} (:status %)) (:responses operation))))

(defn- typed-error
  "Decodes an error body with the operation's error type; the generic Azure
   error shape (no error type) becomes {:error <kebab-cased error>}."
  [descriptor operation content-type key-style]
  (fn [bytes data]
    (let [error-type (get-in operation [:error :type])]
      (or (when (and error-type (map? (:body data)))
            (try (codec/decode-body descriptor error-type bytes content-type {:keys key-style})
                 (catch ExceptionInfo _ nil)))
          (when (:error data) {:error (:error data)})))))

(defn- with-header-collections
  [descriptor op response opts result]
  (if (= :response (second (return-mode opts)))
    (let [headers (:headers (codec/declared-response descriptor op (:status response)))]
      (if (some :header-prefix headers)
        (vary-meta result assoc :cloazure/headers
                   (or (:cloazure/headers (meta (:body result)))
                       (codec/decode-headers descriptor headers (:headers response) opts)))
        result))
    result))

(defn- check-invocation!
  [invocation]
  (check-keys! invocation #{:op :request :opts} "invocation")
  (when-not (contains? invocation :op)
    (incorrect! "The invocation map needs :op"))
  (when-not (or (nil? (:request invocation)) (map? (:request invocation)))
    (incorrect! ":request must be a map")))

(defn encode-wire
  "The wire request for operation op and a request map."
  [client op request key-style]
  (let [{:keys [method endpoint path query headers] :as encoded}
        (codec/encode-request (:descriptor client) op (:client-params client) request {:keys key-style})]
    (cond-> {:method method :url (join-url endpoint path) :query query :headers headers}
      (contains? encoded :body) (assoc :body (:body encoded)))))

(defn invoke-async
  "Encodes an operation call and completes with its decoded result or service error."
  [client invocation]
  (try
    (client/check-descriptor-client! client)
    (check-invocation! invocation)
    (let [{:keys [descriptor client-params]} client
          op (docs/operation! client (:op invocation))
          operation (get-in descriptor [:operations op])
          opts (client/call-opts client (:opts invocation))
          key-style (get opts :keys :kebab)
          request (or (:request invocation) {})
          _ (validate! opts :request descriptor op request client-params)
          wire (encode-wire client op request key-style)]
      (send-async client wire opts (operation-ctx client op)
                  (fn [response]
                    (->> (handle opts response #(declared-status? operation %)
                                 (fn [response]
                                   (let [result (codec/decode-response descriptor op response {:keys key-style})]
                                     (validate! opts :response descriptor op result)
                                     result))
                                 (typed-error descriptor operation
                                              (get-in response [:headers "content-type"]) key-style))
                         (with-header-collections descriptor op response opts)))))
    (catch Exception error
      (future/failed error))))

(defn invoke
  "The blocking invocation shared by the facade and generated operation functions."
  [client invocation]
  (future/deref-unwrapped (invoke-async client invocation)))

(defn exists?
  "Invokes a bodyless HEAD existence operation with service errors enabled."
  [client {:keys [opts] :as invocation}]
  (client/check-descriptor-client! client)
  (check-invocation! invocation)
  (let [op (docs/operation! client (:op invocation))
        {:keys [http responses paging lro]} (get-in client [:descriptor :operations op])]
    (when-not (and (= :head (:method http))
                   (nil? paging)
                   (nil? lro)
                   (= #{204 404} (into #{} (mapcat :status) responses))
                   (every? (comp nil? :type) responses))
      (incorrect! "exists? requires a HEAD operation with bodyless 204 and 404 responses"
                  {:op op}))
    (when-not (or (nil? opts) (map? opts))
      (incorrect! ":opts must be a map"))
    (when (or (contains? opts :return) (contains? opts :throw?))
      (incorrect! ":return and :throw? don't apply to exists?"))
    (= 204 (:status (invoke client (assoc invocation :opts (assoc opts :return :response :throw? true)))))))
