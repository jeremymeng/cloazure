(ns cloazure.core.errors-test
  (:require [cloazure.core.errors :as errors]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream FilterInputStream IOException InputStream)
           (java.nio.charset StandardCharsets)
           (java.util Locale Locale$Category)))

(set! *warn-on-reflection* true)

(defn- fixture-bytes ^bytes [name]
  (with-open [in (io/input-stream (io/resource (str "cloazure/core/errors_fixtures/" name)))]
    (.readAllBytes in)))

(defn- tracked-stream
  "An InputStream over bytes that records whether it was closed."
  [^bytes bytes closed]
  (proxy [FilterInputStream] [(ByteArrayInputStream. bytes)]
    (close [] (reset! closed true))))

(def ^:private json-headers {"content-type" "application/json; charset=utf-8"})

(deftest storage-xml-error
  (let [closed (atom false)
        wire "<Error><Code>BodyCode</Code><Message>Invalid &amp; missing</Message><AuthenticationErrorDetail>missing</AuthenticationErrorDetail><Detail><Value>one</Value><Value>two</Value></Detail></Error>"
        response {:status 403 :headers {"content-type" "application/xml; charset=utf-8"}
                  :body (tracked-stream (.getBytes wire StandardCharsets/UTF_8) closed)}
        data (ex-data (errors/response->ex-info (assoc-in response [:headers "x-ms-error-code"] "HeaderCode")))]
    (is @closed)
    (is (= "HeaderCode" (:error-code data)))
    (is (= "Invalid & missing" (:cognitect.anomalies/message data)))
    (is (= {:code "BodyCode" :message "Invalid & missing"
            :authentication-error-detail "missing" :detail {:value ["one" "two"]}}
           (:error data)))
    (is (= "BodyCode" (:error-code (ex-data (errors/response->ex-info (assoc response :body wire)))))))
  (let [^Throwable ex (errors/response->ex-info
                       {:status 400 :headers {"content-type" "application/xml" "x-ms-error-code" "InvalidXml"}
                        :body "<!DOCTYPE Error [<!ENTITY custom 'bad'>]><Error><Message>&custom;</Message></Error>"})]
    (is (= "InvalidXml" (:error-code (ex-data ex))))
    (is (nil? (:error (ex-data ex))))
    (is (= 1 (count (.getSuppressed ex))))))

;; Sources (see ADR 0007):
;;   kv-secret-not-found: Azure/azure-sdk-for-rust@2583f05
;;     sdk/keyvault/azure_security_keyvault_secrets/README.md
;;   kv-unauthorized: Azure/azure-cli@8d58500 keyvault recording
;;     test_keyvault_key.yaml (status, body and www-authenticate)
;;   appconfig-key-locked: Azure/azure-powershell@0d5a465 recording
;;     AzAppConfigurationLock.Recording.json (status, body, x-ms-request-id)
;;   appconfig-too-many-requests: MicrosoftDocs/azure-docs@0c6b14f
;;     articles/azure-app-configuration/rest-api-throttling.md
;;   arm-authentication-failed: unauthenticated GET
;;     https://management.azure.com/subscriptions?api-version=2022-12-01,
;;     captured 2026-12-11
;;   arm-nested-details: Azure/azure-sdk-for-python@5944f7d
;;     sdk/core/azure-mgmt-core/tests/test_mgmt_exceptions.py
;;   tables-odata-not-found: Azure Tables OData v3 error shape
;;     (TableServiceJsonError in Azure/azure-sdk-for-java@429ad86
;;     sdk/tables/azure-data-tables/swagger/README.md); values illustrative
(def ^:private fixtures
  [{:file "kv-secret-not-found.json"
    :status 404
    :headers (assoc json-headers
                    "x-ms-request-id" "1b1e4c7a-0000-4000-8000-000000000001"
                    "x-ms-client-request-id" "c1")
    :category :cognitect.anomalies/not-found
    :error-code "SecretNotFound"
    :message "A secret with (name/id) secret-name was not found in this key vault. If you recently deleted this secret you may be able to recover it using the correct recovery command. For help resolving this issue, please see https://go.microsoft.com/fwlink/?linkid=2125182"
    :request-id "1b1e4c7a-0000-4000-8000-000000000001"}
   {:file "kv-unauthorized.json"
    :status 401
    :headers (assoc json-headers
                    "www-authenticate" "Bearer authorization=\"https://login.microsoftonline.com/72f988bf-86f1-41af-91ab-2d7cd011db47\", resource=\"https://vault.azure.net\"")
    :category :cognitect.anomalies/forbidden
    :error-code "Unauthorized"
    :message "AKV10000: Request is missing a Bearer, PoP, or MTLS_POP token."
    :www-authenticate [{:scheme "Bearer"
                        :params {"authorization" "https://login.microsoftonline.com/72f988bf-86f1-41af-91ab-2d7cd011db47"
                                 "resource" "https://vault.azure.net"}}]}
   {:file "appconfig-key-locked.json"
    :status 409
    :headers {"content-type" "application/problem+json; charset=utf-8"
              "x-ms-request-id" "f7f588e0-f4fc-46f1-bdb0-7952a7d8197d"
              "x-ms-correlation-request-id" "f7f588e0-f4fc-46f1-bdb0-7952a7d8197d"}
    :category :cognitect.anomalies/conflict
    :message "Modifing key 'dogp' is not allowed: The key is read-only. To allow modification unlock it first."
    :request-id "f7f588e0-f4fc-46f1-bdb0-7952a7d8197d"
    :error {:type "https://azconfig.io/errors/key-locked"
            :title "Modifing key 'dogp' is not allowed"
            :name "dogp"
            :detail "The key is read-only. To allow modification unlock it first."
            :status 409}}
   {:file "appconfig-too-many-requests.json"
    :status 429
    :headers {"content-type" "application/problem+json; charset=utf-8" "retry-after-ms" "10"}
    :category :cognitect.anomalies/busy
    :message "Resource utilization has surpassed the assigned quota"}
   {:file "arm-authentication-failed.json"
    :status 401
    :headers (assoc json-headers
                    "www-authenticate" "Bearer authorization_uri=\"https://login.windows.net/\", error=\"invalid_token\", error_description=\"The authentication failed because of missing 'Authorization' header.\""
                    "x-ms-failure-cause" "gateway"
                    "x-ms-request-id" "9041ec7d-5a13-4003-b494-d179428fd82c")
    :category :cognitect.anomalies/forbidden
    :error-code "AuthenticationFailed"
    :message "Authentication failed. The 'Authorization' header is missing."
    :request-id "9041ec7d-5a13-4003-b494-d179428fd82c"
    :www-authenticate [{:scheme "Bearer"
                        :params {"authorization_uri" "https://login.windows.net/"
                                 "error" "invalid_token"
                                 "error_description" "The authentication failed because of missing 'Authorization' header."}}]}
   {:file "arm-nested-details.json"
    :status 400
    :headers json-headers
    :category :cognitect.anomalies/incorrect
    :error-code "BadArgument"
    :message "The provided database 'foo' has an invalid username."
    :error {:code "BadArgument"
            :message "The provided database 'foo' has an invalid username."
            :target "query"
            :details [{:code "301"
                       :target "$search"
                       :message "$search query option not supported"
                       :additional-info [{:type "PolicyViolation"
                                          :info {:policy-definition-display-name "Allowed locations"
                                                 :policy-assignment-parameters
                                                 {:list-of-allowed-locations {:value ["westus"]}}}}]}]
            :innererror {:custom-key "customValue"}
            :additional-info [{:type "SomeErrorType" :info {:custom-key "customValue"}}]}}
   {:file "tables-odata-not-found.json"
    :status 404
    :headers {"content-type" "application/json;odata=minimalmetadata;streaming=true;charset=utf-8"}
    :category :cognitect.anomalies/not-found
    :error-code "ResourceNotFound"
    :message "The specified resource does not exist.\nRequestId:00000000-0000-0000-0000-000000000000\nTime:2026-12-11T00:00:00.0000000Z"
    :error {:code "ResourceNotFound"
            :message {:lang "en-US"
                      :value "The specified resource does not exist.\nRequestId:00000000-0000-0000-0000-000000000000\nTime:2026-12-11T00:00:00.0000000Z"}}}])

(deftest service-error-fixtures
  (doseq [{:keys [file status headers category error-code message request-id error] :as fixture} fixtures]
    (testing file
      (let [bytes (fixture-bytes file)
            closed (atom false)
            response {:status status :headers headers :body (tracked-stream bytes closed)}
            ex (errors/response->ex-info response)
            data (ex-data ex)]
        (is (instance? ExceptionInfo ex))
        (is @closed "the body stream is closed")
        (is (= category (:cognitect.anomalies/category data)))
        (is (= message (:cognitect.anomalies/message data)))
        (is (= error-code (:error-code data)))
        (is (= request-id (:request-id data)))
        (is (= (:www-authenticate fixture) (:www-authenticate data)))
        (when error (is (= error (:error data))))
        (is (= status (:status data)))
        (is (= headers (:headers data)))
        (is (map? (:body data)) "the decoded body keeps wire names")
        (is (= (seq bytes) (seq (get-in data [:cloazure/response :body]))))
        (is (= (str "HTTP " status (when error-code (str " " error-code)) ": " message)
               (ex-message ex)))))))

(defn- ex-data-for
  ([status body] (ex-data-for status {} body))
  ([status headers body]
   (ex-data (errors/response->ex-info {:status status :headers headers :body body}))))

(deftest body-shapes
  (testing "An unwrapped error object (ARM deployments)"
    (let [data (ex-data-for 400 "{\"code\":\"InvalidTemplateDeployment\",\"message\":\"Failed.\",\"details\":[{\"code\":\"RequestDisallowedByPolicy\",\"target\":\"vm\"}]}")]
      (is (= "InvalidTemplateDeployment" (:error-code data)))
      (is (= "Failed." (:cognitect.anomalies/message data)))
      (is (= [{:code "RequestDisallowedByPolicy" :target "vm"}] (get-in data [:error :details])))))
  (testing "OAuth 2.0 errors"
    (let [data (ex-data-for 400 "{\"error\":\"invalid_client\",\"error_description\":\"AADSTS7000215: Invalid client secret.\",\"error_codes\":[7000215]}")]
      (is (= "invalid_client" (:error-code data)))
      (is (= "AADSTS7000215: Invalid client secret." (:cognitect.anomalies/message data)))
      (is (= [7000215] (get-in data [:error :error-codes])))))
  (testing "Problem details with only a title"
    (is (= "Bad" (:cognitect.anomalies/message (ex-data-for 400 "{\"type\":\"t\",\"title\":\"Bad\",\"status\":400}")))))
  (testing "JSON without an error shape keeps the body but sets no code"
    (let [data (ex-data-for 500 "{\"unexpected\":true}")]
      (is (= {"unexpected" true} (:body data)))
      (is (= errors/default-message (:cognitect.anomalies/message data)))
      (is (not (contains? data :error-code)))
      (is (not (contains? data :error))))))

(deftest non-json-and-empty-bodies
  (testing "Text and invalid JSON stay as text"
    (doseq [body ["<html><body>Bad Gateway</body></html>" "{not json" "upstream timeout"]]
      (let [data (ex-data-for 502 {"content-type" "text/html"} (.getBytes ^String body StandardCharsets/UTF_8))]
        (is (= body (:body data)))
        (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category data)))
        (is (= errors/default-message (:cognitect.anomalies/message data))))))
  (testing "Empty and blank bodies have no :body"
    (doseq [body [nil "" "  \n" (byte-array 0) (ByteArrayInputStream. (byte-array 0))]]
      (let [data (ex-data-for 404 body)]
        (is (not (contains? data :body)) (pr-str body))
        (is (= :cognitect.anomalies/not-found (:cognitect.anomalies/category data))))))
  (testing "The header code is used when the body has none (e.g. HEAD)"
    (let [ex (errors/response->ex-info {:status 404 :headers {"x-ms-error-code" "BlobNotFound"} :body nil})]
      (is (= "BlobNotFound" (:error-code (ex-data ex))))
      (is (= "HTTP 404 BlobNotFound: Service request failed." (ex-message ex)))))
  (testing "The content-type charset is honoured and a BOM is ignored"
    (let [body (.getBytes "\uFEFF{\"error\":{\"code\":\"C\",\"message\":\"caf\u00e9\"}}" StandardCharsets/UTF_16LE)
          data (ex-data-for 400 {"content-type" "application/json; charset=utf-16le"} body)]
      (is (= "caf\u00e9" (:cognitect.anomalies/message data)))))
  (testing "A body read failure is suppressed and leaves no body"
    (let [failing (proxy [InputStream] []
                    (read ([] (throw (IOException. "reset")))
                      ([_ _ _] (throw (IOException. "reset")))))
          ex (errors/response->ex-info {:status 500 :headers {} :body failing})]
      (is (not (contains? (ex-data ex) :body)))
      (is (= "reset" (ex-message (first (.getSuppressed ^Throwable ex))))))))

(deftest error-code-and-request-id
  (testing "x-ms-error-code wins over the body code; the body code stays in :error"
    (let [data (ex-data-for 404 {"x-ms-error-code" "HeaderCode"}
                            "{\"error\":{\"code\":\"BodyCode\",\"message\":\"m\"}}")]
      (is (= "HeaderCode" (:error-code data)))
      (is (= "BodyCode" (get-in data [:error :code])))))
  (testing "x-ms-request-id wins; x-ms-client-request-id is the fallback"
    (is (= "server" (:request-id (ex-data-for 500 {"x-ms-request-id" "server" "x-ms-client-request-id" "client"} nil))))
    (is (= "client" (:request-id (ex-data-for 500 {"x-ms-client-request-id" "client"} nil))))
    (is (not (contains? (ex-data-for 500 {} nil) :request-id))))
  (testing "Every status has a category"
    (is (= :cognitect.anomalies/unavailable (:cognitect.anomalies/category (ex-data-for 408 nil))))
    (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category (ex-data-for 200 nil))))
    (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category (ex-data-for 302 nil))))))

(deftest retry-skipped-annotation
  (let [response (with-meta {:status 503 :headers {} :body (ByteArrayInputStream. (byte-array 0))}
                   {:cloazure/retry-skipped :non-replayable-body})
        data (ex-data (errors/response->ex-info response))]
    (is (= :non-replayable-body (:cloazure/retry-skipped data)))
    (is (= :cognitect.anomalies/busy (:cognitect.anomalies/category data)))
    (is (= {:cloazure/retry-skipped :non-replayable-body} (meta (:cloazure/response data)))))
  (is (not (contains? (ex-data-for 503 nil) :cloazure/retry-skipped))))

(deftest locale-independent-auth-parameter-names
  (let [default (Locale/getDefault)
        display (Locale/getDefault Locale$Category/DISPLAY)
        format (Locale/getDefault Locale$Category/FORMAT)]
    (try
      (Locale/setDefault (Locale/forLanguageTag "tr-TR"))
      (is (= [{:scheme "Bearer" :params {"authorization" "example"}}]
             (errors/parse-www-authenticate "Bearer AUTHORIZATION=\"example\"")))
      (finally
        (Locale/setDefault default)
        (Locale/setDefault Locale$Category/DISPLAY display)
        (Locale/setDefault Locale$Category/FORMAT format)))))

(deftest www-authenticate-parsing
  (is (= [{:scheme "Basic" :params {"realm" "a \"quoted\" realm"}}
          {:scheme "Bearer" :params {"error" "invalid_token" "scope" "x y"}}
          {:scheme "Negotiate" :params {} :token68 "abc123=="}]
         (errors/parse-www-authenticate
          "Basic realm=\"a \\\"quoted\\\" realm\", Bearer Error=invalid_token, scope=\"x y\", Negotiate abc123==")))
  (is (= [{:scheme "HMAC-SHA256" :params {}}
          {:scheme "Bearer" :params {"error" "invalid_token" "error_description" "expired"}}]
         (errors/parse-www-authenticate
          "HMAC-SHA256, Bearer error=\"invalid_token\", error_description=\"expired\"")))
  (is (nil? (errors/parse-www-authenticate nil)))
  (is (nil? (errors/parse-www-authenticate "  ")))
  (is (nil? (errors/parse-www-authenticate "=broken"))))
