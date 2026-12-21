(ns cloazure.http.jdk-test
  (:require [clojure.test :refer [deftest is testing]]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [cloazure.core.protocols :as protocols]
            [cloazure.http.jdk :as jdk])
  (:import (clojure.lang ExceptionInfo)
           (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.io ByteArrayInputStream IOException InputStream OutputStream)
           (java.lang AutoCloseable)
           (java.net InetSocketAddress ServerSocket)
           (java.net.http HttpClient HttpHeaders HttpResponse)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture CountDownLatch Executors ExecutorService
                                 TimeUnit TimeoutException)))

(set! *warn-on-reflection* true)

(defn- await! [^CountDownLatch latch]
  (when-not (.await latch 10 TimeUnit/SECONDS)
    (throw (ex-info "Local server latch timed out" {}))))

(defn- response! [^HttpExchange exchange status text]
  (let [data (.getBytes ^String text StandardCharsets/UTF_8)]
    (.sendResponseHeaders exchange status (alength data))
    (with-open [out (.getResponseBody exchange)] (.write out data))))

(defn- with-server [handler f]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        executor (Executors/newCachedThreadPool)]
    (.setExecutor server executor)
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (try (handler exchange)
                             (finally (.close ^HttpExchange exchange))))))
    (.start server)
    (try
      (f (str "http://127.0.0.1:" (.getPort (.getAddress server))))
      (finally
        (.stop server 0)
        (.shutdownNow ^ExecutorService executor)))))

(defn- result [^CompletableFuture pending]
  (future/deref-unwrapped (future/timeout pending 10000)))

(defn- category [f]
  (try (f) nil
       (catch ExceptionInfo error (:cognitect.anomalies/category (ex-data error)))))

(deftest closeable-transport
  (with-server
    (fn [exchange] (response! exchange 200 "ok"))
    (fn [url]
      (let [transport (jdk/http-client)
            send #(protocols/send! transport {:method :get :url url})]
        (with-open [^java.io.Closeable _transport transport
                    response ^InputStream (:body (result (send)))]
          (is (= "ok" (slurp response))))
        (when (isa? HttpClient AutoCloseable)
          (is (some? (category #(result (send))))))))))

(deftest response-excludes-http2-pseudo-headers
  (let [headers (HttpHeaders/of {":status" ["200"]
                                 ":custom" ["protocol metadata"]
                                 "Content-Type" ["text/plain"]
                                 "X-Multi" ["one" "two"]
                                 "X-Status:Detail" ["retained"]}
                                (fn [_ _] true))
        response (reify HttpResponse
                   (statusCode [_] 200)
                   (headers [_] headers)
                   (body [_] (ByteArrayInputStream. (.getBytes "ok" StandardCharsets/UTF_8))))
        client (proxy [HttpClient] []
                 (sendAsync [_ _] (CompletableFuture/completedFuture response)))
        request {:method :get :url "https://example.com"}
        wire-response (result (#'jdk/send-request client request nil))]
    (is (= 200 (:status wire-response)))
    (is (= {"content-type" "text/plain"
            "x-multi" "one, two"
            "x-status:detail" "retained"}
           (:headers wire-response)))
    (is (= request (:request wire-response)))
    (with-open [body ^InputStream (:body wire-response)]
      (is (= "ok" (slurp body :encoding "UTF-8"))))))

(deftest wire-round-trip
  (with-server
    (fn [^HttpExchange exchange]
      (let [text (slurp (.getRequestBody exchange) :encoding "UTF-8")]
        (.add (.getResponseHeaders exchange) "X-Multi" "one")
        (.add (.getResponseHeaders exchange) "X-Multi" "two")
        (response! exchange 409
                   (str (.getRequestMethod exchange) " " (.toASCIIString (.getRequestURI exchange))
                        " " (.getFirst (.getRequestHeaders exchange) "x-custom") " " text))))
    (fn [url]
      (doseq [version [:http-1.1 :http-2]
              body [nil "héllo" (.getBytes "héllo" StandardCharsets/UTF_8)
                    (ByteArrayInputStream. (.getBytes "héllo" StandardCharsets/UTF_8))
                    (fn [] (ByteArrayInputStream. (.getBytes "héllo" StandardCharsets/UTF_8)))]]
        (let [request {:method :post :url (str url "/path?existing=yes#ignored")
                       :query {"q" ["a b" "+&"] "unicode" "é"}
                       :headers {"x-custom" "value"} :body body}
              response (result (protocols/send! (jdk/http-client {:version version}) request))]
          (is (= 409 (:status response)) "HTTP error statuses remain data")
          (is (= request (:request response)))
          (is (= "one, two" (get-in response [:headers "x-multi"])))
          (with-open [body ^InputStream (:body response)]
            (is (= (str "POST /path?existing=yes&q=a%20b&q=%2B%26&unicode=%C3%A9 value "
                        (when (:body request) "héllo"))
                   (slurp body :encoding "UTF-8")))))))))

(deftest explicit-content-length-uses-the-body-publisher
  (with-server
    (fn [^HttpExchange exchange]
      (response! exchange 200
                 (str (.getFirst (.getRequestHeaders exchange) "Content-Length") ":"
                      (slurp (.getRequestBody exchange) :encoding "UTF-8"))))
    (fn [url]
      (with-open [transport ^java.io.Closeable (jdk/http-client)]
        (let [send #(result (protocols/send! transport {:method :put :url url :body %1
                                                        :headers {"content-length" %2}}))]
          (doseq [body [(.getBytes "abc" StandardCharsets/UTF_8)
                        #(ByteArrayInputStream. (.getBytes "abc" StandardCharsets/UTF_8))]]
            (with-open [response ^InputStream (:body (send body "3"))]
              (is (= "3:abc" (slurp response)))))
          (with-open [response ^InputStream (:body (send nil "0"))]
            (is (= "0:" (slurp response))))
          (doseq [length ["2" "-1" "9223372036854775808"]]
            (is (= :cognitect.anomalies/incorrect (category #(send "abc" length))))))))))

(deftest streams-fifty-mebibytes-before-server-finishes
  (let [continue (CountDownLatch. 1)
        total (* 50 1024 1024)
        chunk (byte-array 8192 (byte 37))]
    (with-server
      (fn [^HttpExchange exchange]
        (.sendResponseHeaders exchange 200 total)
        (with-open [out (.getResponseBody exchange)]
          (.write out chunk)
          (.flush out)
          (await! continue)
          (dotimes [_ (dec (quot total (alength chunk)))] (.write out chunk))))
      (fn [url]
        (try
          (let [response (result (protocols/send! (jdk/http-client) {:method :get :url url}))]
            (is (instance? InputStream (:body response)))
            (with-open [body ^InputStream (:body response)]
              (is (= 37 (.read body)) "Response is readable before remaining 50 MiB is produced")
              (.countDown continue)
              (is (= (dec total) (.transferTo body (OutputStream/nullOutputStream))))))
          (finally (.countDown continue)))))))

(deftest streams-input-body
  (let [remaining (atom (* 50 1024 1024))
        total @remaining
        body (proxy [InputStream] []
               (read
                 ([] (if (pos? @remaining) (do (swap! remaining dec) 0) -1))
                 ([buffer offset length]
                  (let [n (min @remaining length)]
                    (if (zero? n) -1
                        (do
                          (java.util.Arrays/fill ^bytes buffer (int offset) (int (+ offset n)) (byte 0))
                          (swap! remaining - n)
                          (int n)))))))]
    (with-server
      (fn [^HttpExchange exchange]
        (response! exchange 200
                   (str (.transferTo (.getRequestBody exchange) (OutputStream/nullOutputStream)))))
      (fn [url]
        (with-open [response-body ^InputStream
                    (:body (result (protocols/send! (jdk/http-client)
                                                    {:method :put :url url :body body})))]
          (is (= (str total) (slurp response-body))))))))

(deftest function-body-called-once-per-send
  (with-server
    (fn [^HttpExchange exchange]
      (response! exchange 200 (slurp (.getRequestBody exchange) :encoding "UTF-8")))
    (fn [url]
      (let [calls (atom 0)
            client (jdk/http-client)
            request {:method :put :url url
                     :body (fn [] (ByteArrayInputStream. (.getBytes (str "send " (swap! calls inc))
                                                                    StandardCharsets/UTF_8)))}]
        (doseq [expected ["send 1" "send 2"]]
          (with-open [body ^InputStream (:body (result (protocols/send! client request)))]
            (is (= expected (slurp body)))))
        (is (= 2 @calls))
        (is (= :cognitect.anomalies/incorrect
               (category #(result (protocols/send! client (assoc request :body (fn [] "not a stream")))))))))))

(deftest headers-timeout-and-cancellation
  (doseq [mode [:attempt-timeout :read-timeout :cancel :future-cancel]]
    (testing (name mode)
      (let [started (CountDownLatch. 1)
            release (CountDownLatch. 1)
            disconnected (CountDownLatch. 1)
            token (cancel/token)]
        (with-server
          (fn [^HttpExchange exchange]
            (.countDown started)
            (await! release)
            (try
              (.sendResponseHeaders exchange 200 (* 50 1024 1024))
              (with-open [out (.getResponseBody exchange)]
                (dotimes [_ 6400] (.write out (byte-array 8192))))
              (catch IOException _ (.countDown disconnected))))
          (fn [url]
            (let [transport (jdk/http-client (when (= mode :read-timeout) {:read-timeout-ms 500}))
                  pending (protocols/send! transport
                                           {:method :get :url url
                                            :cloazure/ctx (cond-> {:cancel token}
                                                            (= mode :attempt-timeout)
                                                            (assoc :try-timeout-ms 500))})]
              (try
                (await! started)
                (case mode
                  :cancel (cancel/cancel! token)
                  :future-cancel (.cancel ^CompletableFuture pending true)
                  nil)
                (is (= (if (#{:cancel :future-cancel} mode)
                         :cognitect.anomalies/interrupted
                         :cognitect.anomalies/unavailable)
                       (category #(result pending))))
                (.countDown release)
                (await! disconnected)
                (finally (.countDown release))))))))))

(deftest body-timeout-and-cancellation
  (doseq [mode [:read-timeout :attempt-timeout :cancel :timeout-token]]
    (testing (name mode)
      (let [release (CountDownLatch. 1)
            token (cancel/token)
            reason (ex-info "Overall timeout"
                            {:cognitect.anomalies/category :cognitect.anomalies/unavailable})]
        (with-server
          (fn [^HttpExchange exchange]
            (.sendResponseHeaders exchange 200 2)
            (with-open [out (.getResponseBody exchange)]
              (.write out (int 1))
              (.flush out)
              (await! release)))
          (fn [url]
            (try
              (let [transport (jdk/http-client (when (= mode :read-timeout) {:read-timeout-ms 500}))
                    response (result (protocols/send!
                                      transport
                                      {:method :get :url url
                                       :cloazure/ctx (cond-> {:cancel token}
                                                       (= mode :attempt-timeout)
                                                       (assoc :try-timeout-ms 1000))}))]
                (with-open [body ^InputStream (:body response)]
                  (is (= 1 (.read body)))
                  (let [reading (CountDownLatch. 1)
                        read-result (CompletableFuture/supplyAsync
                                     (fn []
                                       (.countDown reading)
                                       (.read body)))]
                    (await! reading)
                    (when (#{:cancel :timeout-token} mode)
                      (is (try (.get read-result 50 TimeUnit/MILLISECONDS) false
                               (catch TimeoutException _ true))
                          "The body read is pending before cancellation")
                      (if (= mode :cancel)
                        (cancel/cancel! token)
                        (cancel/cancel! token reason)))
                    (is (= (if (= mode :cancel)
                             :cognitect.anomalies/interrupted
                             :cognitect.anomalies/unavailable)
                           (category #(result read-result)))))))
              (finally (.countDown release)))))))))

(deftest response-lifecycle-and-redirect-control
  (let [on-cancel cancel/on-cancel
        listeners (atom 0)
        requests (atom 0)]
    (with-redefs [cancel/on-cancel
                  (fn [token callback]
                    (swap! listeners inc)
                    (let [unregister (on-cancel token callback)]
                      (fn [] (swap! listeners dec) (unregister))))]
      (with-server
        (fn [^HttpExchange exchange]
          (swap! requests inc)
          (.add (.getResponseHeaders exchange) "Location" "/not-followed")
          (response! exchange 302 "redirect"))
        (fn [url]
          (let [transport (jdk/http-client)
                token (cancel/token)
                request {:method :get :url url :cloazure/ctx {:cancel token}}]
            (doseq [consume? [false true]]
              (let [response (result (protocols/send! transport request))]
                (is (= 302 (:status response)))
                (is (= 1 @listeners) "Cancellation remains linked after headers")
                (with-open [body ^InputStream (:body response)]
                  (when consume?
                    (is (= "redirect" (slurp body)))
                    (is (zero? @listeners) "EOF releases the token listener")))
                (is (zero? @listeners) "Closing releases the token listener")))
            (is (= 2 @requests) "The transport never follows redirects")
            (cancel/cancel! token)
            (is (= :cognitect.anomalies/interrupted
                   (category #(result (protocols/send! transport request)))))
            (is (= 2 @requests) "A pre-cancelled request is not sent")
            (is (zero? @listeners))))))))

(deftest invalid-and-unreachable-requests
  (let [transport (jdk/http-client)
        token (cancel/token)]
    (cancel/cancel! token)
    (is (= :cognitect.anomalies/interrupted
           (category #(result (protocols/send! transport
                                               {:method :get :url "http://127.0.0.1:1"
                                                :cloazure/ctx {:cancel token}})))))
    (doseq [request [{:method :get :url "bad"}
                     {:method :get :url "http://127.0.0.1:1"
                      :cloazure/ctx {:try-timeout-ms 0}}
                     {:method :get :url "http://127.0.0.1:1"
                      :cloazure/ctx {:cancel :invalid}}
                     {:method :get :url "http://127.0.0.1:1"
                      :headers {"connection" "close"}}]]
      (is (= :cognitect.anomalies/incorrect
             (category #(result (protocols/send! transport request))))))
    (let [port (with-open [socket (ServerSocket. 0)] (.getLocalPort socket))]
      (is (= :cognitect.anomalies/unavailable
             (category #(result (protocols/send! transport
                                                 {:method :get :url (str "http://127.0.0.1:" port)})))))))
  (doseq [options [{:connect-timeout-ms 0} {:read-timeout-ms -1} {:version :invalid}]]
    (is (= :cognitect.anomalies/incorrect (category #(jdk/http-client options))))))

(deftest ^:live azure-metadata
  (with-open [^InputStream body
              (let [response (result (protocols/send!
                                      (jdk/http-client {:connect-timeout-ms 5000
                                                        :read-timeout-ms 5000})
                                      {:method :get
                                       :url "https://management.azure.com/metadata/endpoints"
                                       :query {"api-version" "2022-09-01"}
                                       :cloazure/ctx {:try-timeout-ms 10000}}))]
                (is (= 200 (:status response)))
                (:body response))]
    (is (re-find #"authentication" (slurp body :encoding "UTF-8")))))
