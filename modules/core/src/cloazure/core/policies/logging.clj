(ns cloazure.core.policies.logging
  "HTTP logging policy for the :logging SDK slot (W1.4) and logging of
   on-cancel callback exceptions. See ADR 0006 for the allow-lists, levels and
   message format."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.future :as future]
            [cloazure.core.util :as util]
            [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import (java.io InputStream)
           (java.net URI URLDecoder URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(def redacted
  "Replacement for header and query parameter values that aren't allowed."
  "REDACTED")

(def default-allowed-headers
  "Lower-case header names whose values are logged: the .NET/Go Azure default
   list, plus x-ms-error-code (Python) and the retry delay headers read by the
   retry policy (ADR 0006)."
  #{"x-ms-request-id" "x-ms-client-request-id" "x-ms-return-client-request-id"
    "traceparent" "ms-cv" "accept" "cache-control" "connection" "content-length"
    "content-type" "date" "etag" "expires" "if-match" "if-modified-since"
    "if-none-match" "if-unmodified-since" "last-modified" "pragma" "request-id"
    "retry-after" "server" "transfer-encoding" "user-agent" "www-authenticate"
    "azure-deprecating" "x-ms-error-code" "retry-after-ms" "x-ms-retry-after-ms"})

(def default-allowed-query-params
  "Lower-case query parameter names whose values are logged."
  #{"api-version"})

(def ^:private levels #{:trace :debug :info :warn :error :fatal})

(defn- lower-names [names]
  (into #{} (map util/lower-case) names))

(defn- allowed? [allowed ^String name]
  (contains? allowed (util/lower-case name)))

(defn sanitized-headers
  "Returns headers as a sorted map with every value whose name (compared
   case-insensitively) isn't in allowed replaced by `redacted`. allowed holds
   lower-case names."
  [headers allowed]
  (into (sorted-map)
        (map (fn [[k v]] [k (if (allowed? allowed k) v redacted)]))
        headers))

(defn- decode [^String s]
  (try (URLDecoder/decode s StandardCharsets/UTF_8)
       (catch IllegalArgumentException _ s)))

(defn- encode [^String s]
  (str/replace (URLEncoder/encode s StandardCharsets/UTF_8) "+" "%20"))

(defn- sanitized-raw-query [^String raw allowed]
  (->> (str/split raw #"&")
       (remove str/blank?)
       (map (fn [part]
              (let [[k v] (str/split part #"=" 2)]
                (str k "=" (if (and v (allowed? allowed (decode k))) v redacted)))))))

(defn- sanitized-query-map [query allowed]
  (for [[k values] query
        v (if (vector? values) values [values])]
    (str (encode k) "=" (if (allowed? allowed k) (encode v) redacted))))

(defn sanitized-url
  "The URL a transport sends for request (its :url plus its :query map), with
   query values not in allowed (lower-case names) and any user info replaced by
   `redacted`, and the fragment dropped. Returns \"<invalid url>\" if :url
   can't be parsed."
  [{:keys [url query]} allowed]
  (try
    (let [uri (URI. ^String url)
          host (.getHost uri)
          _ (when-not (and (.getScheme uri) host) (throw (IllegalArgumentException.)))
          pairs (concat (some-> (.getRawQuery uri) (sanitized-raw-query allowed))
                        (sanitized-query-map query allowed))]
      (str (.getScheme uri) "://"
           (when (.getRawUserInfo uri) (str redacted "@"))
           host
           (when (not= -1 (.getPort uri)) (str ":" (.getPort uri)))
           (.getRawPath uri)
           (when (seq pairs) (str "?" (str/join "&" pairs)))))
    (catch Exception _ "<invalid url>")))

(defn- raw-url
  "The unsanitized URL as the JDK transport builds it, for scrubbing messages."
  [{:keys [url query]}]
  (let [base (first (str/split url #"#" 2))
        pairs (for [[k values] query
                    v (if (vector? values) values [values])]
                (str (encode k) "=" (encode v)))]
    (str base (when (seq pairs)
                (str (if (str/includes? base "?") "&" "?") (str/join "&" pairs))))))

(defn- scrub
  "Replaces the request's raw URL in message with its sanitized form, as Go's
   azcore does for transport error text."
  [message request safe-url]
  (reduce (fn [^String m ^String raw]
            (if (and (seq raw) (str/includes? m raw)) (str/replace m raw safe-url) m))
          (str message)
          (distinct [(raw-url request) (:url request)])))

(defn- body-kind [body]
  (cond
    (nil? body) "none"
    (string? body) "String"
    (bytes? body) "byte[]"
    (instance? InputStream body) "InputStream"
    (fn? body) "InputStream function"
    :else (.getName (class body))))

(defn- check-options [{:keys [level additional-allowed-headers additional-allowed-query-params on-event]
                       :as options}]
  (when-not (and (contains? levels level)
                 (every? string? additional-allowed-headers)
                 (every? string? additional-allowed-query-params))
    (anomaly/incorrect! (str "Logging options need :level in " levels " and string collections for "
                             ":additional-allowed-headers and :additional-allowed-query-params")))
  (when-not (or (nil? on-event) (ifn? on-event))
    (anomaly/incorrect! "Logging :on-event must be a function"))
  options)

(defn- emit! [on-event level entry]
  (try
    (let [[event message] (entry)]
      (if on-event
        (on-event event)
        (log/log level (message))))
    (catch Exception _
      ;; Do not leak sink exceptions or let diagnostics change the HTTP result.
      (try (log/warn "HTTP logging sink failed")
           (catch Exception _ nil)))))

(defn logging-policy
  "Returns middleware for the :logging SDK slot of pipeline/assemble. It sits
   inside retry and redirect, so it logs every HTTP attempt. Options:
     :level                            tools.logging level, default :debug
     :additional-allowed-headers       header names added to
                                       `default-allowed-headers`
     :additional-allowed-query-params  query names added to
                                       `default-allowed-query-params`
     :on-event                         (fn [event]) replaces tools.logging,
                                       independent of :level; e.g. tap>

   Emits one record per request and one per response or failure. Without
   :on-event, records go to the cloazure.core.policies.logging logger when
   the level is enabled. Records include the retry attempt when present.
   Header and query values not on the allow-lists become \"REDACTED\"; names
   are matched case-insensitively. Bodies are never logged or read: the
   request record names the body type only. Events have :event
   (:request, :response or :error), :method, :url, :request-id and optional
   :attempt. Responses add :status, :duration-ms and redacted :headers.
   Errors add :duration-ms, :error-type and optional :category, never the
   raw exception or message. The sink runs inline and should not block.
   Sink failures do not change the request or result."
  ([] (logging-policy {}))
  ([options]
   (let [{:keys [level additional-allowed-headers additional-allowed-query-params on-event]}
         (check-options (merge {:level :debug} options))
         headers-allowed (into default-allowed-headers (lower-names additional-allowed-headers))
         query-allowed (into default-allowed-query-params
                             (lower-names additional-allowed-query-params))]
     (fn [next]
       (fn [request]
         (if-not (or on-event (log/enabled? level))
           (next request)
           (let [id (get-in request [:headers "x-ms-client-request-id"] "")
                 attempt (get-in request [:cloazure/ctx :attempt])
                 tag (str "[" id "]" (when attempt (str " attempt " attempt)))
                 safe-url (sanitized-url request query-allowed)
                 base (cond-> {:method (:method request) :url safe-url :request-id id}
                        attempt (assoc :attempt attempt))
                 start (System/nanoTime)
                 elapsed-ms #(quot (- (System/nanoTime) start) 1000000)
                 log-failure (fn [error]
                               (emit! on-event level
                                      (fn []
                                        (let [error (future/unwrap error)
                                              category (:cognitect.anomalies/category (ex-data error))
                                              type (.getName (class error))
                                              duration (elapsed-ms)]
                                          [(cond-> (assoc base :event :error :duration-ms duration :error-type type)
                                             (keyword? category) (assoc :category category))
                                           #(str "Request " tag " failed (" duration " ms): "
                                                 (when category (str (name category) ": "))
                                                 (scrub (or (ex-message error) type) request safe-url))]))))]
             (emit! on-event level
                    (fn []
                      (let [headers (sanitized-headers (:headers request) headers-allowed)
                            kind (body-kind (:body request))]
                        [(assoc base :event :request :headers headers :body-kind kind)
                         #(str "Request " tag " " (str/upper-case (name (:method request))) " " safe-url
                               " headers: " (pr-str headers) " body: " kind)])))
             (let [result (try (next request)
                               (catch Exception error
                                 (log-failure error)
                                 (throw error)))]
               (when (instance? CompletableFuture result)
                 (.whenComplete ^CompletableFuture result
                                (fn [response error]
                                  (if error
                                    (log-failure error)
                                    (emit! on-event level
                                           (fn []
                                             (let [duration (elapsed-ms)
                                                   status (:status response)
                                                   headers (sanitized-headers (:headers response) headers-allowed)]
                                               [(assoc base :event :response :status status
                                                       :duration-ms duration :headers headers)
                                                #(str "Response " tag " " status " (" duration
                                                      " ms) headers: " (pr-str headers))])))))))
               result))))))))

