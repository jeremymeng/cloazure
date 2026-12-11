(ns cloazure.core.policies.bearer-token-live-test
  "Live acceptance for W2.1 (docs/plan.md): list subscriptions through the
   bearer-token policy with the W2.2 Azure CLI credential. Pending (reported,
   not run) until W2.2 adds cloazure.identity.cli; W2.2 should adjust the
   constructor name below if it differs."
  (:require [cloazure.core.future :as future]
            [cloazure.core.pipeline :as pipeline]
            [cloazure.core.policies.bearer-token :as bearer]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]])
  (:import (java.io InputStream)
           (java.util.concurrent CompletableFuture TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private w2-2-missing?
  (nil? (io/resource "cloazure/identity/cli.clj")))

(deftest ^{:live true :kaocha/pending w2-2-missing?} list-subscriptions-with-azure-cli-credential
  (let [azure-cli-credential (requiring-resolve 'cloazure.identity.cli/azure-cli-credential)
        http-client (requiring-resolve 'cloazure.http.jdk/http-client)
        send (pipeline/build-pipeline
              (pipeline/assemble {:auth {:name :auth
                                         :policy (bearer/bearer-token-policy
                                                  (azure-cli-credential)
                                                  {:scopes ["https://management.azure.com/.default"]})}}
                                 [])
              (http-client {:connect-timeout-ms 10000 :read-timeout-ms 30000}))
        response (future/deref-unwrapped
                  (.orTimeout ^CompletableFuture
                   (send {:method :get :url "https://management.azure.com/subscriptions"
                          :query {"api-version" "2022-12-01"}})
                              60 TimeUnit/SECONDS))]
    (with-open [^InputStream _ (:body response)]
      (is (= 200 (:status response))))))
