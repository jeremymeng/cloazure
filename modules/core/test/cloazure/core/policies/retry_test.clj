(ns cloazure.core.policies.retry-test
  (:refer-clojure :exclude [await])
  (:require [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.request-id :as request-id]
            [cloazure.core.policies.retry :as retry]
            [cloazure.core.test-transport :as transport]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop])
  (:import (clojure.lang ExceptionInfo)
           (cloazure.core.cancel CancelToken)
           (java.io ByteArrayInputStream IOException)
           (java.time Instant ZoneOffset ZonedDateTime)
           (java.time.format DateTimeFormatter)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private start-ms 1700000000000)

(def ^:private request {:method :get :url "https://example.test/item"})

(defn- await [^CompletableFuture stage]
  (future/deref-unwrapped (.orTimeout stage 5 TimeUnit/SECONDS)))

(defn- observed-error [stage]
  (try (await stage) nil (catch ExceptionInfo error error)))

(defn- category [error]
  (:cognitect.anomalies/category (ex-data error)))

(defn- fake-clock
  "Sleeps complete at once and advance the clock; :sleeps records each delay."
  []
  (let [now (atom start-ms)
        sleeps (atom [])]
    {:now-ms #(deref now)
     :sleep (fn [ms] (swap! sleeps conj ms) (swap! now + ms) (future/completed nil))
     :sleeps sleeps}))

(defn- send-fn
  ([stub] (send-fn stub {}))
  ([stub options]
   (pipeline/build-pipeline
    [{:name :retry :position :per-call
      :policy (retry/retry-policy (merge {:random (constantly 0.5)} options))}]
    stub)))

(defn- tracked-body [closed tag]
  (proxy [ByteArrayInputStream] [(byte-array 0)] (close [] (swap! closed conj tag))))

(deftest retryable-statuses
  (doseq [[status retried?] [[408 true] [429 true] [500 true] [502 true] [503 true] [504 true]
                             [200 false] [201 false] [400 false] [401 false] [404 false]
                             [409 false] [412 false] [501 false] [505 false]]]
    (testing status
      (let [clock (fake-clock)
            stub (transport/test-transport [{:status status} {:status 200}])
            response (await ((send-fn stub {:clock clock}) request))]
        (is (= (if retried? 200 status) (:status response)))
        (is (= (if retried? 2 1) (count @stub)))
        (is (= (if retried? [800] []) @(:sleeps clock)))))))

(deftest inline-completions-do-not-grow-the-stack
  (let [attempts (atom 0)
        send (send-fn (fn [_]
                        (future/completed {:status (if (< (swap! attempts inc) 10001) 503 200)}))
                      {:clock (fake-clock) :mode :fixed :base-delay-ms 0 :max-retries 10000})]
    (is (= 200 (:status (await (send request)))))
    (is (= 10001 @attempts))))

(deftest delays
  (doseq [[label options expected]
          [["default exponential, exhausted" {} [800 1600 3200]]
           ["exponential is capped" {:max-retries 5 :max-delay-ms 2000} [800 1600 2000 2000 2000]]
           ["fixed mode" {:mode :fixed :base-delay-ms 500} [500 500 500]]
           ["low jitter" {:random (constantly 0.0)} [640 1280 2560]]
           ["high jitter" {:random (constantly 0.999)} [959 1919 3838]]
           ["no retries" {:max-retries 0} []]]]
    (testing label
      (let [clock (fake-clock)
            closed (atom [])
            stub (transport/test-transport
                  (map #(hash-map :status 503 :body (tracked-body closed %)) (range 10)))
            response (await ((send-fn stub (assoc options :clock clock)) request))
            attempts (inc (count expected))]
        (is (= expected @(:sleeps clock)))
        (is (= 503 (:status response)))
        (is (= attempts (count @stub)))
        (is (= (range (dec attempts)) @closed) "discarded streams are closed, the last is kept")))))

(defn- http-date [ms]
  (.format DateTimeFormatter/RFC_1123_DATE_TIME
           (ZonedDateTime/ofInstant (Instant/ofEpochMilli ms) ZoneOffset/UTC)))

(deftest server-requested-delays
  (doseq [[headers expected]
          [[{"retry-after-ms" "250"} 250]
           [{"x-ms-retry-after-ms" "1500"} 1500]
           [{"x-ms-retry-after-ms" "12.5"} 13]
           [{"retry-after" "2"} 2000]
           [{"retry-after" (http-date (+ start-ms 3000))} 3000]
           [{"retry-after" (http-date (- start-ms 3000))} 0]
           [{"retry-after-ms" "10" "x-ms-retry-after-ms" "20" "retry-after" "30"} 10]
           [{"x-ms-retry-after-ms" "20" "retry-after" "30"} 20]
           [{"retry-after" "soon"} 800]
           [{"retry-after-ms" "-5"} 800]
           [{"retry-after-ms" "9223372036854775808" "x-ms-retry-after-ms" "10"} 10]
           [{"retry-after" "9223372036854775807"} 800]
           [{"retry-after" "9223372036854775808"} 800]
           [{"retry-after" "120"} 60000]]]
    (testing headers
      (let [clock (fake-clock)
            stub (transport/test-transport [{:status 429 :headers headers} {:status 200}])]
        (is (= 200 (:status (await ((send-fn stub {:clock clock}) request)))))
        (is (= [expected] @(:sleeps clock))))))
  (testing "server delays are capped at :max-delay-ms in both modes"
    (doseq [mode [:exponential :fixed]]
      (let [clock (fake-clock)
            stub (transport/test-transport [{:status 503 :headers {"retry-after" "5"}}
                                            {:status 503 :headers {"retry-after-ms" "300"}}
                                            {:status 200}])]
        (await ((send-fn stub {:clock clock :mode mode :max-delay-ms 1000}) request))
        (is (= [1000 300] @(:sleeps clock))))))
  (testing "headers on a non-retryable status do not cause a retry"
    (let [stub (transport/test-transport [{:status 400 :headers {"retry-after" "1"}}])]
      (is (= 400 (:status (await ((send-fn stub {:clock (fake-clock)}) request))))))))

(deftest connection-failures
  (doseq [[label error retried?]
          [["unavailable anomaly" (ex-info "reset" {:cognitect.anomalies/category :cognitect.anomalies/unavailable}) true]
           ["busy anomaly" (ex-info "busy" {:cognitect.anomalies/category :cognitect.anomalies/busy}) true]
           ["raw IOException" (IOException. "reset") true]
           ["incorrect anomaly" (ex-info "bad" {:cognitect.anomalies/category :cognitect.anomalies/incorrect}) false]
           ["fault anomaly" (ex-info "bug" {:cognitect.anomalies/category :cognitect.anomalies/fault}) false]
           ["interrupted anomaly" (ex-info "stop" {:cognitect.anomalies/category :cognitect.anomalies/interrupted}) false]]]
    (testing label
      (let [stub (transport/test-transport [error {:status 200}])
            stage ((send-fn stub {:clock (fake-clock)}) request)]
        (if retried?
          (is (= 200 (:status (await stage))))
          (is (some? (observed-error stage))))
        (is (= (if retried? 2 1) (count @stub))))))
  (testing "the last failure is returned once retries are exhausted"
    (let [error (ex-info "offline" {:cognitect.anomalies/category :cognitect.anomalies/unavailable})
          stub (transport/test-transport (repeat 4 error))]
      (is (identical? error (observed-error ((send-fn stub {:clock (fake-clock)}) request))))
      (is (= 4 (count @stub))))))

(deftest request-bodies
  (doseq [body ["text" (.getBytes "bytes" java.nio.charset.StandardCharsets/UTF_8) nil]]
    (let [stub (transport/test-transport [{:status 503} {:status 200}])]
      (await ((send-fn stub {:clock (fake-clock)}) (assoc request :method :put :body body)))
      (is (= 2 (count @stub)))
      (is (identical? body (:body (second @stub))))))
  (testing "a function body is replayed: each attempt gets a fresh stream"
    (let [calls (atom 0)
          body (fn [] (swap! calls inc) (ByteArrayInputStream. (.getBytes "data" "UTF-8")))
          read-body (fn [sent] (slurp ((:body sent))))
          stub (transport/test-transport
                (for [response [{:status 503} {:status 500} {:status 200}]]
                  (fn [sent] (is (= "data" (read-body sent))) response)))
          response (await ((send-fn stub {:clock (fake-clock)}) (assoc request :method :put :body body)))]
      (is (= 200 (:status response)))
      (is (= 3 @calls))
      (is (every? #(identical? body (:body %)) @stub))))
  (doseq [[label first-step retries]
          [["a retryable response" {:status 503} 3]
           ["a retryable failure" (ex-info "reset" {:cognitect.anomalies/category :cognitect.anomalies/unavailable}) 3]
           ["a raw IOException" (IOException. "reset") 3]
           ["retries disabled" {:status 503} 0]]]
    (testing (str "an InputStream body is sent once and not retried after " label)
      (let [closed (atom [])
            first-step (if (map? first-step) (assoc first-step :body (tracked-body closed :kept)) first-step)
            stub (transport/test-transport [first-step {:status 200}])
            stage ((send-fn stub {:clock (fake-clock) :max-retries retries})
                   (assoc request :method :put :body (ByteArrayInputStream. (byte-array 1))))]
        (is (= 1 (count @stub)))
        (if (map? first-step)
          (let [response (await stage)]
            (is (= 503 (:status response)))
            (is (= (when (pos? retries) :non-replayable-body)
                   (:cloazure/retry-skipped (meta response))))
            (is (= [] @closed) "the returned stream stays open"))
          (let [error (observed-error stage)]
            (is (= :non-replayable-body (:cloazure/retry-skipped (ex-data error))))
            (is (= :cognitect.anomalies/unavailable (category error)))
            (is (identical? first-step (ex-cause error))))))))
  (testing "an InputStream body is not annotated when no retry is due"
    (let [stub (transport/test-transport [{:status 200}])
          response (await ((send-fn stub {:clock (fake-clock)})
                           (assoc request :method :put :body (ByteArrayInputStream. (byte-array 1)))))]
      (is (= 200 (:status response)))
      (is (nil? (meta response))))))

(deftest overall-timeout
  (testing "a retry whose delay would reach the deadline is not attempted"
    (let [clock (fake-clock)
          stub (transport/test-transport (repeat 5 {:status 503}))
          response (await ((send-fn stub {:clock clock})
                           (assoc request :cloazure/ctx {:timeout-ms 2000})))]
      (is (= 503 (:status response)))
      (is (= [800] @(:sleeps clock)))
      (is (= 2 (count @stub)))))
  (testing "the server delay counts against the deadline too"
    (let [clock (fake-clock)
          error (ex-info "offline" {:cognitect.anomalies/category :cognitect.anomalies/unavailable})
          stub (transport/test-transport [{:status 429 :headers {"retry-after" "5"}} error])]
      (is (= 429 (:status (await ((send-fn stub {:clock clock})
                                  (assoc request :cloazure/ctx {:timeout-ms 4000}))))))
      (is (= [] @(:sleeps clock)))))
  (testing "the pipeline timeout aborts a pending sleep with unavailable"
    (let [timer (CompletableFuture.)
          stub (transport/test-transport [{:status 503} {:status 200}])
          clock {:now-ms (constantly start-ms) :sleep (constantly timer)}
          error (observed-error ((send-fn stub {:clock clock :base-delay-ms 1})
                                 (assoc request :cloazure/ctx {:timeout-ms 20})))]
      (is (= :cognitect.anomalies/unavailable (category error)))
      (is (.isCancelled timer))
      (is (= 1 (count @stub))))))

(deftest cancellation
  (testing "cancelling the call aborts a pending sleep and never retries"
    (let [timer (CompletableFuture.)
          stub (transport/test-transport [{:status 503} {:status 200}])
          ^CompletableFuture result ((send-fn stub {:clock {:now-ms (constantly start-ms)
                                                            :sleep (constantly timer)}})
                                     request)]
      (is (not (.isDone result)))
      (.cancel result true)
      (is (.isCancelled timer))
      (is (= 1 (count @stub)))))
  (testing "a caller token cancel fails the call with interrupted"
    (let [timer (CompletableFuture.)
          caller (cancel/token)
          stub (transport/test-transport [{:status 503} {:status 200}])
          result ((send-fn stub {:clock {:now-ms (constantly start-ms) :sleep (constantly timer)}})
                  (assoc request :cloazure/ctx {:cancel caller}))]
      (cancel/cancel! caller)
      (is (= :cognitect.anomalies/interrupted (category (observed-error result))))
      (is (not (.complete timer nil)) "the sleep was aborted")
      (is (= 1 (count @stub)))))
  (testing "a failure arriving after cancellation is not retried"
    (let [pending (CompletableFuture.)
          calls (atom 0)
          ^CompletableFuture result ((send-fn (fn [_] (swap! calls inc) pending) {:clock (fake-clock)})
                                     request)]
      (.cancel result true)
      (.completeExceptionally pending (IOException. "reset"))
      (is (= 1 @calls))))
  (testing "a completed sleep unregisters its cancel callback"
    (let [token (cancel/token)
          policy ((retry/retry-policy {:clock (fake-clock) :random (constantly 0.5)})
                  (let [steps (atom [{:status 503} {:status 200}])]
                    (fn [_] (let [step (first @steps)] (swap! steps rest) (future/completed step)))))]
      (is (= 200 (:status (await (policy (assoc request :cloazure/ctx {:cancel token}))))))
      (is (empty? (:fns @(.-callbacks ^CancelToken token)))))))

(deftest retry-in-assembled-pipeline
  (let [attempts (atom [])
        per-retry {:name :count :position :per-retry
                   :policy (fn [next] (fn [req] (swap! attempts conj req) (next req)))}
        entries (pipeline/assemble
                 {:request-id {:name :request-id :policy (request-id/request-id-policy)}
                  :retry {:name :retry :policy (retry/retry-policy {:clock (fake-clock)})}}
                 [per-retry])
        stub (transport/test-transport [{:status 500} {:status 502} {:status 200}])
        response (await ((pipeline/build-pipeline entries stub) request))]
    (is (= [:request-id :retry :count] (mapv :name entries)))
    (is (= 200 (:status response)))
    (is (= 3 (count @attempts)) "per-retry policies run once per attempt")
    (is (= 1 (count (set (map #(get-in % [:headers "x-ms-client-request-id"]) @stub)))))
    (testing "each attempt carries its 1-based number in :cloazure/ctx, keeping the rest"
      (is (= [1 2 3] (mapv #(get-in % [:cloazure/ctx :attempt]) @attempts)))
      (is (every? #(cancel/token? (get-in % [:cloazure/ctx :cancel])) @attempts)))))

(deftest real-sleep-and-options
  (let [stub (transport/test-transport [{:status 503} {:status 200}])
        started (System/nanoTime)]
    (is (= 200 (:status (await ((send-fn stub {:mode :fixed :base-delay-ms 10}) request)))))
    (is (<= 10 (quot (- (System/nanoTime) started) 1000000))))
  (doseq [options [{:mode :linear} {:max-retries -1} {:base-delay-ms 1.5}
                   {:max-delay-ms nil} {:clock {:now-ms (constantly 0)}} {:random nil}]]
    (is (thrown-with-msg? ExceptionInfo #"Retry options" (retry/retry-policy options)))))

(defn- scripted-random
  "A :random function returning jitters in order."
  [jitters]
  (let [remaining (atom jitters)]
    (fn [] (let [[j] @remaining] (swap! remaining rest) j))))

(defspec exponential-delays-stay-within-jitter-and-cap 200
  (prop/for-all [max-retries (gen/choose 0 6)
                 base-delay-ms (gen/choose 0 5000)
                 max-delay-ms (gen/choose 0 60000)
                 jitters (gen/vector (gen/double* {:min 0.0 :max 0.999999 :NaN? false}) 6)]
                (let [clock (fake-clock)
                      stub (transport/test-transport (repeat (inc max-retries) {:status 503}))
                      response (await ((send-fn stub {:clock clock :max-retries max-retries
                                                      :base-delay-ms base-delay-ms :max-delay-ms max-delay-ms
                                                      :random (scripted-random jitters)})
                                       request))
                      sleeps @(:sleeps clock)]
                  (and (= 503 (:status response))
                       (= (inc max-retries) (count @stub))
                       (= max-retries (count sleeps))
                       (every? true?
                               (map-indexed (fn [i delay]
                                              (let [doubled (* base-delay-ms (Math/pow 2.0 i))]
                                                (<= (long (min max-delay-ms (* 0.8 doubled)))
                                                    delay
                                                    (min max-delay-ms (* 1.2 doubled)))))
                                            sleeps))))))

(defspec fixed-delays-ignore-jitter 100
  (prop/for-all [max-retries (gen/choose 0 6)
                 base-delay-ms (gen/choose 0 5000)
                 jitter (gen/double* {:min 0.0 :max 0.999999 :NaN? false})]
                (let [clock (fake-clock)
                      stub (transport/test-transport (repeat (inc max-retries) {:status 503}))]
                  (await ((send-fn stub {:clock clock :mode :fixed :max-retries max-retries
                                         :base-delay-ms base-delay-ms :random (constantly jitter)})
                          request))
                  (= (repeat max-retries base-delay-ms) @(:sleeps clock)))))
