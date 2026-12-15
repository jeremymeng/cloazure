(ns cloazure.identity.chained
  "Credential chains (ADR 0018). A chain tries credentials in order and returns
   the first token. A failure marked credential-unavailable moves on to the
   next credential; any other failure stops the chain. Chains never cache
   tokens and never log; wrap them with core's token cache or bearer policy."
  (:require [clojure.pprint :as pprint]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [clojure.string :as str])
  (:import (clojure.lang ExceptionInfo)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(defn credential-unavailable?
  "True if error is an unavailable anomaly carrying
   :cloazure/credential-unavailable true, so a chain should try the next
   credential. The category alone isn't enough: unavailable also describes
   transient failures, which stop a chain."
  [error]
  (let [data (ex-data error)]
    (and (= anomaly/unavailable (:cognitect.anomalies/category data))
         (true? (:cloazure/credential-unavailable data)))))

(defn unavailable
  "Returns an ex-info that a chain treats as credential-unavailable."
  [message]
  (ex-info message {:cognitect.anomalies/category anomaly/unavailable
                    :cognitect.anomalies/message message
                    :cloazure/credential-unavailable true}))

(defn- attempt
  "A safe summary of one credential's failure. Keeps only the anomaly
   category, message and HTTP status; never causes or other ex-data."
  [credential-name error]
  (if (and (instance? ExceptionInfo error)
           (:cognitect.anomalies/category (ex-data error)))
    (let [data (ex-data error)
          status (:status data)]
      (cond-> {:credential credential-name
               :category (:cognitect.anomalies/category data)
               :message (or (ex-message error) "Token acquisition failed")}
        (and (integer? status) (<= 100 status 599)) (assoc :status status)))
    ;; Messages of arbitrary exceptions may carry secrets; keep only the type.
    {:credential credential-name
     :category anomaly/fault
     :message (str "Token acquisition failed (" (.getSimpleName (class error)) ")")}))

(defn- aggregate [chain-name attempts stopped?]
  (let [last-attempt (peek attempts)
        lines (str/join "\n" (map (fn [{:keys [credential message]}]
                                    (str "  " credential ": " message))
                                  attempts))
        message (if stopped?
                  (str chain-name " stopped: " (:credential last-attempt)
                       " failed with an error that is not credential-unavailable."
                       "\nAttempted credentials:\n" lines)
                  (str chain-name " failed: no credential was available."
                       "\nAttempted credentials:\n" lines))]
    (ex-info message
             (cond-> {:cognitect.anomalies/category (if stopped?
                                                      (:category last-attempt)
                                                      anomaly/unavailable)
                      :cognitect.anomalies/message message
                      :cloazure/credential-errors attempts}
               (not stopped?) (assoc :cloazure/credential-unavailable true)
               (and stopped? (:status last-attempt)) (assoc :status (:status last-attempt))))))

(defn- credential-name [cred index]
  (let [name (when (or (satisfies? credential/NamedCredential cred)
                       (ifn? (get (meta cred) 'cloazure.core.credential/credential-name)))
               (credential/credential-name cred))]
    (if (and (string? name) (not (str/blank? name))) name (str "credential-" index))))

(deftype ^:private CredentialChain [chain-name acquire]
  Object
  (toString [_] (str "#<" chain-name ">"))
  credential/NamedCredential
  (credential-name [_] chain-name)
  credential/TokenCredential
  (get-token [_ request] (acquire request)))

(defmethod print-method CredentialChain [credential ^java.io.Writer writer]
  (.write writer (str credential)))

(defmethod pprint/simple-dispatch CredentialChain [credential] (print (str credential)))

(defn chain
  "Internal: builds a chain from [[name credential] ...]. Used by
   chained-credential and default-credential. With :sticky?, the first
   credential that returns a token is remembered and used exclusively,
   so its later failures are reported without trying the others."
  [chain-name entries {:keys [sticky?]}]
  (let [selected (atom nil)]
    (CredentialChain.
     chain-name
     (fn [request]
       (try
         (let [t (get-in request [:cloazure/ctx :cancel])
               entries (if-let [entry @selected] [entry] entries)
               result (CompletableFuture.)
               current (atom nil)
               unlink (cancel/on-cancel t #(.completeExceptionally result %))]
           (.whenComplete result
                          (fn [_ _]
                            (unlink)
                            (when (or (.isCancelled result) (cancel/cancelled? t))
                              (some-> ^CompletableFuture @current (.cancel true)))))
           (future/run-steps!
            result [0 []]
            (fn [[i attempts]]
              (cond
                (cancel/cancelled? t) nil
                (= i (count entries)) (do (.completeExceptionally result (aggregate chain-name attempts false)) nil)
                :else
                (let [[credential-name cred :as entry] (nth entries i)
                      ^CompletableFuture pending (try
                                                   (let [p (credential/get-token cred request)]
                                                     (if (instance? CompletableFuture p)
                                                       p
                                                       (future/failed (anomaly/exception anomaly/fault "Credential returned no CompletableFuture"))))
                                                   (catch Exception e (future/failed e)))]
                  (reset! current pending)
                  (when (.isDone result) (.cancel ^CompletableFuture pending true))
                  (.handle
                   pending
                   (fn [value error]
                     (cond
                       (or (.isDone result) (cancel/cancelled? t)) nil

                       (nil? error)
                       (do (when sticky? (compare-and-set! selected nil entry))
                           (.complete result value)
                           nil)

                       :else
                       (let [error (future/unwrap error)
                             attempts (conj attempts (attempt credential-name error))]
                         (if (credential-unavailable? error)
                           [(inc i) attempts]
                           (do (.completeExceptionally
                                result (aggregate chain-name attempts true))
                               nil)))))))))))
         (catch Exception e (future/failed e)))))))

(defn chained-credential
  "Returns a TokenCredential that tries credentials in order.

   A failure that is an unavailable anomaly carrying
   :cloazure/credential-unavailable true (see credential-unavailable? and
   unavailable) moves on to the next credential. Any other failure stops the
   chain. Either way the chain fails with an ex-info whose
   :cloazure/credential-errors lists [{:credential :category :message
   :status?} ...] for every attempt. When all were unavailable the chain's
   own failure is marked credential-unavailable, so chains nest. Credentials
   can implement NamedCredential to name themselves in errors; otherwise
   their names are credential-0, credential-1, and so on.

   Requests, including [:cloazure/ctx :cancel], go unchanged to each
   credential. Cancellation, or cancelling the returned future, stops the
   chain and cancels the pending credential future.

   Options: :sticky? (false) remembers the first credential to return a
   token and uses only it afterwards. No tokens are cached."
  ([credentials] (chained-credential credentials {}))
  ([credentials {:keys [sticky?] :as options}]
   (when-not (and (sequential? credentials) (seq credentials)
                  (every? credential/token-credential? credentials))
     (anomaly/incorrect! "Expected a nonempty sequence of TokenCredentials"))
   (when-not (and (map? options) (or (nil? sticky?) (boolean? sticky?)))
     (anomaly/incorrect! "Chained credential options must be a map with optional boolean :sticky?"))
   (chain "chained-credential"
          (vec (map-indexed (fn [i c] [(credential-name c i) c]) credentials))
          {:sticky? (boolean sticky?)})))
