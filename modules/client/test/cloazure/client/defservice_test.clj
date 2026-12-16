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
            [cloazure.malli :as cm]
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

(defn- json-step
  ([status body] (json-step status body {}))
  ([status body headers]
   (cond-> {:status status :headers (cond-> headers body (assoc "content-type" "application/json"))}
     body (assoc :body (ByteArrayInputStream. (.getBytes ^String body StandardCharsets/UTF_8))))))

(defn- interned
  [ns-sym]
  (when (find-ns ns-sym) (set (keys (ns-interns ns-sym)))))

(deftest defservice-wrappers
  (testing "async wrappers for every operation; no paging or LRO namespaces without such operations"
    (with-ns 'cloazure.client.defservice-test.w
      (with-ns 'cloazure.client.defservice-test.w.async
        (let [transport (tt/test-transport [(ok "{\"value\":\"v\"}")])
              kv (kv-client transport)]
          (az/defservice cloazure.client.defservice-test.w kv)
          (is (= (interned 'cloazure.client.defservice-test.w)
                 (interned 'cloazure.client.defservice-test.w.async)))
          (doseq [suffix ["pages" "items" "begin" "begin-async"]]
            (is (nil? (find-ns (symbol (str "cloazure.client.defservice-test.w." suffix)))) suffix))
          (let [get-secret (op-var 'cloazure.client.defservice-test.w.async :get-secret)
                m (meta get-secret)]
            (is (= [:get-secret :async] ((juxt :cloazure.client/op :cloazure.client/wrapper) m)))
            (is (str/includes? (:doc m) "(cloazure.client/invoke-async client {:op :get-secret"))
            (is (= {:value "v"} (az/await (get-secret {:secret-name "a"})))))
          (is (= :invoke (:cloazure.client/wrapper (meta (op-var 'cloazure.client.defservice-test.w :get-secret)))))
          (testing "re-running drops stale wrapper vars too"
            (defservice/intern-ops! 'cloazure.client.defservice-test.w (az/sub-client kv :deleted-secrets))
            (is (= #{'get-deleted-secret} (interned 'cloazure.client.defservice-test.w.async))))
          (testing ":wrappers selects the wrapper kinds; re-running with fewer drops the others"
            (defservice/intern-ops! 'cloazure.client.defservice-test.w kv {:wrappers #{}})
            (is (= #{} (interned 'cloazure.client.defservice-test.w.async)))
            (is (contains? (interned 'cloazure.client.defservice-test.w) 'get-secret))
            (is (= anomaly/incorrect
                   (category #(defservice/intern-ops! 'cloazure.client.defservice-test.w kv {:wrappers [:invoke]})))))))))
  (testing "pages and items for paging operations"
    (with-ns 'cloazure.client.defservice-test.p
      (with-ns 'cloazure.client.defservice-test.p.async
        (with-ns 'cloazure.client.defservice-test.p.pages
          (with-ns 'cloazure.client.defservice-test.p.items
            (let [descriptor (load/from-file (io/file "spec" "descriptor" "fixtures" "paging-next-link.json"))
                  transport (tt/test-transport
                             (mapcat (fn [_] [(json-step 200 "{\"nextLink\":\"https://example.test/items?skip=1\",\"value\":[\"a\"]}")
                                              (json-step 200 "{\"nextLink\":null,\"value\":[\"b\"]}")])
                                     (range 2)))
                  c (az/client {:descriptor descriptor :pipeline {:transport transport :retry false}})]
              (az/defservice cloazure.client.defservice-test.p c {:client-arg? true})
              (is (contains? (interned 'cloazure.client.defservice-test.p.items) 'list-items))
              (is (nil? (find-ns 'cloazure.client.defservice-test.p.begin)))
              (is (= ["a" "b"] ((op-var 'cloazure.client.defservice-test.p.items :list-items) c)))
              (is (= [["a"] ["b"]]
                     (map :items ((op-var 'cloazure.client.defservice-test.p.pages :list-items) c {}))))
              (is (= '([client] [client request] [client request opts])
                     (:arglists (meta (op-var 'cloazure.client.defservice-test.p.pages :list-items))))))))))))

(deftest defservice-lro-wrappers
  (let [ns-syms (map #(symbol (str "cloazure.client.defservice-test.lro" %))
                     ["" ".async" ".pages" ".items" ".begin" ".begin-async"])
        descriptor (load/from-file (io/file "spec" "descriptor" "fixtures" "lro-operation-location.json"))
        accepted #(json-step 202 nil {"operation-location" "https://example.test/ops/1"})
        succeeded #(json-step 200 "{\"status\":\"Succeeded\",\"result\":{\"value\":[\"a\"]}}")
        transport (tt/test-transport [(accepted) (succeeded) (accepted) (succeeded) (accepted) (succeeded)])
        c (az/client {:descriptor descriptor :pipeline {:transport transport :retry false}})]
    (try
      (az/defservice cloazure.client.defservice-test.lro c)
      (let [[_ _ _ items begin begin-async] ns-syms]
        (is (= #{'begin-job 'begin-original} (interned begin) (interned begin-async)))
        (is (= #{'begin-job} (interned items)))
        (is (= {:value ["a"]}
               (az/wait ((op-var begin :begin-job)) {:interval-ms 0 :timeout-ms 10000})))
        (is (= {:value ["a"]}
               (az/wait (az/await ((op-var begin-async :begin-job) {})) {:interval-ms 0 :timeout-ms 10000})))
        (is (= ["a"] ((op-var items :begin-job))))
        (is (= ["https://example.test/jobs" "https://example.test/ops/1"]
               (take 2 (map :url @transport)))))
      (finally (run! remove-ns ns-syms)))))

(deftest defservice-wrapper-conflicts
  (with-ns 'cloazure.client.defservice-test.c
    (with-ns 'cloazure.client.defservice-test.c.async
      (intern (create-ns 'cloazure.client.defservice-test.c.async) 'get-secret :mine)
      (is (= anomaly/incorrect
             (category #(defservice/intern-ops! 'cloazure.client.defservice-test.c (kv-client (tt/test-transport []))))))
      (is (nil? (find-ns 'cloazure.client.defservice-test.c)) "nothing is interned")
      (is (= :mine @(op-var 'cloazure.client.defservice-test.c.async :get-secret)))))
  (is (= 'kv-ops.begin-async (defservice/wrapper-ns-sym 'kv-ops :begin-async)))
  (is (= 'kv-ops (defservice/wrapper-ns-sym 'kv-ops :invoke)))
  (is (= anomaly/incorrect (category #(defservice/wrapper-ns-sym 'kv-ops :nope)))))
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

(deftest defservice-instrumentation
  (let [base 'cloazure.client.defservice-test.instrumented
        wrapper (defservice/wrapper-ns-sym base :async)]
    (with-ns base
      (with-ns wrapper
        (let [transport (tt/test-transport [(ok "{\"value\":\"v\"}")])
              kv (kv-client transport)
              service-ns (defservice/intern-ops! base kv {:client-arg? true :wrappers #{:async}})
              get-secret (op-var base :get-secret)
              get-secret-async (op-var wrapper :get-secret)
              original @get-secret
              original-async @get-secret-async
              unrelated (intern service-ns (with-meta 'unrelated {:malli/schema [:=> :cat :nil]}) identity)]
          (try
            (is (= (set (map #(op-var base %) (az/ops kv))) (cm/instrument! service-ns)))
            (is (identical? identity @unrelated))
            (is (identical? original-async @get-secret-async))
            (is (= :malli.core/invalid-input (-> #(get-secret kv {:typo 1}) failure-data :type)))
            (is (empty? @transport))
            (is (= {:value "v"} (get-secret kv {:secret-name "s"})))
            (is (contains? (cm/instrument! wrapper) get-secret-async))
            (is (= :malli.core/invalid-input (-> #(get-secret-async kv {:typo 1}) failure-data :type)))
            (cm/instrument! base)
            (is (contains? (cm/unstrument! base) get-secret))
            (is (identical? original @get-secret))
            (is (not (identical? original-async @get-secret-async)))
            (cm/unstrument! wrapper)
            (is (identical? original-async @get-secret-async))
            (finally
              (cm/unstrument! base)
              (cm/unstrument! wrapper))))))))
