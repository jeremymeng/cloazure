(ns cloazure.core.anomaly
  "Error vocabulary for ex-info (architecture section 4.4).

  ex-data carries :cognitect.anomalies/category and
  :cognitect.anomalies/message. For a service error it also carries :status,
  :headers, :body and :cloazure/response (the raw wire response), with
  :error-code, :error (kebab-cased Azure error details), and :request-id when
  available. Failures with no HTTP response do not carry response details.")

#?(:clj (set! *warn-on-reflection* true))

(def incorrect "Invalid input." :cognitect.anomalies/incorrect)
(def forbidden "Missing or insufficient authorization." :cognitect.anomalies/forbidden)
(def not-found "The requested resource was not found." :cognitect.anomalies/not-found)
(def conflict "The request conflicts with resource state or a precondition." :cognitect.anomalies/conflict)
(def busy "The service is throttling or temporarily too busy." :cognitect.anomalies/busy)
(def fault "An unexpected failure." :cognitect.anomalies/fault)
(def unsupported "The operation is not implemented or supported." :cognitect.anomalies/unsupported)
(def unavailable "The operation could not reach or get a response from the service." :cognitect.anomalies/unavailable)
(def interrupted "The operation was interrupted or cancelled." :cognitect.anomalies/interrupted)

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
