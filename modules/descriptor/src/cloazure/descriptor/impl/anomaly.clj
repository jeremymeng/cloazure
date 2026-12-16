(ns cloazure.descriptor.impl.anomaly
  "Descriptor anomalies: cloazure.core.anomaly errors tagged with
  :cloazure.descriptor/reason."
  (:require [cloazure.core.anomaly :as anomaly]))

(set! *warn-on-reflection* true)

(defn exception
  "Creates an anomaly whose ex-data also carries :cloazure.descriptor/reason."
  ([category reason message] (exception category reason message nil nil))
  ([category reason message data] (exception category reason message data nil))
  ([category reason message data cause]
   (anomaly/exception category message (assoc data :cloazure.descriptor/reason reason) cause)))

(defn fail!
  "Throws an anomaly whose ex-data also carries :cloazure.descriptor/reason."
  ([category reason message] (throw (exception category reason message)))
  ([category reason message data] (throw (exception category reason message data)))
  ([category reason message data cause] (throw (exception category reason message data cause))))
