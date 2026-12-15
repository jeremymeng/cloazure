(ns cloazure.core.pipeline-test
  (:refer-clojure :exclude [await])
  (:require [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.request-id :as request-id]
            [cloazure.core.policies.user-agent :as user-agent]
            [cloazure.core.test-transport :as transport]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.util UUID)
           (java.util.concurrent CompletableFuture TimeUnit TimeoutException)))

(set! *warn-on-reflection* true)

(def ^:private request {:method :get :url "https://example.test/items"})

(defn- await [^CompletableFuture stage]
  (future/deref-unwrapped (.orTimeout stage 5 TimeUnit/SECONDS)))

(defn- observed-error [f]
  (try (f) nil (catch ExceptionInfo error error)))

(defn- entry [policy-name policy]
  {:name policy-name :position :per-call :policy policy})

(defn- recording-policy [events label]
  (fn [next]
    (fn [req]
      (swap! events conj [label :request])
      (future/then (next req)
                   (fn [response]
                     (swap! events conj [label :response])
                     response)))))

(deftest ordered-composition-and-async-completion
  (let [events (atom [])
        pending (CompletableFuture.)
        stub (transport/test-transport [(fn [_] (swap! events conj :transport) pending)])
        send (pipeline/build-pipeline [(entry :a (recording-policy events :a))
                                       (entry :b (recording-policy events :b))] stub)
        result (send request)]
    (is (instance? CompletableFuture result))
    (is (not (.isDone ^CompletableFuture result)))
    (is (= [[:a :request] [:b :request] :transport] @events))
    (.complete pending {:status 200})
    (is (= 200 (:status (await result))))
    (is (= [[:a :request] [:b :request] :transport [:b :response] [:a :response]] @events)))
  (testing "empty pipelines and function transports"
    (is (= 204 (:status (await ((pipeline/build-pipeline [] (fn [_] (future/completed {:status 204})))
                                request)))))))

(deftest assembly-fills-fixed-slots
  (let [events (atom [])
        sdk (into {} (map (fn [slot] [slot {:name slot :position :per-call
                                            :policy (recording-policy events slot)}]))
                  [:user-agent :request-id :retry :redirect :auth :tracing :logging])
        user (fn [policy-name position]
               {:name policy-name :position position :policy (recording-policy events policy-name)})
        entries (pipeline/assemble sdk [(user :wire-a :before-transport)
                                        (user :call-a :per-call)
                                        (user :retry-a :per-retry)
                                        (user :call-b :per-call)
                                        (user :wire-b :before-transport)
                                        (user :retry-b :per-retry)])
        expected [:user-agent :request-id :call-a :call-b :retry :redirect :retry-a :retry-b
                  :auth :tracing :logging :wire-a :wire-b]]
    (is (vector? entries))
    (is (= expected (mapv :name entries)))
    (is (= {:user-agent :per-call :request-id :per-call :retry :per-call :redirect :per-retry
            :auth :per-retry :tracing :per-retry :logging :per-retry}
           (into {} (keep #(when (contains? sdk (:name %)) [(:name %) (:position %)])) entries)))
    (await ((pipeline/build-pipeline entries (transport/test-transport [{:status 200}])) request))
    (is (= expected (mapv first (filter #(= :request (second %)) @events))))
    (testing "missing SDK slots are skipped and the vector stays editable"
      (let [partial (pipeline/assemble {:request-id (:request-id sdk) :redirect (:redirect sdk)}
                                       [(user :call-a :per-call) (user :wire-a :before-transport)])
            edited (pipeline/insert-before partial :request-id (user :late :before-transport))]
        (is (= [:request-id :call-a :redirect :wire-a] (mapv :name partial)))
        (is (= [:late :request-id :call-a :redirect :wire-a] (mapv :name edited)))
        (is (= [] (pipeline/assemble {} [])))))
    (doseq [bad [#(pipeline/assemble {:metrics (:retry sdk)} [])
                 #(pipeline/assemble sdk [(user :call-a :per-try)])
                 #(pipeline/assemble sdk [(user :call-a :per-call) (user :call-a :per-retry)])
                 #(pipeline/assemble sdk [(user :retry :per-call)])
                 #(pipeline/assemble sdk {:name :x})
                 #(pipeline/insert-after [(user :a :per-call)] :a (user :b :sdk))]]
      (is (= :cognitect.anomalies/incorrect
             (:cognitect.anomalies/category (ex-data (observed-error bad))))))))

(deftest editing-and-retry-placement
  (let [events (atom [])
        retry-entry (entry :retry
                           (fn [next]
                             (fn [req]
                               (future/then (next req)
                                            (fn [response]
                                              (if (= 503 (:status response)) (next req) response))))))
        per-call (entry :call (recording-policy events :call))
        per-retry (assoc (entry :attempt (recording-policy events :attempt)) :position :per-retry)
        entries (-> [retry-entry]
                    (pipeline/insert-before :retry per-call)
                    (pipeline/insert-after :retry per-retry))
        stub (transport/test-transport [{:status 503} {:status 200}])
        send (pipeline/build-pipeline entries stub)]
    (is (= [:call :retry :attempt] (mapv :name entries)))
    (is (= 200 (:status (await (send request)))))
    (is (= [[:call :request] [:attempt :request] [:attempt :response]
            [:attempt :request] [:attempt :response] [:call :response]] @events))
    (is (= 2 (count @stub)))
    (is (= [:call :retry] (mapv :name (pipeline/remove-policy entries :attempt))))
    (is (= [:call :retry :replacement]
           (mapv :name (pipeline/replace-policy entries :attempt (entry :replacement identity)))))
    (doseq [edit [#(pipeline/insert-before entries :absent per-call)
                  #(pipeline/insert-after entries :retry per-call)
                  #(pipeline/remove-policy entries :absent)
                  #(pipeline/replace-policy entries :attempt per-call)
                  #(pipeline/build-pipeline [(dissoc retry-entry :policy)] stub)
                  #(pipeline/build-pipeline [retry-entry retry-entry] stub)]]
      (is (= :cognitect.anomalies/incorrect
             (:cognitect.anomalies/category (ex-data (observed-error edit))))))))

(deftest telemetry-and-identifiers
  (let [stub (transport/test-transport (repeat 4 {:status 200}))
        retry-policy (fn [next] (fn [req] (future/then (next req) (fn [_] (next req)))))
        send (pipeline/build-pipeline [(entry :request-id (request-id/request-id-policy))
                                       (entry :user-agent (user-agent/user-agent-policy "core" "0.1.0"))
                                       (entry :retry retry-policy)] stub)
        context {:trace-ctx {:id 42}}]
    (await (send (assoc request :cloazure/ctx context)))
    (await (send (assoc request :headers {"x-ms-client-request-id" "caller-id"
                                          "user-agent" "my-app/1.0"})))
    (let [[first-attempt second-attempt supplied] @stub
          generated (get-in first-attempt [:headers "x-ms-client-request-id"])
          agent (get-in first-attempt [:headers "user-agent"])]
      (is (= generated (str (UUID/fromString generated))))
      (is (= generated (get-in second-attempt [:headers "x-ms-client-request-id"])))
      (is (= "caller-id" (get-in supplied [:headers "x-ms-client-request-id"])))
      (is (= context (dissoc (:cloazure/ctx second-attempt) :cancel)))
      (is (cancel/token? (get-in second-attempt [:cloazure/ctx :cancel])))
      (is (not= (get-in first-attempt [:cloazure/ctx :cancel])
                (get-in supplied [:cloazure/ctx :cancel])))
      (is (re-matches #"azsdk-clj-core/0\.1\.0 \(Clojure [^;]+; JVM [^;]+; [^)]+\)" agent))
      (is (= (str "my-app/1.0 " agent) (get-in supplied [:headers "user-agent"])))))
  (testing "IDs differ across calls"
    (let [stub (transport/test-transport (repeat 2 {:status 200}))
          send (pipeline/build-pipeline [(entry :id (request-id/request-id-policy))] stub)]
      (dotimes [_ 2] (await (send request)))
      (is (apply not= (map #(get-in % [:headers "x-ms-client-request-id"]) @stub)))))
  (doseq [[package version] [["core\r\nx" "1"] ["core" ""] ["core" "1/2"]]]
    (is (= :cognitect.anomalies/incorrect
           (:cognitect.anomalies/category
            (ex-data (observed-error #(user-agent/user-agent-policy package version))))))))

(deftest pipeline-failures-and-cancellation
  (let [error (ex-info "script failure" {:cognitect.anomalies/category :cognitect.anomalies/unavailable})
        send (pipeline/build-pipeline [] (transport/test-transport [error]))]
    (is (identical? error (observed-error #(await (send request))))))
  (doseq [send [(pipeline/build-pipeline [] (constantly :not-a-future))
                (pipeline/build-pipeline [] (fn [_] (throw (IllegalStateException. "broken"))))]]
    (is (instance? ExceptionInfo (observed-error #(await (send request))))))
  (let [send (pipeline/build-pipeline [] (transport/test-transport [(TimeoutException. "timed out")]))]
    (is (= :cognitect.anomalies/unavailable
           (:cognitect.anomalies/category (ex-data (observed-error #(await (send request))))))))
  (let [stub (transport/test-transport [])
        send (pipeline/build-pipeline [] stub)]
    (is (= :cognitect.anomalies/incorrect
           (:cognitect.anomalies/category (ex-data (observed-error #(await (send {})))))))
    (is (empty? @stub)))
  (let [pending (CompletableFuture.)
        send (pipeline/build-pipeline [] (transport/test-transport [pending]))
        ^CompletableFuture result (send request)]
    (is (.cancel result true))
    (is (.isCancelled pending))
    (is (= :cognitect.anomalies/interrupted
           (:cognitect.anomalies/category (ex-data (observed-error #(await result))))))))

(defn- category [^CompletableFuture result]
  (:cognitect.anomalies/category (ex-data (observed-error #(await result)))))

(deftest cancel-token-propagation
  (testing "a transforming policy built with then does not break cancellation"
    (let [pending (CompletableFuture.)
          stub (transport/test-transport [pending])
          transforming (fn [next]
                         (fn [req]
                           (future/then (next (assoc-in req [:headers "x-extra"] "1"))
                                        #(assoc % :seen true))))
          send (pipeline/build-pipeline [(entry :transform transforming)] stub)
          ^CompletableFuture result (send request)]
      (is (= 1 (count @stub)))
      (is (.cancel result true))
      (is (.isCancelled pending))
      (is (cancel/cancelled? (get-in (first @stub) [:cloazure/ctx :cancel])))
      (is (= :cognitect.anomalies/interrupted (category result)))))
  (testing "cancelling the caller's token interrupts the call"
    (let [pending (CompletableFuture.)
          caller (cancel/token)
          stub (transport/test-transport [pending])
          result ((pipeline/build-pipeline [] stub) (assoc request :cloazure/ctx {:cancel caller}))]
      (is (not (identical? caller (get-in (first @stub) [:cloazure/ctx :cancel]))))
      (cancel/cancel! caller)
      (is (.isCancelled pending))
      (is (= :cognitect.anomalies/interrupted (category result)))))
  (testing "an already-cancelled caller token sends nothing"
    (let [caller (doto (cancel/token) cancel/cancel!)
          stub (transport/test-transport [{:status 200}])]
      (is (= :cognitect.anomalies/interrupted
             (category ((pipeline/build-pipeline [] stub) (assoc request :cloazure/ctx {:cancel caller})))))
      (is (empty? @stub))))
  (testing ":timeout-ms cancels with unavailable and leaves the caller's token alone"
    (let [pending (CompletableFuture.)
          caller (cancel/token)
          ;; A slow abort makes the old race (result failing before the
          ;; transport is told to abort) fail deterministically.
          slow-abort (fn [req]
                       (cancel/on-cancel (get-in req [:cloazure/ctx :cancel])
                                         (fn [_] (Thread/sleep 100) (.cancel pending true)))
                       pending)
          result ((pipeline/build-pipeline [] slow-abort)
                  (assoc request :cloazure/ctx {:cancel caller :timeout-ms 50}))]
      (is (= :cognitect.anomalies/unavailable (category result)))
      (is (.isCancelled pending))
      (is (not (cancel/cancelled? caller)))))
  (testing "completed calls unregister from the caller's token"
    (let [caller (cancel/token)
          stub (transport/test-transport [{:status 200}])]
      (await ((pipeline/build-pipeline [] stub)
              (assoc request :cloazure/ctx {:cancel caller :timeout-ms 5000})))
      (cancel/cancel! caller)
      (is (not (cancel/cancelled? (get-in (first @stub) [:cloazure/ctx :cancel]))))))
  (testing "a custom async policy aborts in-flight work through on-cancel"
    (let [work (CompletableFuture.)
          unregistered (atom nil)
          fetching (fn [next]
                     (fn [req]
                       (let [token (get-in req [:cloazure/ctx :cancel])
                             _ (cancel/throw-if-cancelled! token)
                             unregister (cancel/on-cancel token #(.completeExceptionally work %))]
                         (future/then (future/recover work
                                                      (fn [error]
                                                        (reset! unregistered (unregister))
                                                        (future/failed error)))
                                      (fn [_]
                                        (unregister)
                                        (next req))))))
          stub (transport/test-transport [{:status 200}])
          ^CompletableFuture result ((pipeline/build-pipeline [(entry :fetch fetching)] stub) request)]
      (.cancel result true)
      (is (= :cognitect.anomalies/interrupted
             (:cognitect.anomalies/category (ex-data (observed-error #(future/deref-unwrapped work))))))
      (is (false? @unregistered))
      (is (empty? @stub))))
  (doseq [ctx [{:cancel :opaque} {:timeout-ms 0} {:timeout-ms "10"}]]
    (is (= :cognitect.anomalies/incorrect
           (category ((pipeline/build-pipeline [] (transport/test-transport [{:status 200}]))
                      (assoc request :cloazure/ctx ctx)))))))
