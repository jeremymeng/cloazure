(ns cloazure.async
  "Optional core.async adapters over CompletableFuture operations (ADR 0017).
   A Throwable taken from a channel is an error value, not a thrown exception:
   use <? (in go blocks) or <?? (blocking) to take and rethrow it. A successful
   nil result is the ::nil sentinel, which <?/<?? turn back into nil.
   Cancel explicitly through the request's [:cloazure/ctx :cancel] token.
   Closing or abandoning a channel does not cancel underlying work."
  (:require [clojure.core.async :as async]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future])
  (:import (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(defn- as-error [error]
  (future/as-ex-info (future/unwrap error)))

(defn- finish! [out value]
  (async/put! out value (fn [_] (async/close! out))))

(defn throw-err
  "Returns value, except that a Throwable is thrown and the ::nil sentinel
   becomes nil. The shared check behind <? and <??."
  [value]
  (cond
    (instance? Throwable value) (throw value)
    (= ::nil value) nil
    :else value))

(defmacro <?
  "Like core.async <! (so only inside a go block), but throws an exception
   value and returns nil for the ::nil sentinel. nil also means closed."
  [port]
  `(throw-err (async/<! ~port)))

(defn <??
  "Like core.async <!! (blocking), but throws an exception value and returns
   nil for the ::nil sentinel. nil also means closed."
  [port]
  (throw-err (async/<!! port)))

(defn future->chan
  "Returns a one-slot channel containing one future result, then closes it.
   Failures are unwrapped exception objects, preserving ex-info identity/data.
   A nil success (for example a 204 No Content operation) is the ::nil
   sentinel, since channels cannot carry nil; <? and <?? return it as nil.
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
         (anomaly/incorrect! "The operation must return a CompletableFuture"))
       (reset! unlink (cancel/on-cancel cancel deliver!))
       ;; An already-cancelled token can finish before on-cancel returns.
       (when @done? (@unlink))
       (.whenComplete ^CompletableFuture result
                      (fn [value error]
                        (deliver! (cond
                                    error (as-error error)
                                    (nil? value) ::nil
                                    :else value))))
       (catch Throwable error
         (deliver! (as-error error))))
     out)))

(defn- request-token [request]
  (when-not (and (map? request)
                 (or (nil? (:cloazure/ctx request)) (map? (:cloazure/ctx request))))
    (anomaly/incorrect! "The request and its :cloazure/ctx must be maps"))
  (let [token (get-in request [:cloazure/ctx :cancel])]
    (when-not (or (nil? token) (cancel/token? token))
      (anomaly/incorrect! ":cloazure/ctx :cancel must be a cancel token"))
    token))

(defn invoke-chan
  "Calls (invoke-fn request) on the calling thread and adapts its
   CompletableFuture to a one-result channel (see future->chan). invoke-fn
   must return promptly without blocking, as az/invoke-fn and pipeline send
   functions do, so invoke-chan is safe inside go blocks. Wrap a blocking
   supplier in its own thread or executor. Synchronous failures also become
   exception values. request is passed intact, including :cloazure/ctx :cancel.

   This is a function-based adapter, NOT a ServiceClient API. Use a pipeline
   send function or cloazure.client/invoke-fn for a descriptor client."
  [invoke-fn request]
  (let [[result token]
        (try
          (let [token (request-token request)]
            (when-not (ifn? invoke-fn)
              (anomaly/incorrect! "invoke-fn must be callable"))
            (cancel/throw-if-cancelled! token)
            (let [source (invoke-fn request)]
              (when-not (instance? CompletableFuture source)
                (anomaly/incorrect! "invoke-fn must return a CompletableFuture"))
              [source token]))
          (catch Throwable error
            [(future/failed (as-error error)) nil]))]
    (future->chan result {:cancel token})))

(defn- checked-page [page]
  (when-not (and (map? page) (sequential? (:items page)))
    (anomaly/incorrect! "A page must be a map with sequential :items"))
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
   The stream is a parked go block: it holds no thread while it waits for a
   page or a consumer. page-fn is called from that go block, so like
   invoke-chan's invoke-fn it must return its future without blocking.
   Cancellation interrupts a pending page or put; accepted items remain, then
   one exception is put and the channel closes. Any error is terminal. Nil items
   are incorrect anomalies. Explicitly cancel before abandoning a stream;
   closing alone does not cancel or guarantee interruption of a pending page."
  ([page-fn request] (items-chan page-fn request {}))
  ([page-fn request {:keys [buffer-size] :or {buffer-size 0}}]
   (try
     (when-not (and (integer? buffer-size) (<= 0 buffer-size Integer/MAX_VALUE))
       (anomaly/incorrect! ":buffer-size must be a non-negative integer"))
     (when-not (ifn? page-fn)
       (anomaly/incorrect! "page-fn must be callable"))
     (let [token (request-token request)
           out (async/chan (when (pos? buffer-size) buffer-size))
           stop (async/chan 1)
           unlink (cancel/on-cancel token #(async/put! stop %))]
       (async/go
         (try
           (loop [continuation (:continuation request)]
             (cancel/throw-if-cancelled! token)
             (let [page (async/<! (invoke-chan page-fn (assoc request :continuation continuation)))]
               (when (instance? Throwable page) (throw page))
               (let [{:keys [items continuation]} (checked-page page)
                     accepted? (loop [items (seq items)]
                                 (if items
                                   (let [item (first items)]
                                     (when (nil? item)
                                       (anomaly/incorrect! "A page item cannot be nil"))
                                     (let [[accepted port] (async/alts! [stop [out item]] :priority true)]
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