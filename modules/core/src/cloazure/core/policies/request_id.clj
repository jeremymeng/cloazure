(ns cloazure.core.policies.request-id
  "Stable per-call client request identifiers."
  (:import (java.util UUID)))

(set! *warn-on-reflection* true)

(defn request-id-policy
  "Returns middleware adding x-ms-client-request-id unless already supplied.
   Place before retry and redirect to retain one identifier for the whole call."
  []
  (fn [next]
    (fn [request]
      (next (if (contains? (:headers request) "x-ms-client-request-id")
              request
              (assoc-in request [:headers "x-ms-client-request-id"] (str (UUID/randomUUID))))))))
