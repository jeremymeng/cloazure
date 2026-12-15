(ns cloazure.core.policies.redirect-test
  (:refer-clojure :exclude [await])
  (:require [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.redirect :as redirect]
            [cloazure.core.policies.request-id :as request-id]
            [cloazure.core.test-transport :as transport]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private request {:method :get :url "https://example.test/old/path"
                        :query {"old" "query"}
                        :headers {"authorization" "Bearer token" "accept" "application/json"}
                        :cloazure/ctx {:trace-ctx {:id 1}}})

(defn- await [^CompletableFuture stage]
  (future/deref-unwrapped (.orTimeout stage 5 TimeUnit/SECONDS)))

(defn- send-fn [stub]
  (pipeline/build-pipeline
   [{:name :request-id :position :per-call :policy (request-id/request-id-policy)}
    {:name :redirect :position :per-retry :policy (redirect/redirect-policy)}]
   stub))

(defn- observed-error [stage]
  (try (await stage) nil (catch ExceptionInfo error error)))

(deftest redirects-are-opt-in-and-bounded
  (let [responses (repeat 5 {:status 302 :headers {"location" "/again"}})
        default-stub (transport/test-transport responses)
        redirect-stub (transport/test-transport responses)]
    (is (= 302 (:status (await ((pipeline/build-pipeline [] default-stub) request)))))
    (is (= 1 (count @default-stub)))
    (is (= 302 (:status (await ((send-fn redirect-stub) request)))))
    (is (= 4 (count @redirect-stub))))
  (doseq [[status location] [[300 "/next"] [304 "/next"] [302 nil] [302 ""]]]
    (let [stub (transport/test-transport [{:status status :headers (if location {"location" location} {})}])]
      (is (= status (:status (await ((send-fn stub) request)))))
      (is (= 1 (count @stub))))))

(deftest location-query-origin-and-context
  (doseq [[location expected-url credentials?]
          [["../next?new=value#fragment" "https://example.test/next?new=value" true]
           ["https://EXAMPLE.test:443/next" "https://EXAMPLE.test:443/next" true]
           ["//other.test/next" "https://other.test/next" false]
           ["https://example.test:444/next" "https://example.test:444/next" false]]]
    (let [stub (transport/test-transport [{:status 307 :headers {"location" location}} {:status 200}])
          req (update request :headers assoc "cookie" "cookie-secret"
                      "proxy-authorization" "proxy-secret" "host" "example.test")
          response (await ((send-fn stub) req))
          [initial followed] @stub]
      (is (= expected-url (:url followed)))
      (is (= {} (:query followed)))
      (is (= followed (:request response)))
      (is (= (:cloazure/ctx initial) (dissoc (:cloazure/ctx followed) :origin)))
      (is (= {:id 1} (get-in followed [:cloazure/ctx :trace-ctx])))
      (is (= (get-in initial [:headers "x-ms-client-request-id"])
             (get-in followed [:headers "x-ms-client-request-id"])))
      (is (= "application/json" (get-in followed [:headers "accept"])))
      (doseq [header ["authorization" "cookie" "proxy-authorization" "host"]]
        (is (= credentials? (contains? (:headers followed) header)))))))

(deftest method-and-body-rules
  (doseq [[status method expected] [[301 :post :get] [302 :post :get] [303 :put :get]
                                    [303 :head :head] [301 :put :put] [307 :post :post]
                                    [308 :patch :patch]]]
    (let [body (.getBytes "hello" java.nio.charset.StandardCharsets/UTF_8)
          req (-> request (assoc :method method :body body)
                  (update :headers assoc "content-type" "text/plain" "content-length" "5"
                          "transfer-encoding" "chunked"))
          stub (transport/test-transport [{:status status :headers {"location" "/next"}}
                                          {:status 200}])]
      (await ((send-fn stub) req))
      (let [followed (second @stub)]
        (is (= expected (:method followed)))
        (if (= :get expected)
          (do (is (nil? (:body followed)))
              (is (not-any? #(contains? (:headers followed) %)
                            ["content-type" "content-length" "transfer-encoding"])))
          (is (identical? body (:body followed)))))))
  (testing "redirected request bodies cannot replay an InputStream"
    (let [stub (transport/test-transport [{:status 307 :headers {"location" "/next"}}])
          error (observed-error ((send-fn stub) (assoc request :body (ByteArrayInputStream. (byte-array 1)))))]
      (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category (ex-data error))))
      (is (= 1 (count @stub)))))
  (testing "a function body is replayed on a body-preserving redirect"
    (let [calls (atom 0)
          body (fn [] (swap! calls inc) (ByteArrayInputStream. (.getBytes "data" "UTF-8")))
          read-body (fn [sent] (slurp ((:body sent))))
          stub (transport/test-transport
                (for [response [{:status 307 :headers {"location" "/next"}} {:status 200}]]
                  (fn [sent] (is (= "data" (read-body sent))) response)))]
      (is (= 200 (:status (await ((send-fn stub) (assoc request :method :put :body body))))))
      (is (= 2 @calls))
      (is (= ["https://example.test/old/path" "https://example.test/next"] (map :url @stub)))
      (is (every? #(identical? body (:body %)) @stub)))))

(deftest empty-headers-and-query-only-locations
  (doseq [[method location expected-url expected-query]
          [[:get "https://other.test/next" "https://other.test/next" {}]
           [:post "/next" "https://example.test/next" {}]
           [:get "?new=escaped%2Fvalue" "https://example.test/old/path?new=escaped%2Fvalue" {}]
           [:get "#fragment" "https://example.test/old/path" {"old" "query"}]]]
    (let [req (-> request (dissoc :headers) (assoc :method method))
          stub (transport/test-transport [{:status 302 :headers {"location" location}} {:status 200}])
          send (pipeline/build-pipeline
                [{:name :redirect :position :per-retry :policy (redirect/redirect-policy)}] stub)]
      (is (= 200 (:status (await (send req)))))
      (is (= expected-url (:url (second @stub))))
      (is (= expected-query (:query (second @stub)))))))

(deftest rejected-targets-and-stream-ownership
  (doseq [[location category] [["http://example.test/plain" :cognitect.anomalies/forbidden]
                               ["file:///tmp/item" :cognitect.anomalies/incorrect]
                               ["https://user:pass@other.test/" :cognitect.anomalies/incorrect]
                               ["http://[bad" :cognitect.anomalies/incorrect]]]
    (let [closed? (atom false)
          body (proxy [ByteArrayInputStream] [(byte-array 0)] (close [] (reset! closed? true)))
          stub (transport/test-transport [{:status 302 :headers {"location" location} :body body}])
          error (observed-error ((send-fn stub) request))]
      (is (= category (:cognitect.anomalies/category (ex-data error))))
      (is @closed?)
      (is (= 1 (count @stub)))))
  (let [closed (atom [])
        discarded (proxy [ByteArrayInputStream] [(byte-array 0)] (close [] (swap! closed conj :discarded)))
        terminal (proxy [ByteArrayInputStream] [(byte-array 0)] (close [] (swap! closed conj :terminal)))
        stub (transport/test-transport [{:status 301 :headers {"location" "/next"} :body discarded}
                                        {:status 200 :body terminal}])
        response (await ((send-fn stub) request))]
    (is (= [:discarded] @closed))
    (is (identical? terminal (:body response)))))

(deftest redirect-cancellation-and-failures
  (testing "cancellation reaches a pending redirected attempt"
    (let [pending (CompletableFuture.)
          stub (transport/test-transport [{:status 302 :headers {"location" "/next"}} pending])
          ^CompletableFuture result ((send-fn stub) request)]
      (is (= 2 (count @stub)))
      (is (not (.isDone result)))
      (is (.cancel result true))
      (is (.isCancelled pending))))
  (testing "cancelling the first attempt never starts a follow-up"
    (let [pending (CompletableFuture.)
          stub (transport/test-transport [pending {:status 200}])
          ^CompletableFuture result ((send-fn stub) request)]
      (.cancel result true)
      (is (.isCancelled pending))
      (is (not (.complete pending {:status 302 :headers {"location" "/next"}})))
      (is (= 1 (count @stub)))))
  (testing "a redirect arriving after cancellation is not followed"
    (let [pending (CompletableFuture.)
          calls (atom 0)
          closed? (atom false)
          body (proxy [ByteArrayInputStream] [(byte-array 0)] (close [] (reset! closed? true)))
          ^CompletableFuture result ((send-fn (fn [_] (swap! calls inc) pending)) request)]
      (.cancel result true)
      (.complete pending {:status 302 :headers {"location" "/next"} :body body})
      (is (= 1 @calls))
      (is @closed?)))
  (let [error (ex-info "offline" {:cognitect.anomalies/category :cognitect.anomalies/unavailable})
        stub (transport/test-transport [{:status 302 :headers {"location" "/next"}} error])]
    (is (identical? error (observed-error ((send-fn stub) request))))))
