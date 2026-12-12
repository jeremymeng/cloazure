(ns cloazure.http.jdk
  "Streaming java.net.http transport implementing cloazure.core.protocols/HttpClient."
  (:require [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.protocols :as protocols])
  (:import (clojure.lang ExceptionInfo)
           (java.io IOException InputStream)
           (java.net URI URLEncoder)
           (java.net.http HttpClient HttpClient$Redirect HttpClient$Version
                          HttpRequest HttpRequest$BodyPublishers
                          HttpResponse HttpResponse$BodyHandlers)
           (java.time Duration)
           (java.util Locale)
           (java.util.concurrent CancellationException CompletableFuture CompletionException
                                 ExecutionException TimeUnit)
           (java.util.function BiConsumer Supplier)))

(set! *warn-on-reflection* true)

(defn- failure [category message cause]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}
           cause))

(defn- transport-error [error]
  (cond
    (or (instance? CompletionException error) (instance? ExecutionException error))
    (recur (ex-cause error))
    (instance? ExceptionInfo error) error
    :else (failure (cond
                     (instance? CancellationException error) anomaly/interrupted
                     (instance? InterruptedException error) anomaly/interrupted
                     (instance? IllegalArgumentException error) anomaly/incorrect
                     (instance? IOException error) anomaly/unavailable
                     :else anomaly/fault)
                   (or (ex-message error) "HTTP transport failed") error)))

(defn- timeout-ms [value option]
  (when (some? value)
    (when-not (and (integer? value) (pos? value) (<= value Long/MAX_VALUE))
      (throw (failure anomaly/incorrect (str option " must be a positive millisecond integer") nil)))
    (long value)))

(defn- encode-query [value]
  (-> (URLEncoder/encode ^String value "UTF-8")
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

(defn- jdk-request ^HttpRequest [{:keys [method headers body] :as request} header-timeout]
  (let [publisher (cond
                    (nil? body) (HttpRequest$BodyPublishers/noBody)
                    (string? body) (HttpRequest$BodyPublishers/ofString body)
                    (bytes? body) (HttpRequest$BodyPublishers/ofByteArray body)
                    :else (let [stream (if (fn? body) (body) body)]
                            (when-not (instance? InputStream stream)
                              (throw (failure anomaly/incorrect
                                              "A request body function must return an InputStream" nil)))
                            (HttpRequest$BodyPublishers/ofInputStream
                             (reify Supplier (get [_] stream)))))
        builder (-> (HttpRequest/newBuilder (request-uri request))
                    (.method (.toUpperCase ^String (name method) Locale/ROOT) publisher))]
    (doseq [[header value] headers]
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
                        (reify BiConsumer
                          (accept [_ _ error] (when error (f)))))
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
                                         #(finish (failure anomaly/unavailable
                                                           "HTTP response read timed out" nil))))]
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
        (throw (failure anomaly/incorrect "Invalid wire request" nil)))
      (let [token (get-in request [:cloazure/ctx :cancel])
            attempt-timeout (timeout-ms (get-in request [:cloazure/ctx :try-timeout-ms])
                                        ":try-timeout-ms")
            header-timeout (when-let [timeouts (seq (remove nil? [attempt-timeout read-timeout]))]
                             (apply min timeouts))]
        (cancel/throw-if-cancelled! token)
        (register (cancel/on-cancel token finish))
        (when attempt-timeout
          (register (on-timeout attempt-timeout
                                #(finish (failure anomaly/unavailable "HTTP attempt timed out" nil)))))
        (.whenComplete result
                       (reify BiConsumer
                         (accept [_ _ _]
                           (when (.isCancelled result)
                             (finish (failure anomaly/interrupted "HTTP request cancelled" nil))))))
        (when-not (:done? @state)
          (let [source (.sendAsync client (jdk-request request header-timeout)
                                   (HttpResponse$BodyHandlers/ofInputStream))]
            (register #(.cancel source true))
            (.whenComplete source
                           (reify BiConsumer
                             (accept [_ response error]
                               (if error
                                 (finish (transport-error error))
                                 (let [^HttpResponse response response
                                       ^InputStream body (.body response)]
                                   (register #(.close body))
                                   (when-not (:done? @state)
                                     (let [wire-response
                                           {:status (.statusCode response)
                                            :headers (into {} (comp
                                                               (remove (fn [[k _]] (str/starts-with? k ":")))
                                                               (map (fn [[k vs]]
                                                                      [(.toLowerCase ^String k Locale/ROOT)
                                                                       (str/join ", " vs)])))
                                                           (.map (.headers response)))
                                            :body (response-stream body read-timeout life)
                                            :request request}]
                                       (when-not (.complete result wire-response)
                                         (finish nil))))))))))))
      (catch Exception error
        (finish (transport-error error))))
    result))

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
   Overall :timeout-ms is owned by the pipeline."
  ([] (http-client {}))
  ([{:keys [connect-timeout-ms read-timeout-ms version]
     :or {version :http-2}}]
   (let [connect-timeout (timeout-ms connect-timeout-ms ":connect-timeout-ms")
         read-timeout (timeout-ms read-timeout-ms ":read-timeout-ms")
         http-version (case version
                        :http-1.1 HttpClient$Version/HTTP_1_1
                        :http-2 HttpClient$Version/HTTP_2
                        (throw (failure anomaly/incorrect "Unsupported HTTP version" nil)))
         builder (-> (HttpClient/newBuilder)
                     (.version http-version)
                     (.followRedirects HttpClient$Redirect/NEVER))]
     (when connect-timeout
       (.connectTimeout builder (Duration/ofMillis connect-timeout)))
     (let [client (.build builder)]
       (reify protocols/HttpClient
         (send! [_ request] (send-request client request read-timeout)))))))
