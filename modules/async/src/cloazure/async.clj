(ns cloazure.async
  "Optional core.async adapters over CompletableFuture operations (ADR 0017).
   Take values with <!!; a Throwable value is an error, not a thrown exception.
   Cancel explicitly through the request's [:cloazure/ctx :cancel] token.
   Closing or abandoning a channel does not cancel underlying work."
  (:require [clojure.core.async :as async]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future])
  (:import (java.util.concurrent CompletableFuture)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(defn- incorrect [message]
  (ex-info message {:cognitect.anomalies/category anomaly/incorrect
                    :cognitect.anomalies/message message}))

(defn- as-error [error]
  (try
    (future/deref-unwrapped (future/failed error))
    (catch Throwable cause cause)))

(defn- finish! [out value]
  (async/put! out value (fn [_] (async/close! out))))

(defn future->chan
  "Returns a one-slot channel containing one future result, then closes it.
   Failures are unwrapped exception objects, preserving ex-info identity/data.
   A nil success becomes an incorrect anomaly (channels cannot carry nil).
   Optional {:cancel token} races completion with explicit cancellation; the
   underlying operation must watch that same token. Closing the channel does
   not cancel the future. Completion callbacks never wait for a consumer."
  ([result] (future->chan result {}))
  ([result {:keys [cancel]}]
   (let [out (async/chan 1)
         done? (atom false)
         unlink (atom (constantly false))
         deliver! (fn [value]
                    (when (compare-and-set! done? false true)
                      (@unlink)
                      (finish! out value)))]
     (try
       (when-not (instance? CompletableFuture result)
         (throw (incorrect "The operation must return a CompletableFuture")))
       (reset! unlink (cancel/on-cancel cancel deliver!))
       ;; An already-cancelled token can finish before on-cancel returns.
       (when @done? (@unlink))
       (.whenComplete ^CompletableFuture result
                      (reify BiConsumer
                        (accept [_ value error]
                          (deliver! (cond
                                      error (as-error error)
                                      (nil? value) (incorrect "A channel result cannot be nil")
                                      :else value)))))
       (catch Throwable error
         (deliver! (as-error error))))
     out)))

(defn- request-token [request]
  (when-not (and (map? request)
                 (or (nil? (:cloazure/ctx request)) (map? (:cloazure/ctx request))))
    (throw (incorrect "The request and its :cloazure/ctx must be maps")))
  (let [token (get-in request [:cloazure/ctx :cancel])]
    (when-not (or (nil? token) (cancel/token? token))
      (throw (incorrect ":cloazure/ctx :cancel must be a cancel token")))
    token))

(defn invoke-chan
  "Invokes (invoke-fn request) off core.async dispatch threads and adapts its
   CompletableFuture to a one-result channel. Synchronous failures also become
   exception values. request is passed intact, including :cloazure/ctx :cancel.

   This is a function-based adapter, NOT a ServiceClient API. Until W3.5 lands,
   use a pipeline send function; later a closure over invoke-async can plug in."
  [invoke-fn request]
  (let [result (CompletableFuture.)]
    (try
      (let [token (request-token request)]
        (when-not (ifn? invoke-fn)
          (throw (incorrect "invoke-fn must be callable")))
        (async/thread
          (try
            (cancel/throw-if-cancelled! token)
            (let [source (invoke-fn request)]
              (when-not (instance? CompletableFuture source)
                (throw (incorrect "invoke-fn must return a CompletableFuture")))
              (.whenComplete ^CompletableFuture source
                             (reify BiConsumer
                               (accept [_ value error]
                                 (if error
                                   (.completeExceptionally result error)
                                   (.complete result value))))))
            (catch Throwable error
              (.completeExceptionally result error))))
        (future->chan result {:cancel token}))
      (catch Throwable error
        (future->chan (future/failed (as-error error)))))))

(defn- checked-page [page]
  (when-not (and (map? page) (sequential? (:items page)))
    (throw (incorrect "A page must be a map with sequential :items")))
  page)

(defn items-chan
  "Streams items in order from (page-fn request) -> CompletableFuture<page>.
   A page is {:items sequential :continuation opaque-or-nil}; nil ends paging.
   Each request carries the previous :continuation (initially request's value)
   and the same :cloazure/ctx, including an optional cancel token. Empty pages
   with a continuation are followed. No client/descriptor paging is assumed.

   Optional {:buffer-size n} uses a fixed, non-dropping buffer; default 0 is
   rendezvous back-pressure. At most one page is fetched at a time; another is
   fetched only after every item of the current page is accepted by the channel.
   One worker thread may park per stream, never a core.async dispatch thread.
   Cancellation interrupts a pending page or put; accepted items remain, then
   one exception is put and the channel closes. Any error is terminal. Nil items
   are incorrect anomalies. Explicitly cancel before abandoning a stream;
   closing alone does not cancel or guarantee interruption of a pending page."
  ([page-fn request] (items-chan page-fn request {}))
  ([page-fn request {:keys [buffer-size] :or {buffer-size 0}}]
   (try
     (when-not (and (integer? buffer-size) (<= 0 buffer-size Integer/MAX_VALUE))
       (throw (incorrect ":buffer-size must be a non-negative integer")))
     (when-not (ifn? page-fn)
       (throw (incorrect "page-fn must be callable")))
     (let [token (request-token request)
           out (async/chan (when (pos? buffer-size) buffer-size))
           stop (async/chan 1)
           unlink (cancel/on-cancel token #(async/put! stop %))]
       (async/thread
         (try
           (loop [continuation (:continuation request)]
             (cancel/throw-if-cancelled! token)
             (let [page (async/<!! (invoke-chan page-fn (assoc request :continuation continuation)))]
               (when (instance? Throwable page) (throw page))
               (let [{:keys [items continuation]} (checked-page page)
                     accepted? (loop [items (seq items)]
                                 (if items
                                   (let [item (first items)]
                                     (when (nil? item)
                                       (throw (incorrect "A page item cannot be nil")))
                                     (let [[accepted port] (async/alts!! [stop [out item]] :priority true)]
                                       (when (= port stop) (throw accepted))
                                       (if accepted (recur (next items)) false)))
                                   true))]
                 (when (and accepted? (some? continuation))
                   (recur continuation)))))
           (async/close! out)
           (catch Throwable error
             (finish! out (as-error error)))
           (finally
             (unlink)
             (async/close! stop))))
       out)
     (catch Throwable error
       (future->chan (future/failed (as-error error)))))))
