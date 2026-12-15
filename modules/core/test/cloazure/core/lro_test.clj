(ns cloazure.core.lro-test
  (:require [clojure.datafy :as data]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [cloazure.core.lro :as lro]
            [cloazure.core.serde.json :as json])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(defn- response
  ([status] (response status nil {}))
  ([status body] (response status body {}))
  ([status body headers]
   {:status status
    :headers (cond-> headers body (assoc "content-type" "application/json"))
    :body (when body (ByteArrayInputStream. (.getBytes (json/encode-string body) StandardCharsets/UTF_8)))}))

(defn- scripted
  "A send-fn answering from responses in order and recording requests."
  [responses]
  (let [sent (atom [])
        remaining (atom responses)]
    [sent
     (fn [request]
       (swap! sent conj request)
       (let [[r] @remaining]
         (swap! remaining rest)
         (cond
           (nil? r) (future/failed (ex-info "script exhausted" {}))
           (instance? CompletableFuture r) r
           :else (future/completed r))))]))

(defn- body-of
  [state]
  (some-> (get-in state [:response :body]) (json/decode)))

(defn- run
  "Begins with the first response and waits until done; returns
   [done-state sent-requests]."
  ([spec request responses] (run spec request responses {:interval-ms 0}))
  ([spec request responses opts]
   (let [[sent send] (scripted responses)
         state (future/deref-unwrapped (lro/begin-async send spec request))]
     [(future/deref-unwrapped (lro/run-async send state opts)) @sent])))

(defn- failure
  [f]
  (try (f) nil (catch ExceptionInfo e (ex-data e))))

(def ^:private put {:method :put :url "https://example.test/things/a" :query {"api-version" "1"}
                    :headers {"content-type" "application/json"} :body "{}"})
(def ^:private post {:method :post :url "https://example.test/jobs" :query {"api-version" "1"} :headers {}})
(def ^:private delete {:method :delete :url "https://example.test/things/a" :query {"api-version" "1"} :headers {}})

(defn- gets
  [sent]
  (mapv (juxt :method :url :query) (rest sent)))

(deftest operation-location
  (testing "a POST with final-state-via operation-location reads the result from the monitor"
    (let [[state sent] (run {:final-state-via :operation-location} post
                            [(response 202 {"status" "NotStarted"}
                                       {"operation-location" "https://example.test/ops/1"})
                             (response 200 {"status" "Running"})
                             (response 200 {"status" "succeeded" "result" {"value" [1]}})])]
      (is (= [[:get "https://example.test/ops/1" {}] [:get "https://example.test/ops/1" {}]] (gets sent)))
      (is (= {:strategy :operation-location :phase :done :status :succeeded :final-from :poll
              :service-status "succeeded"}
             (select-keys state [:strategy :phase :status :final-from :service-status])))
      (is (= {"value" [1]} (get (body-of state) "result")))))
  (testing "Operation-Location wins over Azure-AsyncOperation and Location; relative links resolve"
    (let [[_ send] (scripted [(response 202 nil {"operation-location" "/ops/2"
                                                 "azure-asyncoperation" "https://example.test/async"
                                                 "location" "https://example.test/loc"})])
          state (future/deref-unwrapped (lro/begin-async send {} post))]
      (is (= [:operation-location "https://example.test/ops/2" "https://example.test/loc"]
             ((juxt :strategy :poll-url :location-url) state)))))
  (testing "a PUT reads the resource from the original URI, with its query"
    (let [[state sent] (run {:final-state-via :operation-location} put
                            [(response 201 nil {"operation-location" "https://example.test/ops/3"})
                             (response 200 {"status" "Succeeded"})
                             (response 200 {"id" "a"})])]
      (is (= [:get "https://example.test/things/a" {"api-version" "1"}] (last (gets sent))))
      (is (= :final (:final-from state)))
      (is (= {"id" "a"} (body-of state))))))

(deftest final-state-via
  (let [initial (response 202 nil {"azure-asyncoperation" "https://example.test/async/1"
                                   "location" "https://example.test/result/1"})
        final-get (fn [spec request monitor]
                    (let [[state sent] (run spec request [initial (response 200 monitor) (response 200 {"r" 1})])]
                      [(:final-url state) (count sent)]))]
    (is (= ["https://example.test/result/1" 3] (final-get {:final-state-via :location} post {"status" "Succeeded"})))
    (is (= [nil 2] (final-get {:final-state-via :azure-async-operation} post {"status" "Succeeded"})))
    (is (= ["https://example.test/jobs" 3] (final-get {:final-state-via :original-uri} post {"status" "Succeeded"})))
    (is (= ["https://example.test/result/1" 3] (final-get {} post {"status" "Succeeded"}))
        "a POST without final-state-via reads its Location")
    (is (= ["https://example.test/res/9" 3]
           (final-get {} post {"status" "Succeeded" "resourceLocation" "https://example.test/res/9"})))
    (is (= [nil 2] (final-get {:final-state-via :location} delete {"status" "Succeeded"}))
        "a DELETE has no final GET")
    (is (= [nil 2] (final-get {:final-state-via :original-uri :final-get? false} put {"status" "Succeeded"}))
        "without a final result nothing is fetched")))

(deftest azure-async-operation-put
  (testing "the ARM PUT shape reads the resource from the original URI"
    (let [[state sent] (run {:final-state-via :azure-async-operation} put
                            [(response 201 {"properties" {"provisioningState" "Creating"}}
                                       {"azure-asyncoperation" "https://example.test/async/1"})
                             (response 200 {"status" "InProgress"})
                             (response 200 {"status" "Succeeded"})
                             (response 200 {"id" "a" "properties" {"provisioningState" "Succeeded"}})])]
      (is (= :azure-async-operation (:strategy state)))
      (is (= [:get "https://example.test/things/a" {"api-version" "1"}] (last (gets sent))))
      (is (= "a" (get (body-of state) "id"))))))

(deftest location
  (testing "a DELETE polls Location until it is not 202, following new Location headers"
    (let [[state sent] (run {:final-state-via :location :final-get? false} delete
                            [(response 202 nil {"location" "https://example.test/loc/1"})
                             (response 202 nil {"location" "https://example.test/loc/2"})
                             (response 204)])]
      (is (= ["https://example.test/loc/1" "https://example.test/loc/2"] (mapv second (gets sent))))
      (is (= {:strategy :location :status :succeeded :final-from :poll}
             (select-keys state [:strategy :status :final-from])))))
  (testing "a 200 from Location holds the result"
    (let [[state] (run {} post [(response 202 nil {"location" "https://example.test/loc/1"})
                                (response 200 {"done" true})])]
      (is (= {"done" true} (body-of state))))))

(deftest resource-status
  (testing "a PUT without headers polls the resource's provisioningState"
    (let [[state sent] (run {} put [(response 201 {"properties" {"provisioningState" "Accepted"}})
                                    (response 200 {"properties" {"provisioningState" "Updating"}})
                                    (response 200 {"properties" {"provisioningState" "Succeeded"}})])]
      (is (= [[:get "https://example.test/things/a" {"api-version" "1"}]
              [:get "https://example.test/things/a" {"api-version" "1"}]]
             (gets sent)))
      (is (= [:resource :succeeded "Succeeded"] ((juxt :strategy :status :service-status) state)))))
  (testing "a terminal provisioningState or a 200 without one is done at once"
    (let [[state sent] (run {} put [(response 200 {"properties" {"provisioningState" "Succeeded"}})])]
      (is (= 1 (count sent)))
      (is (= [:resource :done :initial] ((juxt :strategy :phase :final-from) state))))
    (let [[state] (run {} put [(response 200 {"id" "a"})])]
      (is (= [:none :done :initial] ((juxt :strategy :phase :final-from) state))))))

(deftest no-polling-headers
  (testing "a 200 or 204 without headers is final"
    (let [[state sent] (run {} post [(response 200 {"x" 1})])]
      (is (= 1 (count sent)))
      (is (= {"x" 1} (body-of state)))))
  (testing "a 202 to a DELETE or POST without a polling link fails"
    (let [[_ send] (scripted [(response 202)])]
      (is (= anomaly/fault (:cognitect.anomalies/category
                            (failure #(future/deref-unwrapped (lro/begin-async send {} delete))))))))
  (testing "an unsuccessful initial response is the service error"
    (let [[_ send] (scripted [(response 409 {"error" {"code" "Conflict" "message" "busy"}})])
          data (failure #(future/deref-unwrapped (lro/begin-async send {} put)))]
      (is (= [anomaly/conflict "Conflict"] ((juxt :cognitect.anomalies/category :error-code) data))))))

(deftest failures
  (testing "a failed operation is a fault with its status and service error"
    (let [data (failure #(run {} post [(response 202 nil {"operation-location" "https://example.test/ops/1"})
                                       (response 200 {"status" "Failed"
                                                      "error" {"code" "BadThing" "message" "it broke"}})]))]
      (is (= anomaly/fault (:cognitect.anomalies/category data)))
      (is (= [:failed "Failed" "BadThing"] ((juxt :cloazure.lro/status :cloazure.lro/service-status :error-code) data)))
      (is (re-find #"it broke" (:cognitect.anomalies/message data)))))
  (testing "Canceled and Cancelled are canceled, case-insensitively"
    (doseq [s ["Canceled" "CANCELLED"]]
      (is (= :canceled (:cloazure.lro/status
                        (failure #(run {} put [(response 201 {"properties" {"provisioningState" "Creating"}})
                                               (response 200 {"properties" {"provisioningState" s}})])))))))
  (testing "a poll error status is the service error"
    (is (= anomaly/not-found
           (:cognitect.anomalies/category
            (failure #(run {} post [(response 202 nil {"location" "https://example.test/loc"})
                                    (response 404 {"error" {"code" "Gone"}})]))))))
  (testing "a monitor without status is a fault"
    (is (= anomaly/fault
           (:cognitect.anomalies/category
            (failure #(run {} post [(response 202 nil {"operation-location" "https://example.test/ops"})
                                    (response 200 {})])))))))

(deftest client-side-polling
  (let [poll-request {:method :get :url "https://v.test/deletedsecrets/s" :query {"api-version" "7.6"}
                      :headers {"accept" "application/json"}}
        spec {:poll {:request poll-request :pending-statuses #{404} :success-statuses #{200}}}]
    (testing "the poll request repeats while pending"
      (let [[state sent] (run spec delete [(response 200 {"recoveryId" "r"})
                                           (response 404 {"error" {"code" "NotFound"}})
                                           (response 200 {"id" "s"})])]
        (is (= [poll-request poll-request] (vec (rest sent))))
        (is (= [:request :succeeded :poll] ((juxt :strategy :status :final-from) state)))
        (is (= {"id" "s"} (body-of state)))))
    (testing "another status is the service error"
      (is (= anomaly/forbidden
             (:cognitect.anomalies/category
              (failure #(run spec delete [(response 200 {}) (response 403 {"error" {"code" "Forbidden"}})]))))))))

(deftest retry-after
  (let [state {:default-interval-ms 1000}]
    (is (= 1000 (lro/delay-ms state)))
    (is (= 5 (lro/delay-ms state 5)))
    (is (= 3000 (lro/delay-ms (assoc state :retry-after-ms (lro/retry-after-ms {:headers {"retry-after" "3"}})) 5))
        "Retry-After wins over the interval")
    (is (= 250 (lro/retry-after-ms {:headers {"retry-after-ms" "250" "retry-after" "9"}})))
    (is (= 40 (lro/retry-after-ms {:headers {"x-ms-retry-after-ms" "40"}})))
    (is (= 2000 (lro/retry-after-ms {:headers {"retry-after" "Thu, 01 Jan 2026 00:00:02 GMT"}}
                                    (.toEpochMilli (java.time.Instant/parse "2026-01-01T00:00:00Z")))))
    (is (nil? (lro/retry-after-ms {:headers {"retry-after" "soon"}}))))
  (testing "polls wait for Retry-After from each response"
    (let [[_ send] (scripted [(response 202 nil {"location" "https://example.test/loc" "retry-after-ms" "150"})
                              (response 200 {})])
          state (future/deref-unwrapped (lro/begin-async send {} post))
          start (System/nanoTime)]
      (future/deref-unwrapped (lro/run-async send state {:interval-ms 0}))
      (is (<= 150 (/ (- (System/nanoTime) start) 1e6))))))

(deftest resume-tokens
  (let [[_ send] (scripted [(response 202 nil {"operation-location" "https://example.test/ops/1"
                                               "location" "https://example.test/loc/1"})])
        state (future/deref-unwrapped (lro/begin-async send {:final-state-via :location :context {:op :x}} post))
        token (lro/state-token state)
        resumed (lro/from-token token)]
    (testing "a token is an EDN string of the polling data"
      (is (string? token))
      (is (not (re-find #"response" token)))
      (is (= (dissoc state :response :retry-after-ms) resumed)))
    (testing "a resumed state polls the same way"
      (let [[sent send] (scripted [(response 200 {"status" "Succeeded"}) (response 200 {"r" 1})])
            done (future/deref-unwrapped (lro/run-async send resumed {:interval-ms 0}))]
        (is (= ["https://example.test/ops/1" "https://example.test/loc/1"] (mapv :url @sent)))
        (is (= {"r" 1} (body-of done)))
        (testing "a done state's token re-reads the result"
          (is (= :final (:phase (lro/from-token (lro/state-token done)))))))))
  (testing "invalid tokens are incorrect"
    (doseq [token [nil "" "{" "#=(+ 1 2)" "#inst \"2020\"" "{:cloazure.lro/version 2}" "[1 2]"
                   "{:cloazure.lro/version 1 :strategy :location :phase :polling :status :in-progress :original {:url \"u\"}}"]]
      (is (= anomaly/incorrect (:cognitect.anomalies/category (failure #(lro/from-token token))))
          (pr-str token)))))

(deftest cancellation
  (testing "cancelling the token stops waiting and cancels the in-flight poll"
    (let [pending (CompletableFuture.)
          [_ send] (scripted [(response 202 nil {"location" "https://example.test/loc"}) pending])
          state (future/deref-unwrapped (lro/begin-async send {} post))
          token (cancel/token)
          waiting (lro/run-async send state {:interval-ms 0 :cancel token})]
      (Thread/sleep 50)
      (cancel/cancel! token)
      (is (= anomaly/interrupted (:cognitect.anomalies/category (failure #(future/deref-unwrapped waiting)))))
      (is (.isCancelled pending))))
  (testing "cancelling the returned future cancels the in-flight poll"
    (let [pending (CompletableFuture.)
          [_ send] (scripted [(response 202 nil {"location" "https://example.test/loc"}) pending])
          state (future/deref-unwrapped (lro/begin-async send {} post))
          ^CompletableFuture waiting (lro/run-async send state {:interval-ms 0})]
      (Thread/sleep 50)
      (.cancel waiting true)
      (is (.isCancelled pending))))
  (testing ":timeout-ms stops waiting with unavailable"
    (let [[_ send] (scripted [(response 202 nil {"location" "https://example.test/loc"}) (CompletableFuture.)])
          state (future/deref-unwrapped (lro/begin-async send {} post))]
      (is (= anomaly/unavailable
             (:cognitect.anomalies/category
              (failure #(future/deref-unwrapped (lro/run-async send state {:interval-ms 0 :timeout-ms 50})))))))))

(deftest early-completion-does-not-schedule-a-timeout-as-a-poll-delay
  (let [[_ send] (scripted [(response 202 nil {"location" "https://example.test/loc"})
                            (response 200 {"value" "done"})])
        state (future/deref-unwrapped (lro/begin-async send {} post))
        delays (atom [])]
    (with-redefs [future/delay (fn [ms] (swap! delays conj ms) (future/completed nil))]
      (is (lro/state-done? (future/deref-unwrapped (lro/run-async send state {:interval-ms 5 :timeout-ms 60000}))))
      (is (= [5] @delays)))))

(deftest poller
  (let [[_ send] (scripted [(response 202 nil {"operation-location" "https://example.test/ops/1"})
                            (response 200 {"status" "Running"})
                            (response 200 {"status" "Succeeded" "v" 1})])
        state (future/deref-unwrapped (lro/begin-async send {:final-state-via :operation-location} post))
        p (lro/poller send state body-of)]
    (is (= :in-progress (lro/status p)))
    (is (= anomaly/incorrect (:cognitect.anomalies/category (failure #(lro/result p)))))
    (is (= :in-progress (future/deref-unwrapped (lro/poll-async p))))
    (is (not (lro/done? p)))
    (is (= {"status" "Succeeded" "v" 1}
           (.get ^CompletableFuture (lro/wait-async p {:interval-ms 0}) 10 TimeUnit/SECONDS)))
    (is (lro/done? p))
    (is (= {"status" "Succeeded" "v" 1} (lro/result p)))
    (is (re-find #"Poller :operation-location :succeeded" (pr-str p))))
  (testing "a failure is remembered"
    (let [[_ send] (scripted [(response 202 nil {"operation-location" "https://example.test/ops/1"})
                              (response 200 {"status" "Failed"})])
          p (lro/poller send (future/deref-unwrapped (lro/begin-async send {} post)))]
      (is (= :failed (:cloazure.lro/status (failure #(future/deref-unwrapped (lro/wait-async p {:interval-ms 0}))))))
      (is (= [true :failed] [(lro/done? p) (lro/status p)]))
      (is (= :failed (:cloazure.lro/status (failure #(lro/result p)))))
      (is (realized? p))
      (is (= :failed (:cloazure.lro/status (failure #(deref p)))))
      (is (= :failed (:cloazure.lro/status (failure #(deref p 100 :timeout)))))
      (is (= :in-progress (:status (lro/from-token (lro/resume-token p))))
          "a failed operation's token polls again"))))

(deftest poller-repl-interfaces
  (let [pending (CompletableFuture.)
        [sent send] (scripted [(response 202 nil {"location" "https://example.test/loc?sig=private"})
                               pending (response 200 {"value" "done"})])
        p (lro/poller send (future/deref-unwrapped (lro/begin-async send {} post)) body-of)
        snapshot (data/datafy p)]
    (is (not (realized? p)))
    (is (= 1 (count @sent)) "inspection must not start a poll")
    (is (= {:strategy :location :phase :polling :status :in-progress}
           (select-keys snapshot [:strategy :phase :status])))
    (is (not-any? #(contains? snapshot %) [:response :error :poll-url]))
    (is (nil? (:state p)))
    (is (= "#<cloazure.core.lro.Poller :location :in-progress>"
           (str/trim-newline (with-out-str (pprint/pprint p)))))
    (with-redefs [future/delay (constantly (future/completed nil))]
      (is (= :timeout (deref p 0 :timeout)))
      (is (.isCancelled pending))
      (is (not (realized? p)))
      (is (= {"value" "done"} @p))
      (is (realized? p))
      (is (= {"value" "done"} (deref p 0 :timeout)))
      (is (= 3 (count @sent))))
    (is (= :succeeded (:status (data/datafy p))))
    (is (= :in-progress (:status snapshot)))))
