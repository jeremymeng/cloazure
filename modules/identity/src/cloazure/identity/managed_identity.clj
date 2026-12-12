(ns cloazure.identity.managed-identity
  "Managed identity TokenCredential for App Service, Azure Arc and IMDS.
   No token cache; wrap with core's token cache when sharing credentials."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.errors :as errors]
            [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.protocols :as protocols]
            [cloazure.core.serde.json :as json]
            [cloazure.http.jdk :as jdk]
            [clojure.string :as str])
  (:import (java.io InputStream)
           (java.net URI)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files LinkOption Path)
           (java.time Duration Instant OffsetDateTime ZonedDateTime)
           (java.time.format DateTimeFormatter)
           (java.util.concurrent CompletableFuture)
           (java.util.function BiConsumer Supplier)))

(set! *warn-on-reflection* true)

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

(defn- not-available
  "An unavailable failure marked so credential chains try the next credential."
  [message]
  (ex-info message {:cognitect.anomalies/category anomaly/unavailable
                    :cognitect.anomalies/message message
                    :cloazure/credential-unavailable true}))

(def ^:private no-identity "Managed identity is unavailable: IMDS has no assigned identity")
(def ^:private no-probe-response "Managed identity is unavailable: IMDS did not respond to the probe")

;; Only these static messages survive sanitizing; others could carry transport text.
(def ^:private unavailable-messages #{no-identity no-probe-response})

(defn- nonblank? [s]
  (and (string? s) (not (str/blank? s))))

(defn- checked-resource [{:keys [scopes claims tenant-id]}]
  (when-not (and (vector? scopes) (= 1 (count scopes)) (nonblank? (first scopes)))
    (throw (failure anomaly/incorrect "Managed identity requires exactly one nonblank scope")))
  (when (or (some? claims) (some? tenant-id))
    (throw (failure anomaly/unsupported "Managed identity does not support claims or tenant overrides")))
  (let [resource (str/replace (first scopes) #"/\.default$" "")]
    (when (str/blank? resource)
      (throw (failure anomaly/incorrect "Managed identity requires a nonblank resource")))
    resource))

(defn- async-work [token f]
  (CompletableFuture/supplyAsync
   (reify Supplier
     (get [_]
       (cancel/throw-if-cancelled! token)
       (let [value (f)]
         (cancel/throw-if-cancelled! token)
         value)))))

(defn- epoch ^Instant [value]
  (Instant/ofEpochSecond
   (cond
     (integer? value) (long value)
     (and (string? value) (re-matches #"\d+" value)) (Long/parseLong value)
     :else (throw (failure anomaly/fault "Managed identity returned an invalid token expiry")))))

(defn- expiry ^Instant [value]
  (if (and (string? value) (not (re-matches #"\d+" value)))
    (try
      (.toInstant (OffsetDateTime/parse value DateTimeFormatter/ISO_OFFSET_DATE_TIME))
      (catch Exception _
        (.toInstant (OffsetDateTime/parse value
                                          (DateTimeFormatter/ofPattern "M/d/yyyy h:mm:ss a XXX"
                                                                       java.util.Locale/US)))))
    (epoch value)))

(defn- token-value [response now source selector value]
  (try
    (let [data (json/decode (:body response))
          token (get data "access_token")
          expires (if-some [expiry-value (get data "expires_on")]
                    (expiry expiry-value)
                    (.plusSeconds ^Instant now (Long/parseLong (str (get data "expires_in")))))]
      (when-not (and (nonblank? token) (.isAfter expires now))
        (throw (failure anomaly/fault "Managed identity returned an invalid token")))
      (when (and (= :arc source) selector)
        (let [echo (case selector
                     :client-id (get data "client_id")
                     :object-id (get data "object_id")
                     :resource-id (or (get data "msi_res_id") (get data "mi_res_id")))]
          (when-not (and (string? echo) (.equalsIgnoreCase ^String value echo))
            (throw (failure anomaly/unsupported "Azure Arc did not honour the requested identity")))))
      (let [lifetime (.getSeconds (Duration/between now expires))]
        (cond-> {:token token :expires-on expires}
          (> lifetime 7200) (assoc :refresh-on (.plusSeconds ^Instant now (quot lifetime 2))))))
    (catch clojure.lang.ExceptionInfo error
      (let [category (:cognitect.anomalies/category (ex-data error))]
        (throw (if (#{anomaly/unsupported anomaly/unavailable anomaly/interrupted} category)
                 (failure category "Managed identity response could not be accepted")
                 (failure anomaly/fault "Managed identity returned an invalid token response")))))
    (catch Exception _
      ;; JSON parser causes may contain token contents. Never retain them.
      (throw (failure anomaly/fault "Managed identity returned an invalid token response")))))

(defn- discard! [response]
  (when (instance? InputStream (:body response))
    (.close ^InputStream (:body response))))

(defn- service-error [response source]
  (discard! response)
  (let [error (errors/response->ex-info {:status (:status response) :headers {}})
        unavailable? (and (= :imds source) (#{400 404} (:status response)))
        message (if unavailable?
                  no-identity
                  (str "Managed identity endpoint returned HTTP " (:status response)))]
    (ex-info message
             (cond-> (assoc (ex-data error) :cognitect.anomalies/message message)
               unavailable? (assoc :cognitect.anomalies/category anomaly/unavailable
                                   :cloazure/credential-unavailable true)))))

(defn- checked-endpoint ^URI [endpoint]
  (try
    (let [uri (URI. ^String endpoint)]
      (when-not (and (#{"http" "https"} (.getScheme uri))
                     (.getHost uri) (nil? (.getUserInfo uri))
                     (nil? (.getRawQuery uri)) (nil? (.getFragment uri)))
        (throw (failure anomaly/incorrect "Invalid managed identity endpoint")))
      uri)
    (catch Exception _
      (throw (failure anomaly/incorrect "Invalid managed identity endpoint")))))

(defn- imds-url [env]
  (let [override (get env "AZURE_POD_IDENTITY_AUTHORITY_HOST")
        base (checked-endpoint (if (or (nil? override)
                                       (and (string? override) (str/blank? override)))
                                 "http://169.254.169.254"
                                 override))]
    (when-not (and (#{"" "/"} (.getRawPath base))
                   (or (= -1 (.getPort base)) (<= 1 (.getPort base) 65535)))
      (throw (failure anomaly/incorrect "AZURE_POD_IDENTITY_AUTHORITY_HOST must be an HTTP(S) base URL")))
    (str (.resolve base "/metadata/identity/oauth2/token"))))

(defn- challenge-secret [header ^Path root]
  (try
    (let [[_ quoted unquoted] (when (string? header)
                                (re-matches #"(?i)Basic\s+realm=(?:\"([^\"\r\n]+)\"|([^\"\r\n]+))" header))
          raw (or quoted unquoted)
          _ (when-not raw (throw (failure anomaly/fault "Invalid Azure Arc challenge")))
          path (Path/of ^String raw (make-array String 0))
          root (.toRealPath root (make-array LinkOption 0))
          canonical (.toRealPath path (make-array LinkOption 0))]
      (when-not (and (.isAbsolute path)
                     (= root (.getParent canonical))
                     (str/ends-with? (str (.getFileName canonical)) ".key")
                     (Files/isRegularFile canonical (make-array LinkOption 0)))
        (throw (failure anomaly/fault "Invalid Azure Arc challenge file")))
      (with-open [in (Files/newInputStream canonical (into-array java.nio.file.OpenOption [LinkOption/NOFOLLOW_LINKS]))]
        (let [bytes (.readNBytes in 4097)
              secret (String. bytes StandardCharsets/UTF_8)]
          (when-not (and (<= 1 (alength bytes) 4096)
                         (not (str/blank? secret))
                         (not (re-find #"[\r\n]" secret)))
            (throw (failure anomaly/fault "Invalid Azure Arc challenge file")))
          secret)))
    (catch Exception _
      (throw (failure anomaly/fault "Invalid or unreadable Azure Arc challenge file")))))

(defn- sleep [token ms]
  (let [timer (future/delay ms)
        unregister (cancel/on-cancel token #(.completeExceptionally timer %))]
    (.whenComplete timer (reify BiConsumer (accept [_ _ _] (unregister))))
    timer))

(defn- retry-delay [response n]
  (let [headers (:headers response)
        retry-after (get headers "retry-after")]
    (min 60000
         (or (when (and (string? retry-after) (re-matches #"\d+" retry-after))
               (* 1000.0 (Double/parseDouble retry-after)))
             (when (string? retry-after)
               (try
                 (max 0 (- (.toEpochMilli (.toInstant (ZonedDateTime/parse retry-after
                                                                           DateTimeFormatter/RFC_1123_DATE_TIME)))
                           (System/currentTimeMillis)))
                 (catch Exception _ nil)))
             (if (= 410 (:status response)) 10000 (* 800 (bit-shift-left 1 n)))))))

(defn- retry-send [send request source]
  (let [token (get-in request [:cloazure/ctx :cancel])]
    (letfn [(attempt [n]
              (cancel/throw-if-cancelled! token)
              (future/then
               (future/catch
                (future/then (send (assoc-in request [:cloazure/ctx :attempt] (inc n)))
                             #(vector % nil))
                #(vector nil %))
               (fn [[response error]]
                 (let [status (:status response)
                       imds? (= :imds source)
                       retry? (if error
                                (= anomaly/unavailable (:cognitect.anomalies/category (ex-data error)))
                                (or (#{408 429 500 502 503 504} status)
                                    (and imds? (or (#{404 410} status) (<= 500 status 599)))))
                       limit (if (and imds? (= 410 status)) 7 3)]
                   (if (and retry? (< n limit) (not (cancel/cancelled? token)))
                     (let [ms (long (retry-delay response n))]
                       (discard! response)
                       (future/then (sleep token ms) (fn [_] (attempt (inc n)))))
                     (if error (future/failed error) response))))))]
      (attempt 0))))

(defn- detect-source [env]
  (let [endpoint (get env "IDENTITY_ENDPOINT")
        header (get env "IDENTITY_HEADER")
        arc (get env "IMDS_ENDPOINT")]
    (cond
      (nonblank? (get env "IDENTITY_SERVER_THUMBPRINT"))
      (throw (failure anomaly/unsupported "Service Fabric managed identity is not supported"))

      (and (nonblank? endpoint) (nonblank? header))
      {:source :app-service :url (str (checked-endpoint endpoint))
       :headers {"x-identity-header" header} :api-version "2019-08-01"}

      (and (nonblank? endpoint) (nonblank? arc))
      {:source :arc :url (str (checked-endpoint endpoint))
       :headers {"metadata" "true"} :api-version "2020-06-01"}

      (or (nonblank? endpoint) (nonblank? header) (nonblank? arc)
          (nonblank? (get env "MSI_ENDPOINT")))
      (throw (not-available "Managed identity environment is incomplete or unsupported"))

      :else
      {:source :imds :url (imds-url env)
       :headers {"metadata" "true"} :api-version "2018-02-01"})))

(defn- arc-directory ^Path [env]
  (let [os (str/lower-case (System/getProperty "os.name"))]
    (cond
      (str/includes? os "win")
      (if-let [program-data (get env "ProgramData")]
        (Path/of ^String program-data (into-array String ["AzureConnectedMachineAgent" "Tokens"]))
        (throw (failure anomaly/unavailable "Azure Arc token directory is unavailable")))

      (str/includes? os "linux")
      (Path/of "/var/opt/azcmagent/tokens" (make-array String 0))

      :else (throw (failure anomaly/unsupported "Azure Arc requires Windows or Linux")))))

(defn- selector-query [source selector value]
  (when selector
    {(case selector
       :client-id "client_id"
       :object-id "object_id"
       :resource-id (if (= :app-service source) "mi_res_id" "msi_res_id"))
     value}))

(defn- safe-error [error]
  (let [data (ex-data error)
        category (get #{anomaly/incorrect anomaly/forbidden anomaly/not-found
                        anomaly/conflict anomaly/busy anomaly/fault anomaly/unsupported
                        anomaly/unavailable anomaly/interrupted}
                      (:cognitect.anomalies/category data) anomaly/fault)
        status (when (and (integer? (:status data)) (<= 100 (:status data) 599)) (:status data))
        unavailable? (and (= anomaly/unavailable category)
                          (true? (:cloazure/credential-unavailable data)))
        message (if unavailable?
                  (get unavailable-messages (:cognitect.anomalies/message data)
                       "Managed identity is unavailable")
                  (str "Managed identity token acquisition failed"
                       (when status (str " (HTTP " status ")"))))]
    (ex-info message
             (cond-> {:cognitect.anomalies/category category
                      :cognitect.anomalies/message message}
               status (assoc :status status)
               unavailable? (assoc :cloazure/credential-unavailable true)))))

(defn- probe-failure [error]
  (if (= anomaly/interrupted (:cognitect.anomalies/category (ex-data error)))
    error
    (not-available no-probe-response)))

(defn- acquire-response [send request source env]
  (future/then
   (retry-send send request source)
   (fn [response]
     (if (and (= :arc source) (= 401 (:status response)))
       (let [challenge (get-in response [:headers "www-authenticate"])
             _ (discard! response)
             token (get-in request [:cloazure/ctx :cancel])]
         (future/then
          (async-work token #(challenge-secret challenge (arc-directory env)))
          (fn [secret]
            (cancel/throw-if-cancelled! token)
            (retry-send send (assoc-in request [:headers "authorization"] (str "Basic " secret)) source))))
       response))))

(defn managed-identity
  "Creates a plain TokenCredential for App Service, Azure Arc or IMDS.

   Options:
     :client-id / :object-id / :resource-id  at most one user-assigned selector
     :http-client  HttpClient transport; defaults to the JDK transport
     :environment  environment map; defaults to a snapshot of System/getenv
     :probe-imds?  use a 1s, no-retry reachability probe (for credential chains)
                   until IMDS first answers with any HTTP response

   get-token takes one resource or /.default scope and optional :cloazure/ctx.
   The context's :cancel, :timeout-ms and :try-timeout-ms are honoured; default
   overall/attempt timeouts are 90s/10s. Optional IMDS probing omits Metadata.
   AZURE_POD_IDENTITY_AUTHORITY_HOST overrides the IMDS base URL only.
   Claims and tenant overrides are unsupported.
   Failures meaning no identity is available here (no probe response, IMDS
   400/404, incomplete environment) carry :cloazure/credential-unavailable.
   No logging, token caching or fallback to another configured source."
  ([] (managed-identity {}))
  ([options]
   (when-not (map? options)
     (throw (failure anomaly/incorrect "Managed identity options must be a map")))
   (let [{:keys [http-client environment client-id object-id resource-id probe-imds?]} options
         _ (when-not (and (or (nil? environment) (map? environment))
                          (or (nil? probe-imds?) (boolean? probe-imds?)))
             (throw (failure anomaly/incorrect "Invalid managed identity environment or probe option")))
         env (or environment (into {} (System/getenv)))
         selected (filter (comp some? val) {:client-id client-id :object-id object-id
                                            :resource-id resource-id})
         _ (when-not (and (<= (count selected) 1) (every? (comp nonblank? val) selected))
             (throw (failure anomaly/incorrect "Specify at most one nonblank managed identity selector")))
         [selector value] (first selected)
         {:keys [source url headers api-version]} (detect-source env)
         transport (or http-client (jdk/http-client {:connect-timeout-ms 1000 :read-timeout-ms 10000}))
         _ (when-not (satisfies? protocols/HttpClient transport)
             (throw (failure anomaly/incorrect ":http-client must implement HttpClient")))
         send #(protocols/send! transport %)
         probe (pipeline/build-pipeline [] transport)
         ;; Like the other SDKs, stop probing once IMDS has answered.
         imds-answered? (atom false)
         run (pipeline/build-pipeline
              []
              (fn [request]
                (try
                  (let [token (get-in request [:cloazure/ctx :cancel])
                        fetch (fn []
                                (future/then
                                 (acquire-response send request source env)
                                 (fn [response]
                                   (if (= 200 (:status response))
                                     (async-work token #(token-value response (Instant/now) source selector value))
                                     (throw (service-error response source))))))]
                    (future/catch
                     (if (and (= :imds source) probe-imds? (not @imds-answered?))
                       (future/then
                        (future/catch
                         (probe (-> request
                                    (assoc :headers {})
                                    (assoc-in [:cloazure/ctx :timeout-ms] 1000)
                                    (assoc-in [:cloazure/ctx :try-timeout-ms] 1000)))
                         #(future/failed (probe-failure %)))
                        (fn [response]
                          (discard! response)
                          (reset! imds-answered? true)
                          (fetch)))
                       (fetch))
                     #(future/failed (safe-error %))))
                  (catch Exception error (future/failed (safe-error error))))))]
     (reify
       Object
       (toString [_] "#<ManagedIdentityCredential>")
       credential/TokenCredential
       (get-token [_ token-request]
         (try
           (when-not (map? token-request)
             (throw (failure anomaly/incorrect "Token request must be a map")))
           (when-not (or (nil? (:cloazure/ctx token-request)) (map? (:cloazure/ctx token-request)))
             (throw (failure anomaly/incorrect ":cloazure/ctx must be a map")))
           (let [resource (checked-resource token-request)]
             (run {:method :get :url url :headers headers
                   :query (merge {"api-version" api-version "resource" resource}
                                 (selector-query source selector value))
                   :cloazure/ctx (merge {:timeout-ms 90000 :try-timeout-ms 10000}
                                        (:cloazure/ctx token-request))}))
           (catch Exception error (future/failed error))))))))
