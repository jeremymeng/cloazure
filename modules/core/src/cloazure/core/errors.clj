(ns cloazure.core.errors
  "Service errors from non-success HTTP responses (W1.5, architecture section
   4.4, ADR 0007).

   `response->ex-info` reads the response body, parses the Azure error shapes
   and returns an ex-info whose ex-data follows cloazure.core.anomaly. The
   pure parsing functions work on decoded JSON and are portable; reading the
   wire body is JVM-only."
  (:require [clojure.string :as str]
            [cloazure.core.util :as util]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.http :as http]
            [cloazure.core.serde.xml :as xml]
            [jsonista.core :as json])
  (:import (java.io InputStream)
           (java.nio.charset Charset StandardCharsets)
           (javax.xml.stream XMLStreamException)))

(set! *warn-on-reflection* true)

(def ^:private camel-boundary #"(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

(defn- kebab
  "Descriptor spec section 1 naming: split on _ - . and spaces, then on
   lower-to-upper and acronym-to-word boundaries, lower-case and join with -."
  [s]
  (->> (str/split s #"[_\-.\s]+")
       (mapcat #(str/split % camel-boundary))
       (remove str/blank?)
       (map util/lower-case)
       (str/join "-")))

(defn- kebab-keys
  "Converts string map keys to kebab-case keywords, recursively through maps
   and sequences. Values are unchanged."
  [x]
  (cond
    (map? x) (into {} (map (fn [[k v]]
                             [(if (string? k) (keyword (kebab k)) k) (kebab-keys v)]))
                   x)
    (sequential? x) (mapv kebab-keys x)
    :else x))

(defn- text [x]
  (cond
    (string? x) (when-not (str/blank? x) x)
    ;; OData v3 (JSON verbose / minimal metadata): {"lang": "en-US", "value": "..."}
    (map? x) (text (get x "value"))
    :else nil))

(defn- problem-details? [body]
  (and (or (contains? body "title") (contains? body "detail"))
       (or (contains? body "type") (contains? body "status"))))

(defn parse-error
  "Finds the Azure error object in a decoded JSON body (string keys, as from
   jsonista). Returns nil when no shape matches, otherwise a map with
     :error    the error object, kebab-cased (see ADR 0007)
     :code     the error code string, when present
     :message  the error message string, when present

   Recognised shapes, first match wins:
     {\"error\": {\"code\", \"message\", \"target\", \"details\", ...}}
         Azure REST / ARM / OData v4; nested details, innererror and
         additionalInfo are kept
     {\"odata.error\": {\"code\", \"message\": {\"lang\", \"value\"}}}
         OData v3 (e.g. Azure Tables, legacy Graph)
     {\"error\": \"code\", \"error_description\": \"...\"}
         OAuth 2.0 (Microsoft Entra token endpoints)
     {\"code\": \"...\", \"message\": \"...\"}
         an unwrapped error object
     {\"type\", \"title\", \"detail\", \"status\"}
         RFC 7807 problem details (e.g. App Configuration); no code"
  [body]
  (when (map? body)
    (let [wrapped (get body "error")
          odata (get body "odata.error")]
      (cond
        (map? wrapped)
        {:error (kebab-keys wrapped) :code (text (get wrapped "code")) :message (text (get wrapped "message"))}

        (map? odata)
        {:error (kebab-keys odata) :code (text (get odata "code")) :message (text (get odata "message"))}

        (string? wrapped)
        {:error (kebab-keys body) :code (text wrapped) :message (text (get body "error_description"))}

        (string? (get body "code"))
        {:error (kebab-keys body) :code (text (get body "code")) :message (text (get body "message"))}

        (problem-details? body)
        {:error (kebab-keys body)
         :code nil
         :message (let [title (text (get body "title"))
                        detail (text (get body "detail"))]
                    (cond
                      (and title detail (not= title detail)) (str title ": " detail)
                      :else (or detail title)))}

        :else nil))))

(def ^:private token "[!#$%&'*+.^_`|~0-9A-Za-z-]+")

(def ^:private separators #"^[\s,]*")

(def ^:private auth-param-re
  (re-pattern (str "^(" token ")\\s*=\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|(" token "))")))

(def ^:private scheme-re (re-pattern (str "^(" token ")")))

(def ^:private token68-re #"^\s+([A-Za-z0-9._~+/-]+=*)(?=\s*,|\s*$)")

(defn parse-www-authenticate
  "Parses a WWW-Authenticate header value (RFC 9110 section 11.6.1) into a
   vector of {:scheme \"Bearer\" :params {\"authorization\" \"...\"}}. Param
   names are lower-cased and quoted values unescaped; a token68 credential is
   kept as :token68. Parsing stops at the first malformed part. Returns nil
   when nothing parses."
  [value]
  (when (string? value)
    (loop [s value
           challenges []]
      (let [s (subs s (count (re-find separators s)))
            current (peek challenges)]
        (if (= "" s)
          (not-empty challenges)
          (if-let [[m k quoted plain] (when current (re-find auth-param-re s))]
            (recur (subs s (count m))
                   (conj (pop challenges)
                         (assoc-in current [:params (util/lower-case k)]
                                   (if quoted (str/replace quoted #"\\(.)" "$1") plain))))
            (if-let [[m scheme] (re-find scheme-re s)]
              (let [s (subs s (count m))
                    [m68 t68] (re-find token68-re s)]
                (recur (if m68 (subs s (count m68)) s)
                       (conj challenges (cond-> {:scheme scheme :params {}}
                                          t68 (assoc :token68 t68)))))
              (not-empty challenges))))))))

(defn request-id
  "The service request id from wire response headers: x-ms-request-id, else
   the echoed x-ms-client-request-id."
  [headers]
  (or (get headers "x-ms-request-id") (get headers "x-ms-client-request-id")))

(def default-message
  "Message used when the response has no parseable error message."
  "Service request failed.")

(defn- read-body
  "Returns [bytes read-error]. An InputStream is read fully and closed."
  [body]
  (cond
    (nil? body) [nil nil]
    (bytes? body) [body nil]
    (string? body) [(.getBytes ^String body StandardCharsets/UTF_8) nil]
    (instance? InputStream body)
    (try
      (with-open [in ^InputStream body]
        [(.readAllBytes in) nil])
      (catch Exception error [nil error]))
    :else [nil nil]))

(defn- decode-body
  "Decodes body bytes to JSON (string keys) when they parse as a JSON
   object or array, otherwise to text. Blank bodies decode to nil."
  [^bytes bytes ^Charset encoding]
  (when (and bytes (pos? (alength bytes)))
    (let [text (str/replace-first (String. bytes encoding) "\uFEFF" "")
          trimmed (str/trim text)]
      (cond
        (= "" trimmed) nil
        (#{\{ \[} (first trimmed)) (try (json/read-value trimmed)
                                        (catch Exception _ text))
        :else text))))

(defn ^:no-doc with-error-body-redactor
  "Attaches `redact` (string -> string) to `response`. response->ex-info
  applies it to the error body and message."
  [response redact]
  (vary-meta response assoc ::redact-error-body redact))

(defn- read-error-body
  [bytes encoding content-type]
  (letfn [(fallback []
            (let [decoded (decode-body bytes encoding)]
              [decoded (parse-error decoded)]))]
    (if (xml/media? content-type)
      (try
        (if-let [{:keys [tag] :as root} (xml/read-tree bytes)]
          (if (= "Error" tag)
            (let [decoded (xml/element-value root)]
              [decoded (when (map? decoded)
                         {:error (kebab-keys decoded)
                          :code (text (get decoded "Code"))
                          :message (text (get decoded "Message"))})])
            (fallback))
          [nil])
        (catch XMLStreamException _
          (conj (fallback) (ex-info "Could not parse the XML error body" {}))))
      (fallback))))

(defn response->ex-info
  "Turns a non-success wire response into an ex-info (architecture 4.4,
   ADR 0007). Reads and closes an InputStream body. ex-data has:
     :cognitect.anomalies/category  from anomaly/status->category (fault
                                    for a 2xx or invalid status)
     :cognitect.anomalies/message   the service error message, or
                                    `default-message`
     :status, :headers              from the response
     :body                          decoded body: JSON or Storage XML with
                                    string keys, text otherwise
     :error-code                    x-ms-error-code header, else the
                                    body's error code
     :error                         the error object, kebab-cased
     :request-id                    see `request-id`
     :www-authenticate              parsed challenges (see
                                    `parse-www-authenticate`)
     :cloazure/retry-skipped        copied from the response metadata
     :cloazure/response             the response with :body replaced by
                                    its bytes (nil when empty or unreadable)
   Optional keys are present only when they have a value. The ex-message
   is \"HTTP <status> <error-code>: <message>\" (without the code when
   there is none). A failure to read the body is added as a suppressed
   exception."
  [response]
  (let [{:keys [status headers body]} response
        response-meta (meta response)
        redact (::redact-error-body response-meta)
        [bytes read-error] (read-body body)
        ^Charset encoding (when (and bytes (or redact (pos? (alength ^bytes bytes))))
                            (http/charset headers))
        bytes (if (and redact bytes)
                (let [text (String. ^bytes bytes encoding)
                      ^String sanitized (redact text)]
                  (if (= text sanitized) bytes (.getBytes sanitized encoding)))
                bytes)
        [decoded {:keys [error code message]} xml-error]
        (read-error-body bytes encoding (get headers "content-type"))
        error-code (or (not-empty (get headers "x-ms-error-code")) code)
        message (or message default-message)
        category (or (anomaly/status->category status) anomaly/fault)
        id (request-id headers)
        challenges (parse-www-authenticate (get headers "www-authenticate"))
        retry-skipped (:cloazure/retry-skipped response-meta)
        data (cond-> {:cognitect.anomalies/category category
                      :cognitect.anomalies/message message
                      :status status
                      :headers headers
                      :cloazure/response (with-meta (assoc response :body bytes)
                                           (dissoc response-meta ::redact-error-body))}
               (some? decoded) (assoc :body decoded)
               error-code (assoc :error-code error-code)
               error (assoc :error error)
               id (assoc :request-id id)
               challenges (assoc :www-authenticate challenges)
               retry-skipped (assoc :cloazure/retry-skipped retry-skipped))
        ^Throwable ex (ex-info (str "HTTP " status (when error-code (str " " error-code)) ": " message) data)]
    (when read-error
      (.addSuppressed ex (if redact
                           (ex-info (redact (or (ex-message read-error) "Could not read error response")) {})
                           read-error)))
    (when xml-error (.addSuppressed ex xml-error))
    ex))
