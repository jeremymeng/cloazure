(ns cloazure.http.jdk
  "Streaming java.net.http transport implementing cloazure.core.protocols/HttpClient."
  (:require [clojure.pprint :as pprint]
            [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [cloazure.core.protocols :as protocols]
            [cloazure.core.serde.body :as body]
            [cloazure.core.util :as util])
  (:import (clojure.lang ExceptionInfo)
           (java.io Closeable IOException InputStream)
           (java.lang AutoCloseable)
           (java.net URI URLEncoder)
           (java.net.http HttpClient HttpClient$Redirect HttpClient$Version
                          HttpRequest HttpRequest$BodyPublisher HttpRequest$BodyPublishers
                          HttpResponse HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.time Duration)
           (java.util Locale)
           (java.util.concurrent CancellationException CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(defn- transport-error [error]
  (let [error (future/unwrap error)]
    (if (instance? ExceptionInfo error)
      error
      (anomaly/exception (cond
                           (instance? CancellationException error) anomaly/interrupted
                           (instance? InterruptedException error) anomaly/interrupted
                           (instance? IllegalArgumentException error) anomaly/incorrect
                           (instance? IOException error) anomaly/unavailable
                           :else anomaly/fault)
                         (or (ex-message error) "HTTP transport failed") nil error))))

(defn- timeout-ms [value option]
  (when (some? value)
    (when-not (and (integer? value) (pos? value) (<= value Long/MAX_VALUE))
      (anomaly/incorrect! (str option " must be a positive millisecond integer")))
    (long value)))

(defn- encode-query [value]
  (-> (URLEncoder/encode ^String value StandardCharsets/UTF_8)
      (str/replace "+" "%20")))

(defn- request-uri ^URI [{:keys [url query]}]
  (let [uri (URI. ^String url)
        pairs (for [[k values] query
                    v (if (vector? values) values [values])]
                (str (encode-query k) "=" (encode-query v)))
        base (first (str/split url #"#" 2))]
    (URI. (str base (when (seq pairs)
                      (str (if (some? (.getRawQuery uri)) "&" "?")
                           (str/join "&" pairs)))))))

(defn- declared-length [^String value]
  (when value
    (or (when (re-matches #"[0-9]+" value)
          (parse-long value))
        (anomaly/incorrect! "Content-Length must be a nonnegative byte count"))))

(defn- request-publisher ^HttpRequest$BodyPublisher [body length]
  (let [publisher (cond
                    (nil? body) (HttpRequest$BodyPublishers/noBody)
                    (string? body) (HttpRequest$BodyPublishers/ofString body)
                    (bytes? body) (HttpRequest$BodyPublishers/ofByteArray body)
                    :else (let [stream (if (fn? body) (body) body)]
                            (when-not (instance? InputStream stream)
                              (anomaly/incorrect! "A request body function must return an InputStream"))
                            (HttpRequest$BodyPublishers/ofInputStream (fn [] stream))))
        actual (.contentLength publisher)]
    (cond
      (or (nil? length) (= length actual)) publisher
      (and (neg? actual) (pos? length)) (HttpRequest$BodyPublishers/fromPublisher publisher length)
      :else (anomaly/incorrect! "Content-Length does not match the request body"))))

(defn- jdk-request ^HttpRequest [{:keys [method headers body] :as request} header-timeout]
  (let [publisher (request-publisher body (declared-length (get headers "content-length")))
        builder (-> (HttpRequest/newBuilder (request-uri request))
                    (.method (.toUpperCase ^String (name method) Locale/ROOT) publisher))]
    ;; The JDK sets Content-Length from the publisher and reserves the header.
    (doseq [[header value] (dissoc headers "content-length")]
      (.header builder header value))
    (when header-timeout
      (.timeout builder (Duration/ofMillis header-timeout)))
    (.build builder)))

(defn- on-timeout
  "The JDK cancels its internal timer when signal completes. Cleanup runs off
   the JDK's single timer thread, since closing a stream can block."
  [ms f]
  (let [signal (CompletableFuture.)]
    (.whenCompleteAsync (.orTimeout signal ms TimeUnit/MILLISECONDS)
                        (fn [_ error] (when error (f))))
    #(.complete signal nil)))

(defn- cleanup! [cleanup error]
  (try (cleanup)
       (catch Exception cause
         (let [cause (transport-error cause)]
           (if error
             (.addSuppressed ^Throwable error cause)
             (throw cause))))))

(defn- lifecycle [^CompletableFuture result]
  (let [state (atom {:done? false :error nil :cleanups []})
        finish (fn [error]
                 (let [[before _] (swap-vals! state
                                              #(if (:done? %) %
                                                   {:done? true :error error :cleanups []}))]
                   (when-not (:done? before)
                     (when error (.completeExceptionally result error))
                     (doseq [cleanup (:cleanups before)]
                       (cleanup! cleanup error)))))
        register (fn [cleanup]
                   (let [[before _] (swap-vals! state
                                                #(if (:done? %) %
                                                     (update % :cleanups conj cleanup)))]
                     (when (:done? before) (cleanup! cleanup (:error before)))))]
    {:state state :finish finish :register register}))

(defn- response-stream ^InputStream [^InputStream input read-timeout
                                     {:keys [state finish]}]
  (let [check #(when-let [error (:error @state)] (throw error))
        read! (fn [f]
                (check)
                (let [stop (when read-timeout
                             (on-timeout read-timeout
                                         #(finish (anomaly/exception anomaly/unavailable
                                                                     "HTTP response read timed out"))))]
                  (try
                    (let [n (f)]
                      (when stop (stop))
                      (check)
                      (when (= -1 n) (finish nil))
                      n)
                    (catch Exception error
                      (let [error (or (:error @state) (transport-error error))]
                        (finish error)
                        (throw error)))
                    (finally (when stop (stop))))))]
    (proxy [InputStream] []
      (read
        ([] (read! #(.read input)))
        ([buffer] (read! #(.read input ^bytes buffer)))
        ([buffer offset length] (read! #(.read input ^bytes buffer (int offset) (int length)))))
      (available []
        (check)
        (try (.available input)
             (catch IOException error (throw (transport-error error)))))
      (close [] (finish nil)))))

(defn- send-request ^CompletableFuture [^HttpClient client request read-timeout]
  (let [result (CompletableFuture.)
        {:keys [state finish register] :as life} (lifecycle result)]
    (try
      (when-not (protocols/valid-request? request)
        (anomaly/incorrect! "Invalid wire request"))
      (let [token (get-in request [:cloazure/ctx :cancel])
            attempt-timeout (timeout-ms (get-in request [:cloazure/ctx :try-timeout-ms])
                                        ":try-timeout-ms")
            header-timeout (when-let [timeouts (seq (remove nil? [attempt-timeout read-timeout]))]
                             (apply min timeouts))]
        (cancel/throw-if-cancelled! token)
        (register (cancel/on-cancel token finish))
        (when attempt-timeout
          (register (on-timeout attempt-timeout
                                #(finish (anomaly/exception anomaly/unavailable "HTTP attempt timed out")))))
        (.whenComplete result
                       (fn [_ _]
                         (when (.isCancelled result)
                           (finish (anomaly/exception anomaly/interrupted "HTTP request cancelled")))))
        (when-not (:done? @state)
          (let [source (.sendAsync client (jdk-request request header-timeout)
                                   (HttpResponse$BodyHandlers/ofInputStream))]
            (register #(.cancel source true))
            (.whenComplete source
                           (fn [response error]
                             (if error
                               (finish (transport-error error))
                               (let [^HttpResponse response response
                                     ^InputStream body (.body response)]
                                 (register #(body/close! body))
                                 (when-not (:done? @state)
                                   (let [wire-response
                                         {:status (.statusCode response)
                                          :headers (into {} (comp
                                                             (remove (fn [[k _]] (str/starts-with? k ":")))
                                                             (map (fn [[k vs]]
                                                                    [(util/lower-case k)
                                                                     (str/join ", " vs)])))
                                                         (.map (.headers response)))
                                          :body (response-stream body read-timeout life)
                                          :request request}]
                                     (when-not (.complete result wire-response)
                                       (finish nil)))))))))))
      (catch Exception error
        (finish (transport-error error))))
    result))

(deftype ^:private JdkTransport [^HttpClient client read-timeout]
  protocols/HttpClient
  (send! [_ request] (send-request client request read-timeout))
  Closeable
  (close [_]
    (when (instance? AutoCloseable client)
      (.close ^AutoCloseable client)))
  Object
  (toString [_] "#<JdkTransport>"))

(defmethod print-method JdkTransport [transport ^java.io.Writer writer]
  (.write writer (str transport)))

(defmethod pprint/simple-dispatch JdkTransport [transport] (print (str transport)))

(defn http-client
  "Creates a reusable HttpClient transport. Options:
   :connect-timeout-ms - positive connection timeout in milliseconds.
   :read-timeout-ms    - positive response-header and blocking body-read timeout.
   :version            - :http-2 (default, with JDK fallback) or :http-1.1.

   Uses the JDK default proxy selector (including JVM proxy settings), with
   redirects disabled so pipeline policies retain control. Request bodies may
   be nil, byte[], UTF-8 String, InputStream, or a zero-arg function returning
   an InputStream, called once per send. Response bodies are always
   streamed InputStreams: callers must close them, or read to EOF, to release
   cancellation listeners and timers. :try-timeout-ms covers the entire HTTP
   attempt through body consumption. Token cancellation aborts both pending
   requests and open response streams; stream read failures carry anomalies.
   Overall :timeout-ms is owned by the pipeline. A caller-owned transport can
   be used with `with-open`: close delegates to the JDK client on JDK 21+
   (finish or close response bodies first), and does nothing on older JDKs."
  ([] (http-client {}))
  ([{:keys [connect-timeout-ms read-timeout-ms version]
     :or {version :http-2}}]
   (let [connect-timeout (timeout-ms connect-timeout-ms ":connect-timeout-ms")
         read-timeout (timeout-ms read-timeout-ms ":read-timeout-ms")
         http-version (case version
                        :http-1.1 HttpClient$Version/HTTP_1_1
                        :http-2 HttpClient$Version/HTTP_2
                        (anomaly/incorrect! "Unsupported HTTP version"))
         builder (-> (HttpClient/newBuilder)
                     (.version http-version)
                     (.followRedirects HttpClient$Redirect/NEVER))]
     (when connect-timeout
       (.connectTimeout builder (Duration/ofMillis connect-timeout)))
     (JdkTransport. (.build builder) read-timeout))))
