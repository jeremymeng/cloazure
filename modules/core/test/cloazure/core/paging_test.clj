(ns cloazure.core.paging-test
  (:require [clojure.test :refer [deftest is testing]]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.future :as future]
            [cloazure.core.paging :as paging]
            [cloazure.core.serde.json :as json])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(deftest empty-pages-do-not-grow-the-stack
  (let [pages (concat (repeat 20000 {:items []}) [{:items [nil :last]}])]
    (is (= [nil :last] (paging/lazy-items pages)))))

(defn- json-response
  ([body] (json-response body {}))
  ([body headers]
   {:status 200
    :headers (merge {"content-type" "application/json"} headers)
    :body (ByteArrayInputStream. (.getBytes (json/encode-string body) StandardCharsets/UTF_8))}))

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
         (if (fn? r) (r request) (future/completed r))))]))

(def ^:private next-link {:item-path ["value"] :next-link-path ["nextLink"]})

(def ^:private first-request
  {:method :get :url "https://example.test/items" :query {"api-version" "1" "top" "2"}
   :headers {"accept" "application/json" "x-ms-custom" "a"}})

(defn- category [f]
  (try (f) nil (catch ExceptionInfo e (:cognitect.anomalies/category (ex-data e)))))

(deftest next-link-paging
  (let [[sent send] (scripted [(json-response {"value" [1 2] "nextLink" "https://example.test/items?skip=2"})
                               (json-response {"value" [] "nextLink" "/items?skip=4&api-version=2"})
                               (json-response {"value" [5] "nextLink" ""})])
        paging (assoc next-link :next-link-reinject ["api-version" "top" "missing"])]
    (is (= [1 2 5] (paging/items send paging first-request)))
    (testing "the first request is sent as given"
      (is (= first-request (first @sent))))
    (testing "next links are GETs with the first request's headers"
      (is (= {:method :get :url "https://example.test/items?skip=2"
              :query {"api-version" "1" "top" "2"} :headers (:headers first-request)}
             (second @sent))))
    (testing "an empty page is followed; a relative link resolves; reinjected values replace the link's"
      (is (= {:method :get :url "https://example.test/items?skip=4"
              :query {"api-version" "1" "top" "2"} :headers (:headers first-request)}
             (nth @sent 2))))
    (testing "an empty next link ends paging"
      (is (= 3 (count @sent))))))

(deftest no-reinjection-by-default
  (let [[sent send] (scripted [(json-response {"value" [1] "nextLink" "https://example.test/items?skip=1"})
                               (json-response {"value" [2]})])]
    (is (= [1 2] (paging/items send next-link first-request)))
    (is (= {} (:query (second @sent))))))

(deftest pages-are-lazy-and-unchunked
  (let [[sent send] (scripted (for [i (range 40)]
                                (json-response {"value" [i] "nextLink" (str "https://example.test/items?page=" (inc i))})))
        items (paging/items send next-link first-request)]
    (is (= 0 (count @sent)) "nothing is fetched until the seq is realized")
    (is (= [0 1 2] (take 3 items)))
    (is (= 3 (count @sent)) "only the pages whose items were consumed are fetched")
    (let [[sent send] (scripted (for [i (range 3)]
                                  (json-response {"value" [i] "nextLink" (str "https://example.test/items?page=" (inc i))})))
          pages (paging/pages send next-link first-request)]
      (is (= [0] (:items (first pages))))
      (is (= 1 (count @sent)))
      (is (= "https://example.test/items?page=1" (:continuation (first pages))))
      (is (bytes? (get-in (first pages) [:response :body])) "the body is kept as bytes for decoding"))))

(deftest continuation-token-paging
  (testing "header token in, header token out"
    (let [[sent send] (scripted [(json-response {"value" [1]} {"x-ms-continuation" "t2"})
                                 (json-response {"value" [2]} {})])
          paging {:item-path ["value"]
                  :continuation {:request {:in :header :wire "X-Ms-Continuation"}
                                 :response {:in :header :header "x-ms-continuation"}}}]
      (is (= [1 2] (paging/items send paging first-request)))
      (is (= (assoc-in first-request [:headers "x-ms-continuation"] "t2") (second @sent)))))
  (testing "body token into a query parameter"
    (let [[sent send] (scripted [(json-response {"value" [1] "@nextToken" "t2"})
                                 (json-response {"value" [2] "@nextToken" nil})])
          paging {:item-path ["value"]
                  :continuation {:request {:in :query :wire "pageToken"}
                                 :response {:in :body :path ["@nextToken"]}}}]
      (is (= [1 2] (paging/items send paging first-request)))
      (is (= "t2" (get-in (second @sent) [:query "pageToken"])))))
  (testing "resuming from a continuation fetches that page first"
    (let [[sent send] (scripted [(json-response {"value" [9]})])
          paging {:item-path ["value"]
                  :continuation {:request {:in :query :wire "pageToken"}
                                 :response {:in :body :path ["next"]}}}]
      (is (= [9] (paging/items send paging first-request "t9" nil)))
      (is (= "t9" (get-in (first @sent) [:query "pageToken"]))))))

(deftest next-link-request-function
  (let [[sent send] (scripted [(json-response {"value" [1] "nextLink" "/more?x=1"})
                               (json-response {"value" [2]})])
        paging (assoc next-link :next-link-request
                      (fn [request link] {:method :get :url "https://example.test/next"
                                          :query {"nextLink" link} :headers (:headers request)}))]
    (is (= [1 2] (paging/items send paging first-request)))
    (is (= {"nextLink" "https://example.test/more?x=1"} (:query (second @sent))))))

(deftest failures
  (testing "a repeated continuation fails instead of looping"
    (let [[_ send] (scripted [(json-response {"value" [1] "nextLink" "https://example.test/a"})
                              (json-response {"value" [2] "nextLink" "https://example.test/a"})])]
      (is (= anomaly/fault (category #(doall (paging/items send next-link first-request)))))))
  (testing "an error response mid-stream throws the service error when realized"
    (let [[_ send] (scripted [(json-response {"value" [1] "nextLink" "https://example.test/a"})
                              {:status 404 :headers {"content-type" "application/json"}
                               :body "{\"error\":{\"code\":\"Gone\",\"message\":\"gone\"}}"}])
          items (paging/items send next-link first-request)]
      (is (= 1 (first items)))
      (let [data (try (doall items) nil (catch ExceptionInfo e (ex-data e)))]
        (is (= anomaly/not-found (:cognitect.anomalies/category data)))
        (is (= "https://example.test/a" (:cloazure.paging/continuation data))
            "the failed page's continuation is kept for resuming"))))
  (testing ":success? decides what is a page"
    (let [[_ send] (scripted [(assoc (json-response {"value" [1]}) :status 201)])]
      (is (= anomaly/fault (category #(doall (paging/items send next-link first-request nil
                                                           {:success? (fn [status _] (= 200 status))})))))))
  (testing "non-array items are a fault"
    (let [[_ send] (scripted [(json-response {"value" {"a" 1}})])]
      (is (= anomaly/fault (category #(doall (paging/items send next-link first-request)))))))
  (testing "invalid specs are incorrect"
    (doseq [spec [{} {:item-path ["value"]}
                  (assoc next-link :continuation {:request {:in :query :wire "t"} :response {:in :body :path ["t"]}})
                  {:item-path ["value"] :continuation {:request {:in :path :wire "t"} :response {:in :body :path ["t"]}}}]]
      (is (= anomaly/incorrect (category #(paging/check-paging! spec))) (pr-str spec))))
  (testing "page-async never throws"
    (let [f (paging/page-async (fn [_] (throw (ex-info "boom" {}))) next-link first-request nil)]
      (is (.isCompletedExceptionally ^CompletableFuture f)))))

(deftest page-async-cancellation
  (let [inflight (CompletableFuture.)
        f (paging/page-async (constantly inflight) next-link first-request nil)]
    (.cancel ^CompletableFuture f true)
    (is (.isCancelled inflight) "cancelling the page cancels the request")))

(deftest decode-option
  (let [[_ send] (scripted [(json-response {"value" [1]})])
        page @(paging/page-async send next-link first-request nil
                                 {:decode (fn [page continuation] [continuation (:items page)])})]
    (is (= [nil [1]] page))))
