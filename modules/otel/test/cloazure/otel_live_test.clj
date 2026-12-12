(ns cloazure.otel-live-test
  "Live W6.2 acceptance: a Key Vault get-secret through a traced client
   produces an operation span and attempt span(s) with the vault's real
   server.address and status code. The vault comes from the client live
   test's provisioning (KEYVAULT_URL, or a dedicated vault deployed from
   services/keyvault-secrets/test-resources.bicep and deleted afterwards)."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.client-live-test]
            [cloazure.descriptor.load :as load]
            [cloazure.identity :as identity]
            [cloazure.otel :as otel])
  (:import (io.opentelemetry.api.common AttributeKey)
           (io.opentelemetry.api.trace SpanKind StatusCode)
           (io.opentelemetry.sdk OpenTelemetrySdk)
           (io.opentelemetry.sdk.testing.exporter InMemorySpanExporter)
           (io.opentelemetry.sdk.trace SdkTracerProvider)
           (io.opentelemetry.sdk.trace.data SpanData)
           (io.opentelemetry.sdk.trace.export SimpleSpanProcessor)
           (java.net URI)
           (java.util UUID)))

(set! *warn-on-reflection* true)

(defn- attr
  [^SpanData span k]
  (let [attrs (.getAttributes span)]
    (or (.get attrs (AttributeKey/stringKey k))
        (.get attrs (AttributeKey/longKey k)))))

(deftest ^:live key-vault-get-secret-spans
  (@#'cloazure.client-live-test/with-vault
   (fn [url]
     (let [exporter (InMemorySpanExporter/create)
           sdk (-> (OpenTelemetrySdk/builder)
                   (.setTracerProvider (-> (SdkTracerProvider/builder)
                                           (.addSpanProcessor (SimpleSpanProcessor/create exporter))
                                           (.build)))
                   (.build))
           client (az/client {:descriptor (load/from-file (io/file "emitter" "test" "goldens" "descriptors"
                                                                   "keyvault.secrets" "7.6.json"))
                              :endpoint url
                              :credential (identity/azure-cli-credential
                                           (if-let [tenant (System/getenv "AZURE_TENANT_ID")] {:tenant-id tenant} {}))
                              :pipeline {:tracing (otel/tracing {:open-telemetry sdk
                                                                 :namespace "Microsoft.KeyVault"})}
                              :opts {:timeout-ms 120000}})
           secret-name (str "cloazure-otel-" (subs (str (UUID/randomUUID)) 0 8))
           host (.getHost (URI. ^String url))]
       (try
         (az/invoke client {:op :set-secret :request {:secret-name secret-name :parameters {:value "v"}}})
         (.reset exporter)
         (is (= "v" (:value (az/invoke client {:op :get-secret :request {:secret-name secret-name}}))))
         (let [spans (vec (.getFinishedSpanItems exporter))
               ops (filterv #(= SpanKind/INTERNAL (.getKind ^SpanData %)) spans)
               attempts (filterv #(= SpanKind/CLIENT (.getKind ^SpanData %)) spans)
               ^SpanData op (first ops)
               ^SpanData last-attempt (peek attempts)]
           (testing "one operation span"
             (is (= 1 (count ops)))
             (is (= "key-vault-client.get-secret" (.getName op)))
             (is (= "Microsoft.KeyVault" (attr op "azure.resource_provider.namespace")))
             (is (string? (attr op "azure.client.request.id")))
             (is (= StatusCode/UNSET (.getStatusCode (.getStatus op)))))
           (testing "attempt spans under it with the real host and status"
             (is (<= 1 (count attempts)))
             (is (every? #(= (.getSpanId op) (.getParentSpanId ^SpanData %)) attempts))
             (is (every? #(= host (attr % "server.address")) attempts))
             (is (every? #(= 443 (attr % "server.port")) attempts))
             (is (every? #(= "GET" (attr % "http.request.method")) attempts))
             (is (= 200 (attr last-attempt "http.response.status_code")))
             (is (string? (attr last-attempt "azure.service.request.id")))
             (is (= (attr op "azure.client.request.id") (attr last-attempt "azure.client.request.id")))))
         (finally
           (when (System/getenv "KEYVAULT_URL")
             (try (az/invoke client {:op :delete-secret :request {:secret-name secret-name}})
                  (catch Exception _ nil)))))))))
