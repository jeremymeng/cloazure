(ns cloazure.core.policies.bearer-token-test
  (:refer-clojure :exclude [await])
  (:require [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.bearer-token :as bearer]
            [cloazure.core.policies.redirect :as redirect]
            [cloazure.core.test-transport :as transport]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (cloazure.core.cancel CancelToken)
           (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.util Base64)
           (java.util.concurrent CompletableFuture Executors Future TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private scopes ["https://management.azure.com/.default"])

(def ^:private request {:method :get :url "https://management.azure.com/subscriptions"
                        :query {"api-version" "2022-12-01"}})

(defn- await [^CompletableFuture stage]
  (future/deref-unwrapped (.orTimeout stage 5 TimeUnit/SECONDS)))

(defn- error-of [stage]
  (try (await stage) nil (catch ExceptionInfo error error)))

(defn- category [error]
  (:cognitect.anomalies/category (ex-data error)))

(defn- hour-token [value]
  {:token value :expires-on (.plusSeconds (Instant/now) 3600)})

(defn- fake-credential
  "Records get-token requests; (respond n request) gives the nth (0-based)
   result. The default issues token t<n>, valid for an hour."
  ([] (fake-credential (fn [n _] (future/completed (hour-token (str "t" n))))))
  ([respond]
   (let [calls (atom [])]
     {:calls calls
      :credential (reify credential/TokenCredential
                    (get-token [_ request]
                      (let [n (count (swap! calls conj request))]
                        (respond (dec n) request))))})))

(defn- send-fn
  ([credential stub] (send-fn credential stub false))
  ([credential stub redirect?] (send-fn credential stub redirect? {}))
  ([credential stub redirect? options]
   (pipeline/build-pipeline
    (pipeline/assemble (cond-> {:auth {:name :auth
                                       :policy (bearer/bearer-token-policy credential (assoc options :scopes scopes))}}
                         redirect? (assoc :redirect {:name :redirect :policy (redirect/redirect-policy)}))
                       [])
    stub)))

(defn- authorizations [stub]
  (mapv #(get-in % [:headers "authorization"]) @stub))

(defn- base64 [^String s]
  (.encodeToString (Base64/getEncoder) (.getBytes s StandardCharsets/UTF_8)))

(def ^:private claims "{\"access_token\":{\"nbf\":{\"essential\":true,\"value\":\"1726077595\"}}}")

(defn- tracked-body
  "An InputStream that sets closed to true when closed."
  [closed]
  (proxy [ByteArrayInputStream] [(.getBytes "{}" StandardCharsets/UTF_8)]
    (close [] (reset! closed true))))

(defn- challenge
  ([] (challenge "insufficient_claims" (base64 claims)))
  ([error claims-value]
   {:status 401
    :headers {"www-authenticate"
              (str "Bearer realm=\"\", authorization_uri=\"https://login.microsoftonline.com/common/oauth2/authorize\", "
                   "error=\"" error "\", claims=\"" claims-value "\"")}}))

(deftest adds-and-reuses-a-bearer-token
  (let [{:keys [calls credential]} (fake-credential)
        stub (transport/test-transport [{:status 200} {:status 200}])
        send (send-fn credential stub)]
    (is (= 200 (:status (await (send request)))))
    (is (= 200 (:status (await (send (assoc request :headers {"authorization" "Basic old"}))))))
    (is (= ["Bearer t0" "Bearer t0"] (authorizations stub)))
    (is (= [{:scopes scopes}] @calls))))

(deftest one-get-token-for-100-parallel-requests
  (let [pending (CompletableFuture.)
        {:keys [calls credential]} (fake-credential (fn [_ _] pending))
        stub (transport/test-transport (repeat 100 {:status 200}))
        send (send-fn credential stub)
        pool (Executors/newFixedThreadPool 16)]
    (try
      (let [submitted (mapv (fn [_] (.submit pool ^Callable #(send request))) (range 100))
            stages (mapv #(.get ^Future %) submitted)]
        (.complete pending (hour-token "shared"))
        (is (every? #(= 200 (:status (await %))) stages))
        (is (= 1 (count @calls)))
        (is (= 100 (count @stub)))
        (is (every? #{"Bearer shared"} (authorizations stub))))
      (finally (.shutdownNow pool)))))

(deftest claims-challenge-is-answered-once
  (let [{:keys [calls credential]} (fake-credential)
        closed (atom false)
        stub (transport/test-transport [(assoc (challenge) :body (tracked-body closed))
                                        {:status 200} {:status 200}])
        send (send-fn credential stub)]
    (is (= 200 (:status (await (send request)))))
    (is (= [{:scopes scopes} {:scopes scopes :claims claims}] @calls))
    (is (= ["Bearer t0" "Bearer t1"] (authorizations stub)))
    (is @closed "the 401 body is closed before the request is resent")
    (testing "the challenged token was dropped, so the next call gets a new one"
      (await (send request))
      (is (= [{:scopes scopes} {:scopes scopes :claims claims} {:scopes scopes}] @calls))
      (is (= "Bearer t2" (peek (authorizations stub))))))
  (testing "a second challenge is returned, not answered again"
    (let [{:keys [calls credential]} (fake-credential)
          stub (transport/test-transport [(challenge) (challenge)])]
      (is (= 401 (:status (await ((send-fn credential stub) request)))))
      (is (= 2 (count @stub)))
      (is (= 2 (count @calls))))))

(deftest other-401s-are-returned-unchanged
  (doseq [[label response] [["not insufficient_claims" (challenge "invalid_token" (base64 claims))]
                            ["claims that aren't base64" (challenge "insufficient_claims" "not base64!")]
                            ["no www-authenticate" {:status 401}]
                            ["a 403" (assoc (challenge) :status 403)]]]
    (testing label
      (let [{:keys [calls credential]} (fake-credential)
            stub (transport/test-transport [response])]
        (is (= (:status response) (:status (await ((send-fn credential stub) request)))))
        (is (= 1 (count @stub)))
        (is (= 1 (count @calls))))))
  (testing "a plain InputStream body can't be resent"
    (let [{:keys [calls credential]} (fake-credential)
          stub (transport/test-transport [(challenge)])
          body (ByteArrayInputStream. (byte-array 1))]
      (is (= 401 (:status (await ((send-fn credential stub) (assoc request :method :put :body body))))))
      (is (= 1 (count @stub)))
      (is (= 1 (count @calls)))))
  (testing "a replayable body is resent"
    (let [{:keys [credential]} (fake-credential)
          stub (transport/test-transport [(challenge) {:status 201}])]
      (is (= 201 (:status (await ((send-fn credential stub) (assoc request :method :put :body "{}"))))))
      (is (= ["{}" "{}"] (map :body @stub))))))

(deftest claims-challenge-parsing
  (let [url-safe (-> (.encodeToString (Base64/getUrlEncoder) (.getBytes "{\"a\":\"??>\"}" StandardCharsets/UTF_8))
                     (.replace "=" ""))]
    (is (= "{\"a\":\"??>\"}" (bearer/claims-challenge (challenge "insufficient_claims" url-safe)))))
  (is (= claims (bearer/claims-challenge
                 {:status 401
                  :headers {"www-authenticate" (str "Basic realm=\"x\", bearer error=\"insufficient_claims\", claims="
                                                    (base64 claims))}})))
  (is (nil? (bearer/claims-challenge (challenge "insufficient_claims" ""))))
  (is (nil? (bearer/claims-challenge {:status 200 :headers (:headers (challenge))}))))

(deftest http-requires-explicit-opt-in
  (let [http-request (assoc request :url "http://emulator.example/x")]
    (testing "omitted or false rejects HTTP before requesting a token or sending"
      (doseq [options [{} {:insecure-allow-credential-with-http? false}]]
        (let [{:keys [calls credential]} (fake-credential)
              stub (transport/test-transport [{:status 200}])
              error (error-of ((send-fn credential stub false options) http-request))]
          (is (= :cognitect.anomalies/incorrect (category error)))
          (is (empty? @stub))
          (is (empty? @calls)))))
    (testing "true authorizes an HTTP request"
      (let [{:keys [calls credential]} (fake-credential)
            stub (transport/test-transport [{:status 200}])
            send (send-fn credential stub false {:insecure-allow-credential-with-http? true})]
        (is (= 200 (:status (await (send http-request)))))
        (is (= ["Bearer t0"] (authorizations stub)))
        (is (= [{:scopes scopes}] @calls))))))

(deftest http-opt-in-does-not-authorize-other-schemes
  (let [{:keys [calls credential]} (fake-credential)
        send ((bearer/bearer-token-policy credential {:scopes scopes :insecure-allow-credential-with-http? true})
              (fn [_] (future/completed {:status 200})))
        error (error-of (send (assoc request :url "ftp://emulator.example/x")))]
    (is (= :cognitect.anomalies/incorrect (category error)))
    (is (empty? @calls))))

(deftest http-opt-in-keeps-the-first-authorized-origin
  (let [{:keys [calls credential]} (fake-credential)
        stub (transport/test-transport [{:status 307 :headers {"location" "/next"}}
                                        {:status 307 :headers {"location" "http://emulator.example:8080/x"}}
                                        (challenge)])
        send (send-fn credential stub true {:insecure-allow-credential-with-http? true})]
    (is (= 401 (:status (await (send (assoc request :url "http://emulator.example/x"))))))
    (is (= ["Bearer t0" "Bearer t0" nil] (authorizations stub)))
    (is (= [{:scopes scopes}] @calls))))

(deftest redirects-keep-the-first-authorized-origin
  (testing "a same-origin redirect is authorized"
    (let [{:keys [calls credential]} (fake-credential)
          stub (transport/test-transport [{:status 307 :headers {"location" "/next"}} {:status 200}])]
      (is (= 200 (:status (await ((send-fn credential stub true) request)))))
      (is (= ["Bearer t0" "Bearer t0"] (authorizations stub)))
      (is (= 1 (count @calls)))))
  (testing "a cross-origin redirect gets no token and its challenge is ignored"
    (let [{:keys [calls credential]} (fake-credential)
          stub (transport/test-transport [{:status 302 :headers {"location" "https://other.example/x"}}
                                          (challenge)])]
      (is (= 401 (:status (await ((send-fn credential stub true) request)))))
      (is (= ["Bearer t0" nil] (authorizations stub)))
      (is (= 1 (count @calls)))))
  (testing "the policy itself removes authorization for another origin in the same call"
    (let [{:keys [calls credential]} (fake-credential)
          sent (atom [])
          send ((bearer/bearer-token-policy credential {:scopes scopes})
                (fn [req] (swap! sent conj req) (future/completed (challenge))))
          ctx {:origin ["https" "management.azure.com" 443]}]
      (await (send (assoc request :cloazure/ctx ctx)))
      (await (send {:method :get :url "https://management.azure.com:8443/x"
                    :headers {"authorization" "Bearer leaked"} :cloazure/ctx ctx}))
      (await (send {:method :get :url "http://other.example/x" :cloazure/ctx ctx}))
      (is (= [nil nil] (map #(get-in % [:headers "authorization"]) (drop 2 @sent))))
      (is (= 4 (count @sent)) "only the first origin's challenge is answered")
      (is (= 2 (count @calls)))
      (is (= ctx (:cloazure/ctx (last @sent)))))))

(deftest cancellation-and-timeout-stop-waiting-for-a-token
  (testing "cancelling the caller's token"
    (let [{:keys [credential]} (fake-credential (fn [_ _] (CompletableFuture.)))
          stub (transport/test-transport [{:status 200}])
          caller (cancel/token)
          stage ((send-fn credential stub) (assoc request :cloazure/ctx {:cancel caller}))]
      (cancel/cancel! caller)
      (is (= :cognitect.anomalies/interrupted (category (error-of stage))))
      (is (empty? @stub))))
  (testing "the overall timeout"
    (let [{:keys [credential]} (fake-credential (fn [_ _] (CompletableFuture.)))
          stub (transport/test-transport [{:status 200}])
          stage ((send-fn credential stub) (assoc request :cloazure/ctx {:timeout-ms 50}))]
      (is (= :cognitect.anomalies/unavailable (category (error-of stage))))
      (is (empty? @stub))))
  (testing "an already-cancelled token never asks for a token"
    (let [{:keys [calls credential]} (fake-credential)
          token (doto (cancel/token) cancel/cancel!)
          send ((bearer/bearer-token-policy credential {:scopes scopes}) (fn [_] (future/completed {:status 200})))]
      (is (= :cognitect.anomalies/interrupted
             (category (error-of (send (assoc request :cloazure/ctx {:cancel token}))))))
      (is (empty? @calls))))
  (testing "the on-cancel callback is unregistered once the token arrives"
    (let [pending (CompletableFuture.)
          {:keys [credential]} (fake-credential (fn [_ _] pending))
          ^CancelToken token (cancel/token)
          send ((bearer/bearer-token-policy credential {:scopes scopes}) (fn [_] (future/completed {:status 200})))
          stage (send (assoc request :cloazure/ctx {:cancel token}))]
      (is (= 1 (count (:fns @(.-callbacks token)))))
      (.complete pending (hour-token "t"))
      (is (= 200 (:status (await stage))))
      (is (empty? (:fns @(.-callbacks token)))))))

(deftest credential-failures-and-options
  (let [{:keys [credential]} (fake-credential
                              (fn [_ _] (future/failed (ex-info "Azure CLI not logged in"
                                                                {:cognitect.anomalies/category
                                                                 :cognitect.anomalies/forbidden}))))
        stub (transport/test-transport [{:status 200}])
        error (error-of ((send-fn credential stub) request))]
    (is (= "Azure CLI not logged in" (ex-message error)))
    (is (empty? @stub)))
  (testing "a malformed token never appears in the error"
    (let [{:keys [credential]} (fake-credential (fn [_ _] (future/completed {:token "secret-token"})))
          error (error-of ((send-fn credential (transport/test-transport [])) request))]
      (is (= :cognitect.anomalies/fault (category error)))
      (is (not (re-find #"secret-token" (pr-str [(ex-message error) (ex-data error)]))))))
  (let [{:keys [credential]} (fake-credential)]
    (doseq [options [nil {} {:scopes []} {:scopes "x"} {:scopes scopes :tenant-id 1}
                     {:scopes scopes :insecure-allow-credential-with-http? "false"}]]
      (is (thrown? ExceptionInfo (bearer/bearer-token-policy credential options))))))
