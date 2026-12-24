(ns cloazure.test-proxy-integration-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.serde.json :as json]
            [cloazure.http.jdk :as jdk]
            [cloazure.test :as sut])
  (:import (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
           (java.net InetSocketAddress URLEncoder)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(defn- remove-tree! [^java.io.File directory]
  (doseq [^java.io.File file (reverse (file-seq directory))]
    (Files/delete (.toPath file))))

(defn- send! [session request]
  (let [send (pipeline/build-pipeline [(sut/policy-entry session)] (jdk/http-client))
        response (.join ^CompletableFuture (send request))]
    (update response :body json/decode)))

(defn- operation-location [entry]
  (some (fn [[k v]] (when (= "operation-location" (str/lower-case k)) v)) (get entry "ResponseHeaders")))

(defn- allow-only [json-path pattern]
  (sut/body-key-sanitizer {:json-path json-path :regex (sut/allow-only-regex pattern)}))

(deftest ^:integration proxy-with-open-stops-owned-process
  (let [directory (.toFile (Files/createTempDirectory "cloazure-proxy-" (make-array FileAttribute 0)))]
    (try
      (let [^Process process (with-open [^java.io.Closeable proxy
                                         (sut/start-proxy! {:storage-root (.getAbsolutePath directory)})]
                               (is (.isAlive ^Process (:process proxy)))
                               (:process proxy))]
        (is (not (.isAlive process))))
      (finally (remove-tree! directory)))))

(deftest ^:integration record-sanitize-and-replay-with-upstream-offline
  (let [directory (.toFile (Files/createTempDirectory "cloazure-proxy-" (make-array FileAttribute 0)))
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        proxy-process (atom nil)
        requests (atom [])
        subscription "01234567-89ab-cdef-0123-456789abcdef"
        vault "private-test-vault"
        opaque "opaque+secret/with=\"quotes\""
        response-secret "response-secret-do-not-record"
        request-secret "request-secret-do-not-record"
        request {:method :post
                 :url (str "http://127.0.0.1:" (.getPort (.getAddress server))
                           "/subscriptions/" subscription "/secrets/demo?token=query-token-private")
                 :query {"api-version" "7.4" "extra" opaque}
                 :headers {"content-type" "application/json"
                           "authorization" "Bearer authorization-token-private"
                           "cookie" "session=cookie-private"
                           "x-resource" (str "https://" vault ".vault.azure.net/" subscription)
                           "x-opaque" opaque}
                 :body (json/encode-string {"value" request-secret "access_token" "body-token-private"
                                            "nested" {"password" "nested-password-private"}
                                            "opaque" opaque})}]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (let [^HttpExchange exchange exchange
                              body (json/decode (.getRequestBody exchange))
                              response (json/encode {"value" response-secret
                                                     "id" "https://private-test-vault.vault.azure.net/secrets/pilot-sample"
                                                     "key" "pilot/sample"
                                                     "name" "pilot-sample"
                                                     "etag" "opaque_etag-1"
                                                     "nested" {"id" "unrelated-sensitive-id"
                                                               "name" "unrelated-sensitive-name"
                                                               "etag" "not an etag"
                                                               "value" "nested-value-private"}
                                                     "checks" [{"value" true} {"value" false}
                                                               {"value" "true"}]
                                                     "uri" (str "https://" vault ".vault.azure.net/" subscription)
                                                     "vaultName" "bare-vault-name-private"
                                                     "access_token" "response-token-private"
                                                     "opaque" opaque "ok" true})]
                          (swap! requests conj {:body body :uri (str (.getRequestURI exchange))
                                                :authorization (.getFirst (.getRequestHeaders exchange) "authorization")})
                          (.set (.getResponseHeaders exchange) "content-type" "application/json")
                          (.add (.getResponseHeaders exchange) "set-cookie" "a=response-cookie-private")
                          (.add (.getResponseHeaders exchange) "set-cookie" "b=second-cookie-private")
                          (.set (.getResponseHeaders exchange) "location"
                                (str "https://" vault ".vault.azure.net/subscriptions/" subscription))
                          (.set (.getResponseHeaders exchange) "operation-location"
                                (if (str/includes? (str (.getRequestURI exchange)) "app-config")
                                  "https://private-store.azconfig.io/operations?snapshot=pilot-sample&api-version=2026-04-01"
                                  "https://private-store.azconfig.io/operations?snapshot=private-name"))
                          (.sendResponseHeaders exchange 200 (alength response))
                          (with-open [out (.getResponseBody exchange)] (.write out response))))))
    (.start server)
    (try
      (sut/call-with-proxy
       {:mode :record :storage-root (.getAbsolutePath directory)}
       (fn [proxy]
         (reset! proxy-process (:process proxy))
         (let [opts {:recording-file "roundtrip.json" :secrets [opaque]}]
           (sut/call-with-recording
            proxy (assoc opts :mode :record :recording-file "key-vault.json"
                         :sanitizers
                         [(allow-only "$..id" (str "https://sanitized-vault\\.vault\\.azure\\.net(?::443)?"
                                                   "/secrets/pilot-[a-z0-9-]+(?:/[a-f0-9]{32})?"))]
                         :remove-sanitizers ["AZSDK3430"])
            #(send! % request))
           (let [body (get-in (json/decode (slurp (io/file directory "key-vault.json")))
                              ["Entries" 0 "ResponseBody"])]
             (is (= "https://sanitized-vault.vault.azure.net/secrets/pilot-sample" (get body "id")))
             (is (= "Sanitized" (get-in body ["nested" "id"])))
             (is (= "Sanitized" (get body "value")))
             (is (= "Sanitized" (get-in body ["nested" "value"])))
             (is (= [true false "Sanitized"] (mapv #(get % "value") (get body "checks")))))
           (sut/call-with-recording
            proxy (assoc opts :mode :record :recording-file "app-config.json"
                         :sanitizers
                         [(allow-only "$.key" "pilot/[a-z0-9/-]+")
                          (allow-only "$..name" "pilot[a-z0-9/-]*")
                          (allow-only "$..etag" "[A-Za-z0-9_-]{1,64}")
                          (sut/header-regex-sanitizer
                           {:key "Operation-Location"
                            :regex (sut/allow-only-regex
                                    "https://private-store\\.azconfig\\.io/operations\\?snapshot=pilot-[a-z0-9-]+&api-version=[a-z0-9-]+")})]
                         :remove-sanitizers ["AZSDK2030" "AZSDK3447" "AZSDK3490" "AZSDK3493"])
            #(send! % (update request :url str/replace "/secrets/demo" "/app-config/demo")))
           (let [entry (get-in (json/decode (slurp (io/file directory "app-config.json"))) ["Entries" 0])
                 body (get entry "ResponseBody")]
             (is (= ["pilot/sample" "pilot-sample" "opaque_etag-1"] (mapv #(get body %) ["key" "name" "etag"])))
             (is (= {"id" "Sanitized" "name" "Sanitized" "etag" "Sanitized" "value" "Sanitized"}
                    (get body "nested")))
             (is (= "Sanitized" (get body "value")))
             (is (= "https://private-store.azconfig.io/operations?snapshot=pilot-sample&api-version=2026-04-01"
                    (operation-location entry))))
           (with-open [^java.io.Closeable session (sut/start-recording! proxy (assoc opts :mode :record))]
             (let [response (send! session request)]
               (is (= 200 (:status response)))
               (is (= response-secret (get-in response [:body "value"])))
               (is (= opaque (get-in response [:body "opaque"])))))
           (is (= request-secret (get-in @requests [0 :body "value"])))
           (is (= opaque (get-in @requests [0 :body "opaque"])))
           (is (= "Bearer authorization-token-private" (:authorization (first @requests))))
           (is (str/includes? (:uri (first @requests)) "token=query-token-private"))
           (.stop server 0)
           (let [recording (slurp (io/file directory "roundtrip.json"))
                 entry (get-in (json/decode recording) ["Entries" 0])]
             (is (= 1 (count (get (json/decode recording) "Entries"))))
             (is (= ["Sanitized" "Sanitized" "Sanitized"]
                    (mapv #(get-in entry ["ResponseBody" %]) ["id" "key" "name"]))
                 "Ordinary sessions still apply the central ID, key and name sanitizers")
             (is (= "https://example.com" (operation-location entry))
                 "Ordinary sessions still apply the central Operation-Location sanitizer")
             (doseq [sensitive [subscription vault opaque
                                (URLEncoder/encode opaque "UTF-8")
                                request-secret response-secret
                                "authorization-token-private" "query-token-private"
                                "cookie-private" "response-cookie-private" "second-cookie-private"
                                "body-token-private" "response-token-private" "nested-password-private"
                                "bare-vault-name-private"]]
               (is (not (str/includes? recording sensitive))
                   "Synthetic sensitive value must not occur in the persisted recording")))
           (is (thrown-with-msg?
                Exception #"/Admin/AddSanitizers failed"
                (sut/start-recording!
                 proxy {:mode :record :recording-file "unsafe-setup.json"
                        :sanitizers [{:Name "NotARealSanitizer" :Body {}}]})))
           (is (not (.exists (io/file directory "unsafe-setup.json")))
               "Sanitizer setup failure must discard the session")
           (sut/call-with-recording
            proxy (assoc opts :mode :playback)
            (fn [session]
              (let [response (send! session request)]
                (is (= 200 (:status response)))
                (is (true? (get-in response [:body "ok"])))
                (is (= "Sanitized" (get-in response [:body "value"])))
                (is (= "Sanitized" (get-in response [:body "opaque"])))
                (is (= (str "https://sanitized-vault.vault.azure.net/"
                            "00000000-0000-0000-0000-000000000000")
                       (get-in response [:body "uri"]))))))
           (is (= 3 (count @requests)) "Playback must not contact the stopped upstream")
           (let [failed-opts {:mode :record :recording-file "discarded.json"}]
             (is (thrown-with-msg?
                  Exception #"test failure"
                  (sut/call-with-recording proxy failed-opts
                                           (fn [_] (throw (ex-info "test failure" {}))))))
             (is (not (.exists (io/file directory "discarded.json"))))))))
      (is (not (.isAlive ^Process @proxy-process)) "Fixture must stop its owned proxy")
      (finally
        (.stop server 0)
        (remove-tree! directory)))))
