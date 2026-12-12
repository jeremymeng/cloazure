(ns cloazure.test
  "Azure SDK test-proxy lifecycle, recording sessions, and pipeline middleware.
   See modules/test/README.md and ADR 0020."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.serde.json :as json])
  (:import (java.io BufferedReader File IOException InputStreamReader)
           (java.net URI URLEncoder)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
                          HttpResponse HttpResponse$BodyHandlers)
           (java.time Duration)
           (java.util.concurrent CompletableFuture TimeUnit TimeoutException)))

(set! *warn-on-reflection* true)

(def proxy-version
  "Pinned Azure.Sdk.Tools.TestProxy package version (ADR 0020)."
  "1.0.0-dev.20260521.2")

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

(defn test-mode
  "Returns :playback (default), :record, or :live. Invalid modes fail closed.
   With no argument, reads CLOAZURE_TEST_MODE."
  ([] (test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "playback")))
  ([mode]
   (let [mode (if (keyword? mode) mode
                  (when (string? mode) (keyword (str/lower-case mode))))]
     (when-not (#{:record :playback :live} mode)
       (throw (failure anomaly/incorrect "Test mode must be record, playback, or live")))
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
         ^java.util.List command
         ["dotnet" "tool" "install" "Azure.Sdk.Tools.TestProxy"
          "--tool-path" directory "--version" proxy-version
          "--add-source"
          "https://pkgs.dev.azure.com/azure-sdk/public/_packaging/azure-sdk-for-net/nuget/v3/index.json"
          "--ignore-failed-sources"]
         process (-> (ProcessBuilder. command)
                     (.inheritIO)
                     (.start))]
     (when-not (zero? (.waitFor process))
       (throw (failure anomaly/unavailable "dotnet test-proxy installation failed")))
     (.getAbsolutePath (tool-file directory)))))

(defn- parse-uri ^URI [url]
  (when-not (string? url)
    (throw (failure anomaly/incorrect "Expected an HTTP(S) URL")))
  (try (URI. ^String url)
       (catch java.net.URISyntaxException _
         (throw (failure anomaly/incorrect "Invalid HTTP(S) URL")))))

(defn- proxy-uri ^URI [url]
  (let [uri (parse-uri url)]
    (when-not (and (= "http" (.getScheme uri))
                   (#{"localhost" "127.0.0.1" "[::1]"} (.getHost uri))
                   (nil? (.getUserInfo uri))
                   (#{"" "/"} (.getPath uri))
                   (nil? (.getQuery uri)) (nil? (.getFragment uri)))
      (throw (failure anomaly/incorrect "Test-proxy URL must be a loopback HTTP origin")))
    uri))

(defn stop-proxy!
  "Stops only the process owned by start-proxy!. Safe to call more than once."
  [{:keys [process]}]
  (when-let [^Process process process]
    (.destroy process)
    (when-not (.waitFor process 5 TimeUnit/SECONDS)
      (.destroyForcibly process)
      (when-not (.waitFor process 5 TimeUnit/SECONDS)
        (throw (failure anomaly/unavailable "Test-proxy process did not stop"))))))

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
       (throw (failure anomaly/fault (str "Test-proxy " path " failed (HTTP " status ")"))))
     response)))

(defn start-proxy!
  "Starts a loopback-only proxy with an OS-assigned port and waits for /Info/Available.
   :storage-root defaults to the current directory; recording paths are relative to it.
   :executable overrides CLOAZURE_TEST_PROXY_EXE, the private install, then PATH.
   :startup-timeout-ms defaults to 30000. Returned handle must be stopped.
   Does not install software implicitly or disable upstream TLS validation."
  ([] (start-proxy! {}))
  ([{:keys [executable storage-root startup-timeout-ms]
     :or {storage-root "." startup-timeout-ms 30000}}]
   (when-not (pos-int? startup-timeout-ms)
     (throw (failure anomaly/incorrect ":startup-timeout-ms must be positive")))
   (let [installed (tool-file (tool-directory))
         executable (or executable (System/getenv "CLOAZURE_TEST_PROXY_EXE")
                        (when (.isFile installed) (.getAbsolutePath installed))
                        "test-proxy")
         ^java.util.List command
         [executable "start" "--storage-location"
          (.getCanonicalPath (io/file storage-root))
          "--" "--urls" "http://127.0.0.1:0"]
         ^Process process (try
                            (.start
                             (doto (ProcessBuilder. command)
                               (.redirectErrorStream true)))
                            (catch IOException _
                              (throw (failure anomaly/unavailable
                                              "Cannot start test-proxy; call install-proxy! or set CLOAZURE_TEST_PROXY_EXE"))))
         ready (CompletableFuture.)
         reader (Thread.
                 ^Runnable
                 (fn []
                   (try
                     (with-open [lines (BufferedReader.
                                        (InputStreamReader. (.getInputStream process)))]
                       (loop []
                         (when-let [line (.readLine lines)]
                           (when-let [[_ url] (re-find #"Now listening on: (http://127\.0\.0\.1:\d+)" line)]
                             (.complete ready url))
                           (recur))))
                     (finally
                       (.completeExceptionally
                        ready (failure anomaly/unavailable "Test-proxy exited before becoming ready")))))
                 "cloazure-test-proxy-output")]
     (.setDaemon reader true)
     (.start reader)
     (try
       (let [url (.get ready (long startup-timeout-ms) TimeUnit/MILLISECONDS)
             proxy {:process process :url url :storage-root storage-root
                    :client (-> (HttpClient/newBuilder)
                                (.connectTimeout (Duration/ofSeconds 5))
                                (.build))}]
         (admin! proxy "GET" "/Info/Available" {} nil)
         proxy)
       (catch Exception error
         (try (stop-proxy! {:process process})
              (catch Exception cleanup (.addSuppressed error cleanup)))
         (if (instance? TimeoutException error)
           (throw (failure anomaly/unavailable "Timed out starting test-proxy"))
           (throw error)))))))

(defn- sanitizer [type body] {:Name type :Body body})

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
      (sanitizer "HeaderRegexSanitizer" {:key header :value "Sanitized"}))
    [(sanitizer "GeneralRegexSanitizer"
                {:regex "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
                 :value "00000000-0000-0000-0000-000000000000"})
     (sanitizer "GeneralRegexSanitizer"
                {:regex "(?i)[a-z0-9-]+(?=\\.vault(?:core)?\\.(?:azure\\.net|azure\\.cn|usgovcloudapi\\.net))"
                 :value "sanitized-vault"})
     (sanitizer "GeneralRegexSanitizer"
                {:regex "(?i)Bearer\\s+(?<secret>[^\\s\"'<>\\\\,;]+)"
                 :groupForReplace "secret" :value "Sanitized"})
     (sanitizer "GeneralRegexSanitizer"
                {:regex "(?i)(?:[?&]|^)(?:sig|token|access_token|refresh_token|client_secret|secret|password|api[-_]?key)=(?<secret>[^&\\s\"'<>]*)"
                 :groupForReplace "secret" :value "Sanitized"})]
    (for [key ["value" "access_token" "refresh_token" "id_token" "client_secret"
               "secret" "password" "token" "accessToken" "refreshToken" "clientSecret"
               "vaultName" "vault_name"]]
      (sanitizer "BodyKeySanitizer" {:jsonPath (str "$.." key) :value "Sanitized"})))))

(defn- secret-sanitizers [secrets]
  (when-not (and (sequential? secrets) (every? #(and (string? %) (not (str/blank? %))) secrets))
    (throw (failure anomaly/incorrect ":secrets must be a sequence of nonblank strings")))
  (for [secret (->> secrets
                    (mapcat (fn [^String secret]
                              [secret
                               (subs (json/encode-string secret) 1
                                     (dec (count (json/encode-string secret))))
                               (URLEncoder/encode secret "UTF-8")
                               (str/replace (URLEncoder/encode secret "UTF-8") "+" "%20")]))
                    distinct
                    (sort-by count >))]
    (sanitizer "GeneralStringSanitizer" {:target secret :value "Sanitized"})))

(defn- recording-path [path]
  (when-not (and (string? path) (not (str/blank? path))
                 (not (str/starts-with? path "/"))
                 (not (str/includes? path "\\"))
                 (not (str/includes? path ":"))
                 (not-any? #{".." "." ""} (str/split path #"/" -1)))
    (throw (failure anomaly/incorrect "Recording file must be a relative slash-separated path without traversal")))
  path)

(def ^:private key-vault-id-sanitizer
  (sanitizer "BodyKeySanitizer"
             {:jsonPath "$..id"
              :regex "(?s)\\A(?!https://sanitized-vault\\.vault\\.azure\\.net(?::443)?/secrets/pilot-[a-z0-9-]+(?:/[a-f0-9]{32})?\\z).*\\z"
              :value "Sanitized"}))

(defn- allow-only
  "Replaces a JSON value with Sanitized unless the whole value matches pattern."
  [json-path pattern]
  (sanitizer "BodyKeySanitizer"
             {:jsonPath json-path :regex (str "(?s)\\A(?!" pattern "\\z).*\\z") :value "Sanitized"}))

(def ^:private app-configuration-sanitizers
  [(sanitizer "GeneralRegexSanitizer"
              {:regex "(?i)[a-z0-9-]+(?=\\.azconfig\\.io)" :value "sanitized-store"})
   (sanitizer "HeaderRegexSanitizer"
              {:key "Operation-Location"
               :regex "(?s)\\A(?!https://sanitized-store\\.azconfig\\.io/operations\\?snapshot=pilot-[a-z0-9-]+&api-version=[a-z0-9-]+\\z).*\\z"
               :value "Sanitized"})
   (allow-only "$.key" "pilot/[a-z0-9/-]+")
   (allow-only "$..name" "pilot[a-z0-9/-]*")
   (allow-only "$..etag" "[A-Za-z0-9_-]{1,64}")])

(def ^:private sanitizer-profiles
  "Explicit per-service replacements of central proxy sanitizers (ADR 0020
   amendments). Each removes only the listed IDs, after installing narrower
   sanitizers that keep synthetic test values on sanitized hosts."
  {:key-vault-secrets {:remove ["AZSDK3430"] :sanitizers [key-vault-id-sanitizer]}
   :app-configuration {:remove ["AZSDK2030" "AZSDK3447" "AZSDK3490" "AZSDK3493"]
                       :sanitizers app-configuration-sanitizers}})

(defn stop-recording!
  "Stops a record/playback session. :save? false discards a failed recording.
   Live mode is a no-op. No variables are persisted (they can contain secrets)."
  ([session] (stop-recording! session {}))
  ([{:keys [mode proxy recording-id]} {:keys [save?] :or {save? true}}]
   (when-not (= :live mode)
     (admin! proxy (str "/" (name mode) "/stop")
             (cond-> {"x-recording-id" recording-id}
               (and (= :record mode) (not save?))
               (assoc "x-recording-skip" "request-response"))
             nil))))

(defn start-recording!
  "Starts a session, then installs mandatory defaults and additional sanitizers
   scoped to its recording ID before returning. Options: :mode (env by default),
   :recording-file, :secrets [literal ...], :sanitizers [proxy descriptors ...].
   The optional :sanitizer-profile replaces only the central sanitizers an
   approved ADR 0020 amendment lists: :key-vault-secrets permits host-redacted
   synthetic pilot secret IDs; :app-configuration permits synthetic pilot keys,
   names, opaque etags and snapshot Operation-Location monitors on the
   sanitized store host.
   Live mode needs no proxy or recording file and makes no admin calls."
  [proxy {:keys [mode recording-file secrets sanitizers sanitizer-profile]
          :or {secrets [] sanitizers []}}]
  (when-not (or (nil? sanitizer-profile) (contains? sanitizer-profiles sanitizer-profile))
    (throw (failure anomaly/incorrect "Unknown test-proxy sanitizer profile")))
  (let [mode (if (nil? mode) (test-mode) (test-mode mode))]
    (if (= :live mode)
      {:mode mode}
      (let [file (recording-path recording-file)
            profile (get sanitizer-profiles sanitizer-profile)
            sanitizers (vec (concat default-sanitizers (secret-sanitizers secrets) sanitizers
                                    (:sanitizers profile)))
            response (admin! proxy (str "/" (name mode) "/start") {} {"x-recording-file" file})
            id (.orElse (.firstValue (.headers ^HttpResponse response) "x-recording-id") nil)
            session {:mode mode :proxy proxy :recording-id id}]
        (when (str/blank? id)
          (throw (failure anomaly/fault "Test-proxy did not return a recording ID")))
        (try
          (admin! proxy "/Admin/AddSanitizers" {"x-recording-id" id} sanitizers)
          (when-let [removed (:remove profile)]
            (let [response (admin! proxy "/Admin/RemoveSanitizers" {"x-recording-id" id}
                                   {:Sanitizers removed})]
              (when-not (= (set removed) (set (get (json/decode (.body ^HttpResponse response)) "Removed")))
                (throw (failure anomaly/fault "Test-proxy did not confirm replacement of the profile's central sanitizers")))))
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
        (throw (failure anomaly/incorrect "Recording policy requires a started session")))
      (fn [next]
        (fn [request]
          (let [uri (parse-uri (:url request))]
            (when-not (and (#{"http" "https"} (.getScheme uri))
                           (.getHost uri) (nil? (.getUserInfo uri)))
              (throw (failure anomaly/incorrect "Recorded request must have an HTTP(S) URL without user info")))
            (next (-> request
                      (assoc :url (str origin (.getRawPath uri)
                                       (when-let [query (.getRawQuery uri)] (str "?" query))))
                      (update :headers
                              (fn [headers]
                                (merge
                                 (into {} (remove (fn [[k _]]
                                                    (let [k (str/lower-case k)]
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

(def ^:dynamic *proxy*
  "Proxy bound by proxy-fixture; nil in live mode."
  nil)

(defn proxy-fixture
  "clojure.test :once fixture binding *proxy*. Reads the mode at invocation."
  [opts]
  (fn [run-tests]
    (call-with-proxy opts (fn [proxy] (binding [*proxy* proxy] (run-tests))))))
