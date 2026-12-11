(ns cloazure.core.test-transport
  "Deterministic, concurrency-safe scripted HttpClient for tests; no network I/O."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [cloazure.core.protocols :as protocols])
  (:import (java.util.concurrent CompletableFuture)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

(defn- response [request value]
  (when-not (and (map? value) (integer? (:status value)) (<= 100 (:status value) 599))
    (throw (failure anomaly/incorrect "Invalid test transport script response")))
  (assoc (merge {:headers {} :body nil} value) :request request))

(defn- scripted-future [request token ^CompletableFuture source]
  (let [result (future/then source #(response request %))
        unregister (cancel/on-cancel token
                                     (fn [reason]
                                       (.completeExceptionally result reason)
                                       (.cancel source true)))]
    (.whenComplete result
                   (reify BiConsumer
                     (accept [_ _ _] (unregister))))
    result))

(defn test-transport
  "Creates an HttpClient from a finite sequence of script steps.
   Each step is a response map, Throwable, CompletableFuture, or a request
   function returning one of these. Responses default :headers to {} and :body
   to nil, and always contain the actual :request. Exhaustion fails explicitly.
   Like a real transport, it watches the [:cloazure/ctx :cancel] token: a
   request whose token is already cancelled is neither recorded nor sent, and
   cancelling the token while a scripted future is pending cancels that future
   and fails the response with the cancel reason.
   Deref the transport to obtain recorded requests in script-consumption order."
  [steps]
  (let [state (atom {:remaining (vec steps) :requests []})]
    (reify
      clojure.lang.IDeref
      (deref [_] (:requests @state))
      protocols/HttpClient
      (send! [_ request]
        (if-not (protocols/valid-request? request)
          (future/failed (failure anomaly/incorrect "Invalid wire request"))
          (try
            (let [token (get-in request [:cloazure/ctx :cancel])
                  _ (cancel/throw-if-cancelled! token)
                  [before _] (swap-vals! state
                                         (fn [{:keys [remaining] :as current}]
                                           (-> current
                                               (update :requests conj request)
                                               (assoc :remaining (if (seq remaining)
                                                                   (subvec remaining 1) remaining)))))]
              (if (empty? (:remaining before))
                (future/failed (failure anomaly/fault "Test transport script exhausted"))
                (let [step (first (:remaining before))
                      value (if (fn? step) (step request) step)]
                  (cond
                    (instance? CompletableFuture value) (scripted-future request token value)
                    (instance? Throwable value) (future/failed value)
                    :else (future/completed (response request value))))))
            (catch Exception error
              (future/failed error))))))))
