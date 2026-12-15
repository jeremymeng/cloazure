(ns cloazure.identity.chained-test
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.identity.chained :as chained]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.time Instant)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(def ^:private request {:scopes ["https://management.azure.com/.default"]})

(defn- token [n] {:token (str "token-" n) :expires-on (Instant/parse "2099-01-01T00:00:00Z")})

(defn- fake
  "A credential named n that records calls in log and answers with (f)."
  [log n f]
  (reify
    credential/NamedCredential
    (credential-name [_] n)
    credential/TokenCredential
    (get-token [_ req]
      (swap! log conj [n req])
      (let [v (f)]
        (if (instance? CompletableFuture v) v
            (if (instance? Throwable v) (future/failed v) (future/completed v)))))))

(defn- fails [category & [marked?]]
  (ex-info (str "failed " (name category))
           (cond-> {:cognitect.anomalies/category category
                    :cognitect.anomalies/message (str "failed " (name category))}
             marked? (assoc :cloazure/credential-unavailable true))))

(defn- result [^CompletableFuture pending]
  (future/deref-unwrapped (future/timeout pending 5000)))

(defn- error [pending]
  (try (result pending) nil (catch ExceptionInfo e e)))

(defn- names [log] (mapv first @log))

(deftest inline-completions-do-not-grow-the-stack
  (let [log (atom [])
        failed (future/failed (chained/unavailable "not configured"))
        chain (chained/chained-credential
               (conj (vec (repeat 10000 (fake log "A" (constantly failed))))
                     (fake log "B" #(token "b"))))]
    (is (= "token-b" (:token (result (credential/get-token chain request)))))
    (is (= 10001 (count @log)))))

(deftest chain-order-and-continuation
  (testing "unavailable continues in order; the first token wins"
    (let [log (atom [])
          chain (chained/chained-credential
                 [(fake log "A" #(chained/unavailable "A not configured"))
                  (fake log "B" #(token "b"))
                  (fake log "C" #(token "c"))])]
      (is (= "token-b" (:token (result (credential/get-token chain request)))))
      (is (= ["A" "B"] (names log)))
      (is (every? #(= request (second %)) @log))))
  (testing "other failures stop the chain"
    (doseq [stopping [(fails anomaly/forbidden)
                      (fails anomaly/fault)
                      (fails anomaly/unsupported)
                      ;; unavailable without the marker is transient, not credential-unavailable
                      (fails anomaly/unavailable)
                      (ex-info "no category" {})]]
      (let [log (atom [])
            chain (chained/chained-credential
                   [(fake log "A" #(chained/unavailable "A missing"))
                    (fake log "B" (constantly stopping))
                    (fake log "C" #(token "c"))])
            e (error (credential/get-token chain request))
            data (ex-data e)]
        (is (= ["A" "B"] (names log)))
        (is (= (or (:cognitect.anomalies/category (ex-data stopping)) anomaly/fault)
               (:cognitect.anomalies/category data)))
        (is (not (chained/credential-unavailable? e)))
        (is (= ["A" "B"] (mapv :credential (:cloazure/credential-errors data))))
        (is (str/includes? (ex-message e) "stopped: B"))
        (is (str/includes? (ex-message e) "A: A missing"))))))

(deftest aggregated-unavailable-error
  (let [log (atom [])
        chain (chained/chained-credential
               [(fake log "A" #(chained/unavailable "A missing"))
                (fake log "B" #(ex-info "B absent" {:cognitect.anomalies/category anomaly/unavailable
                                                    :cloazure/credential-unavailable true
                                                    :status 404
                                                    :secret "do-not-copy"}))])
        e (error (credential/get-token chain request))
        data (ex-data e)]
    (is (chained/credential-unavailable? e))
    (is (= [{:credential "A" :category anomaly/unavailable :message "A missing"}
            {:credential "B" :category anomaly/unavailable :message "B absent" :status 404}]
           (:cloazure/credential-errors data)))
    (is (= "chained-credential failed: no credential was available.\nAttempted credentials:\n  A: A missing\n  B: B absent"
           (ex-message e)))
    (is (nil? (ex-cause e)))
    (is (not (str/includes? (pr-str data) "do-not-copy"))))
  (testing "nested chains continue past an exhausted inner chain"
    (let [log (atom [])
          inner (chained/chained-credential [(fake log "A" #(chained/unavailable "A missing"))])
          outer (chained/chained-credential [inner (fake log "B" #(token "b"))])]
      (is (= "token-b" (:token (result (credential/get-token outer request)))))
      (is (= ["A" "B"] (names log))))))

(deftest unexpected-errors-are-summarized-without-their-text
  (let [log (atom [])
        chain (chained/chained-credential
               [(fake log "A" #(throw (RuntimeException. "fake-secret")))
                (fake log "B" #(token "b"))])
        e (error (credential/get-token chain request))]
    (is (= anomaly/fault (:cognitect.anomalies/category (ex-data e))))
    (is (not (str/includes? (pr-str (Throwable->map e)) "fake-secret")))
    (is (= ["A"] (names log))))
  (let [chain (chained/chained-credential
               [(reify credential/TokenCredential (get-token [_ _] :not-a-future))])]
    (is (= anomaly/fault (:cognitect.anomalies/category (ex-data (error (credential/get-token chain request))))))))

(deftest sticky-chains-remember-the-successful-credential
  (doseq [[sticky? expected] [[true ["A" "B" "B"]] [false ["A" "B" "A" "B"]]]]
    (let [log (atom [])
          chain (chained/chained-credential
                 [(fake log "A" #(chained/unavailable "A missing"))
                  (fake log "B" #(token "b"))]
                 {:sticky? sticky?})]
      (dotimes [_ 2] (result (credential/get-token chain request)))
      (is (= expected (names log)))))
  (testing "a sticky credential's later failure is reported without fallback"
    (let [log (atom [])
          calls (atom 0)
          chain (chained/chained-credential
                 [(fake log "A" #(if (= 1 (swap! calls inc)) (token "a") (fails anomaly/forbidden)))
                  (fake log "B" #(token "b"))]
                 {:sticky? true})]
      (result (credential/get-token chain request))
      (is (= anomaly/forbidden (:cognitect.anomalies/category (ex-data (error (credential/get-token chain request))))))
      (is (= ["A" "A"] (names log))))))

(deftest cancellation
  (testing "a cancelled request token stops before any credential"
    (let [log (atom [])
          t (doto (cancel/token) (cancel/cancel!))
          chain (chained/chained-credential [(fake log "A" #(token "a"))])
          e (error (credential/get-token chain (assoc request :cloazure/ctx {:cancel t})))]
      (is (= anomaly/interrupted (:cognitect.anomalies/category (ex-data e))))
      (is (empty? @log))))
  (testing "cancelling the request token while pending stops the chain"
    (let [log (atom [])
          pending (CompletableFuture.)
          t (cancel/token)
          chain (chained/chained-credential [(fake log "A" (constantly pending))
                                             (fake log "B" #(token "b"))])
          result-future (credential/get-token chain (assoc request :cloazure/ctx {:cancel t}))]
      (cancel/cancel! t)
      (is (= anomaly/interrupted (:cognitect.anomalies/category (ex-data (error result-future)))))
      (is (.isCancelled pending))
      (.completeExceptionally pending (chained/unavailable "late"))
      (is (= ["A"] (names log)))))
  (testing "cancelling the returned future cancels the pending credential"
    (let [log (atom [])
          pending (CompletableFuture.)
          chain (chained/chained-credential [(fake log "A" (constantly pending))])
          ^CompletableFuture result-future (credential/get-token chain request)]
      (.cancel result-future true)
      (is (.isCancelled pending)))))

(deftest construction-and-names
  (doseq [bad [nil [] [:not-a-credential] "x"]]
    (is (thrown? ExceptionInfo (chained/chained-credential bad))))
  (is (thrown? ExceptionInfo (chained/chained-credential [(fake (atom []) "A" #(token "a"))] {:sticky? "yes"})))
  (let [missing (chained/unavailable "gone")
        anonymous (reify
                    Object
                    (toString [_] (throw (AssertionError. "must not read toString")))
                    credential/TokenCredential
                    (get-token [_ _] (future/failed missing)))
        named (with-meta {}
                {'cloazure.core.credential/get-token (fn [_ _] (future/failed missing))
                 'cloazure.core.credential/credential-name (constantly "metadata-credential")})
        chain (chained/chained-credential [anonymous named])
        e (error (credential/get-token chain request))]
    (is (= ["credential-0" "metadata-credential"]
           (mapv :credential (:cloazure/credential-errors (ex-data e)))))
    (is (= "#<chained-credential>" (pr-str chain)))
    (is (= (pr-str chain) (str/trim-newline (with-out-str (pprint/pprint chain)))))))
