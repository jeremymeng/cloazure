(ns cloazure.identity.default-test
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.core.test-transport :as transport]
            [cloazure.identity :as id]
            [cloazure.identity.chained :as chained]
            [cloazure.identity.default :as default]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(def ^:private request {:scopes ["https://management.azure.com/.default"]})

(def ^:private mi-token
  {:status 200 :body (json/encode {"access_token" "mi-token" "expires_on" "4102444800"})})

(def ^:private az-ok {:exit 0 :err "" :out (json/encode-string {"accessToken" "az-token" "expires_on" 4102444800})})
(def ^:private azd-ok {:exit 0 :err "" :out (json/encode-string {"token" "azd-token" "expiresOn" "2099-01-01T00:00:00Z"})})
(def ^:private signed-out {:exit 1 :out "" :err "Please run 'az login' to setup account."})
(def ^:private no-probe-response (ex-info "connect timed out" {:cognitect.anomalies/category anomaly/unavailable}))

(defn- setup
  "Returns [credential log http]. log records :managed-identity requests and
   :azure-cli / :azure-developer-cli process runs in call order."
  [{:keys [env http-script az azd options]}]
  (let [log (atom [])
        http (transport/test-transport
              (map (fn [step] (fn [req] (swap! log conj [:managed-identity req]) step)) http-script))
        runner (fn [{:keys [command] :as call}]
                 (let [tool (if (some #{"azd"} command) :azure-developer-cli :azure-cli)]
                   (swap! log conj [tool call])
                   (future/completed (if (= tool :azure-cli) az azd))))]
    [(default/default-credential (merge {:environment (or env {}) :http-client http
                                         :process-runner runner}
                                        options))
     log
     http]))

(defn- result [pending] (future/deref-unwrapped (future/timeout pending 15000)))

(defn- error [pending]
  (try (result pending) nil (catch ExceptionInfo e e)))

(defn- order [log] (mapv first @log))

(deftest default-chain-order
  (testing "no IMDS response and a signed-out az fall through to azd"
    (let [[cred log] (setup {:http-script [no-probe-response] :az signed-out :azd azd-ok})]
      (is (= "azd-token" (:token (result (credential/get-token cred request)))))
      (is (= [:managed-identity :azure-cli :azure-developer-cli] (order log)))
      (is (= {} (:headers (second (first @log)))) "the managed identity request is the probe")))
  (testing "Azure CLI is used when managed identity is unavailable"
    (let [[cred log] (setup {:http-script [no-probe-response] :az az-ok})]
      (is (= "az-token" (:token (result (credential/get-token cred request)))))
      (is (= [:managed-identity :azure-cli] (order log)))))
  (testing "a reachable IMDS without an assigned identity continues"
    (let [[cred log] (setup {:http-script [{:status 400} {:status 400}] :az az-ok})]
      (is (= "az-token" (:token (result (credential/get-token cred request)))))
      (is (= [:managed-identity :managed-identity :azure-cli] (order log)))))
  (testing "managed identity wins when available, and is remembered; IMDS is probed once"
    (let [[cred log] (setup {:http-script [{:status 400} mi-token mi-token] :az az-ok})]
      (is (= "mi-token" (:token (result (credential/get-token cred request)))))
      (is (= "mi-token" (:token (result (credential/get-token cred request)))))
      (is (= (repeat 3 :managed-identity) (order log)))
      (is (= [{} {"metadata" "true"} {"metadata" "true"}] (mapv (comp :headers second) @log))))))

(deftest developer-cli-failures-continue
  (let [[cred log] (setup {:http-script [no-probe-response]
                           :az {:exit 1 :out "" :err "AADSTS50076 fake-secret"}
                           :azd azd-ok})]
    (is (= "azd-token" (:token (result (credential/get-token cred request)))))
    (is (= [:managed-identity :azure-cli :azure-developer-cli] (order log)))))

(deftest sticky-developer-credential
  (let [[cred log] (setup {:http-script [no-probe-response] :az az-ok})]
    (dotimes [_ 3] (result (credential/get-token cred request)))
    (is (= [:managed-identity :azure-cli :azure-cli :azure-cli] (order log)))))

(deftest managed-identity-failures-stop
  (let [[cred log] (setup {:http-script [{:status 400} {:status 403}] :az az-ok})
        e (error (credential/get-token cred request))]
    (is (= anomaly/forbidden (:cognitect.anomalies/category (ex-data e))))
    (is (= 403 (:status (ex-data e))))
    (is (= [:managed-identity :managed-identity] (order log)))
    (is (= ["workload-identity" "managed-identity"]
           (mapv :credential (:cloazure/credential-errors (ex-data e)))))))

(deftest unsupported-requests-reach-developer-credentials
  (let [[cred log] (setup {:http-script [] :az az-ok :azd azd-ok})
        token (result (credential/get-token cred (assoc request :claims "{\"access_token\":{}}")))]
    (is (= "azd-token" (:token token)))
    (is (= [:azure-developer-cli] (order log)) "MI and az reject claims before any I/O")))

(deftest exhausted-chain-aggregates-every-credential
  (let [[cred _] (setup {:http-script [no-probe-response] :az signed-out
                         :azd {:exit 1 :out "" :err "{\"error\":\"not logged in, run azd auth login\"}"}})
        e (error (credential/get-token cred request))
        data (ex-data e)]
    (is (chained/credential-unavailable? e))
    (is (= ["workload-identity" "managed-identity" "azure-cli" "azure-developer-cli"]
           (mapv :credential (:cloazure/credential-errors data))))
    (is (str/starts-with? (ex-message e) "default-credential failed: no credential was available."))
    (is (str/includes? (ex-message e) "azure-cli: Azure CLI is not signed in"))
    (is (not (str/includes? (pr-str (Throwable->map e)) "fake-secret")))))

(deftest workload-identity-guard
  (let [env {"AZURE_FEDERATED_TOKEN_FILE" "/var/run/secrets/azure/tokens/azure-identity-token"
             "AZURE_CLIENT_ID" "00000000-0000-0000-0000-000000000000"}
        [cred log http] (setup {:env env :http-script [mi-token] :az az-ok :azd azd-ok})
        e (error (credential/get-token cred request))
        data (ex-data e)]
    (testing "stops before managed identity could return the node's identity"
      (is (= anomaly/unsupported (:cognitect.anomalies/category data)))
      (is (not (chained/credential-unavailable? e)))
      (is (empty? @log))
      (is (empty? @http)))
    (is (str/includes? (ex-message e) "AZURE_FEDERATED_TOKEN_FILE is set"))
    (is (not (str/includes? (ex-message e) "/var/run")))
    (is (= ["workload-identity"] (mapv :credential (:cloazure/credential-errors data)))))
  (testing "blank values are not configured"
    (let [[cred _] (setup {:env {"AZURE_FEDERATED_TOKEN_FILE" " "} :http-script [no-probe-response] :az az-ok})]
      (is (= "az-token" (:token (result (credential/get-token cred request))))))))

(deftest managed-identity-options
  (testing "AZURE_CLIENT_ID selects a user-assigned identity"
    (let [[cred log] (setup {:env {"AZURE_CLIENT_ID" "client"} :http-script [{:status 400} mi-token]})]
      (result (credential/get-token cred request))
      (is (= "client" (get-in (second (second @log)) [:query "client_id"])))))
  (testing "an explicit selector wins over AZURE_CLIENT_ID"
    (let [[cred log] (setup {:env {"AZURE_CLIENT_ID" "client"} :http-script [{:status 400} mi-token]
                             :options {:managed-identity {:object-id "object"}}})]
      (result (credential/get-token cred request))
      (is (= {"object_id" "object"} (select-keys (:query (second (second @log))) ["object_id" "client_id"])))))
  (testing "an incomplete managed identity environment is unavailable, not fatal"
    (let [[cred log] (setup {:env {"IDENTITY_HEADER" "secret"} :az az-ok})]
      (is (= "az-token" (:token (result (credential/get-token cred request)))))
      (is (= [:azure-cli] (order log)))))
  (testing "invalid options fail at construction"
    (doseq [options [{:managed-identity {:client-id "a" :object-id "b"}}
                     {:managed-identity "x"} {:environment "x"} {:tenant-id "-bad"}]]
      (is (thrown? ExceptionInfo (default/default-credential (merge {:environment {}} options)))))
    (is (thrown? ExceptionInfo (default/default-credential :x)))))

(deftest facade
  (is (= "#<default-credential>" (str (id/default-credential {:environment {}}))))
  (is (= "#<chained-credential>" (str (id/chained-credential [(id/azure-cli-credential)]))))
  (is (true? (id/credential-unavailable? (chained/unavailable "x")))))
