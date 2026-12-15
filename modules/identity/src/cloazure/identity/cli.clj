(ns cloazure.identity.cli
  "Azure CLI TokenCredential and shared CLI process support (ADR 0011).
   Credentials do not cache tokens. Neither process output nor exceptions
   containing process output are logged or attached to failures."
  (:require [clojure.pprint :as pprint]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.core.util :as util]
            [clojure.java.io :as io]
            [clojure.java.process :as process]
            [clojure.string :as str])
  (:import (java.io ByteArrayOutputStream IOException InputStream)
           (java.lang ProcessHandle)
           (java.nio.charset StandardCharsets)
           (java.time Instant LocalDateTime ZoneId)
           (java.time.format DateTimeFormatter DateTimeFormatterBuilder)
           (java.time.temporal ChronoField)
           (java.util Base64 Locale)
           (java.util.concurrent Callable CompletableFuture Executor ExecutorService Executors
                                 Future RejectedExecutionException ScheduledFuture ScheduledThreadPoolExecutor
                                 ThreadFactory TimeUnit)))

(set! *warn-on-reflection* true)

(defn- failure
  ([category message] (anomaly/exception category message))
  ([category message marked?]
   (anomaly/exception category message (when marked? {:cloazure/credential-unavailable true}))))

(defn- not-available
  "Marked so credential chains try the next credential (ADR 0018)."
  [message]
  (failure anomaly/unavailable message true))

(def ^:private ^ThreadFactory thread-factory
  (reify ThreadFactory
    (newThread [_ runnable]
      (doto (Thread. runnable "cloazure-identity-cli")
        (.setDaemon true)))))

(defonce ^:private workers
  (delay (Executors/newCachedThreadPool thread-factory)))

(defonce ^:private timer
  (delay
    (doto (ScheduledThreadPoolExecutor. 1 thread-factory)
      (.setRemoveOnCancelPolicy true))))

(defn- read-output [^InputStream stream]
  (with-open [stream stream
              out (ByteArrayOutputStream.)]
    (let [buffer (byte-array 8192)]
      (loop [total 0]
        (let [n (.read stream buffer)]
          (if (neg? n)
            (.toString out StandardCharsets/UTF_8)
            (let [total (+ total n)]
              (when (> total (* 1024 1024))
                (throw (failure anomaly/fault "CLI output exceeded the 1 MiB limit")))
              (.write out buffer 0 n)
              (recur total))))))))

(defn- kill-process! [^Process process]
  (when process
    ;; Destroy descendants before cmd.exe, which would otherwise orphan az.
    (with-open [descendants (.descendants (.toHandle process))]
      (doseq [^ProcessHandle child (reverse (vec (.toArray descendants)))]
        (.destroyForcibly child)))
    (.destroyForcibly process)))

(defn run-process
  "Internal shared runner, also the :process-runner injection contract.
   Takes {:command [String ...] :directory File :timeout-ms positive-integer
          :cancel CancelToken}, returns CompletableFuture<{:exit int :out :err}>.
   Timeout/cancellation kills the process tree. stdin is closed; stdout and
   stderr are drained concurrently with separate 1 MiB limits."
  ^CompletableFuture [{:keys [command directory timeout-ms cancel executor]}]
  (let [^Executor executor (or executor @workers)
        result (CompletableFuture.)
        process (atom nil)
        lock (Object.)
        stop! #(locking lock (kill-process! @process))
        unlink (cancel/on-cancel cancel
                                 (fn [reason]
                                   (.completeExceptionally result reason)))
        deadline (.schedule ^ScheduledThreadPoolExecutor @timer
                            ^Runnable #(.completeExceptionally
                                        result (failure anomaly/unavailable "CLI token acquisition timed out"))
                            (long timeout-ms) TimeUnit/MILLISECONDS)]
    (.whenComplete result
                   (fn [_ _]
                     (unlink)
                     (.cancel ^ScheduledFuture deadline false)
                     (stop!)))
    (try
      (.execute executor
                ^Runnable
                (fn []
                  (try
                    (when-let [^Process child
                               (locking lock
                                 (when-not (.isDone result)
                                   (reset! process
                                           (apply process/start {:dir directory
                                                                 :env {"AZURE_CORE_NO_COLOR" "true"
                                                                       "NO_COLOR" "true"}}
                                                  command))))]
                      (.close (process/stdin child))
                      (let [^ExecutorService readers @workers
                            read! (fn [stream]
                                    (try
                                      (read-output stream)
                                      (catch Exception _
                                        (.completeExceptionally
                                         result (failure anomaly/fault "CLI output could not be read or exceeded the 1 MiB limit"))
                                        nil)))
                            out (.submit readers ^Callable #(read! (process/stdout child)))
                            err (.submit readers ^Callable #(read! (process/stderr child)))]
                        (.waitFor child)
                        (.complete result {:exit (.exitValue child)
                                           :out (.get ^Future out)
                                           :err (.get ^Future err)})))
                    (catch IOException _
                      (.completeExceptionally result
                                              (not-available "CLI executable could not be started; check installation and PATH")))
                    (catch InterruptedException _
                      (.interrupt (Thread/currentThread))
                      (.completeExceptionally result (failure anomaly/interrupted "CLI token acquisition interrupted")))
                    (catch Exception _
                      (.completeExceptionally result (failure anomaly/fault "CLI process or output could not be read"))))))
      (catch RejectedExecutionException _
        (.completeExceptionally result (failure anomaly/unavailable "CLI process executor rejected the task"))))
    result))

(defn- windows? []
  (str/starts-with? (util/lower-case (System/getProperty "os.name")) "windows"))

(defn- valid-text! [value pattern label]
  (when-not (and (string? value) (re-matches pattern value)
                 (not (str/starts-with? value "-")))
    (throw (failure anomaly/incorrect (str label " contains unsupported characters or is empty"))))
  value)

(defn- tenant! [value]
  (valid-text! value #"[A-Za-z0-9.-]+" "Tenant ID"))

(defn- safe-directory []
  (if (windows?)
    (if-let [root (System/getenv "SystemRoot")]
      (io/file root "System32")
      (throw (failure anomaly/unavailable "SystemRoot is required to run Azure CLI tools on Windows")))
    (io/file "/bin")))

(defn command
  "Internal: builds the platform command. All variable arguments have already
   passed ASCII allow-lists; no caller-supplied executable or shell text."
  [tool args]
  (if (windows?)
    (into [(str (io/file (safe-directory) "cmd.exe")) "/d" "/c" tool] args)
    (into [tool] args)))

(defn- check-options [tool {:keys [tenant-id subscription process-timeout-ms
                                   process-runner executor additionally-allowed-tenants]
                            :or {process-timeout-ms 10000 process-runner run-process}
                            :as options}]
  (when tenant-id (tenant! tenant-id))
  (when subscription
    (when-not (= tool "az")
      (throw (failure anomaly/incorrect "Subscription selection is supported only by Azure CLI")))
    (valid-text! subscription #"[A-Za-z0-9_. -]+" "Subscription"))
  (when (and tenant-id subscription)
    (throw (failure anomaly/incorrect "Azure CLI accepts either :tenant-id or :subscription, not both")))
  (when-not (and (integer? process-timeout-ms) (pos? process-timeout-ms)
                 (<= process-timeout-ms Long/MAX_VALUE))
    (throw (failure anomaly/incorrect ":process-timeout-ms must be a positive integer")))
  (when-not (ifn? process-runner)
    (throw (failure anomaly/incorrect ":process-runner must be a function")))
  (when (and (some? executor)
             (not (and (instance? Executor executor) (identical? process-runner run-process))))
    (throw (failure anomaly/incorrect ":executor must be a java.util.concurrent.Executor for the built-in process runner")))
  (when-not (or (nil? additionally-allowed-tenants)
                (and (sequential? additionally-allowed-tenants)
                     (every? string? additionally-allowed-tenants)))
    (throw (failure anomaly/incorrect ":additionally-allowed-tenants must be a sequence of tenant IDs")))
  (doseq [tenant additionally-allowed-tenants :when (not= "*" tenant)] (tenant! tenant))
  (assoc options :process-timeout-ms process-timeout-ms :process-runner process-runner))

(defn- request-args [tool options {:keys [scopes tenant-id claims] :as request}]
  (when-not (and (sequential? scopes) (seq scopes))
    (throw (failure anomaly/incorrect "At least one scope is required")))
  (doseq [scope scopes] (valid-text! scope #"[A-Za-z0-9_.:/-]+" "Scope"))
  (when (and (= tool "az") (not= 1 (count scopes)))
    (throw (failure anomaly/incorrect "Azure CLI requires exactly one scope")))
  (when tenant-id (tenant! tenant-id))
  (let [configured (:tenant-id options)
        tenant (or tenant-id configured)
        allowed (set (:additionally-allowed-tenants options))]
    (when (and tenant (:subscription options))
      (throw (failure anomaly/incorrect "Azure CLI accepts either :tenant-id or :subscription, not both")))
    (when (and configured tenant-id (not= (util/lower-case configured) (util/lower-case tenant-id))
               (not (contains? allowed "*"))
               (not (contains? (set (map util/lower-case allowed)) (util/lower-case tenant-id))))
      (throw (failure anomaly/incorrect "Requested tenant is not in :additionally-allowed-tenants")))
    (when (some? claims)
      (when-not (and (string? claims) (not (str/blank? claims)))
        (throw (failure anomaly/incorrect "Claims must be a non-empty string")))
      (when (= tool "az")
        (throw (failure anomaly/unsupported "Azure CLI cannot supply claims; sign in with az login --claims-challenge or use another credential"))))
    (let [ctx (:cloazure/ctx request)]
      (when (and (:cancel ctx) (not (cancel/token? (:cancel ctx))))
        (throw (failure anomaly/incorrect ":cloazure/ctx :cancel must be a cancel token"))))
    (if (= tool "az")
      (let [scope (first scopes)
            resource (str/replace scope #"/\.default$" "")]
        (when (str/blank? resource)
          (throw (failure anomaly/incorrect "Scope must identify a resource")))
        (cond-> ["account" "get-access-token" "--output" "json" "--resource" resource]
          tenant (into ["--tenant" tenant])
          (:subscription options) (into ["--subscription" (:subscription options)])))
      (cond-> (into ["auth" "token" "--output" "json" "--no-prompt"]
                    (mapcat #(vector "--scope" %) scopes))
        tenant (into ["--tenant-id" tenant])
        claims (into ["--claims" (.encodeToString (Base64/getEncoder)
                                                  (.getBytes ^String claims StandardCharsets/UTF_8))])))))

(def ^:private ^DateTimeFormatter local-expiry-format
  (-> (DateTimeFormatterBuilder.)
      (.appendPattern "yyyy-MM-dd HH:mm:ss")
      (.optionalStart)
      (.appendFraction ChronoField/NANO_OF_SECOND 0 9 true)
      (.optionalEnd)
      (.toFormatter Locale/ROOT)))

(defn- parse-token [tool output]
  ;; Codec exceptions may embed the input, including a token. Never retain them.
  (try
    (let [data (json/decode output)
          token (get data (if (= tool "az") "accessToken" "token"))
          epoch (get data "expires_on")
          expiry (if (= tool "az")
                   (if (some? epoch)
                     (Instant/ofEpochSecond
                      (cond
                        (integer? epoch) (long epoch)
                        (string? epoch) (Long/parseLong epoch)
                        :else (throw (IllegalArgumentException.))))
                     (-> (LocalDateTime/parse (get data "expiresOn") local-expiry-format)
                         (.atZone (ZoneId/systemDefault))
                         (.toInstant)))
                   (Instant/parse (get data "expiresOn")))]
      (when-not (and (string? token) (not (str/blank? token))
                     (.isAfter ^Instant expiry (Instant/now)))
        (throw (IllegalArgumentException.)))
      {:token token :expires-on expiry})
    (catch Exception _
      (throw (failure anomaly/fault "CLI returned an invalid token or expiration; update the CLI and sign in again")))))

(defn- stderr-message [tool stderr]
  (if (= tool "azd")
    (try
      (let [data (json/decode stderr)
            error (get data "error")]
        (or (when (string? error) error)
            (when (map? error) (get error "message"))
            (get-in data ["data" "message"])
            stderr))
      (catch Exception _ stderr))
    stderr))

(defn- process-error [tool exit stderr]
  (let [text (str (stderr-message tool stderr))
        lower (util/lower-case text)
        aadsts (re-find #"AADSTS[0-9]+" text)
        label (if (= tool "az") "Azure CLI" "Azure Developer CLI")
        login (if (= tool "az") "az login" "azd auth login")
        [category message marked?]
        (cond
          (or (= exit 127) (= exit 9009) (str/includes? lower "is not recognized")
              (re-find #"(?:az|azd):.*(?:not found|no such file)" lower))
          [anomaly/unavailable (str label " is not installed or not on PATH") true]

          (and (not aadsts)
               (or (str/includes? lower login) (str/includes? lower "not logged in")
                   (str/includes? lower "az account set")))
          [anomaly/unavailable (str label " is not signed in; run " login " in a terminal") true]

          :else
          [anomaly/forbidden (str label " authentication failed"
                                  (when aadsts (str " (" aadsts ")"))
                                  "; sign in again or check account, tenant and subscription access")
           false])]
    (failure category message marked?)))

(defn acquire-token
  "Internal shared credential implementation. Direct requests may carry
   [:cloazure/ctx :cancel]. Cancelling the returned future also stops its child.
   The W2.1 shared cache deliberately doesn't forward caller cancellation."
  ^CompletableFuture [tool options request]
  (try
    (let [args (request-args tool options request)
          signal (cancel/token)
          caller (get-in request [:cloazure/ctx :cancel])
          result (CompletableFuture.)
          unlink (cancel/on-cancel caller #(cancel/cancel! signal %))
          stop-wait (cancel/on-cancel signal #(.completeExceptionally result %))]
      (.whenComplete result
                     (fn [_ _]
                       (unlink)
                       (stop-wait)
                       (when (.isCancelled result) (cancel/cancel! signal))))
      (try
        (cancel/throw-if-cancelled! signal)
        (let [^CompletableFuture pending
              ((:process-runner options) (cond-> {:command (command tool args)
                                                  :directory (safe-directory)
                                                  :timeout-ms (:process-timeout-ms options)
                                                  :cancel signal}
                                           (:executor options) (assoc :executor (:executor options))))]
          (.whenComplete pending
                         (fn [value error]
                           (if error
                             (let [data (ex-data error)
                                   cancelled? (cancel/cancelled? signal)
                                   marked? (and (not cancelled?)
                                                (true? (:cloazure/credential-unavailable data)))]
                               (.completeExceptionally
                                result
                                (failure (if marked?
                                           anomaly/unavailable
                                           (or (:cognitect.anomalies/category data) anomaly/unavailable))
                                         (cond
                                           cancelled? "CLI token acquisition cancelled"
                                           marked? "CLI executable could not be started; check installation and PATH"
                                           (= anomaly/fault (:cognitect.anomalies/category data)) "CLI process or output could not be read"
                                           :else "CLI executable unavailable or timed out; check installation, PATH and sign-in")
                                         marked?)))
                             (try
                               (if (and (map? value) (integer? (:exit value))
                                        (string? (:out value)) (string? (:err value)))
                                 (if (zero? (:exit value))
                                   (.complete result (parse-token tool (:out value)))
                                   (.completeExceptionally result (process-error tool (:exit value) (:err value))))
                                 (.completeExceptionally result (failure anomaly/fault "CLI process runner returned an invalid result")))
                               (catch Exception error
                                 (.completeExceptionally result error)))))))
        (catch Exception _
          (.completeExceptionally result
                                  (failure (if (cancel/cancelled? signal) anomaly/interrupted anomaly/unavailable)
                                           "CLI invocation failed; check installation, PATH and sign-in"))))
      result)
    (catch Exception error
      (future/failed error))))

(deftype ^:private AzureCliCredential [options]
  Object
  (toString [_] "#<AzureCliCredential>")
  credential/NamedCredential
  (credential-name [_] "AzureCliCredential")
  credential/TokenCredential
  (get-token [_ request] (acquire-token "az" options request)))

(defmethod print-method AzureCliCredential [credential ^java.io.Writer writer]
  (.write writer (str credential)))

(defmethod pprint/simple-dispatch AzureCliCredential [credential] (print (str credential)))

(defn azure-cli-credential
  "Uses the account signed in with az login. Returns an uncached TokenCredential.
   Options: :tenant-id, :subscription (name or ID), :process-timeout-ms (10000),
   :additionally-allowed-tenants (explicit IDs or [\"*\"]), :process-runner.
   The built-in runner also accepts :executor, a caller-owned Executor that
   must run work asynchronously. Pipe readers use a separate executor.
   get-token accepts one scope, e.g. https://management.azure.com/.default.
   Azure CLI accepts tenant or subscription selection, not both together.
   A different request tenant requires opt-in when :tenant-id is configured.
   CLI claims challenges require an interactive az login, never started here."
  ([] (azure-cli-credential {}))
  ([options] (AzureCliCredential. (check-options "az" options))))

(defn developer-cli-options
  "Internal: validates options shared with Azure Developer CLI."
  [options]
  (check-options "azd" options))
