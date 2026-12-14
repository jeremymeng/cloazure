(ns cloazure.core.policies.api-key
  "Header API-key authorization for the :auth SDK slot."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.credential :as credential]
            [cloazure.core.errors :as errors]
            [cloazure.core.future :as future]
            [cloazure.core.policies.auth :as auth]
            [clojure.string :as str])
  (:import (java.io IOException)
           (java.util Locale)
           (java.util.concurrent CancellationException TimeoutException)))

(set! *warn-on-reflection* true)

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

(defn- protect-response [response header redact]
  (cond-> (errors/with-error-body-redactor response redact)
    (map? (:headers response))
    (update :headers #(update-vals % redact))

    (contains? (:request response) :headers)
    (update-in [:request :headers] dissoc header)))

(defn- safe-error [error redact]
  ;; A downstream exception can carry the authenticated request in its data or cause.
  (failure (or (:cognitect.anomalies/category (ex-data error))
               (cond
                 (instance? CancellationException error) anomaly/interrupted
                 (or (instance? IOException error) (instance? TimeoutException error)) anomaly/unavailable
                 (instance? IllegalArgumentException error) anomaly/incorrect
                 :else anomaly/fault))
           (redact (or (ex-message error) "API-key request failed"))))

(defn- send-authorized [next request header key]
  (let [redact #(str/replace % key "REDACTED")
        secured (-> request
                    (assoc-in [:headers header] key)
                    (assoc-in [:cloazure/ctx :api-key-header] header))]
    (try
      (-> (next secured)
          (future/then #(protect-response % header redact))
          (future/catch #(future/failed (safe-error % redact))))
      (catch Exception error
        (future/failed (safe-error error redact))))))

(defn api-key-policy
  "Returns middleware for the :auth slot of pipeline/assemble. Reads a
   KeyCredential on each attempt and replaces the named :header, whose name
   is case-insensitive. With :insecure-allow-credential-with-http? true, sends
   the key in clear text on HTTP; otherwise requires HTTPS. On cross-origin
   redirects within a pipeline call, removes the header instead of setting it."
  [credential {:keys [header insecure-allow-credential-with-http?]}]
  (when-not (credential/key-credential? credential)
    (throw (failure anomaly/incorrect "API-key auth needs a KeyCredential")))
  (when-not (and (string? header) (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" header))
    (throw (failure anomaly/incorrect "API-key auth requires a valid HTTP header name")))
  (when-not (or (nil? insecure-allow-credential-with-http?) (boolean? insecure-allow-credential-with-http?))
    (throw (failure anomaly/incorrect ":insecure-allow-credential-with-http? must be a boolean")))
  (let [header (.toLowerCase ^String header Locale/ROOT)
        check-origin (auth/origin-check)]
    (fn [next]
      (fn [request]
        (let [[scheme same-origin?] (check-origin request)]
          (cond
            (not same-origin?)
            (next (update request :headers (fnil dissoc {}) header))

            (or (= scheme "https") (and insecure-allow-credential-with-http? (= scheme "http")))
            (send-authorized next request header (credential/key-value credential))

            :else
            (future/failed (failure anomaly/incorrect "API-key authentication requires an HTTPS URL"))))))))
