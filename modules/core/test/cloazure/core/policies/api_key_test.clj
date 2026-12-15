(ns cloazure.core.policies.api-key-test
  (:refer-clojure :exclude [await])
  (:require [cloazure.core.credential :as credential]
            [cloazure.core.errors :as errors]
            [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.api-key :as api-key]
            [cloazure.core.policies.logging :as logging]
            [cloazure.core.policies.redirect :as redirect]
            [cloazure.core.protocols :as protocols]
            [cloazure.core.test-transport :as transport]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.tools.logging :as log]
            [clojure.tools.logging.test :as log-test])
  (:import (clojure.lang ExceptionInfo)
           (java.io IOException)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private request {:method :post :url "https://cs.example.test/contentsafety/text:analyze"})

(defn- await [^CompletableFuture stage]
  (future/deref-unwrapped (.orTimeout stage 5 TimeUnit/SECONDS)))

(defn- error-of [stage]
  (try (await stage) nil (catch ExceptionInfo error error)))

(defn- category [error]
  (:cognitect.anomalies/category (ex-data error)))

(defn- send-fn
  ([key stub] (send-fn key stub {}))
  ([key stub {:keys [redirect? logging?] :as options}]
   (pipeline/build-pipeline
    (pipeline/assemble (cond-> {:auth {:name :auth
                                       :policy (api-key/api-key-policy
                                                key (merge {:header "Ocp-Apim-Subscription-Key"}
                                                           (dissoc options :redirect? :logging?)))}}
                         redirect? (assoc :redirect {:name :redirect :policy (redirect/redirect-policy)})
                         logging? (assoc :logging {:name :logging :policy (logging/logging-policy)}))
                       [])
    stub)))

(defn- keys-sent [stub]
  (mapv #(get-in % [:headers "ocp-apim-subscription-key"]) @stub))

(deftest sets-the-named-header-and-follows-rotation
  (let [key (credential/key-credential "first-key")
        stub (transport/test-transport [{:status 200} {:status 200}])
        send (send-fn key stub)]
    (await (send (assoc request :headers {"ocp-apim-subscription-key" "caller-value"})))
    (is (identical? key (credential/update-key! key "second-key")))
    (await (send request))
    (is (= ["first-key" "second-key"] (keys-sent stub)))
    (is (not (str/includes? (pr-str key) "second-key")))
    (is (not (str/includes? (str key) "second-key")))))

(deftest https-is-required-unless-opted-in
  (let [http-request (assoc request :url "http://localhost:5000/x")]
    (doseq [options [{} {:insecure-allow-credential-with-http? false}]]
      (let [stub (transport/test-transport [{:status 200}])]
        (is (= :cognitect.anomalies/incorrect
               (category (error-of ((send-fn (credential/key-credential "k") stub options) http-request)))))
        (is (empty? @stub))))
    (let [stub (transport/test-transport [{:status 200}])]
      (is (= 200 (:status (await ((send-fn (credential/key-credential "k") stub
                                           {:insecure-allow-credential-with-http? true})
                                  http-request)))))
      (is (= ["k"] (keys-sent stub))))
    (let [stub (transport/test-transport [{:status 200}])]
      (is (= :cognitect.anomalies/incorrect
             (category (error-of ((send-fn (credential/key-credential "k") stub
                                           {:insecure-allow-credential-with-http? true})
                                  (assoc request :url "ftp://cs.example.test/x"))))))
      (is (empty? @stub)))))

(deftest cross-origin-redirects-never-get-the-key
  (testing "through the redirect policy"
    (let [stub (transport/test-transport [{:status 307 :headers {"location" "/same"}}
                                          {:status 307 :headers {"location" "https://other.example.test/x"}}
                                          {:status 200}])]
      (await ((send-fn (credential/key-credential "k") stub {:redirect? true}) request))
      (is (= ["k" "k" nil] (keys-sent stub)))))
  (testing "a chain keeps the original origin without a pipeline cancel token"
    (let [stub (transport/test-transport [{:status 307 :headers {"location" "https://other.example.test/x"}}
                                          {:status 307 :headers {"location" "/same-foreign-origin"}}
                                          {:status 307 :headers {"location" "https://cs.example.test:443/back"}}
                                          {:status 200}])
          auth (api-key/api-key-policy (credential/key-credential "k") {:header "Ocp-Apim-Subscription-Key"})
          send ((redirect/redirect-policy) (auth #(protocols/send! stub %)))]
      (await (send request))
      (is (= ["k" nil nil "k"] (keys-sent stub))))))

(deftest the-key-is-redacted-from-logs
  (let [entries (log-test/atomic-log log-test/->LogEntry)
        stub (transport/test-transport [{:status 200}])]
    (with-redefs [log/*logger-factory* (log-test/logger-factory entries (constantly true))]
      (await ((send-fn (credential/key-credential "log-secret-key") stub {:logging? true}) request)))
    (let [logged (str/join "\n" (map :message (log-test/entries entries)))]
      (is (str/includes? logged "\"ocp-apim-subscription-key\" \"REDACTED\""))
      (is (not (str/includes? logged "log-secret-key"))))))

(deftest the-key-never-appears-in-errors
  (testing "transport failures are rebuilt without the key or the authenticated request"
    (let [send (send-fn (credential/key-credential "error-secret-key")
                        (fn [req] (future/failed (ex-info "failed with error-secret-key"
                                                          {:cognitect.anomalies/category :cognitect.anomalies/unavailable
                                                           :request req}))))
          error (error-of (send request))]
      (is (= :cognitect.anomalies/unavailable (category error)))
      (is (= "failed with REDACTED" (ex-message error)))
      (is (not (str/includes? (pr-str (ex-data error)) "error-secret-key")))
      (is (nil? (ex-cause error)))))
  (testing "raw transport exceptions keep a category"
    (let [send (send-fn (credential/key-credential "io-secret-key")
                        (fn [_] (future/failed (IOException. "io-secret-key reset"))))]
      (is (= :cognitect.anomalies/unavailable (category (error-of (send request)))))))
  (testing "service errors echoing the key and responses carrying the request"
    (let [key (credential/key-credential "echo-secret-key")
          send (send-fn key (fn [req]
                              (future/completed {:status 401
                                                 :headers {"content-type" "application/json"
                                                           "x-echo" "echo-secret-key"}
                                                 :body "{\"error\":{\"code\":\"Denied\",\"message\":\"bad key echo-secret-key\"}}"
                                                 :request req})))
          response (await (send request))
          error (errors/response->ex-info response)]
      (is (nil? (get-in response [:request :headers "ocp-apim-subscription-key"])))
      (is (= "REDACTED" (get-in response [:headers "x-echo"])))
      (is (= "HTTP 401 Denied: bad key REDACTED" (ex-message error)))
      (is (not (str/includes? (pr-str (ex-data error)) "echo-secret-key")))
      (is (not (str/includes? (String. ^bytes (get-in (ex-data error) [:cloazure/response :body]))
                              "echo-secret-key"))))))

(deftest invalid-options-are-incorrect
  (doseq [[key options] [["plain-string" {:header "x-api-key"}]
                         [(credential/key-credential "k") {}]
                         [(credential/key-credential "k") {:header "bad header"}]
                         [(credential/key-credential "k") {:header "x-api-key"
                                                           :insecure-allow-credential-with-http? "yes"}]]]
    (is (thrown? ExceptionInfo (api-key/api-key-policy key options))))
  (doseq [bad [nil "" "has space" "line\nbreak"]]
    (is (thrown? ExceptionInfo (credential/key-credential bad)))
    (is (thrown? ExceptionInfo (credential/update-key! (credential/key-credential "k") bad)))))

(deftest rotation-requires-a-key-credential
  (doseq [invalid [nil "raw-key" {}]]
    (let [error (try (credential/update-key! invalid "new-secret")
                     (catch ExceptionInfo error error))]
      (is (= {:cognitect.anomalies/category :cognitect.anomalies/incorrect
              :cognitect.anomalies/message "Expected a KeyCredential"}
             (ex-data error))))))
