(ns cloazure.core.future
  "JDK CompletableFuture helpers for composing policies without blocking.
   Only deref-unwrapped waits for completion; use it at the sync API boundary."
  (:refer-clojure :exclude [delay])
  #?(:clj (:require [cloazure.core.anomaly :as anomaly]))
  #?(:clj (:import (clojure.lang ExceptionInfo)
                   (java.util.concurrent CancellationException CompletableFuture CompletionException
                                         ExecutionException TimeUnit TimeoutException))))

#?(:clj (set! *warn-on-reflection* true))

#?(:clj
   (do
     (defn completed
       "Returns a CompletableFuture already completed with value."
       ^CompletableFuture [value]
       (CompletableFuture/completedFuture value))

     (defn failed
       "Returns a CompletableFuture already completed exceptionally with error."
       ^CompletableFuture [^Throwable error]
       (CompletableFuture/failedFuture error))

     (defn unwrap
       "Returns the cause after peeling ExecutionException and
        CompletionException wrappers that have causes."
       ^Throwable [error]
       (loop [^Throwable cause error]
         (if-let [inner (when (or (instance? CompletionException cause)
                                  (instance? ExecutionException cause))
                          (.getCause cause))]
           (recur inner)
           cause)))

     (defn pipe!
       "Completes target with source's value or unwrapped failure and returns
        target. Cancelling target does not cancel source."
       ^CompletableFuture [^CompletableFuture source ^CompletableFuture target]
       (.whenComplete source
                      (fn [value error]
                        (if error
                          (.completeExceptionally target (unwrap error))
                          (.complete target value))))
       target)

     (defn as-ex-info
       "Preserves ExceptionInfo and Error; wraps other failures in an anomaly."
       [error]
       (if (or (instance? ExceptionInfo error) (instance? Error error))
         error
         (let [[category fallback] (cond
                                     (instance? TimeoutException error) [anomaly/unavailable "Operation timed out"]
                                     (instance? CancellationException error) [anomaly/interrupted "Operation cancelled"]
                                     :else [anomaly/fault "Operation failed"])
               message (or (ex-message error) fallback)]
           (anomaly/exception category message nil error))))

     (defn then
       "Calls f on successful completion of future. Returns a CompletableFuture
        of f's result, flattening a returned CompletableFuture. f must not block."
       ^CompletableFuture [^CompletableFuture future f]
       (.thenCompose future
                     (fn [value]
                       (let [result (f value)]
                         (if (instance? CompletableFuture result)
                           result
                           (completed result))))))

     (defn recover
       "Calls f with the unwrapped cause of a failed or cancelled future.
        Passes successful values through unchanged. Returns a CompletableFuture,
        flattening a CompletableFuture returned by f. f must not block."
       ^CompletableFuture [^CompletableFuture future f]
       (then (.handle future
                      (fn [value error]
                        (if error
                          (f (unwrap error))
                          (completed value))))
             identity))

     (defn ^:deprecated catch
       "Use `recover` instead."
       ^CompletableFuture [future f]
       (recover future f))

     (defn run-steps!
       "Drives (step state) until result completes. A step returns a future
        of the next state, or nil (directly or through the future) to stop.
        Completed futures advance in a loop; pending futures resume
        asynchronously even if they complete during callback registration."
       [^CompletableFuture result initial step]
       (letfn [(advance [state]
                 (try
                   (loop [state state]
                     (when-not (.isDone result)
                       (when-let [^CompletableFuture pending (step state)]
                         (if (.isDone pending)
                           (when-some [next-state (.getNow pending nil)]
                             (recur next-state))
                           (.whenCompleteAsync pending
                                               (fn [value error]
                                                 (if error
                                                   (.completeExceptionally result (unwrap error))
                                                   (when (some? value) (advance value)))))))))
                   (catch Throwable error
                     (.completeExceptionally result (unwrap error)))))]
         (advance initial))
       result)

     (defn all
       "Returns a CompletableFuture of the values in input order. Waits
        asynchronously for all inputs; any failure fails the result."
       ^CompletableFuture [futures]
       (let [inputs (into-array CompletableFuture futures)]
         (then (CompletableFuture/allOf inputs)
               (fn [_]
                 (mapv (fn [^CompletableFuture future] (.getNow future nil)) inputs)))))

     (defn after
       "Returns a CompletableFuture that completes with nil after ms milliseconds."
       ^CompletableFuture [ms]
       (CompletableFuture/runAsync (fn [] nil)
                                   (CompletableFuture/delayedExecutor ms TimeUnit/MILLISECONDS)))

     (defn ^:deprecated delay
       "Use `after` instead."
       ^CompletableFuture [ms]
       (after ms))

     (defn timeout
       "Returns a CompletableFuture that follows future, but fails with an
        unavailable anomaly if ms milliseconds elapse first. Does not mutate
        or cancel the source future."
       ^CompletableFuture [^CompletableFuture future ms]
       (recover (.orTimeout (.copy future) ms TimeUnit/MILLISECONDS)
                (fn [error]
                  (failed (if (instance? TimeoutException error)
                            (as-ex-info error)
                            error)))))

     (defn deref-unwrapped
       "Waits for future and returns its value or rethrows the original ex-info
        through any ExecutionException or CompletionException wrappers.
        Other Java exceptions are reported as ex-info with their cause."
       [^CompletableFuture future]
       (try
         (.join future)
         (catch CompletionException error
           (throw (as-ex-info (unwrap error))))
         (catch CancellationException error
           (throw (as-ex-info error)))))))
