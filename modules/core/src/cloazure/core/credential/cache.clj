(ns cloazure.core.credential.cache
  "Access-token cache wrapping a TokenCredential (W2.1, ADR 0009).

   A cache is itself a TokenCredential. Tokens are kept per
   {:scopes :tenant-id :claims} request. A cached token is returned until it
   is due for refresh: when its :refresh-on passes or once it is within
   :refresh-window-ms (5 minutes) of its :expires-on, whichever comes first.
   A due token that
   hasn't expired is still returned while one background request refreshes
   it. A failed background refresh keeps the cached token, and no other
   background refresh starts until :retry-delay-ms (30 seconds) after the
   last attempt. Without an unexpired token, callers wait for a single
   in-flight request (single-flight) and share its outcome. Failures aren't
   cached.

   The cache never logs tokens or puts them in exception messages or ex-data."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future])
  (:import (java.time Instant)
           (java.util.concurrent CompletableFuture CompletionException ExecutionException)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(def defaults
  "Default options: refresh 5 minutes before expiry, and wait 30 seconds
   after a background refresh attempt before starting another."
  {:refresh-window-ms 300000
   :retry-delay-ms 30000})

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

(defn- unwrap [^Throwable error]
  (if (and (or (instance? CompletionException error) (instance? ExecutionException error))
           (.getCause error))
    (recur (.getCause error))
    error))

(defn- optional-string? [x]
  (or (nil? x) (string? x)))

(defn- cache-key
  "Validates a get-token request and returns its cache key."
  [request]
  (let [{:keys [scopes tenant-id claims]} (when (map? request) request)]
    (when-not (and (map? request)
                   (sequential? scopes) (seq scopes) (every? #(and (string? %) (seq %)) scopes)
                   (optional-string? tenant-id) (optional-string? claims))
      (throw (failure anomaly/incorrect
                      (str "A token request needs :scopes, a non-empty vector of non-blank "
                           "strings, and optional :tenant-id and :claims strings"))))
    {:scopes (vec scopes) :tenant-id tenant-id :claims claims}))

(defn- ms ^long [^Instant instant]
  (.toEpochMilli instant))

(defn- check-token
  "Checks the shape of a credential's result without putting the token in the
   error."
  [token]
  (when-not (and (map? token)
                 (string? (:token token)) (seq (:token token))
                 (instance? Instant (:expires-on token))
                 (or (nil? (:refresh-on token)) (instance? Instant (:refresh-on token))))
    (throw (failure anomaly/fault
                    (str "The credential returned an invalid access token: expected a map with "
                         "a non-blank :token string, an :expires-on Instant and an optional "
                         ":refresh-on Instant"))))
  token)

(defn- valid? [{:keys [token]} now]
  (boolean (and token (< (long now) (ms (:expires-on token))))))

(defn- due? [{:keys [token]} now refresh-window-ms]
  (let [window-start (- (ms (:expires-on token)) (long refresh-window-ms))]
    (>= (long now)
        (if-let [refresh-on (:refresh-on token)]
          (min (ms refresh-on) window-start)
          window-start))))

(defn- plan
  "Decides what a get-token call does with entry at now. Returns
   [new-entry action]: :cached returns the cached token, :refresh returns it
   and refreshes in the background with fresh, :wait waits for the pending
   request and :fetch waits for fresh."
  [entry now fresh {:keys [refresh-window-ms retry-delay-ms]}]
  (let [start (assoc entry :pending fresh :last-attempt now)]
    (cond
      (not (valid? entry now)) (if (:pending entry) [entry :wait] [start :fetch])
      (not (due? entry now refresh-window-ms)) [entry :cached]
      (or (:pending entry)
          (and (:last-attempt entry)
               (< (- (long now) (long (:last-attempt entry))) (long retry-delay-ms))))
      [entry :cached]
      :else [start :refresh])))

(defn- prune
  "Drops entries whose token has expired and that have no request in flight."
  [state now]
  (into {} (remove (fn [[_ entry]] (and (not (:pending entry)) (not (valid? entry now))))) state))

(defn- start-fetch
  "Asks cred for a token and completes fresh with the outcome. A token
   replaces the entry's token only while fresh is still the entry's pending
   request, so a token requested before invalidate! isn't cached. A failure
   leaves any cached token in place."
  [cred state now-ms k request ^CompletableFuture fresh]
  (let [settle (fn [token]
                 (swap! state
                        (fn [current]
                          (let [entry (get current k)]
                            (if (identical? fresh (:pending entry))
                              (cond-> (assoc current k (cond-> (dissoc entry :pending)
                                                         token (assoc :token token)))
                                token (prune (now-ms)))
                              current)))))
        fail (fn [cause]
               (settle nil)
               (.completeExceptionally fresh cause))]
    (try
      (let [source (credential/get-token cred request)]
        (when-not (instance? CompletableFuture source)
          (throw (failure anomaly/fault "A credential's get-token must return a CompletableFuture")))
        (.whenComplete ^CompletableFuture source
                       (reify BiConsumer
                         (accept [_ token error]
                           (if error
                             (fail (unwrap error))
                             (try
                               (check-token token)
                               (settle token)
                               (.complete fresh token)
                               (catch Throwable cause
                                 (fail cause))))))))
      (catch Throwable cause
        (fail cause)))))

(deftype TokenCache [cred state options]
  credential/TokenCredential
  (get-token [_ request]
    (try
      (let [k (cache-key request)
            now-ms (:now-ms options)
            now (long (now-ms))
            fresh (CompletableFuture.)
            [before after] (swap-vals! state
                                       (fn [current]
                                         (assoc current k (first (plan (get current k) now fresh options)))))
            action (second (plan (get before k) now fresh options))
            entry (get after k)]
        (case action
          :cached (future/completed (:token entry))
          :refresh (do (start-fetch cred state now-ms k request fresh)
                       (future/completed (:token entry)))
          :wait (.copy ^CompletableFuture (:pending entry))
          :fetch (do (start-fetch cred state now-ms k request fresh)
                     (.copy fresh))))
      (catch Exception error
        (future/failed error))))

  Object
  (toString [_] "#<TokenCache>"))

(defn token-cache
  "Wraps credential in a new cache, itself a TokenCredential. Options
   (defaults in `defaults`):
     :refresh-window-ms refresh a token this long before its :expires-on, or
                        at its :refresh-on if that is earlier
     :retry-delay-ms    after a background refresh attempt, wait this long
                        before starting another
     :now-ms            (fn [] epoch-ms), for tests

   get-token returns a CompletableFuture of the credential's token map. Each
   caller gets its own future, so cancelling one doesn't affect other callers
   or the shared request. An invalid request is an incorrect anomaly; a
   credential result without a non-blank :token and an :expires-on Instant is
   a fault."
  ([credential] (token-cache credential {}))
  ([credential options]
   (when-not (satisfies? credential/TokenCredential credential)
     (throw (failure anomaly/incorrect "token-cache needs a TokenCredential")))
   (let [options (merge defaults {:now-ms #(System/currentTimeMillis)} options)]
     (when-not (and (nat-int? (:refresh-window-ms options)) (nat-int? (:retry-delay-ms options))
                    (ifn? (:now-ms options)))
       (throw (failure anomaly/incorrect
                       "Token cache options need non-negative integer :refresh-window-ms and :retry-delay-ms")))
     (->TokenCache credential (atom {}) options))))

(defn token-cache?
  "True if x is a token cache."
  [x]
  (instance? TokenCache x))

(defn invalidate!
  "Drops the cached token for request ({:scopes :tenant-id :claims}), so the
   next get-token for it asks the credential. A request already in flight
   still completes for its callers, but its token isn't cached. Returns nil."
  [^TokenCache cache request]
  (swap! (.-state cache) dissoc (cache-key request))
  nil)
