(ns cloazure.core.cancel
  "Cancel tokens carried at [:cloazure/ctx :cancel] (architecture section 4.5,
   ADR 0004). The pipeline creates one token per call and cancels it when the
   caller's own token is cancelled, the returned future is cancelled, or the
   overall :timeout-ms elapses. A token is cancelled at most once, with a
   reason: an ex-info carrying a Cognitect anomaly category (:interrupted for
   cancellation, :unavailable for timeouts).

   Functions that read a token accept nil as a token that is never cancelled.

   Exceptions thrown by on-cancel callbacks go to set-callback-error-handler!;
   creating a logging-policy installs a handler that logs them at warning
   level when no handler is set (ADR 0006)."
  #?(:clj (:require [cloazure.core.anomaly :as anomaly]))
  #?(:clj (:import (clojure.lang ExceptionInfo)
                   (java.util.concurrent CompletableFuture))))

#?(:clj (set! *warn-on-reflection* true))

#?(:clj
   (do
     (deftype CancelToken [^CompletableFuture signal callbacks]
       Object
       (toString [_] (str "#<CancelToken " (if (.isDone signal) "cancelled" "active") ">")))

     (defn- incorrect [message]
       (ex-info message {:cognitect.anomalies/category anomaly/incorrect
                         :cognitect.anomalies/message message}))

     (defn token
       "Returns a new, uncancelled token."
       []
       (->CancelToken (CompletableFuture.) (atom {:next 0 :fns (sorted-map)})))

     (defn token?
       "True if x is a cancel token."
       [x]
       (instance? CancelToken x))

     (defn- checked ^CancelToken [t]
       (when-not (or (nil? t) (token? t))
         (throw (incorrect ":cloazure/ctx :cancel must be a cloazure.core.cancel token")))
       t)

     (defn- reason [t]
       (when-let [^CancelToken t (checked t)]
         (.getNow ^CompletableFuture (.-signal t) nil)))

     (defonce ^:private handler-atom (atom nil))

     (defn set-callback-error-handler!
       "Sets (handler exception reason), called when an on-cancel callback
        throws; nil clears it. Creating a cloazure.core.policies.logging
        logging-policy installs one that logs at warning level if none is set;
        without a handler they are swallowed. The handler's own exceptions are
        ignored. Returns the previous handler."
       [handler]
       (first (reset-vals! handler-atom handler)))

     (defn callback-error-handler
       "Returns the current on-cancel callback error handler, or nil."
       []
       @handler-atom)

     (defn compare-and-set-callback-error-handler!
       "Sets the callback error handler to new only if the current one is
        identical to old (nil for none). Returns true if it was set."
       [old new]
       (compare-and-set! handler-atom old new))

     (defn- run-callback [f reason]
       (try (f reason)
            (catch Exception e
              (when-let [handler @handler-atom]
                (try (handler e reason) (catch Exception _ nil))))))

     (defn cancelled?
       "True once the token has been cancelled."
       [t]
       (some? (reason t)))

     (defn cancel!
       "Cancels the token with reason, by default an :interrupted anomaly, and
        runs its registered callbacks in registration order on this thread.
        reason must be an ex-info carrying :cognitect.anomalies/category.
        Returns true if this call cancelled the token, false if it already was."
       ([t]
        (cancel! t (ex-info "Operation cancelled"
                            {:cognitect.anomalies/category anomaly/interrupted
                             :cognitect.anomalies/message "Operation cancelled"})))
       ([t reason]
        (let [^CancelToken t (checked t)]
          (when-not t
            (throw (incorrect "cancel! requires a token")))
          (when-not (and (instance? ExceptionInfo reason)
                         (:cognitect.anomalies/category (ex-data reason)))
            (throw (incorrect "A cancel reason must be an ex-info with an anomaly category")))
          (if (.complete ^CompletableFuture (.-signal t) reason)
            (let [[before _] (swap-vals! (.-callbacks t) assoc :fns (sorted-map))]
              (doseq [f (vals (:fns before))]
                (run-callback f reason))
              true)
            false))))

     (defn on-cancel
       "Registers (f reason) to run once when the token is cancelled, or right
        away on this thread if it already is. An exception thrown by f doesn't
        stop other callbacks; it goes to set-callback-error-handler!.
        Returns a function that unregisters f; it returns true if f was removed
        before running. Always unregister when the guarded work completes."
       [t f]
       (if-let [^CancelToken t (checked t)]
         (let [callbacks (.-callbacks t)
               [_ after] (swap-vals! callbacks
                                     (fn [{:keys [next] :as state}]
                                       (-> state (update :next inc) (assoc-in [:fns next] f))))
               id (dec (:next after))
               unregister (fn []
                            (let [[before _] (swap-vals! callbacks update :fns dissoc id)]
                              (contains? (:fns before) id)))]
           (when-let [r (reason t)]
             (when (unregister)
               (run-callback f r)))
           unregister)
         (constantly false)))

     (defn throw-if-cancelled!
       "Throws the token's cancel reason if it has been cancelled; returns nil
        otherwise."
       [t]
       (when-let [r (reason t)]
         (throw r)))))
