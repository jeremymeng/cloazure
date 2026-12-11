(ns cloazure.core.pipeline
  "Ordered asynchronous middleware and named pipeline editing helpers."
  (:require [cloazure.core.anomaly :as anomaly]
            #?(:clj [cloazure.core.cancel :as cancel])
            #?(:clj [cloazure.core.future :as future])
            #?(:clj [cloazure.core.protocols :as protocols]))
  #?(:clj (:import (clojure.lang ExceptionInfo)
                   (java.io InputStream)
                   (java.util.concurrent CancellationException CompletableFuture CompletionException
                                         ExecutionException TimeUnit TimeoutException)
                   (java.util.function BiConsumer))))

#?(:clj (set! *warn-on-reflection* true))

(defn- incorrect [message]
  (ex-info message {:cognitect.anomalies/category anomaly/incorrect
                    :cognitect.anomalies/message message}))

(def positions
  "Slots a user policy can name with :position."
  #{:per-call :per-retry :before-transport})

(def assembly-order
  "Run order used by assemble. SDK slot names are filled from the SDK policy
   map; position keywords are filled with user entries for that position."
  [:user-agent :request-id :per-call :retry :redirect :per-retry :auth :tracing
   :logging :before-transport])

(def ^:private sdk-positions
  {:user-agent :per-call
   :request-id :per-call
   :retry :per-call
   :redirect :per-retry
   :auth :per-retry
   :tracing :per-retry
   :logging :per-retry})

(defn- entry? [entry]
  (and (map? entry) (keyword? (:name entry))
       (contains? positions (:position entry)) (ifn? (:policy entry))))

(defn- check-entries [entries]
  (when-not (and (vector? entries)
                 (every? entry? entries)
                 (= (count entries) (count (set (map :name entries)))))
    (throw (incorrect (str "Pipeline entries must be a vector of uniquely named "
                           "{:name :position :policy} maps with :position in "
                           positions))))
  entries)

(defn assemble
  "Builds the entry vector once, at client creation, in assembly-order.
   sdk-policies maps SDK slot names (:user-agent, :request-id, :retry,
   :redirect, :auth, :tracing, :logging) to entries; missing slots are skipped and each
   entry's :position is set to the slot's fixed position. user-entries go into
   the slot named by their :position, keeping their given order within a slot.
   The result is a plain vector whose order is the run order."
  [sdk-policies user-entries]
  (when-not (and (map? sdk-policies)
                 (every? #(contains? sdk-positions %) (keys sdk-policies))
                 (sequential? user-entries))
    (throw (incorrect (str "SDK policies must be keyed by " (set (keys sdk-positions))
                           " and user policies must be a sequence"))))
  (when-not (every? entry? user-entries)
    (throw (incorrect (str "User policies must be {:name :position :policy} maps with :position in "
                           positions))))
  (let [by-position (group-by :position user-entries)]
    (check-entries
     (into []
           (mapcat (fn [slot]
                     (if (contains? positions slot)
                       (get by-position slot)
                       (when-let [entry (get sdk-policies slot)]
                         [(assoc entry :position (sdk-positions slot))]))))
           assembly-order))))

(defn- entry-index [entries policy-name]
  (or (first (keep-indexed #(when (= policy-name (:name %2)) %1) entries))
      (throw (incorrect (str "No pipeline entry named " policy-name)))))

(defn- insert-at [entries index entry]
  (check-entries (vec (concat (subvec entries 0 index) [entry] (subvec entries index)))))

(defn insert-before
  "Inserts entry immediately before the uniquely named anchor. Missing anchors
   and duplicate names are incorrect anomalies. Vector order is authoritative:
   the inserted entry's :position does not move it."
  [entries anchor-name entry]
  (check-entries entries)
  (insert-at entries (entry-index entries anchor-name) entry))

(defn insert-after
  "Inserts entry immediately after the uniquely named anchor."
  [entries anchor-name entry]
  (check-entries entries)
  (insert-at entries (inc (entry-index entries anchor-name)) entry))

(defn remove-policy
  "Removes the entry with policy-name; fails if the name is absent."
  [entries policy-name]
  (check-entries entries)
  (let [index (entry-index entries policy-name)]
    (vec (concat (subvec entries 0 index) (subvec entries (inc index))))))

(defn replace-policy
  "Replaces the named entry in place, validating the resulting unique names."
  [entries policy-name entry]
  (check-entries entries)
  (check-entries (assoc entries (entry-index entries policy-name) entry)))

#?(:clj
   (do
     (defn- request-error [^Throwable error]
       (cond
         (and (or (instance? CompletionException error) (instance? ExecutionException error))
              (.getCause error))
         (recur (.getCause error))

         (instance? ExceptionInfo error) error
         :else
         (let [message (or (ex-message error) "Pipeline request failed")]
           (ex-info message
                    {:cognitect.anomalies/category (cond
                                                     (instance? CancellationException error) anomaly/interrupted
                                                     (instance? TimeoutException error) anomaly/unavailable
                                                     :else anomaly/fault)
                     :cognitect.anomalies/message message}
                    error))))

     (defn- check-context [ctx]
       (when-not (or (nil? (:cancel ctx)) (cancel/token? (:cancel ctx)))
         (throw (incorrect ":cloazure/ctx :cancel must be a cloazure.core.cancel token")))
       (when-not (or (nil? (:timeout-ms ctx)) (pos-int? (:timeout-ms ctx)))
         (throw (incorrect ":cloazure/ctx :timeout-ms must be a positive integer"))))

     (defn- timeout-reason [ms]
       (let [message (str "Operation timed out after " ms " ms")]
         (ex-info message {:cognitect.anomalies/category anomaly/unavailable
                           :cognitect.anomalies/message message})))

     (defn- call-error
       "Once the call's token is cancelled, any downstream failure reports the
        token's reason (interrupted or timed out) rather than the abort error."
       [token error]
       (try (cancel/throw-if-cancelled! token)
            (request-error error)
            (catch ExceptionInfo reason reason)))

     (defn- close-body [response]
       (when (instance? InputStream (:body response))
         (.close ^InputStream (:body response))))

     (defn build-pipeline
       "Compiles a vector of entries around an HttpClient or async send function.
   The first entry is outermost. :position is used by assemble, not here: the
   vector is never re-sorted.
   Returns a send function producing CompletableFuture<wire-response>.

   Each call gets a new cancel token at [:cloazure/ctx :cancel], replacing any
   caller token in the request. It is cancelled when the caller's token is
   cancelled or the returned future is cancelled (reason :interrupted), or
   when the overall :timeout-ms elapses (reason :unavailable). The returned
   future then fails with that reason as soon as the token's callbacks have
   run; policies and the transport see the token and abort their own work
   (see cloazure.core.protocols)."
       [entries transport]
       (check-entries entries)
       (let [send-fn (cond
                       (satisfies? protocols/HttpClient transport) #(protocols/send! transport %)
                       (ifn? transport) transport
                       :else (throw (incorrect "Transport must implement HttpClient or be a send function")))
             composed (reduce (fn [next {:keys [policy]}]
                                (let [wrapped (policy next)]
                                  (when-not (ifn? wrapped)
                                    (throw (incorrect "A policy must return a send function")))
                                  wrapped))
                              send-fn (rseq entries))]
         (fn [request]
           (if-not (protocols/valid-request? request)
             (future/failed (incorrect "Invalid wire request"))
             (try
               (let [{caller :cancel timeout-ms :timeout-ms :as ctx} (:cloazure/ctx request)
                     _ (check-context ctx)
                     token (cancel/token)
                     result (CompletableFuture.)
                     timer (CompletableFuture.)
                     ;; Fail the result only after cancel! has run every
                     ;; callback, so downstream work is already told to abort.
                     cancel-call (fn [reason]
                                   (cancel/cancel! token reason)
                                   (.completeExceptionally result reason))
                     unlink (cancel/on-cancel caller cancel-call)]
                 (.whenComplete result
                                (reify BiConsumer
                                  (accept [_ _ _]
                                    (when (.isCancelled result)
                                      (cancel/cancel! token))
                                    (unlink)
                                    (.complete timer nil))))
                 (when timeout-ms
                   (.whenComplete (.orTimeout timer timeout-ms TimeUnit/MILLISECONDS)
                                  (reify BiConsumer
                                    (accept [_ _ error]
                                      (when (instance? TimeoutException error)
                                        (cancel-call (timeout-reason timeout-ms)))))))
                 (when-not (cancel/cancelled? token)
                   (try
                     (let [source (composed (assoc-in request [:cloazure/ctx :cancel] token))]
                       (when-not (instance? CompletableFuture source)
                         (throw (incorrect "A send function must return CompletableFuture")))
                       (.whenComplete ^CompletableFuture source
                                      (reify BiConsumer
                                        (accept [_ response error]
                                          (if error
                                            (.completeExceptionally result (call-error token error))
                                            (when-not (.complete result response)
                                              (close-body response)))))))
                     (catch Exception error
                       (.completeExceptionally result (call-error token error)))))
                 result)
               (catch Exception error
                 (future/failed (request-error error))))))))))
