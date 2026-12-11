(ns cloazure.core.serde.body
  "Reads wire bodies (ADR 0002): byte[], String, InputStream, a zero-arg
  function returning a fresh InputStream, or nil. Strings are UTF-8."
  (:require [cloazure.core.anomaly :as anomaly])
  (:import (java.io ByteArrayInputStream InputStream)
           (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(defn input-stream
  "Returns an InputStream over a wire body, or nil for a nil body. The caller
   closes it. A function body is called once."
  ^InputStream [body]
  (cond
    (nil? body) nil
    (instance? InputStream body) body
    (bytes? body) (ByteArrayInputStream. ^bytes body)
    (string? body) (ByteArrayInputStream. (.getBytes ^String body StandardCharsets/UTF_8))
    (fn? body) (input-stream (body))
    :else (throw (ex-info "Unsupported wire body type"
                          {:cognitect.anomalies/category anomaly/incorrect
                           :cognitect.anomalies/message "Unsupported wire body type"
                           :cloazure.serde/body-type (type body)}))))

(defn ->bytes
  "Reads a wire body fully into a byte array, closing any stream. nil stays nil."
  ^bytes [body]
  (cond
    (nil? body) nil
    (bytes? body) body
    (string? body) (.getBytes ^String body StandardCharsets/UTF_8)
    :else (with-open [in (input-stream body)]
            (.readAllBytes in))))
