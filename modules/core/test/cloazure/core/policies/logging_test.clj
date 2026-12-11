(ns cloazure.core.policies.logging-test
  (:refer-clojure :exclude [await])
  (:require [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.logging :as logging]
            [cloazure.core.policies.request-id :as request-id]
            [cloazure.core.policies.retry :as retry]
            [cloazure.core.test-transport :as transport]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.tools.logging :as log]
            [clojure.tools.logging.test :as log-test])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(defn- await [^CompletableFuture stage]
  (future/deref-unwrapped (.orTimeout stage 5 TimeUnit/SECONDS)))

(defn- capture
  "Runs f with tools.logging writing to an in-memory log (root binding, so
   entries from other threads are kept). Returns [result entries]."
  ([f] (capture (constantly true) f))
  ([enabled? f]
   (let [entries (log-test/atomic-log log-test/->LogEntry)]
     (with-redefs [log/*logger-factory* (log-test/logger-factory entries #(enabled? %2))]
       (let [result (f)]
         [result (log-test/entries entries)])))))

(defn- text [entries]
  (str/join "\n" (map :message entries)))

(defn- send-through [policy steps request]
  (let [client (transport/test-transport steps)
        send (pipeline/build-pipeline
              (pipeline/assemble {:request-id {:name :request-id :policy (request-id/request-id-policy)}
                                  :logging {:name :logging :policy policy}}
                                 [])
              client)]
    [(send request) client]))

(def ^:private secret-request
  {:method :get
   :url "https://acct.blob.core.windows.net/c/b?sv=2024-01-01&sig=url-secret-sig#frag"
   :query {"api-version" "2024-05-01" "SIG" "query-secret-sig"}
   :headers {"authorization" "Bearer header-secret-token"
             "x-ms-client-request-id" "req-1"
             "accept" "application/json"}})

(deftest authorization-and-sig-never-logged
  (let [[response entries]
        (capture #(await (first (send-through
                                 (logging/logging-policy)
                                 [{:status 200 :headers {"set-cookie" "cookie-secret"
                                                         "x-ms-request-id" "server-1"}}]
                                 secret-request))))
        logged (text entries)]
    (is (= 200 (:status response)))
    (is (= 2 (count entries)))
    (is (every? #(= :debug (:level %)) entries))
    (is (every? #(= "cloazure.core.policies.logging" (str (:logger-ns %))) entries))
    (doseq [secret ["header-secret-token" "url-secret-sig" "query-secret-sig" "cookie-secret" "frag"]]
      (is (not (str/includes? logged secret)) secret))
    (is (str/includes? logged (str "Request [req-1] GET https://acct.blob.core.windows.net/c/b"
                                   "?sv=REDACTED&sig=REDACTED&api-version=2024-05-01&SIG=REDACTED")))
    (is (str/includes? logged "\"authorization\" \"REDACTED\""))
    (is (str/includes? logged "\"accept\" \"application/json\""))
    (is (str/includes? logged "body: none"))
    (is (re-find #"Response \[req-1\] 200 \(\d+ ms\) headers: \{\"set-cookie\" \"REDACTED\", \"x-ms-request-id\" \"server-1\"\}"
                 logged))))

(deftest allow-lists
  (testing "additional names are added case-insensitively to the defaults"
    (let [policy (logging/logging-policy {:additional-allowed-headers ["X-Custom"]
                                          :additional-allowed-query-params ["Comp"]})
          [_ entries] (capture #(await (first (send-through
                                               policy [{:status 204}]
                                               {:method :put :url "https://h.test/p?comp=list&token=t"
                                                :headers {"x-custom" "visible" "x-other" "hidden"}}))))
          logged (text entries)]
      (is (str/includes? logged "PUT https://h.test/p?comp=list&token=REDACTED"))
      (is (str/includes? logged "\"x-custom\" \"visible\""))
      (is (str/includes? logged "\"x-other\" \"REDACTED\""))
      (is (not (str/includes? logged "hidden")))))
  (testing "user info, ports and repeated query values"
    (is (= "https://REDACTED@h.test:8443/a%20b?api-version=1&k=REDACTED&k=REDACTED"
           (logging/sanitized-url {:url "https://user:pass@h.test:8443/a%20b?api-version=1"
                                   :query {"k" ["a" "b"]}}
                                  logging/default-allowed-query-params)))
    (is (= "<invalid url>" (logging/sanitized-url {:url "not a url"} #{})))))

(deftest bodies-are-never-read
  (let [stream (ByteArrayInputStream. (.getBytes "stream-secret"))
        calls (atom 0)
        body-fn (fn [] (swap! calls inc) (ByteArrayInputStream. (.getBytes "fn-secret")))
        policy (logging/logging-policy)
        response-stream (ByteArrayInputStream. (.getBytes "response-secret"))
        ;; Calls the policy directly, so nothing downstream reads the bodies.
        sent (atom [])
        send (policy (fn [request]
                       (swap! sent conj request)
                       (future/completed {:status 200 :headers {} :body response-stream
                                          :request request})))
        [_ entries] (capture (fn []
                               (doseq [body [stream body-fn "string-secret" (.getBytes "bytes-secret")]]
                                 (await (send {:method :post :url "https://h.test/" :body body})))))
        logged (text entries)]
    (is (= 0 @calls))
    (is (= 13 (.available stream)))
    (is (= 15 (.available response-stream)))
    (is (= 4 (count @sent)))
    (doseq [kind ["body: InputStream" "body: InputStream function" "body: String" "body: byte[]"]]
      (is (str/includes? logged kind)))
    (is (not (re-find #"secret" logged)))))

(deftest failures-are-logged-without-secrets
  (let [error (ex-info "connect failed for https://h.test/x?sig=fail-secret&api-version=1"
                       {:cognitect.anomalies/category :cognitect.anomalies/unavailable})
        [stage entries] (capture #(let [stage (first (send-through (logging/logging-policy) [error]
                                                                   {:method :get
                                                                    :url "https://h.test/x?sig=fail-secret&api-version=1"}))]
                                    (try (await stage) (catch ExceptionInfo e e))))
        logged (text entries)]
    (is (= error stage))
    (is (re-find #"failed \(\d+ ms\): unavailable: connect failed for https://h.test/x\?sig=REDACTED&api-version=1"
                 logged))
    (is (not (str/includes? logged "fail-secret")))
    (is (every? (comp nil? :throwable) entries))))

(deftest logs-every-attempt
  (let [client (transport/test-transport [{:status 503} {:status 200}])
        send (pipeline/build-pipeline
              (pipeline/assemble {:retry {:name :retry
                                          :policy (retry/retry-policy {:mode :fixed :base-delay-ms 0})}
                                  :logging {:name :logging :policy (logging/logging-policy)}}
                                 [])
              client)
        [response entries] (capture #(await (send {:method :get :url "https://h.test/"})))
        messages (map :message entries)]
    (is (= 200 (:status response)))
    (is (= 2 (count (filter #(str/starts-with? % "Request [") messages))))
    (is (some #(str/starts-with? % "Request [] attempt 1 GET https://h.test/") messages))
    (is (some #(re-find #"Response \[\] attempt 1 503 " %) messages))
    (is (some #(str/starts-with? % "Request [] attempt 2 GET https://h.test/") messages))
    (is (some #(re-find #"Response \[\] attempt 2 200 " %) messages))))

(deftest failure-records-include-the-attempt
  (let [policy (logging/logging-policy)
        send (policy (fn [_] (future/failed (ex-info "reset" {:cognitect.anomalies/category
                                                              :cognitect.anomalies/fault}))))
        [_ entries] (capture #(try (await (send {:method :get :url "https://h.test/"
                                                 :cloazure/ctx {:attempt 3}}))
                                   (catch ExceptionInfo e e)))]
    (is (some #(re-find #"Request \[\] attempt 3 failed \(\d+ ms\): fault: reset" %)
              (map :message entries)))))

(deftest disabled-level-logs-nothing
  (let [[response entries] (capture #{:info}
                                    #(await (first (send-through (logging/logging-policy)
                                                                 [{:status 200}] secret-request))))]
    (is (= 200 (:status response)))
    (is (empty? entries)))
  (let [[_ entries] (capture #{:info}
                             #(await (first (send-through (logging/logging-policy {:level :info})
                                                          [{:status 200}] secret-request))))]
    (is (= [:info :info] (map :level entries)))))

(deftest invalid-options
  (doseq [options [{:level :verbose} {:additional-allowed-headers [:x]}
                   {:additional-allowed-query-params "sig"}]]
    (is (thrown-with-msg? ExceptionInfo #"Logging options" (logging/logging-policy options)))))

(deftest cancel-callback-logger-installation
  (let [previous (cancel/set-callback-error-handler! nil)]
    (try
      (testing "creating a policy installs the logger once when no handler is set"
        (logging/logging-policy)
        (is (= logging/log-cancel-callback-error (cancel/callback-error-handler)))
        (is (false? (logging/install-cancel-callback-logger!)) "idempotent"))
      (testing "a user's own handler is never replaced"
        (let [mine (fn [_ _])]
          (cancel/set-callback-error-handler! mine)
          (logging/logging-policy)
          (is (false? (logging/install-cancel-callback-logger!)))
          (is (identical? mine (cancel/callback-error-handler)))))
      (finally (cancel/set-callback-error-handler! previous)))))

(deftest cancel-callback-errors-are-logged-at-warn
  (let [previous (cancel/set-callback-error-handler! nil)
        _ (logging/logging-policy)
        token (cancel/token)
        boom (RuntimeException. "callback failed")
        ran (atom false)
        [_ entries] (try
                      (capture (fn []
                                 (cancel/on-cancel token (fn [_] (throw boom)))
                                 (cancel/on-cancel token (fn [_] (reset! ran true)))
                                 (cancel/cancel! token)))
                      (finally (cancel/set-callback-error-handler! previous)))]
    (is @ran)
    (is (= 1 (count entries)))
    (let [{:keys [level throwable message]} (first entries)]
      (is (= :warn level))
      (is (identical? boom throwable))
      (is (str/includes? message "Operation cancelled")))))
