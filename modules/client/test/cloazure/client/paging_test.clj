(ns cloazure.client.paging-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.core.test-transport :as tt]
            [cloazure.descriptor.codec :as codec]
            [cloazure.descriptor.load :as load])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private fixtures (io/file "spec" "descriptor" "fixtures"))
(def ^:private next-link-descriptor (delay (load/from-file (io/file fixtures "paging-next-link.json"))))
(def ^:private continuation-descriptor (delay (load/from-file (io/file fixtures "paging-continuation.json"))))
(def ^:private kv-golden
  (delay (load/from-file (io/file "emitter" "test" "goldens" "descriptors" "keyvault.secrets" "7.6.json"))))

(defn- json-response
  ([body] (json-response body {}))
  ([body headers]
   {:status 200
    :headers (merge {"content-type" "application/json"} headers)
    :body (ByteArrayInputStream. (.getBytes (json/encode-string body) StandardCharsets/UTF_8))}))

(def ^:private fake-credential
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "fake-token" :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- client
  ([descriptor transport] (client descriptor transport {}))
  ([descriptor transport options]
   (az/client (merge {:descriptor descriptor
                      :pipeline {:transport transport :retry false}}
                     options))))

(defn- sent
  [request]
  (-> (select-keys request [:method :url :query :headers])
      (update :headers #(dissoc % "authorization" "x-api-key" "user-agent" "x-ms-client-request-id"))))

(defn- failure
  [f]
  (try (f) nil (catch ExceptionInfo e (ex-data e))))

(deftest next-link-fixture
  (testing "list-items follows next links and reinjects api-version, replacing the link's"
    (let [transport (tt/test-transport
                     [(json-response {"nextLink" "https://example.test/items?skip=2" "value" ["a" "b"]})
                      (json-response {"nextLink" "https://example.test/items?api-version=2&skip=3#f" "value" []})
                      (json-response {"nextLink" nil "value" ["c"]})])
          c (client @next-link-descriptor transport)]
      (is (= ["a" "b" "c"] (az/items c {:op :list-items})))
      (is (= [{:method :get :url "https://example.test/items" :query {"api-version" "1"} :headers {}}
              {:method :get :url "https://example.test/items?skip=2" :query {"api-version" "1"} :headers {}}
              {:method :get :url "https://example.test/items?skip=3#f" :query {"api-version" "1"} :headers {}}]
             (mapv sent @transport)))))
  (testing "pages decode with the codec and expose the continuation"
    (let [transport (tt/test-transport
                     [(json-response {"nextLink" "https://example.test/items?skip=2" "value" ["a" "b"]})
                      (json-response {"value" ["c"]})])
          [p1 p2 :as pages] (az/pages (client @next-link-descriptor transport) {:op :list-items})]
      (is (= 2 (count pages)))
      (is (= {:items ["a" "b"] :continuation "https://example.test/items?skip=2"
              :body {:next-link "https://example.test/items?skip=2" :value ["a" "b"]}}
             p1))
      (is (= 200 (get-in (meta p1) [:cloazure/response :status])))
      (is (= {:items ["c"] :continuation nil :body {:value ["c"]}} p2))))
  (testing ":keys :wire applies to items and bodies"
    (let [transport (tt/test-transport [(json-response {"nextLink" nil "value" ["a"]})])
          [page] (az/pages (client @next-link-descriptor transport) {:op :list-items :opts {:keys :wire}})]
      (is (= {:items ["a"] :continuation nil :body {:value ["a"] :nextLink nil}} page))))
  (testing "next-link-op fetches later pages through the named operation"
    (let [transport (tt/test-transport
                     [(json-response {"nextLink" "https://example.test/items?skip=2" "value" ["a"]})
                      (json-response {"nextLink" "https://example.test/items?skip=3" "value" ["b"]})
                      (json-response {"nextLink" nil "value" ["c"]})])
          c (client @next-link-descriptor transport)]
      (is (= ["a" "b" "c"] (az/items c {:op :list-items-via-operation})))
      (is (= [{:method :get :url "https://example.test/items/explicit" :query {"api-version" "1"} :headers {}}
              {:method :get :url "https://example.test/items/next"
               :query {"api-version" "1" "nextLink" "https://example.test/items?skip=2"} :headers {}}
              {:method :get :url "https://example.test/items/next"
               :query {"api-version" "1" "nextLink" "https://example.test/items?skip=3"} :headers {}}]
             (mapv sent @transport))))))

(deftest continuation-fixture
  (let [auth {:credential (credential/key-credential "paging-test-key")}]
    (testing "header continuation token"
      (let [transport (tt/test-transport [(json-response {"value" [1 2]} {"x-ms-continuation" "page-2"})
                                          (json-response {"value" [3]})])
            c (client @continuation-descriptor transport auth)]
        (is (= [1 2 3] (az/items c {:op :list-items})))
        (is (= [{} {"x-ms-continuation" "page-2"}] (mapv (comp :headers sent) @transport)))))
    (testing "body continuation token into a query parameter, resumed from a token"
      (let [transport (tt/test-transport [(json-response {"@nextToken" "page-3" "value" [3]})
                                          (json-response {"value" [4]})])
            c (client @continuation-descriptor transport auth)
            pages (az/pages c {:op :list-body-items :continuation "page-2"})]
        (is (= [[3] [4]] (map :items pages)))
        (is (= {:next-token "page-3" :value [3]} (:body (first pages))))
        (is (= [{"pageToken" "page-2"} {"pageToken" "page-3"}] (mapv :query @transport)))))))

(deftest key-vault-golden
  (let [link "https://v.vault.azure.net/secrets?api-version=7.6&$skiptoken=x&maxresults=1"
        transport (tt/test-transport
                   [(json-response {"value" [{"id" "https://v.vault.azure.net/secrets/a"
                                              "attributes" {"enabled" true "created" 1767225600}}]
                                    "nextLink" link})
                    (json-response {"value" [] "nextLink" nil})])
        c (client @kv-golden transport {:endpoint "https://v.vault.azure.net" :credential fake-credential})
        items (az/items c {:op :get-secrets :request {:maxresults 1}})]
    (is (= [{:id "https://v.vault.azure.net/secrets/a"
             :attributes {:enabled true :created (Instant/ofEpochSecond 1767225600)}}]
           items))
    (is (= {"api-version" "7.6" "maxresults" "1"} (:query (first @transport))))
    (is (= {:url link :query {} :accept "application/json"}
           (let [r (second @transport)] {:url (:url r) :query (:query r) :accept (get-in r [:headers "accept"])})))))

(deftest storage-style-xml-paging
  (let [descriptor (load/from-file (io/file fixtures "storage-xml.json"))
        transport (tt/test-transport
                   [{:status 200 :headers {"content-type" "application/xml; charset=UTF-8"}
                     :body "<EnumerationResults><Items><Item>1</Item></Items><NextMarker>a&amp;b</NextMarker></EnumerationResults>"}
                    {:status 200 :headers {}
                     :body "<EnumerationResults><Items><Item>2</Item></Items><NextMarker/></EnumerationResults>"}])
        c (client descriptor transport {:credential fake-credential :api-version "override"})
        pages (vec (az/pages c {:op :list-items :opts {:keys :wire}}))]
    (is (= [[1] [2]] (mapv :items pages)))
    (is (= ["a&b" nil] (mapv :continuation pages)))
    (is (= [1] (get-in pages [0 :body :pageItems])))
    (is (= [{"comp" "list"} {"comp" "list" "marker" "a&b"}] (mapv :query @transport)))
    (is (= ["override" "override"] (mapv #(get-in % [:headers "x-ms-version"]) @transport)))))

(deftest raw-request-paging
  (let [transport (tt/test-transport
                   [(json-response {"value" [{"id" 1}] "nextLink" "https://management.azure.com/subscriptions?page=2"})
                    (json-response {"value" [{"id" 2}]})])
        c (az/client {:endpoint "https://management.azure.com" :api-version "2022-12-01"
                      :pipeline {:transport transport :retry false}})]
    (is (= [{"id" 1} {"id" 2}] (az/items c {:path "/subscriptions"})))
    (is (= [{"api-version" "2022-12-01"} {}] (mapv :query @transport)))))

(deftest async-pages
  (let [transport (tt/test-transport
                   [(json-response {"nextLink" "https://example.test/items?skip=1" "value" ["a"]})
                    (json-response {"value" ["b"]})])
        c (client @next-link-descriptor transport)
        p1 (.get ^CompletableFuture (az/page-async c {:op :list-items}) 10 TimeUnit/SECONDS)
        p2 (.get ^CompletableFuture (az/page-async c {:op :list-items :continuation (:continuation p1)})
                 10 TimeUnit/SECONDS)]
    (is (= [["a"] ["b"]] [(:items p1) (:items p2)]))
    (is (nil? (:continuation p2))))
  (testing "page-fn is an ADR 0017 page supplier honoring the request's cancel token"
    (let [transport (tt/test-transport [(json-response {"value" ["z"]}) (CompletableFuture.)])
          token (cancel/token)
          supply (az/page-fn (client @next-link-descriptor transport) {:op :list-items})
          page (.get ^CompletableFuture (supply {:continuation nil}) 10 TimeUnit/SECONDS)
          pending (supply {:continuation "https://example.test/x" :cloazure/ctx {:cancel token}})]
      (is (= {:items ["z"] :continuation nil} (select-keys page [:items :continuation])))
      (cancel/cancel! token)
      (is (= anomaly/interrupted
             (:cognitect.anomalies/category
              (failure #(future/deref-unwrapped pending))))))))

(deftest reducible-paging-stops-without-fetching-ahead
  (let [link "https://example.test/items?skip=1"
        transport (tt/test-transport [(json-response {"nextLink" link "value" []})
                                      (json-response {"nextLink" "https://example.test/items?skip=2"
                                                      "value" ["a" "b"]})])
        c (client @next-link-descriptor transport)]
    (is (= ["a"] (into [] (take 1) (az/items-reducible c {:op :list-items}))))
    (is (= ["https://example.test/items" link] (mapv :url @transport))))
  (let [transport (tt/test-transport [(json-response {"nextLink" "https://example.test/items?skip=1"
                                                      "value" ["a"]})])
        c (client @next-link-descriptor transport)]
    (is (= ["a"] (reduce (fn [_ page] (reduced (:items page))) nil
                         (az/pages-reducible c {:op :list-items}))))
    (is (= 1 (count @transport)))))

(deftest page-supplier-encodes-the-initial-request-once
  (let [encodes (atom 0)
        encode codec/encode-request
        link "https://example.test/items?skip=1"
        transport (tt/test-transport [(json-response {"nextLink" link "value" ["a"]})
                                      (json-response {"value" ["b"]})])
        c (client @next-link-descriptor transport)]
    (with-redefs [codec/encode-request (fn [& args] (swap! encodes inc) (apply encode args))]
      (let [supply (az/page-fn c {:op :list-items})
            page (future/deref-unwrapped (supply {}))]
        (is (= ["b"] (:items (future/deref-unwrapped (supply (select-keys page [:continuation]))))))
        (is (= 1 @encodes))))))

(deftest paging-errors
  (let [c (client @next-link-descriptor (tt/test-transport []))]
    (testing "a non-paging operation is incorrect"
      (is (= anomaly/incorrect (:cognitect.anomalies/category (failure #(az/pages c {:op :next-items}))))))
    (testing ":return and :throw? don't apply"
      (is (= anomaly/incorrect (:cognitect.anomalies/category
                                (failure #(az/pages c {:op :list-items :opts {:throw? false}}))))))
    (testing "a bad continuation is incorrect"
      (is (= anomaly/incorrect (:cognitect.anomalies/category
                                (failure #(az/pages c {:op :list-items :continuation 1}))))))
    (testing "page-async fails its future instead of throwing"
      (is (.isCompletedExceptionally ^CompletableFuture (az/page-async c {:op :nope})))))
  (testing "a service error mid-stream throws when realized and names the failed page"
    (let [transport (tt/test-transport
                     [(json-response {"nextLink" "https://example.test/items?skip=1" "value" ["a"]})
                      {:status 500 :headers {"content-type" "application/json"}
                       :body "{\"error\":{\"code\":\"Boom\",\"message\":\"boom\"}}"}])
          items (az/items (client @next-link-descriptor transport) {:op :list-items})
          data (failure #(doall items))]
      (is (= "Boom" (:error-code data)))
      (is (= "https://example.test/items?skip=1" (:cloazure.paging/continuation data))))))
