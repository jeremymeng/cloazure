(ns cloazure.test
  "Azure SDK test-proxy lifecycle, recording sessions, and pipeline middleware.
   See modules/test/README.md and ADR 0020."
  (:require [clojure.java.io :as io]
            [clojure.java.process :as process]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.serde.json :as json]
            [cloazure.core.util :as util])
  (:import (clojure.lang ILookup)
           (java.io BufferedReader Closeable File IOException InputStreamReader)
           (java.lang AutoCloseable)
           (java.net URI URLEncoder)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
                          HttpResponse HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.time Duration)
           (java.util.concurrent CompletableFuture TimeUnit TimeoutException)))

(set! *warn-on-reflection* true)

(def proxy-version
  "Pinned Azure.Sdk.Tools.TestProxy package version (ADR 0020)."
  "1.0.0-dev.20260521.2")

(defn test-mode
  "Returns :playback (default), :record, or :live. Invalid modes fail closed.
   With no argument, reads CLOAZURE_TEST_MODE."
  ([] (test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "playback")))
  ([mode]
   (let [mode (if (keyword? mode) mode
                  (when (string? mode) (keyword (util/lower-case mode))))]
     (when-not (#{:record :playback :live} mode)
       (anomaly/incorrect! "Test mode must be record, playback, or live"))
     mode)))

(defn- tool-directory ^File []
  (io/file (System/getProperty "user.home") ".cloazure" "test-proxy"))

(defn- tool-file ^File [directory]
  (io/file directory (if (str/starts-with? (System/getProperty "os.name") "Windows")
                       "test-proxy.exe" "test-proxy")))

(defn install-proxy!
  "Explicitly installs the pinned dotnet tool to a private, non-global directory.
   Requires the .NET 10 SDK. Returns the executable's absolute path.
   Optional :directory overrides ~/.cloazure/test-proxy."
  ([] (install-proxy! {}))
  ([{:keys [directory] :or {directory (tool-directory)}}]
   (let [directory (.getAbsolutePath (io/file directory))
         process (process/start {:in :inherit :out :inherit :err :inherit}
                                "dotnet" "tool" "install" "Azure.Sdk.Tools.TestProxy"
                                "--tool-path" directory "--version" proxy-version
                                "--add-source"
                                "https://pkgs.dev.azure.com/azure-sdk/public/_packaging/azure-sdk-for-net/nuget/v3/index.json"
                                "--ignore-failed-sources")]
     (when-not (zero? @(process/exit-ref process))
       (anomaly/fail! anomaly/unavailable "dotnet test-proxy installation failed"))
     (.getAbsolutePath (tool-file directory)))))

(defn- parse-uri ^URI [url]
  (when-not (string? url)
    (anomaly/incorrect! "Expected an HTTP(S) URL"))
  (try (URI. ^String url)
       (catch java.net.URISyntaxException _
         (anomaly/incorrect! "Invalid HTTP(S) URL"))))

(defn- proxy-uri ^URI [url]
  (let [uri (parse-uri url)]
    (when-not (and (= "http" (.getScheme uri))
                   (#{"localhost" "127.0.0.1" "[::1]"} (.getHost uri))
                   (nil? (.getUserInfo uri))
                   (#{"" "/"} (.getPath uri))
                   (nil? (.getQuery uri)) (nil? (.getFragment uri)))
      (anomaly/incorrect! "Test-proxy URL must be a loopback HTTP origin"))
    uri))

(defn- stop-process! [^Process process]
  (when process
    (.destroy process)
    (when-not (.waitFor process 5 TimeUnit/SECONDS)
      (.destroyForcibly process)
      (when-not (.waitFor process 5 TimeUnit/SECONDS)
        (anomaly/fail! anomaly/unavailable "Test-proxy process did not stop")))))

(defrecord ProxyHandle [process url storage-root client]
  Closeable
  (close [_]
    (try
      (stop-process! process)
      (finally
        (when (instance? AutoCloseable client)
          (.close ^AutoCloseable client)))))
  Object
  (toString [_] "#<ProxyHandle>"))

(defmethod print-method ProxyHandle [proxy ^java.io.Writer writer] (.write writer (str proxy)))

(defmethod pprint/simple-dispatch ProxyHandle [proxy] (print (str proxy)))

(defn stop-proxy!
  "Stops the owned proxy process and closes its admin client when supported.
   Safe to call more than once."
  [proxy]
  (if (instance? ProxyHandle proxy)
    (.close ^Closeable proxy)
    (stop-process! (:process proxy))))

(defn- admin!
  ([proxy path headers body] (admin! proxy "POST" path headers body))
  ([proxy method path headers body]
   (let [url (str (str/replace (:url proxy) #"/$" "") path)
         _ (proxy-uri (:url proxy))
         builder (-> (HttpRequest/newBuilder (URI. url))
                     (.timeout (Duration/ofSeconds 10))
                     (.method method (if (some? body)
                                       (HttpRequest$BodyPublishers/ofByteArray (json/encode body))
                                       (HttpRequest$BodyPublishers/noBody))))
         _ (when (some? body) (.header builder "content-type" "application/json"))
         _ (doseq [[k v] headers] (.header builder k v))
         response (.send ^HttpClient (:client proxy) (.build builder)
                         (HttpResponse$BodyHandlers/ofByteArray))
         status (.statusCode response)]
     (when-not (<= 200 status 299)
      ;; Proxy error bodies can include the original request, including secrets.
       (anomaly/fault! (str "Test-proxy " path " failed (HTTP " status ")")))
     response)))

(defn start-proxy!
  "Starts a loopback-only proxy with an OS-assigned port and waits for /Info/Available.
   :storage-root defaults to the current directory; recording paths are relative to it.
   :executable overrides CLOAZURE_TEST_PROXY_EXE, the private install, then PATH.
   :startup-timeout-ms defaults to 30000. Use `with-open` or `stop-proxy!`.
   Does not install software implicitly or disable upstream TLS validation."
  ([] (start-proxy! {}))
  ([{:keys [executable storage-root startup-timeout-ms]
     :or {storage-root "." startup-timeout-ms 30000}}]
   (when-not (pos-int? startup-timeout-ms)
     (anomaly/incorrect! ":startup-timeout-ms must be positive"))
   (let [installed (tool-file (tool-directory))
         executable (or executable (System/getenv "CLOAZURE_TEST_PROXY_EXE")
                        (when (.isFile installed) (.getAbsolutePath installed))
                        "test-proxy")
         process (try
                   (process/start {:err :stdout}
                                  executable "start" "--storage-location"
                                  (.getCanonicalPath (io/file storage-root))
                                  "--" "--urls" "http://127.0.0.1:0")
                   (catch IOException _
                     (anomaly/fail! anomaly/unavailable
                                    "Cannot start test-proxy; call install-proxy! or set CLOAZURE_TEST_PROXY_EXE")))
         ready (CompletableFuture.)
         reader (Thread.
                 ^Runnable
                 (fn []
                   (try
                     (with-open [lines (BufferedReader.
                                        (InputStreamReader. (process/stdout process)))]
                       (loop []
                         (when-let [line (.readLine lines)]
                           (when-let [[_ url] (re-find #"Now listening on: (http://127\.0\.0\.1:\d+)" line)]
                             (.complete ready url))
                           (recur))))
                     (finally
                       (.completeExceptionally
                        ready (anomaly/exception anomaly/unavailable "Test-proxy exited before becoming ready")))))
                 "cloazure-test-proxy-output")]
     (.setDaemon reader true)
     (.start reader)
     (let [proxy (try
                   (let [url (.get ready (long startup-timeout-ms) TimeUnit/MILLISECONDS)]
                     (->ProxyHandle process url storage-root
                                    (-> (HttpClient/newBuilder)
                                        (.connectTimeout (Duration/ofSeconds 5))
                                        (.build))))
                   (catch Exception error
                     (try (stop-process! process)
                          (catch Exception cleanup (.addSuppressed error cleanup)))
                     (if (instance? TimeoutException error)
                       (anomaly/fail! anomaly/unavailable "Timed out starting test-proxy")
                       (throw error))))]
       (try
         (admin! proxy "GET" "/Info/Available" {} nil)
         proxy
         (catch Exception error
           (try (.close ^Closeable proxy)
                (catch Exception cleanup (.addSuppressed error cleanup)))
           (throw error)))))))

(defn- nonblank? [s] (and (string? s) (not (str/blank? s))))

(def ^:private wire-keys
  {:regex :regex :value :value :key :key :target :target :json-path :jsonPath
   :group-for-replace :groupForReplace :headers-for-removal :headersForRemoval})

(defn- sanitizer
  "Builds a proxy descriptor from kebab-case opts. Required keys must be
   nonblank strings, optional keys strings; :condition is {:uri-regex ...}.
   Unknown keys are rejected so a misspelled option cannot silently widen or
   disable a sanitizer."
  [type opts required optional]
  (when-not (map? opts)
    (anomaly/incorrect! (str type " options must be a map")))
  (let [{:keys [condition]} opts
        fields (dissoc opts :condition)]
    (when-let [unknown (seq (remove (set (concat required optional)) (keys fields)))]
      (anomaly/incorrect! (str type " does not accept " (str/join ", " unknown))))
    (doseq [k required]
      (when-not (nonblank? (get opts k))
        (anomaly/incorrect! (str type " requires a nonblank " k))))
    (doseq [k optional]
      (when (and (contains? opts k) (not (string? (get opts k))))
        (anomaly/incorrect! (str type " " k " must be a string"))))
    (when-not (or (not (contains? opts :condition))
                  (and (map? condition) (= #{:uri-regex} (set (keys condition)))
                       (nonblank? (:uri-regex condition))))
      (anomaly/incorrect! (str type " :condition must be {:uri-regex \"...\"}")))
    {:Name type
     :Body (cond-> (into {} (map (fn [[k v]] [(wire-keys k) v])) fields)
             condition (assoc :condition {:uriRegex (:uri-regex condition)}))}))

(defn general-regex-sanitizer
  "GeneralRegexSanitizer over URIs, headers and bodies. Options: :regex
   (required), :value (default \"Sanitized\"), :group-for-replace and
   :condition {:uri-regex \"...\"}."
  [opts]
  (sanitizer "GeneralRegexSanitizer" (merge {:value "Sanitized"} opts)
             [:regex] [:value :group-for-replace]))

(defn header-regex-sanitizer
  "HeaderRegexSanitizer for one header. Options: :key (required), :regex (the
   whole value when omitted), :value (default \"Sanitized\"),
   :group-for-replace and :condition."
  [opts]
  (sanitizer "HeaderRegexSanitizer" (merge {:value "Sanitized"} opts)
             [:key] [:regex :value :group-for-replace]))

(defn body-key-sanitizer
  "BodyKeySanitizer for a JSONPath. Options: :json-path (required), :regex
   (the whole value when omitted), :value (default \"Sanitized\"),
   :group-for-replace and :condition."
  [opts]
  (sanitizer "BodyKeySanitizer" (merge {:value "Sanitized"} opts)
             [:json-path] [:regex :value :group-for-replace]))

(defn general-string-sanitizer
  "GeneralStringSanitizer replacing a literal. Options: :target (required),
   :value (default \"Sanitized\") and :condition."
  [opts]
  (sanitizer "GeneralStringSanitizer" (merge {:value "Sanitized"} opts) [:target] [:value]))

(defn remove-header-sanitizer
  "RemoveHeaderSanitizer dropping headers. Options: :headers [\"name\" ...]
   (required) and :condition."
  [{:keys [headers] :as opts}]
  (when-not (and (sequential? headers) (seq headers) (every? nonblank? headers)
                 (not-any? #(str/includes? % ",") headers))
    (anomaly/incorrect! "RemoveHeaderSanitizer requires :headers [\"name\" ...]"))
  (sanitizer "RemoveHeaderSanitizer"
             (-> opts (dissoc :headers) (assoc :headers-for-removal (str/join "," headers)))
             [:headers-for-removal] []))

(defn allow-only-regex
  "Returns a :regex for header/body-key sanitizers that matches the whole value
   unless all of it matches pattern, so only allowed (synthetic) values survive."
  [pattern]
  (when-not (nonblank? pattern)
    (anomaly/incorrect! "allow-only-regex requires a nonblank pattern"))
  (str "(?s)\\A(?!" pattern "\\z).*\\z"))

(def non-boolean-value-path
  "JSONPath selecting value properties, except JSON booleans such as Key Vault verify results."
  "$..[?(@.value !== true && @.value !== false)].value")

(def default-sanitizers
  "Recording-scoped additions to the proxy defaults. Covers credential headers,
   GUIDs (including subscription IDs), public/sovereign vault hosts, credential
   query/form fields and JSON secret/token/value fields. Opaque secrets in other
   fields or text must be declared with :secrets; see README."
  (vec
   (concat
    (for [header ["authorization" "proxy-authorization" "cookie" "set-cookie"
                  "x-api-key" "api-key" "ocp-apim-subscription-key" "x-ms-encryption-key"
                  "x-ms-keyvault-name"]]
      (header-regex-sanitizer {:key header}))
    [(general-regex-sanitizer
      {:regex "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
       :value "00000000-0000-0000-0000-000000000000"})
     (general-regex-sanitizer
      {:regex "(?i)[a-z0-9-]+(?=\\.vault(?:core)?\\.(?:azure\\.net|azure\\.cn|usgovcloudapi\\.net))"
       :value "sanitized-vault"})
     (general-regex-sanitizer
      {:regex "(?i)Bearer\\s+(?<secret>[^\\s\"'<>\\\\,;]+)" :group-for-replace "secret"})
     (general-regex-sanitizer
      {:regex "(?i)(?:[?&]|^)(?:sig|token|access_token|refresh_token|client_secret|secret|password|api[-_]?key)=(?<secret>[^&\\s\"'<>]*)"
       :group-for-replace "secret"})]
    [(body-key-sanitizer {:json-path non-boolean-value-path})]
    (for [key ["access_token" "refresh_token" "id_token" "client_secret"
               "secret" "password" "token" "accessToken" "refreshToken" "clientSecret"
               "vaultName" "vault_name"]]
      (body-key-sanitizer {:json-path (str "$.." key)})))))

(defn- secret-sanitizers [secrets]
  (when-not (and (sequential? secrets) (every? #(and (string? %) (not (str/blank? %))) secrets))
    (anomaly/incorrect! ":secrets must be a sequence of nonblank strings"))
  (for [secret (->> secrets
                    (mapcat (fn [^String secret]
                              (let [encoded-json (json/encode-string secret)
                                    encoded-url (URLEncoder/encode secret StandardCharsets/UTF_8)]
                                [secret (subs encoded-json 1 (dec (count encoded-json)))
                                 encoded-url (str/replace encoded-url "+" "%20")])))
                    distinct
                    (sort-by count >))]
    (general-string-sanitizer {:target secret})))

(defn- recording-path [path]
  (when-not (and (string? path) (not (str/blank? path))
                 (not (str/starts-with? path "/"))
                 (not (str/includes? path "\\"))
                 (not (str/includes? path ":"))
                 (not-any? #{".." "." ""} (str/split path #"/" -1)))
    (anomaly/incorrect! "Recording file must be a relative slash-separated path without traversal"))
  path)

(defn- central-sanitizer-ids? [ids]
  (and (sequential? ids)
       (every? #(and (string? %) (re-matches #"AZSDK[0-9]{4}" %)) ids)))

(declare stop-recording!)

(deftype RecordingSession [details stopped?]
  ILookup
  (valAt [_ k] (get details k))
  (valAt [_ k not-found] (get details k not-found))
  Closeable
  (close [this] (stop-recording! this))
  Object
  (toString [_] (str "#<RecordingSession " (:mode details) ">")))

(defmethod print-method RecordingSession [session ^java.io.Writer writer]
  (.write writer (str session)))

(defmethod pprint/simple-dispatch RecordingSession [session] (print (str session)))

(defn- stop-session! [{:keys [mode proxy recording-id]} save?]
  (when-not (= :live mode)
    (admin! proxy (str "/" (name mode) "/stop")
            (cond-> {"x-recording-id" recording-id}
              (and (= :record mode) (not save?))
              (assoc "x-recording-skip" "request-response"))
            nil)))

(defn stop-recording!
  "Stops a record/playback session once. :save? false discards a recording.
   Live mode is a no-op. No variables are persisted (they can contain secrets)."
  ([session] (stop-recording! session {}))
  ([session {:keys [save?] :or {save? true}}]
   (if (instance? RecordingSession session)
     (let [stopped? (.-stopped? ^RecordingSession session)]
       (locking session
         (when-not @stopped?
           (let [response (stop-session! session save?)]
             (vreset! stopped? true)
             response))))
     (stop-session! session save?))))

(defn start-recording!
  "Starts a session, then installs mandatory defaults and additional sanitizers
   scoped to its recording ID before returning. Options: :mode (env by default),
   :recording-file, :secrets [literal ...], :sanitizers [proxy descriptors ...].
   :remove-sanitizers [\"AZSDKnnnn\" ...] removes those central sanitizers for
   this session only, after :sanitizers installs narrower replacements; the
   proxy must confirm every removal or the session is discarded. Each removal
   must be justified in the service's ADR (ADR 0020 amendment). Build
   descriptors with the *-sanitizer functions. Use the same options for record
   and playback.
   Live mode needs no proxy or recording file and makes no admin calls.
   The session supports read-only keyword lookup and `with-open`. Closing
   saves a recording even if the body throws; use `call-with-recording`
   to discard automatically on exceptions."
  [proxy {:keys [mode recording-file secrets sanitizers remove-sanitizers]
          :or {secrets [] sanitizers [] remove-sanitizers []}}]
  (when-not (central-sanitizer-ids? remove-sanitizers)
    (anomaly/incorrect! ":remove-sanitizers must be a sequence of central sanitizer IDs"))
  (let [mode (if (nil? mode) (test-mode) (test-mode mode))]
    (if (= :live mode)
      (RecordingSession. {:mode mode} (volatile! false))
      (let [file (recording-path recording-file)
            sanitizers (vec (concat default-sanitizers (secret-sanitizers secrets) sanitizers))
            removed (vec (distinct remove-sanitizers))
            response (admin! proxy (str "/" (name mode) "/start") {} {"x-recording-file" file})
            id (.orElse (.firstValue (.headers ^HttpResponse response) "x-recording-id") nil)
            session (RecordingSession. {:mode mode :proxy proxy :recording-id id} (volatile! false))]
        (when (str/blank? id)
          (anomaly/fault! "Test-proxy did not return a recording ID"))
        (try
          (admin! proxy "/Admin/AddSanitizers" {"x-recording-id" id} sanitizers)
          (when (seq removed)
            (let [response (admin! proxy "/Admin/RemoveSanitizers" {"x-recording-id" id}
                                   {:Sanitizers removed})]
              (when-not (= (set removed) (set (get (json/decode (.body ^HttpResponse response)) "Removed")))
                (anomaly/fault! "Test-proxy did not confirm removal of the requested central sanitizers"))))
          session
          (catch Exception error
            (try (stop-recording! session {:save? false})
                 (catch Exception cleanup (.addSuppressed error cleanup)))
            (throw error)))))))

(defn recording-policy
  "Returns middleware for the last :before-transport entry, after auth/logging.
   Preserves raw path/query, separate :query, body, and :cloazure/ctx (including
   cancellation); returns next's future unchanged. Live mode is identity."
  [{:keys [mode proxy recording-id]}]
  (if (= :live mode)
    identity
    (let [origin (str/replace (str (proxy-uri (:url proxy))) #"/$" "")]
      (when-not (and (#{:record :playback} mode) (string? recording-id)
                     (not (str/blank? recording-id)))
        (anomaly/incorrect! "Recording policy requires a started session"))
      (fn [next]
        (fn [request]
          (let [uri (parse-uri (:url request))]
            (when-not (and (#{"http" "https"} (.getScheme uri))
                           (.getHost uri) (nil? (.getUserInfo uri)))
              (anomaly/incorrect! "Recorded request must have an HTTP(S) URL without user info"))
            (next (-> request
                      (assoc :url (str origin (.getRawPath uri)
                                       (when-let [query (.getRawQuery uri)] (str "?" query))))
                      (update :headers
                              (fn [headers]
                                (merge
                                 (into {} (remove (fn [[k _]]
                                                    (let [k (util/lower-case k)]
                                                      (or (= k "host")
                                                          (str/starts-with? k "x-recording-")))))
                                       headers)
                                 {"x-recording-id" recording-id
                                  "x-recording-mode" (name mode)
                                  "x-recording-upstream-base-uri"
                                  (str (.getScheme uri) "://" (.getRawAuthority uri))})))))))))))

(defn policy-entry
  "Returns the pipeline entry; keep it last among :before-transport policies."
  [session]
  {:name :test-proxy :position :before-transport :policy (recording-policy session)})

(defn- call-with-cleanup [resource f cleanup]
  (let [failed (volatile! nil)]
    (try
      (f resource)
      (catch Throwable error
        (vreset! failed error)
        (throw error))
      (finally
        (try (cleanup resource (nil? @failed))
             (catch Throwable error
               (if-let [^Throwable original @failed]
                 (.addSuppressed original error)
                 (throw error))))))))

(defn call-with-proxy
  "Calls f with a managed proxy, always stopping it. Live mode passes nil."
  [opts f]
  (if (= :live (if-let [mode (:mode opts)] (test-mode mode) (test-mode)))
    (f nil)
    (call-with-cleanup (start-proxy! opts) f (fn [proxy _] (stop-proxy! proxy)))))

(defn call-with-recording
  "Calls f with a started session; stops in finally, discarding on exceptions.
   clojure.test assertion failures do not throw; inspect their result before
   committing recordings. Stop is awaited; finish/close HTTP bodies inside f."
  [proxy opts f]
  (call-with-cleanup (start-recording! proxy opts) f
                     (fn [session success?] (stop-recording! session {:save? success?}))))

(defmacro with-proxy
  "(with-proxy [proxy opts] body...) evaluates body with proxy bound to a
   managed proxy (nil in live mode), always stopping it; see call-with-proxy."
  [[proxy-sym opts] & body]
  `(call-with-proxy ~opts (fn [~proxy-sym] ~@body)))

(defmacro with-recording
  "(with-recording [session proxy opts] body...) evaluates body with session
   bound to a started session, discarding the recording when body throws; see
   call-with-recording. Unlike with-open, a thrown failure is not saved."
  [[session-sym proxy opts] & body]
  `(call-with-recording ~proxy ~opts (fn [~session-sym] ~@body)))

(def ^:dynamic *proxy*
  "Proxy bound by proxy-fixture; nil in live mode."
  nil)

(defn proxy-fixture
  "clojure.test :once fixture binding *proxy*. Reads the mode at invocation."
  [opts]
  (fn [run-tests]
    (call-with-proxy opts (fn [proxy] (binding [*proxy* proxy] (run-tests))))))
