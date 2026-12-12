(ns cloazure.identity.default-live-test
  "Live acceptance for W2.5: default-credential lists ARM subscriptions through
   core's bearer-token policy. Off Azure, the IMDS probe fails and the chain
   falls back to the signed-in Azure CLI. Never prints tokens or identifiers;
   set AZURE_TENANT_ID in the environment only."
  (:require [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.bearer-token :as bearer]
            [cloazure.http.jdk :as jdk]
            [cloazure.identity :as id]
            [clojure.test :refer [deftest is]])
  (:import (java.io InputStream)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(deftest ^:live list-subscriptions-with-default-credential
  (let [credential (id/default-credential
                    (cond-> {:process-timeout-ms 30000}
                      (System/getenv "AZURE_TENANT_ID") (assoc :tenant-id (System/getenv "AZURE_TENANT_ID"))))
        send (pipeline/build-pipeline
              (pipeline/assemble {:auth {:name :auth
                                         :policy (bearer/bearer-token-policy
                                                  credential
                                                  {:scopes ["https://management.azure.com/.default"]})}}
                                 [])
              (jdk/http-client {:connect-timeout-ms 10000 :read-timeout-ms 30000}))
        response (future/deref-unwrapped
                  (.orTimeout ^CompletableFuture
                   (send {:method :get :url "https://management.azure.com/subscriptions"
                          :query {"api-version" "2022-12-01"}})
                              90 TimeUnit/SECONDS))]
    (with-open [^InputStream _ (:body response)]
      (is (= 200 (:status response))))))
