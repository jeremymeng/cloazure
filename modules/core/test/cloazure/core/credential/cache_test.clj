(ns cloazure.core.credential.cache-test
  (:refer-clojure :exclude [await])
  (:require [cloazure.core.credential :as credential]
            [cloazure.core.credential.cache :as cache]
            [cloazure.core.future :as future]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.time Instant)
           (java.util.concurrent CompletableFuture Executors TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private minute 60000)

(defn- await [^CompletableFuture stage]
  (future/deref-unwrapped (.orTimeout stage 5 TimeUnit/SECONDS)))

(defn- error-of [stage]
  (try (await stage) nil (catch ExceptionInfo error error)))

(defn- token [value expires-ms & [refresh-ms]]
  (cond-> {:token value :expires-on (Instant/ofEpochMilli expires-ms)}
    refresh-ms (assoc :refresh-on (Instant/ofEpochMilli refresh-ms))))

(defn- fake-credential
  "A credential whose get-token records the request and returns (respond n
   request) for the nth call (0-based)."
  [respond]
  (let [calls (atom [])]
    {:calls calls
     :credential (reify credential/TokenCredential
                   (get-token [_ request]
                     (let [n (count (swap! calls conj request))]
                       (respond (dec n) request))))}))

(defn- clocked [cred now]
  (cache/token-cache cred {:now-ms #(deref now)}))

(def ^:private request {:scopes ["https://management.azure.com/.default"]})

(deftest single-flight-for-concurrent-callers
  (let [pending (CompletableFuture.)
        {:keys [calls credential]} (fake-credential (fn [_ _] pending))
        tokens (cache/token-cache credential)
        pool (Executors/newFixedThreadPool 16)]
    (try
      (let [futures (mapv (fn [_] (.submit pool ^Callable #(credential/get-token tokens request)))
                          (range 100))
            stages (mapv #(.get ^java.util.concurrent.Future %) futures)]
        (.complete pending (token "t1" (+ (System/currentTimeMillis) (* 60 minute))))
        (is (every? #(= "t1" (:token (await %))) stages))
        (is (= 1 (count @calls))))
      (finally (.shutdownNow pool)))))

(deftest cached-until-due
  (let [now (atom 0)
        {:keys [calls credential]} (fake-credential
                                    (fn [n _] (future/completed (token (str "t" n) (* 60 minute)))))
        tokens (clocked credential now)]
    (is (= "t0" (:token (await (credential/get-token tokens request)))))
    (reset! now (dec (* 55 minute)))
    (is (= "t0" (:token (await (credential/get-token tokens request)))))
    (is (= 1 (count @calls)))
    (testing "within 5 minutes of expiry the cached token is returned while it refreshes"
      (reset! now (* 55 minute))
      (is (= "t0" (:token (await (credential/get-token tokens request)))))
      (is (= 2 (count @calls)))
      (is (= "t1" (:token (await (credential/get-token tokens request))))))
    (testing "an expired token is never returned"
      (reset! now (* 61 minute))
      (is (= "t2" (:token (await (credential/get-token tokens request)))))
      (is (= 3 (count @calls))))))

(deftest refresh-on-or-window-whichever-comes-first
  (let [now (atom 0)
        {:keys [calls credential]} (fake-credential
                                    (fn [n _] (future/completed (token (str "t" n) (* 60 minute)
                                                                       (* 30 minute)))))
        tokens (clocked credential now)]
    (await (credential/get-token tokens request))
    (reset! now (dec (* 30 minute)))
    (await (credential/get-token tokens request))
    (is (= 1 (count @calls)))
    (reset! now (* 30 minute))
    (is (= "t0" (:token (await (credential/get-token tokens request)))))
    (is (= 2 (count @calls))))
  (testing "a refresh-on after the window doesn't delay the 5-minute window"
    (let [now (atom 0)
          {:keys [calls credential]} (fake-credential
                                      (fn [n _] (future/completed (token (str "t" n) (* 60 minute)
                                                                         (* 58 minute)))))
          tokens (clocked credential now)]
      (await (credential/get-token tokens request))
      (reset! now (dec (* 55 minute)))
      (await (credential/get-token tokens request))
      (is (= 1 (count @calls)))
      (reset! now (* 55 minute))
      (is (= "t0" (:token (await (credential/get-token tokens request)))))
      (is (= 2 (count @calls))))))

(deftest background-refresh-is-single-flight-and-backs-off-after-failure
  (let [now (atom 0)
        refresh (atom (CompletableFuture.))
        {:keys [calls credential]} (fake-credential
                                    (fn [n _] (if (zero? n)
                                                (future/completed (token "t0" (* 60 minute)))
                                                @refresh)))
        tokens (clocked credential now)]
    (await (credential/get-token tokens request))
    (reset! now (* 56 minute))
    (dotimes [_ 10]
      (is (= "t0" (:token (await (credential/get-token tokens request))))))
    (is (= 2 (count @calls)))
    (testing "a failed refresh keeps the cached token and waits 30 s before the next attempt"
      (.completeExceptionally ^CompletableFuture @refresh (ex-info "boom" {:cognitect.anomalies/category
                                                                           :cognitect.anomalies/unavailable}))
      (is (= "t0" (:token (await (credential/get-token tokens request)))))
      (swap! now + 29999)
      (is (= "t0" (:token (await (credential/get-token tokens request)))))
      (is (= 2 (count @calls)))
      (reset! refresh (future/completed (token "t2" (* 120 minute))))
      (swap! now inc)
      (is (= "t0" (:token (await (credential/get-token tokens request)))))
      (is (= 3 (count @calls)))
      (is (= "t2" (:token (await (credential/get-token tokens request))))))))

(deftest failures-are-shared-and-not-cached
  (let [pending (CompletableFuture.)
        {:keys [calls credential]} (fake-credential
                                    (fn [n _] (if (zero? n)
                                                pending
                                                (future/completed (token "t1" (+ (System/currentTimeMillis)
                                                                                 (* 60 minute)))))))
        tokens (cache/token-cache credential)
        a (credential/get-token tokens request)
        b (credential/get-token tokens request)]
    (.completeExceptionally pending (ex-info "denied" {:cognitect.anomalies/category
                                                       :cognitect.anomalies/forbidden}))
    (is (= "denied" (ex-message (error-of a))))
    (is (= "denied" (ex-message (error-of b))))
    (is (= "t1" (:token (await (credential/get-token tokens request)))))
    (is (= 2 (count @calls)))))

(deftest keyed-by-scopes-tenant-and-claims
  (let [{:keys [calls credential]} (fake-credential
                                    (fn [n _] (future/completed (token (str "t" n) (+ (System/currentTimeMillis)
                                                                                      (* 60 minute))))))
        tokens (cache/token-cache credential)
        requests [request
                  {:scopes ["https://vault.azure.net/.default"]}
                  (assoc request :tenant-id "tenant")
                  (assoc request :claims "{\"access_token\":{}}")]]
    (is (= ["t0" "t1" "t2" "t3"]
           (mapv #(:token (await (credential/get-token tokens %))) requests)))
    (is (= ["t0" "t1" "t2" "t3"]
           (mapv #(:token (await (credential/get-token tokens %))) requests)))
    (is (= requests @calls))
    (cache/invalidate! tokens request)
    (is (= "t4" (:token (await (credential/get-token tokens request)))))))

(deftest a-token-requested-before-invalidate-is-not-cached
  (let [pending (CompletableFuture.)
        {:keys [calls credential]} (fake-credential
                                    (fn [n _] (if (zero? n)
                                                pending
                                                (future/completed (token "t1" (+ (System/currentTimeMillis)
                                                                                 (* 60 minute)))))))
        tokens (cache/token-cache credential)
        waiting (credential/get-token tokens request)]
    (cache/invalidate! tokens request)
    (.complete pending (token "t0" (+ (System/currentTimeMillis) (* 60 minute))))
    (is (= "t0" (:token (await waiting))))
    (is (= "t1" (:token (await (credential/get-token tokens request)))))
    (is (= 2 (count @calls)))))

(deftest invalid-input-and-results
  (let [{:keys [credential]} (fake-credential
                              (fn [n _] (case (int n)
                                          0 (future/completed {:token "secret-token" :expires-on "soon"})
                                          1 {:token "secret-token"}
                                          (throw (ex-info "thrown" {:cognitect.anomalies/category
                                                                    :cognitect.anomalies/fault})))))
        tokens (cache/token-cache credential)]
    (doseq [bad [nil {} {:scopes []} {:scopes "x"} {:scopes [""]} (assoc request :claims 1)]]
      (is (= :cognitect.anomalies/incorrect
             (:cognitect.anomalies/category (ex-data (error-of (credential/get-token tokens bad)))))))
    (doseq [_ (range 2)]
      (let [error (error-of (credential/get-token tokens request))]
        (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category (ex-data error))))
        (is (not (re-find #"secret-token" (pr-str [(ex-message error) (ex-data error)]))))))
    (is (= "thrown" (ex-message (error-of (credential/get-token tokens request))))))
  (is (thrown? ExceptionInfo (cache/token-cache :not-a-credential)))
  (is (thrown? ExceptionInfo (cache/token-cache (reify credential/TokenCredential
                                                  (get-token [_ _] nil))
                                                {:retry-delay-ms -1}))))
