(ns cloazure.core.policies.auth
  "Internal helpers for header authorization policies."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.util :as util])
  (:import (java.net URI URISyntaxException)
           (java.util Collections Map WeakHashMap)))

(set! *warn-on-reflection* true)

(defn origin-check
  "Returns a function reporting [scheme first-origin?] for a wire request.
   The pipeline cancel token identifies the call across redirects and retries."
  []
  (let [^Map origins (Collections/synchronizedMap (WeakHashMap.))]
    (fn [request]
      (let [^URI uri (try (URI. ^String (:url request))
                          (catch URISyntaxException _ nil))
            scheme (some-> uri .getScheme util/lower-case)
            host (some-> uri .getHost util/lower-case)]
        (when-not (and scheme host)
          (let [message "Invalid request URL"]
            (throw (ex-info message {:cognitect.anomalies/category anomaly/incorrect
                                     :cognitect.anomalies/message message}))))
        (let [port (.getPort uri)
              origin [scheme host (if (= -1 port) (if (= "https" scheme) 443 80) port)]
              call (get-in request [:cloazure/ctx :cancel])]
          [scheme (or (nil? call) (= origin (or (.putIfAbsent origins call origin) origin)))])))))
