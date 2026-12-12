(ns cloazure.identity.java-live-test
  "Live W2.6 acceptance. Requires an existing Azure CLI login; never logs in."
  (:require [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.bearer-token :as bearer]
            [cloazure.http.jdk :as http]
            [cloazure.identity.java :as java]
            [clojure.test :refer [deftest is]])
  (:import (com.azure.identity AzureCliCredentialBuilder DefaultAzureCredentialBuilder)
           (java.io InputStream)
           (java.time Duration)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(defn- list-subscriptions [delegate]
  (let [send (pipeline/build-pipeline
              (pipeline/assemble
               {:auth {:name :auth
                       :policy (bearer/bearer-token-policy
                                (java/java-credential delegate)
                                {:scopes ["https://management.azure.com/.default"]})}}
               [])
              (http/http-client {:connect-timeout-ms 10000 :read-timeout-ms 30000}))
        response (future/deref-unwrapped
                  (.orTimeout ^CompletableFuture
                   (send {:method :get
                          :url "https://management.azure.com/subscriptions"
                          :query {"api-version" "2022-12-01"}
                          :cloazure/ctx {:timeout-ms 90000}})
                              100 TimeUnit/SECONDS))]
    (with-open [^InputStream _ (:body response)]
      (is (= 200 (:status response))))))

(deftest ^:live list-subscriptions-with-java-azure-cli
  (let [builder (doto (AzureCliCredentialBuilder.)
                  (.processTimeout (Duration/ofSeconds 20)))]
    (when-let [tenant (System/getenv "AZURE_TENANT_ID")]
      (.tenantId builder tenant))
    (list-subscriptions (.build builder))))

(deftest ^:live list-subscriptions-with-java-default-azure-credential
  (let [builder (doto (DefaultAzureCredentialBuilder.)
                  (.credentialProcessTimeout (Duration/ofSeconds 20)))]
    (when-let [tenant (System/getenv "AZURE_TENANT_ID")]
      (.tenantId builder tenant))
    (list-subscriptions (.build builder))))
