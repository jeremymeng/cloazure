(ns cloazure.core.anomaly
  "Error vocabulary for ex-info (architecture section 4.4).

  ex-data carries :cognitect.anomalies/category and
  :cognitect.anomalies/message. For a service error it also carries :status,
  :headers, :body and :cloazure/response (the raw wire response), with
  :error-code, :error (kebab-cased Azure error details), and :request-id when
  available. Failures with no HTTP response do not carry response details."
  (:require [cloazure.core.suggest :as suggest]))

(set! *warn-on-reflection* true)

(def incorrect "Invalid input." :cognitect.anomalies/incorrect)
(def forbidden "Missing or insufficient authorization." :cognitect.anomalies/forbidden)
(def not-found "The requested resource was not found." :cognitect.anomalies/not-found)
(def conflict "The request conflicts with resource state or a precondition." :cognitect.anomalies/conflict)
(def busy "The service is throttling or temporarily too busy." :cognitect.anomalies/busy)
(def fault "An unexpected failure." :cognitect.anomalies/fault)
(def unsupported "The operation is not implemented or supported." :cognitect.anomalies/unsupported)
(def unavailable "The operation could not reach or get a response from the service." :cognitect.anomalies/unavailable)
(def interrupted "The operation was interrupted or cancelled." :cognitect.anomalies/interrupted)

(defn exception
  "Creates ex-info with an anomaly category and message, plus optional data
   and cause. Data may override the default anomaly fields."
  ([category message] (exception category message nil))
  ([category message data] (exception category message data nil))
  ([category message data cause]
   (ex-info message (merge {:cognitect.anomalies/category category
                            :cognitect.anomalies/message message}
                           data)
            cause)))

(defn fail!
  "Throws an anomaly with optional data and cause."
  ([category message] (throw (exception category message)))
  ([category message data] (throw (exception category message data)))
  ([category message data cause] (throw (exception category message data cause))))

(defn incorrect!
  "Throws an incorrect anomaly with optional data."
  ([message] (fail! incorrect message))
  ([message data] (fail! incorrect message data)))

(defn fault!
  "Throws a fault anomaly with optional data."
  ([message] (fail! fault message))
  ([message data] (fail! fault message data)))

(defn check-keys!
  "Requires an optional options map to contain only allowed keys. Uses label
   to identify the map in an incorrect anomaly."
  [options allowed label]
  (when-not (or (nil? options) (map? options))
    (incorrect! (str label " must be a map")))
  (when-let [unknown (seq (remove allowed (keys options)))]
    (let [suggestions (into [] (comp (mapcat #(suggest/suggestions % allowed)) (distinct)) unknown)]
      (incorrect! (str "Unknown " label " keys " (pr-str (vec unknown)) "; expected some of "
                       (pr-str (vec (sort allowed))) (suggest/hint suggestions))
                  (suggest/data suggestions)))))

(defn check-options!
  "Checks non-nil option values against ordered [key predicate message]
   rules. For the first invalid value, calls (invalid! message key value),
   which must throw; by default it throws an incorrect anomaly with message."
  ([options rules] (check-options! options rules (fn [message _ _] (incorrect! message))))
  ([options rules invalid!]
   (doseq [[k pred message] rules
           :let [value (get options k)]
           :when (and (some? value) (not (pred value)))]
     (invalid! message k value))))

(defn status->category
  "Returns nil for 2xx, the mapped anomaly category for a known HTTP status,
   incorrect for other 4xx, and fault for other statuses. Connection failures
   and cancellations are classified separately from HTTP responses."
  [status]
  (if (and (integer? status) (<= 100 status 599))
    (case (long status)
      (400 422) incorrect
      (401 403) forbidden
      404 not-found
      408 unavailable
      (409 412) conflict
      (429 503) busy
      501 unsupported
      (cond
        (<= 200 status 299) nil
        (<= 400 status 499) incorrect
        :else fault))
    fault))
