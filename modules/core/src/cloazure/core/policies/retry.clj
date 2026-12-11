(ns cloazure.core.policies.retry
  "Retry policy for the :retry SDK slot (W1.3). See ADR 0005 for the delay,
   deadline and body-replay rules."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [clojure.string :as str])
  (:import (clojure.lang ExceptionInfo)
           (java.io IOException InputStream)
           (java.time ZonedDateTime)
           (java.time.format DateTimeFormatter DateTimeParseException)
           (java.util.concurrent CompletableFuture CompletionException ExecutionException
                                 ThreadLocalRandom TimeoutException)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(def retryable-statuses
  "HTTP statuses that are retried."
  #{408 429 500 502 503 504})

(def defaults
  "Default options: exponential mode, 3 retries, 800 ms base delay, 60 s cap."
  {:mode :exponential
   :max-retries 3
   :base-delay-ms 800
   :max-delay-ms 60000})

(def ^:private system-clock
  {:now-ms #(System/currentTimeMillis)
   :sleep future/delay})

(defn- failure
  ([category message] (failure category message nil))
  ([category message cause]
   (ex-info message {:cognitect.anomalies/category category
                     :cognitect.anomalies/message message}
            cause)))

(defn- check-options [{:keys [mode max-retries base-delay-ms max-delay-ms clock random] :as options}]
  (when-not (and (#{:exponential :fixed} mode)
                 (nat-int? max-retries) (nat-int? base-delay-ms) (nat-int? max-delay-ms)
                 (ifn? (:now-ms clock)) (ifn? (:sleep clock)) (ifn? random))
    (throw (failure anomaly/incorrect
                    (str "Retry options need :mode :exponential or :fixed and non-negative "
                         "integer :max-retries, :base-delay-ms and :max-delay-ms"))))
  options)

(defn- unwrap [^Throwable error]
  (if (and (or (instance? CompletionException error) (instance? ExecutionException error))
           (.getCause error))
    (recur (.getCause error))
    error))

(defn- close-body [response]
  (when (instance? InputStream (:body response))
    (.close ^InputStream (:body response))))

(defn- retryable-error?
  "Connection failures: unavailable/busy anomalies (the JDK transport reports
   I/O errors and per-attempt timeouts as unavailable) and raw I/O or timeout
   exceptions from custom transports."
  [error]
  (if (instance? ExceptionInfo error)
    (contains? #{anomaly/unavailable anomaly/busy}
               (:cognitect.anomalies/category (ex-data error)))
    (or (instance? IOException error) (instance? TimeoutException error))))

(defn- replayable? [body]
  (or (nil? body) (string? body) (bytes? body) (fn? body)))

(defn- skipped-error
  "Annotates a retryable failure that wasn't retried because the request body
   can't be resent. Returns a new ex-info with the same message, the original
   ex-data (or the unavailable category for a raw exception) plus
   :cloazure/retry-skipped :non-replayable-body, and the original failure as
   its cause."
  [^Throwable error]
  (ex-info (or (ex-message error) "HTTP attempt failed")
           (assoc (or (ex-data error)
                      {:cognitect.anomalies/category anomaly/unavailable
                       :cognitect.anomalies/message (or (ex-message error) "HTTP attempt failed")})
                  :cloazure/retry-skipped :non-replayable-body)
           error))

(defn- parse-ms [value]
  (when (and (string? value) (re-matches #"\s*\d+(\.\d+)?\s*" value))
    (long (Math/ceil (Double/parseDouble (str/trim value))))))

(defn- parse-retry-after [value now-ms]
  (when (string? value)
    (if (re-matches #"\s*\d+\s*" value)
      (* 1000 (Long/parseLong (str/trim value)))
      (try
        (let [at (.toEpochMilli (.toInstant (ZonedDateTime/parse (str/trim value)
                                                                 DateTimeFormatter/RFC_1123_DATE_TIME)))]
          (max 0 (- at now-ms)))
        (catch DateTimeParseException _ nil)))))

(defn- server-delay-ms
  "Delay requested by the response: retry-after-ms, then x-ms-retry-after-ms
   (milliseconds), then retry-after (seconds or an HTTP date). Invalid values
   are ignored."
  [response now-ms]
  (let [headers (:headers response)]
    (or (parse-ms (get headers "retry-after-ms"))
        (parse-ms (get headers "x-ms-retry-after-ms"))
        (parse-retry-after (get headers "retry-after") now-ms))))

(defn- backoff-ms
  "Delay before retry number n (1-based). Exponential mode jitters the base
   delay by a factor in [0.8, 1.2), doubles it per retry and caps it at
   :max-delay-ms. Fixed mode waits :base-delay-ms every time."
  [{:keys [mode base-delay-ms max-delay-ms random]} n]
  (if (= :fixed mode)
    base-delay-ms
    (let [jittered (* base-delay-ms (+ 0.8 (* 0.4 (double (random)))))]
      (long (min (double max-delay-ms) (* jittered (Math/pow 2.0 (dec n))))))))

(defn retry-policy
  "Returns middleware for the :retry SDK slot of pipeline/assemble. Options
   (defaults in `defaults`):
     :mode          :exponential (jittered, doubling, capped) or :fixed
     :max-retries   retries after the first attempt
     :base-delay-ms first exponential delay, or the fixed delay
     :max-delay-ms  cap for exponential and server-requested delays
     :clock         {:now-ms (fn [] epoch-ms) :sleep (fn [ms] CompletableFuture)}
                    for tests; defaults to the system clock and future/delay
     :random        (fn [] double in [0, 1)) for jitter; for tests

   Retries statuses in `retryable-statuses` and connection failures. A
   retry-after-ms, x-ms-retry-after-ms or retry-after response header replaces
   the computed delay, capped at :max-delay-ms. Discarded response streams are
   closed.

   Retrying needs a replayable body: nil, a String, a byte array or a zero-arg
   function returning a fresh InputStream (the transport calls it once per
   attempt). A plain InputStream body is sent once; when a retry would be due,
   the policy doesn't retry and returns the last outcome with
   :cloazure/retry-skipped :non-replayable-body in the response's metadata or
   in the failure's ex-data (see `skipped-error`).

   Watches the [:cloazure/ctx :cancel] token: never starts an attempt or a
   retry once it is cancelled, and a cancel aborts a pending sleep with the
   token's reason. With [:cloazure/ctx :timeout-ms], a retry whose delay would
   reach the overall deadline is not attempted; the last response or failure
   is returned instead.

   Each attempt's request carries its 1-based attempt number at
   [:cloazure/ctx :attempt] (1 for the first try, as Java's requestRetryCount
   and Go's Try=n count it)."
  ([] (retry-policy {}))
  ([options]
   (let [{:keys [max-retries max-delay-ms clock] :as options}
         (check-options (merge defaults
                               {:clock system-clock
                                :random #(.nextDouble (ThreadLocalRandom/current))}
                               options))
         now-ms (:now-ms clock)
         sleep (:sleep clock)]
     (fn [next]
       (fn [request]
         (let [result (CompletableFuture.)
               {token :cancel timeout-ms :timeout-ms} (:cloazure/ctx request)
               deadline (when (pos-int? timeout-ms) (+ (long (now-ms)) (long timeout-ms)))]
           (letfn [(finish [response error]
                     (if error
                       (.completeExceptionally result error)
                       (when-not (.complete result response)
                         (close-body response))))
                   (send-attempt [n]
                     (try
                       (cancel/throw-if-cancelled! token)
                       (let [attempt (next (assoc-in request [:cloazure/ctx :attempt] (inc n)))]
                         (when-not (instance? CompletableFuture attempt)
                           (throw (failure anomaly/incorrect "A send function must return CompletableFuture")))
                         (.whenComplete ^CompletableFuture attempt
                                        (reify BiConsumer
                                          (accept [_ response error]
                                            (on-attempt n response (some-> error unwrap))))))
                       (catch Exception error
                         (on-attempt n nil error))))
                   (on-attempt [n response error]
                     (try
                       (if-not (and (< n max-retries)
                                    (not (cancel/cancelled? token))
                                    (if error
                                      (retryable-error? error)
                                      (contains? retryable-statuses (:status response))))
                         (finish response error)
                         (let [now (long (now-ms))
                               delay (long (or (some-> (when response (server-delay-ms response now))
                                                       (min (long max-delay-ms)))
                                               (backoff-ms options (inc n))))]
                           (cond
                             (and deadline (>= (+ now delay) (long deadline)))
                             (finish response error)

                             (not (replayable? (:body request)))
                             (if error
                               (finish nil (skipped-error error))
                               (finish (vary-meta response assoc :cloazure/retry-skipped
                                                  :non-replayable-body)
                                       nil))

                             :else
                             (do (close-body response)
                                 (sleep-then n delay)))))
                       (catch Exception cause
                         (close-body response)
                         (.completeExceptionally result cause))))
                   (sleep-then [n delay]
                     (let [slept (CompletableFuture.)
                           ^CompletableFuture timer (sleep delay)
                           unregister (cancel/on-cancel token
                                                        (fn [reason]
                                                          (.completeExceptionally slept reason)
                                                          (.cancel timer false)))]
                       (.whenComplete timer
                                      (reify BiConsumer
                                        (accept [_ _ error]
                                          (if error
                                            (.completeExceptionally slept (unwrap error))
                                            (.complete slept nil)))))
                       (.whenComplete slept
                                      (reify BiConsumer
                                        (accept [_ _ error]
                                          (unregister)
                                          (if error
                                            (.completeExceptionally result error)
                                            (send-attempt (inc n))))))))]
             (send-attempt 0))
           result))))))
