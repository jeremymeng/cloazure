(ns cloazure.client.lro
  "Descriptor support for cloazure.client LROs (W4.2, ADR 0024): turns an
   operation's descriptor lro metadata into a cloazure.core.lro spec and
   decodes the final result with the model codec. Use it through
   cloazure.client/begin, begin-async and wait."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.serde.json :as json]
            [cloazure.descriptor.codec :as codec])
  (:import (clojure.lang IObj)))

(set! *warn-on-reflection* true)

(defn- fail!
  [category message data]
  (throw (ex-info message (merge {:cognitect.anomalies/category category
                                  :cognitect.anomalies/message message}
                                 data))))

(defn declared-statuses
  "The statuses an operation declares, as a set."
  [descriptor op]
  (into #{} (mapcat :status) (get-in descriptor [:operations op :responses])))

(defn operation-spec
  "The cloazure.core.lro spec for a descriptor operation. An operation
   without lro metadata is accepted only with client-side polling (poll?)."
  [descriptor op poll?]
  (let [{:keys [lro]} (get-in descriptor [:operations op])]
    (cond
      (and lro poll?)
      (fail! anomaly/incorrect (str "Operation " (name op) " is a long-running operation; :poll is for other operations")
             {:cloazure.client/op op})

      (and (nil? lro) (not poll?))
      (fail! anomaly/incorrect
             (str "Operation " (name op) " is not a long-running operation; use invoke, or pass :poll")
             {:cloazure.client/op op}))
    (if lro
      {:final-state-via (:final-state-via lro)
       :final-get? (some? (:final-type lro))
       :default-interval-ms (get-in lro [:polling :default-interval-ms] 1000)}
      {:final-get? false :default-interval-ms 1000})))

(defn- with-response-meta
  [value response]
  (if (and (map? value) (instance? IObj value))
    (vary-meta value assoc :cloazure/response (select-keys response [:status :headers]))
    value))

(defn final-data
  "The wire JSON of the final result in a final response's body bytes: the
   body at result-path, or nil for an empty body."
  [^bytes bytes result-path]
  (when (and bytes (pos? (alength bytes)))
    (let [data (json/decode bytes {:bigdecimals? true})]
      (if (seq result-path) (get-in data result-path) data))))

(defn decode-result
  "Decodes the result of a done cloazure.core.lro state. Its :context holds
   :op and, for client-side polling, :poll-op. A result read from the
   initial or a client-side poll response decodes as that operation's
   response; otherwise the final body at the lro result-path decodes as the
   lro final-type (nil when there is none)."
  [descriptor {:keys [response final-from strategy context]} key-style]
  (let [{:keys [op poll-op]} context
        opts {:keys key-style}]
    (cond
      (nil? response) nil
      (= :request strategy) (codec/decode-response descriptor poll-op response opts)
      (= :initial final-from) (codec/decode-response descriptor op response opts)
      :else
      (let [{:keys [final-type result-path]} (get-in descriptor [:operations op :lro])]
        (when final-type
          (some-> (final-data (:body response) result-path)
                  (as-> data (codec/decode-value descriptor final-type data opts))
                  (with-response-meta response)))))))
