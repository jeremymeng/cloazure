(ns cloazure.core.policies.logging
  "HTTP logging policy for the :logging SDK slot (W1.4) and logging of
   on-cancel callback exceptions. See ADR 0006 for the allow-lists, levels and
   message format."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import (java.io InputStream)
           (java.net URI URLDecoder URLEncoder)
           (java.util.concurrent CompletableFuture CompletionException ExecutionException)
           (java.util.function BiConsumer)))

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

(defn- incorrect [message]
  (ex-info message {:cognitect.anomalies/category anomaly/incorrect
                    :cognitect.anomalies/message message}))

(defn- lower-names [names]
  (into #{} (map str/lower-case) names))

(defn- allowed? [allowed ^String name]
  (contains? allowed (str/lower-case name)))

(defn sanitized-headers
  "Returns headers as a sorted map with every value whose name (compared
   case-insensitively) isn't in allowed replaced by `redacted`. allowed holds
   lower-case names."
  [headers allowed]
  (into (sorted-map)
        (map (fn [[k v]] [k (if (allowed? allowed k) v redacted)]))
        headers))

(defn- decode [^String s]
  (try (URLDecoder/decode s "UTF-8")
       (catch IllegalArgumentException _ s)))

(defn- encode [^String s]
  (str/replace (URLEncoder/encode s "UTF-8") "+" "%20"))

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

(defn- unwrap [^Throwable error]
  (if (and (or (instance? CompletionException error) (instance? ExecutionException error))
           (.getCause error))
    (recur (.getCause error))
    error))

(defn- check-options [{:keys [level additional-allowed-headers additional-allowed-query-params]
                       :as options}]
  (when-not (and (contains? levels level)
                 (every? string? additional-allowed-headers)
                 (every? string? additional-allowed-query-params))
    (throw (incorrect (str "Logging options need :level in " levels " and string collections for "
                           ":additional-allowed-headers and :additional-allowed-query-params"))))
  options)

(defn log-cancel-callback-error
  "cloazure.core.cancel callback error handler: logs an exception thrown by an
   on-cancel callback at warning level, with the cancel reason's message."
  [exception reason]
  (log/warn exception (str "An on-cancel callback threw; cancel reason: " (ex-message reason))))

(defn install-cancel-callback-logger!
  "Installs log-cancel-callback-error as the cloazure.core.cancel callback
   error handler if no handler is set, so a user's own handler is never
   replaced. Idempotent. Returns true if this call installed it."
  []
  (cancel/compare-and-set-callback-error-handler! nil log-cancel-callback-error))

(defn logging-policy
  "Returns middleware for the :logging SDK slot of pipeline/assemble. It sits
   inside retry and redirect, so it logs every HTTP attempt. Options:
     :level                            tools.logging level, default :debug
     :additional-allowed-headers       header names added to
                                       `default-allowed-headers`
     :additional-allowed-query-params  query names added to
                                       `default-allowed-query-params`

   Logs one record per request and one per response or failure, under the
   cloazure.core.policies.logging logger, only when the level is enabled.
   Records include [:cloazure/ctx :attempt] (set by the retry policy) when
   present. Creating the policy calls install-cancel-callback-logger!.
   Header and query values not on the allow-lists become \"REDACTED\"; names
   are matched case-insensitively. Bodies are never logged or read: the
   request record names the body type only, and response streams are left
   untouched. Logging failures are swallowed; the request and its result pass
   through unchanged."
  ([] (logging-policy {}))
  ([options]
   (let [{:keys [level additional-allowed-headers additional-allowed-query-params]}
         (check-options (merge {:level :debug} options))
         headers-allowed (into default-allowed-headers (lower-names additional-allowed-headers))
         query-allowed (into default-allowed-query-params
                             (lower-names additional-allowed-query-params))]
     (install-cancel-callback-logger!)
     (fn [next]
       (fn [request]
         (if-not (log/enabled? level)
           (next request)
           (let [id (get-in request [:headers "x-ms-client-request-id"] "")
                 attempt (get-in request [:cloazure/ctx :attempt])
                 tag (str "[" id "]" (when attempt (str " attempt " attempt)))
                 safe-url (sanitized-url request query-allowed)
                 start (System/nanoTime)
                 elapsed-ms #(quot (- (System/nanoTime) start) 1000000)
                 log-failure (fn [error]
                               (let [error (unwrap error)
                                     category (some-> (ex-data error) :cognitect.anomalies/category name)]
                                 (log/log level
                                          (str "Request " tag " failed (" (elapsed-ms) " ms): "
                                               (when category (str category ": "))
                                               (scrub (or (ex-message error) (.getName (class error)))
                                                      request safe-url)))))]
             (try
               (log/log level
                        (str "Request " tag " " (str/upper-case (name (:method request))) " " safe-url
                             " headers: " (pr-str (sanitized-headers (:headers request) headers-allowed))
                             " body: " (body-kind (:body request))))
               (catch Exception _ (log/log level "Failed to log request")))
             (let [result (try (next request)
                               (catch Exception error
                                 (try (log-failure error) (catch Exception _ nil))
                                 (throw error)))]
               (when (instance? CompletableFuture result)
                 (.whenComplete ^CompletableFuture result
                                (reify BiConsumer
                                  (accept [_ response error]
                                    (try
                                      (if error
                                        (log-failure error)
                                        (log/log level
                                                 (str "Response " tag " " (:status response)
                                                      " (" (elapsed-ms) " ms) headers: "
                                                      (pr-str (sanitized-headers (:headers response)
                                                                                 headers-allowed)))))
                                      (catch Exception _ nil))))))
               result))))))))

