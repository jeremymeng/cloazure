(ns cloazure.client.defservice-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.client.defservice :as defservice]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.test-transport :as tt]
            [cloazure.descriptor.load :as load]
            [malli.core :as m])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)
           (java.time Instant)))

(set! *warn-on-reflection* true)

(def ^:private kv-mini
  (delay (load/from-file (io/file "spec" "descriptor" "fixtures" "kv-secrets-mini.json"))))

(def ^:private fake-credential
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "fake-token" :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- ok
  [json]
  {:status 200 :headers {"content-type" "application/json"}
   :body (ByteArrayInputStream. (.getBytes ^String json StandardCharsets/UTF_8))})

(defn- kv-client
  ([transport] (kv-client transport {}))
  ([transport options]
   (az/client (merge {:descriptor @kv-mini
                      :endpoint "https://myvault.vault.azure.net"
                      :credential fake-credential
                      :pipeline {:transport transport :retry false}}
                     options))))

(defn- category
  [f]
  (try (f) nil (catch ExceptionInfo e (:cognitect.anomalies/category (ex-data e)))))

(defn- failure-data
  [f]
  (try (f) nil (catch ExceptionInfo e (ex-data e))))

(defmacro ^:private with-ns
  "Runs body with ns-sym removed before and after."
  [ns-sym & body]
  `(try (remove-ns ~ns-sym) ~@body (finally (remove-ns ~ns-sym))))

(defn- op-var
  [ns-sym op]
  (ns-resolve ns-sym (symbol (name op))))

(deftest sub-client
  (let [transport (tt/test-transport [(ok "{\"value\":\"v\"}")])
        root (kv-client transport)
        sub (az/sub-client root :deleted-secrets)]
    (is (= [:deleted-secrets] (az/sub-clients root)))
    (is (= [] (az/sub-clients sub)))
    (is (= [:get-deleted-secret] (az/ops sub)))
    (is (= :deleted-secrets (:client-name sub)))
    (is (= (az/ops sub) (az/ops (az/sub-client root "deleted-secrets"))))
    (is (= (az/ops root) (az/ops (az/sub-client root :secret-client))) "the client itself")
    (is (= (:pipeline root) (:pipeline sub)))
    (is (= {:value "v"} (az/invoke sub {:op :get-deleted-secret :request {:secret-name "a"}})))
    (is (= "https://myvault.vault.azure.net/deletedsecrets/a" (:url (first @transport))))
    (is (= "7.5" (get-in (first @transport) [:query "api-version"])) "keeps the root's client params")
    (is (= anomaly/incorrect (category #(az/invoke sub {:op :get-secret :request {:secret-name "a"}}))))
    (testing "only the client itself and its descendants"
      (is (= anomaly/incorrect (category #(az/sub-client sub :secret-client))))
      (is (= anomaly/incorrect (category #(az/sub-client root :nope))))
      (is (= (az/sub-clients root)
             (try (az/sub-client root :nope)
                  (catch ExceptionInfo e (:cloazure.client/sub-clients (ex-data e)))))))
    (is (= anomaly/incorrect (category #(az/sub-clients (az/client {})))))
    (is (= anomaly/incorrect (category #(az/sub-client (az/client {}) :deleted-secrets))) "needs a descriptor")))

(deftest sub-client-descendants
  (let [descriptor (-> @kv-mini
                       (assoc-in [:clients :archived] {:name :archived :parent :deleted-secrets})
                       (assoc-in [:cloazure/index :client-tree :children :deleted-secrets] [:archived]))
        root (kv-client (tt/test-transport []) {:descriptor descriptor})]
    (is (= [:archived :deleted-secrets] (az/sub-clients root)))
    (is (= [:archived] (az/sub-clients (az/sub-client root :deleted-secrets))))
    (is (= [] (az/sub-clients (az/sub-client root :archived))))))

(deftest defservice-vars
  (with-ns 'cloazure.client.defservice-test.kv
    (let [transport (tt/test-transport (repeatedly 3 #(ok "{\"value\":\"v\"}")))
          kv (kv-client transport)
          result (az/defservice cloazure.client.defservice-test.kv kv)
          ns-sym 'cloazure.client.defservice-test.kv]
      (is (= (find-ns ns-sym) result))
      (is (= #{'get-secret 'set-secret 'get-deleted-secret} (set (keys (ns-interns ns-sym)))))
      (testing "metadata"
        (let [m (meta (op-var ns-sym :get-secret))]
          (is (str/starts-with? (:doc m) "Fetch a secret."))
          (is (str/includes? (:doc m) "GET /secrets/{secret-name}/{secret-version}"))
          (is (= '([] [request] [request opts]) (:arglists m)))
          (is (= :get-secret (:cloazure.client/op m)))
          (is (not (contains? m :deprecated))))
        (let [m (meta (op-var ns-sym :get-deleted-secret))]
          (is (str/starts-with? (:doc m) "Invokes :get-deleted-secret.") "no :docs")
          (is (true? (:deprecated m)))))
      (testing "vars are thin wrappers around invoke"
        (is (= {:value "v"} ((op-var ns-sym :get-secret) {:secret-name "a"})))
        (is (= 200 (:status ((op-var ns-sym :get-secret) {:secret-name "b"} {:return :response}))))
        (is (= {:value "v"} ((op-var ns-sym :get-deleted-secret) {:secret-name "c"})))
        (is (= ["https://myvault.vault.azure.net/secrets/a/"
                "https://myvault.vault.azure.net/secrets/b/"
                "https://myvault.vault.azure.net/deletedsecrets/c"]
               (map :url @transport)))
        (let [get-secret (op-var ns-sym :get-secret)
              failure (failure-data #(get-secret {}))]
          (is (= anomaly/incorrect (:cognitect.anomalies/category failure)))
          (is (= failure (failure-data get-secret))))))))

(deftest defservice-without-request
  (with-ns 'cloazure.client.defservice-test.items
    (let [descriptor (load/from-file (io/file "spec" "descriptor" "fixtures" "paging-next-link.json"))
          transport (tt/test-transport [(ok "{\"value\":[]}")])
          client (az/client {:descriptor descriptor
                             :pipeline {:transport transport :retry false}})]
      (az/defservice cloazure.client.defservice-test.items client)
      (is (= {:value []} ((op-var 'cloazure.client.defservice-test.items :list-items))))
      (is (= {"api-version" "1"} (:query (first @transport)))))))

(deftest defservice-client-arg
  (with-ns 'cloazure.client.defservice-test.stateless
    (let [ns-sym 'cloazure.client.defservice-test.stateless
          template (kv-client (tt/test-transport []))
          transport (tt/test-transport (repeatedly 3 #(ok "{\"value\":\"v\"}")))
          other (kv-client transport {:endpoint "https://other.vault.azure.net"})]
      (az/defservice cloazure.client.defservice-test.stateless template {:client-arg? true})
      (let [get-secret (op-var ns-sym :get-secret)
            m (meta get-secret)]
        (is (= '([client] [client request] [client request opts]) (:arglists m)))
        (is (str/includes? (:doc m) "(f client request) is"))
        (is (= {:value "v"} (get-secret other {:secret-name "a"})))
        (is (= 200 (:status (get-secret other {:secret-name "b"} {:return :response}))))
        (is (= anomaly/incorrect (category #(get-secret other))) "(f client) sends {}")
        (is (= ["https://other.vault.azure.net/secrets/a/"
                "https://other.vault.azure.net/secrets/b/"]
               (map :url @transport)))
        (is (= anomaly/incorrect
               (category #(get-secret (az/sub-client other :deleted-secrets) {:secret-name "a"})))
            "the client's scope must have the operation"))
      (testing "re-running without the option replaces the vars"
        (defservice/intern-ops! ns-sym other)
        (is (= '([] [request] [request opts]) (:arglists (meta (op-var ns-sym :get-secret))))))))
  (testing "options"
    (let [kv (kv-client (tt/test-transport []))]
      (is (= anomaly/incorrect (category #(defservice/intern-ops! 'cloazure.client.defservice-test.bad kv {:nope true}))))
      (is (= anomaly/incorrect (category #(defservice/intern-ops! 'cloazure.client.defservice-test.bad kv {:client-arg? 1}))))
      (is (nil? (find-ns 'cloazure.client.defservice-test.bad))))))

(deftest defservice-redefinition-and-conflicts
  (with-ns 'cloazure.client.defservice-test.redef
    (let [ns-sym 'cloazure.client.defservice-test.redef
          kv (kv-client (tt/test-transport []))]
      (defservice/defservice cloazure.client.defservice-test.redef kv)
      (testing "re-running replaces generated vars and drops stale ones"
        (defservice/intern-ops! ns-sym (az/sub-client kv :deleted-secrets))
        (is (= #{'get-deleted-secret} (set (keys (ns-interns ns-sym))))))
      (testing "vars it didn't create are left alone"
        (intern ns-sym 'get-secret :mine)
        (is (= anomaly/incorrect (category #(defservice/intern-ops! ns-sym kv))))
        (is (= :mine @(op-var ns-sym :get-secret))))))
  (with-ns 'cloazure.client.defservice-test.source
    (with-ns 'cloazure.client.defservice-test.target
      (let [source 'cloazure.client.defservice-test.source
            target 'cloazure.client.defservice-test.target
            kv (kv-client (tt/test-transport []))]
        (defservice/intern-ops! source kv)
        (binding [*ns* (create-ns target)]
          (refer source :only '[get-secret]))
        (is (= anomaly/incorrect (category #(defservice/intern-ops! target kv))))
        (is (identical? (op-var source :get-secret) (op-var target :get-secret))))))
  (is (= anomaly/incorrect (category #(defservice/intern-ops! 'a/b (kv-client (tt/test-transport []))))))
  (is (= anomaly/incorrect (category #(defservice/intern-ops! 'cloazure.client.defservice-test.none (az/client {})))))
  (is (nil? (find-ns 'cloazure.client.defservice-test.none))))

(deftest defservice-malli-schema
  (let [calls (atom [])
        provider (fn [descriptor op opts]
                   (swap! calls conj [(some? descriptor) op opts])
                   {:request (m/schema [:map [:secret-name :string]])
                    :result (m/schema [:map [:value :string]])})]
    (testing "with a schema provider"
      (with-ns 'cloazure.client.defservice-test.malli
        (with-redefs [defservice/schema-provider (constantly [provider m/schema])]
          (defservice/intern-ops! 'cloazure.client.defservice-test.malli
                                  (kv-client (tt/test-transport []) {:opts {:keys :wire}})))
        (let [schema (:malli/schema (meta (op-var 'cloazure.client.defservice-test.malli :get-secret)))]
          (is (m/schema? schema))
          (is (= [:function
                  [:=> :cat [:map [:value :string]]]
                  [:=> [:cat [:map [:secret-name :string]]] [:map [:value :string]]]
                  [:=> [:cat [:map [:secret-name :string]] :map] :any]]
                 (m/form schema))))
        (is (= #{[true :get-secret {:keys :wire}] [true :set-secret {:keys :wire}]
                 [true :get-deleted-secret {:keys :wire}]}
               (set @calls)))))
    (testing "with :client-arg?"
      (with-ns 'cloazure.client.defservice-test.malli-arg
        (with-redefs [defservice/schema-provider (constantly [provider m/schema])]
          (defservice/intern-ops! 'cloazure.client.defservice-test.malli-arg
                                  (kv-client (tt/test-transport []))
                                  {:client-arg? true}))
        (is (= [:function
                [:=> [:cat :any] [:map [:value :string]]]
                [:=> [:cat :any [:map [:secret-name :string]]] [:map [:value :string]]]
                [:=> [:cat :any [:map [:secret-name :string]] :map] :any]]
               (m/form (:malli/schema (meta (op-var 'cloazure.client.defservice-test.malli-arg :get-secret))))))))
    (testing "without cloazure.malli/operation-schemas"
      (with-ns 'cloazure.client.defservice-test.no-malli
        (with-redefs [defservice/schema-provider (constantly nil)]
          (defservice/intern-ops! 'cloazure.client.defservice-test.no-malli (kv-client (tt/test-transport []))))
        (is (not (contains? (meta (op-var 'cloazure.client.defservice-test.no-malli :get-secret)) :malli/schema)))))))

(deftest defservice-with-cloazure-malli
  ;; Checks the real provider once cloazure.malli has operation-schemas (W3.7, ADR 0025).
  (if-not (try (requiring-resolve 'cloazure.malli/operation-schemas) (catch Exception _ nil))
    (with-ns 'cloazure.client.defservice-test.real-malli
      (defservice/intern-ops! 'cloazure.client.defservice-test.real-malli (kv-client (tt/test-transport [])))
      (is (not (contains? (meta (op-var 'cloazure.client.defservice-test.real-malli :get-secret)) :malli/schema))))
    (with-ns 'cloazure.client.defservice-test.real-malli
      (defservice/intern-ops! 'cloazure.client.defservice-test.real-malli (kv-client (tt/test-transport [])))
      (let [schema (:malli/schema (meta (op-var 'cloazure.client.defservice-test.real-malli :get-secret)))
            request (-> schema m/children second m/children first m/children first)]
        (is (= :function (m/type schema)))
        (is (m/validate (m/schema [:cat request]) [{:secret-name "a"}]))
        (is (not (m/validate (m/schema [:cat request]) [{:typo 1}])))))))
