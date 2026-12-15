(ns cloazure.core.serde.body
  "Reads wire bodies (ADR 0002): byte[], String, InputStream, a zero-arg
  function returning a fresh InputStream, or nil. Strings are UTF-8."
  (:require [cloazure.core.anomaly :as anomaly])
  (:import (java.io ByteArrayInputStream Closeable InputStream)
           (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(defn close!
  "Closes an already-open body without opening a stream or calling a factory."
  [body]
  (when (instance? Closeable body)
    (.close ^Closeable body)))

(defn discard!
  "Closes the body of an unused wire response without reading it."
  [response]
  (close! (:body response)))

(defn replayable?
  "True if the request body may be sent more than once."
  [body]
  (or (nil? body) (string? body) (bytes? body) (fn? body)))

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
    :else (anomaly/incorrect! "Unsupported wire body type" {:cloazure.serde/body-type (type body)})))

(defn ->bytes
  "Reads a wire body fully into a byte array, closing any stream. nil stays nil."
  ^bytes [body]
  (cond
    (nil? body) nil
    (bytes? body) body
    (string? body) (.getBytes ^String body StandardCharsets/UTF_8)
    :else (with-open [in (input-stream body)]
            (.readAllBytes in))))
