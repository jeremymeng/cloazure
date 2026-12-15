(ns cloazure.core.policies.auth
  "Internal helpers for header authorization policies."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.util :as util])
  (:import (java.net URI URISyntaxException)))

(set! *warn-on-reflection* true)

(defn origin
  "The normalized scheme, host and effective port of an absolute URI."
  [^URI uri]
  (let [scheme (some-> uri .getScheme util/lower-case)
        host (some-> uri .getHost util/lower-case)]
    (when-not (and scheme host)
      (anomaly/incorrect! "Invalid request URL"))
    (let [port (.getPort uri)]
      [scheme host (if (= -1 port) (if (= "https" scheme) 443 80) port)])))

(defn origin-check
  "Reports [scheme first-origin?] for a wire request. The redirect policy
   carries the original origin on redirected requests."
  [request]
  (let [[scheme :as current] (origin (try (URI. ^String (:url request))
                                          (catch URISyntaxException _ nil)))
        original (get-in request [:cloazure/ctx :origin])]
    [scheme (or (nil? original) (= current original))]))
