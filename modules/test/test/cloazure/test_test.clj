(ns cloazure.test-test
  (:require [clojure.test :refer [deftest is testing]]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.test :as sut])
  (:import (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(deftest modes-fail-closed
  (doseq [[input expected] [["record" :record] ["PLAYBACK" :playback]
                            [:live :live]]]
    (is (= expected (sut/test-mode input))))
  (doseq [input ["" "invalid" :invalid nil 1]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Test mode" (sut/test-mode input)))))

(deftest policy-preserves-wire-contract
  (let [token (cancel/token)
        body (.getBytes "payload" "UTF-8")
        request {:method :post
                 :url "https://example.test:8443/a%2Fb?sig=a%2Bb&k=1&k=2#ignored"
                 :query {"extra" ["a b" "c"]}
                 :headers {"authorization" "Bearer fake"
                           "Host" "stale-host" "X-Recording-Mode" "live"}
                 :body body :cloazure/ctx {:cancel token :timeout-ms 1000}}
        seen (atom nil)
        result (CompletableFuture/completedFuture {:status 200})
        policy (:policy (sut/policy-entry {:mode :record :recording-id "id"
                                           :proxy {:url "http://127.0.0.1:5000"}}))
        send (policy (fn [request] (reset! seen request) result))]
    (is (identical? result (send request)))
    (is (= "http://127.0.0.1:5000/a%2Fb?sig=a%2Bb&k=1&k=2" (:url @seen)))
    (is (= {"authorization" "Bearer fake"
            "x-recording-id" "id" "x-recording-mode" "record"
            "x-recording-upstream-base-uri" "https://example.test:8443"}
           (:headers @seen)))
    (is (= (:query request) (:query @seen)))
    (is (identical? body (:body @seen)))
    (is (identical? (:cloazure/ctx request) (:cloazure/ctx @seen)))
    (testing "placement follows auth and retry; cancellation still reaches transport"
      (let [calls (atom 0)
            send (pipeline/build-pipeline
                  [(sut/policy-entry {:mode :playback :recording-id "id"
                                      :proxy {:url "http://localhost:5000"}})]
                  (fn [_] (swap! calls inc) result))]
        (cancel/cancel! token (ex-info "cancelled" {:cognitect.anomalies/category
                                                    :cognitect.anomalies/interrupted}))
        (is (thrown? java.util.concurrent.CompletionException (.join ^CompletableFuture (send request))))
        (is (zero? @calls))))))

(deftest live-is-transparent
  (let [request {:url "https://example.test" :headers {"authorization" "fake"}}
        seen (atom nil)
        result (CompletableFuture/completedFuture :ok)]
    (with-open [^java.io.Closeable session (sut/start-recording! nil {:mode :live})]
      (is (= :live (:mode session)))
      (is (identical? result (((sut/recording-policy session)
                               (fn [r] (reset! seen r) result)) request))))
    (is (identical? request @seen))
    (with-redefs [sut/start-proxy! (fn [_] (throw (AssertionError. "must not start")))]
      (is (= :ok (sut/call-with-proxy {:mode :live} #(if (nil? %) :ok :bad)))))))

(deftest reject-unsafe-paths-and-proxy-origins
  (doseq [path [nil "" "../unsafe" "/absolute" "C:/outside" "dir\\file"
                "dir/../outside" "dir//file"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Recording file"
                          (sut/start-recording! nil {:mode :record :recording-file path}))))
  (doseq [ids ["AZSDK3430" ["AZSDK343"] ["azsdk3430"] [:AZSDK3430] ["AZSDK3430 "]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"central sanitizer IDs"
                          (sut/start-recording! nil {:mode :live :remove-sanitizers ids}))))
  (doseq [url ["http://remote.test" "https://localhost:5001"
               "http://user:password@localhost:5000" "http://localhost:5000/path"
               "http://localhost:5000?token=unsafe"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"loopback"
                          (sut/recording-policy {:mode :record :recording-id "id"
                                                 :proxy {:url url}})))))

(deftest sanitizer-builders-emit-proxy-descriptors
  (is (= {:Name "BodyKeySanitizer"
          :Body {:jsonPath "$.value" :value "AA" :groupForReplace "g"
                 :condition {:uriRegex "/backup"}}}
         (sut/body-key-sanitizer {:json-path "$.value" :value "AA" :group-for-replace "g"
                                  :condition {:uri-regex "/backup"}})))
  (is (= {:Name "HeaderRegexSanitizer" :Body {:key "Location" :value "Sanitized"}}
         (sut/header-regex-sanitizer {:key "Location"})))
  (is (= {:Name "RemoveHeaderSanitizer" :Body {:headersForRemoval "a,b"}}
         (sut/remove-header-sanitizer {:headers ["a" "b"]})))
  (is (re-matches (re-pattern (sut/allow-only-regex "x")) "not x"))
  (is (not (re-matches (re-pattern (sut/allow-only-regex "pilot-[a-z]+")) "pilot-a"))))

(deftest sanitizer-builders-reject-invalid-options
  (doseq [build [#(sut/general-regex-sanitizer {:regex ""})
                 #(sut/general-regex-sanitizer {:regex "a" :groupForReplace "g"})
                 #(sut/header-regex-sanitizer {:key "k" :value 1})
                 #(sut/body-key-sanitizer {:regex "a"})
                 #(sut/body-key-sanitizer {:json-path "$.a" :condition {:uriRegex "x"}})
                 #(sut/general-string-sanitizer nil)
                 #(sut/remove-header-sanitizer {:headers ["a,b"]})
                 #(sut/remove-header-sanitizer {:headers ["a"] :value "x"})
                 #(sut/allow-only-regex "")]]
    (is (thrown? clojure.lang.ExceptionInfo (build)))))

(deftest lifecycle-cleans-up-without-masking-failure
  (let [events (atom [])
        original (ex-info "test failed" {})
        cleanup (ex-info "cleanup failed" {})]
    (with-redefs [sut/start-proxy! (fn [_] (swap! events conj :start) :proxy)
                  sut/stop-proxy! (fn [p] (swap! events conj [:stop p]) (throw cleanup))]
      (try
        (sut/call-with-proxy {:mode :record} (fn [_] (throw original)))
        (is false "must throw")
        (catch Exception e
          (is (identical? original e))
          (is (= [cleanup] (vec (.getSuppressed e))))))
      (is (= [:start [:stop :proxy]] @events)))
    (reset! events [])
    (with-redefs [sut/start-recording! (fn [_ _] :session)
                  sut/stop-recording! (fn [session opts] (swap! events conj [session opts]))]
      (is (= :ok (sut/call-with-recording nil {} (constantly :ok))))
      (is (thrown? Exception (sut/call-with-recording nil {} (fn [_] (throw original)))))
      (is (= [[:session {:save? true}] [:session {:save? false}]] @events)))))
