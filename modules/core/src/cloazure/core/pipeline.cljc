(ns cloazure.core.pipeline
  "Ordered asynchronous middleware and named pipeline editing helpers."
  (:require [cloazure.core.anomaly :as anomaly]
            #?(:clj [cloazure.core.future :as future])
            #?(:clj [cloazure.core.protocols :as protocols]))
  #?(:clj (:import (clojure.lang ExceptionInfo)
                   (java.util.concurrent CancellationException CompletableFuture CompletionException
                                         ExecutionException TimeoutException)
                   (java.util.function BiConsumer))))

#?(:clj (set! *warn-on-reflection* true))

(defn- incorrect [message]
  (ex-info message {:cognitect.anomalies/category anomaly/incorrect
                    :cognitect.anomalies/message message}))

(defn- check-entries [entries]
  (when-not (and (vector? entries)
                 (every? #(and (map? %) (keyword? (:name %))
                               (keyword? (:position %)) (ifn? (:policy %))) entries)
                 (= (count entries) (count (set (map :name entries)))))
    (throw (incorrect "Pipeline entries must be a vector of uniquely named {:name :position :policy} maps")))
  entries)

(defn- entry-index [entries policy-name]
  (or (first (keep-indexed #(when (= policy-name (:name %2)) %1) entries))
      (throw (incorrect (str "No pipeline entry named " policy-name)))))

(defn- insert-at [entries index entry]
  (check-entries (vec (concat (subvec entries 0 index) [entry] (subvec entries index)))))

(defn insert-before
  "Inserts entry immediately before the uniquely named anchor. Missing anchors
   and duplicate names are incorrect anomalies. Vector order is authoritative."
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

     (defn build-pipeline
       "Compiles a vector of entries around an HttpClient or async send function.
   The first entry is outermost; :position is placement metadata, not a sort key.
   Returns a send function producing CompletableFuture<wire-response>.
   Cancelling it cancels the future returned by the outermost policy. Policies
   that compose futures must propagate cancellation to their downstream work."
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
               (let [source (composed request)
                     result (CompletableFuture.)]
                 (when-not (instance? CompletableFuture source)
                   (throw (incorrect "A send function must return CompletableFuture")))
                 (.whenComplete ^CompletableFuture source
                                (reify BiConsumer
                                  (accept [_ response error]
                                    (if error
                                      (.completeExceptionally result (request-error error))
                                      (.complete result response)))))
                 (.whenComplete result
                                (reify BiConsumer
                                  (accept [_ _ _]
                                    (when (.isCancelled result)
                                      (.cancel ^CompletableFuture source true)))))
                 result)
               (catch Exception error
                 (future/failed (request-error error))))))))))
