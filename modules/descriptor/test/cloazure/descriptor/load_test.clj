(ns cloazure.descriptor.load-test
  (:require [clojure.datafy :as data]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.core.serde.json :as json]
            [cloazure.descriptor.load :as load])
  (:import (clojure.lang ExceptionInfo)
           (java.io File)
           (java.net URL URLClassLoader)))

(set! *warn-on-reflection* true)

(def ^:private fixtures (io/file "spec" "descriptor" "fixtures"))
(def ^:private goldens (io/file "emitter" "test" "goldens" "descriptors"))

(defn- fixture
  [filename]
  (io/file fixtures (str filename ".json")))

(defn- raw
  [filename]
  (json/decode (slurp (fixture filename) :encoding "UTF-8") {:bigdecimals? true}))

(defn- load-data
  [data]
  (load/from-string (json/encode-string data)))

(defn- failure
  [f]
  (try
    (f)
    nil
    (catch ExceptionInfo e (ex-data e))))

(deftest loads-all-descriptors
  (doseq [dir [fixtures goldens]
          :let [files (filter (fn [^File file] (and (.isFile file) (str/ends-with? (.getName file) ".json")))
                              (file-seq dir))]]
    (is (seq files) (str dir))
    (doseq [^File file files]
      (testing (str file)
        (let [{:keys [operations types] :cloazure/keys [index]} (load/from-file file)]
          (is (= (set (keys operations)) (set (keys (:operation-params index)))))
          (is (= (into #{} (keep (fn [[k t]] (when (= :model (:kind t)) k))) types)
                 (set (keys (:model-fields index)))))
          (is (seq (get-in index [:client-tree :roots]))))))))

(deftest file-classpath-and-string-agree
  (let [^File file (fixture "kv-secrets-mini")
        descriptor (load/from-file (.toPath file))]
    (is (= descriptor (load/from-file (str file))))
    (is (= descriptor (load/from-string (slurp file :encoding "UTF-8"))))
    (let [thread (Thread/currentThread)
          parent (.getContextClassLoader thread)]
      (with-open [loader (URLClassLoader. (into-array URL [(.toURL (.toURI ^File fixtures))]) parent)]
        (.setContextClassLoader thread loader)
        (try
          (is (= descriptor (load/from-resource "kv-secrets-mini.json")))
          (is (= :cognitect.anomalies/not-found
                 (:cognitect.anomalies/category (failure #(load/from-resource "not-a-descriptor.json")))))
          (finally
            (.setContextClassLoader thread parent)))))
    (is (= :cognitect.anomalies/not-found
           (:cognitect.anomalies/category (failure #(load/from-file (fixture "does-not-exist"))))))))

(deftest loaded-descriptor-navigation
  (let [descriptor (load/from-file (fixture "kv-secrets-mini"))
        view (data/datafy descriptor)
        deleted (get-in view [:clients :deleted-secrets])
        operations (data/nav deleted :operations (:operations deleted))]
    (is (map? descriptor))
    (is (contains? descriptor :cloazure/index))
    (is (not (contains? view :cloazure/index)))
    (is (= (get-in descriptor [:clients :secret-client]) (data/nav deleted :parent (:parent deleted))))
    (is (= (get-in descriptor [:operations :get-deleted-secret])
           (data/nav operations 0 (first operations))))))

(deftest normalized-names-and-wire-values
  (let [{:keys [auth operations provenance types] :cloazure/keys [index]}
        (load/from-file (fixture "kv-secrets-mini"))]
    (is (= :oauth2 (get-in auth [0 :type])))
    (is (= "keyvault.secrets/client.tsp" (get-in provenance [:overlay :path])))
    (is (= {:method :get :path "/secrets/{secret-name}/{secret-version}"}
           (get-in operations [:get-secret :http])))
    (is (= {:kind :ref :name :SecretBundle} (get-in operations [:get-secret :responses 0 :type])))
    (is (= :SecretBundle (get-in types [:SecretBundle :name])))
    (is (= "contentType" (get-in index [:model-fields :SecretBundle :name->wire :content-type])))
    (is (= :content-type (get-in index [:model-fields :SecretBundle :wire->name "contentType"])))
    (is (= :e-tag (get-in index [:operation-params :get-secret :response-headers 0 :wire->name "etag"])))
    (is (= "ETag" (get-in index [:operation-params :get-secret :response-headers 0 :name->wire :e-tag])))
    (is (= {:roots [:secret-client] :children {:secret-client [:deleted-secrets] :deleted-secrets []}}
           (:client-tree index)))
    (is (= :parameters (get-in index [:operation-params :set-secret :by-name :parameters :name])))
    (is (not (contains? (get-in index [:operation-params :set-secret :name->wire]) :parameters))))
  (let [d (load/from-file (fixture "paging-next-link"))]
    (is (= [:api-version] (get-in d [:operations :list-items :paging :next-link-reinject])))
    (is (= :next-items (get-in d [:operations :list-items-via-operation :paging :next-link-op])))
    (is (= ["nextLink"] (get-in d [:operations :list-items :paging :next-link-path]))))
  (let [d (load/from-file (fixture "polymorphic"))]
    (is (= :pet-kind (get-in d [:types :Pet :discriminator :property])))
    (is (= {"cat" :Cat "dog" :Dog} (get-in d [:types :Pet :subtypes])))))

(deftest literal-data-and-unknown-fields
  (let [path ["operations" "search" "params"]
        value {"kind" "ref" "name" "NotAType" "x/y" [{"wire-type" "integer"}]
               "uint64" 18446744073709551615N "integer" -184467440737095516160N
               "decimal" 0.12345678901234567890123456789M}
        data (-> (raw "codec-edge-cases")
                 (assoc "future" {"kind" "ref" "name" "NotAType"})
                 (assoc-in ["operations" "search" "future"] {"kind" "ref" "name" "NotAType"})
                 (assoc-in (conj path 7 "type") {"kind" "nullable" "type" {"kind" "boolean"}})
                 (assoc-in (conj path 7 "default") nil)
                 (assoc-in (conj path 8 "type") {"kind" "unknown"})
                 (assoc-in (conj path 8 "default") value))
        d (load-data data)
        params (get-in d [:operations :search :params])
        type-kinds (into {} (map (juxt :name #(get-in % [:type :kind])))
                         (get-in d [:types :EdgeTypes :properties]))]
    (is (not (contains? d :future)))
    (is (not (contains? (get-in d [:operations :search]) :future)))
    (is (nil? (find (first params) :default)))
    (is (= [:default nil] (find (params 7) :default)))
    (is (= value (:default (params 8))))
    (is (= :uint64 (:u64 type-kinds)))
    (is (= :integer (:big type-kinds)))))

(deftest nearest-client-binding-and-location-scoped-wires
  (let [data (raw "kv-secrets-mini")
        base (get-in data ["clients" "secret-client" "params" 0])
        path ["operations" "get-secret" "params"]
        d (load-data (-> data
                         (assoc-in ["clients" "deleted-secrets" "params"]
                                   [(assoc base "default" "7.4" "wire" "childVersion")])
                         (assoc-in (conj path 0 "wire") "ignored-on-reference")
                         (assoc-in (conj path 3 "wire") "API-VERSION")))
        ops (get-in d [:cloazure/index :operation-params])]
    (is (= "7.5" (get-in ops [:get-secret :by-name :api-version :default])))
    (is (= "7.4" (get-in ops [:get-deleted-secret :by-name :api-version :default])))
    (is (= :api-version (get-in ops [:get-deleted-secret :wire->name :query "childVersion"])))
    (is (= :api-version (get-in ops [:get-secret :wire->name :query "api-version"])))
    (is (= :accept (get-in ops [:get-secret :wire->name :header "api-version"])))
    (is (= "API-VERSION" (get-in ops [:get-secret :name->wire :accept])))))

(deftest resource-provider-namespace
  (is (= "Microsoft.KeyVault"
         (get-in (load/from-file (fixture "kv-secrets-mini")) [:service :resource-provider-namespace])))
  (is (= "Microsoft.Resources"
         (get-in (load/from-file (fixture "arm-resource-group-mini")) [:service :resource-provider-namespace])))
  (testing "optional, so descriptors from before ADR 0028 still load"
    (is (not (contains? (:service (load-data (update (raw "kv-secrets-mini") "service" dissoc
                                                     "resource-provider-namespace")))
                        :resource-provider-namespace))))
  (is (= "Dynatrace.Observability"
         (get-in (load-data (assoc-in (raw "kv-secrets-mini") ["service" "resource-provider-namespace"]
                                      "Dynatrace.Observability"))
                 [:service :resource-provider-namespace])))
  (is (= "microsoft.insights"
         (get-in (load-data (assoc-in (raw "kv-secrets-mini") ["service" "resource-provider-namespace"]
                                      "microsoft.insights"))
                 [:service :resource-provider-namespace]))
      "lower-case segments are valid")
  (doseq [value ["KeyVault" "1Microsoft.KeyVault" "Microsoft..KeyVault" "Microsoft.Key-Vault" "" nil 1]]
    (testing (pr-str value)
      (let [data (failure #(load-data (assoc-in (raw "kv-secrets-mini")
                                                ["service" "resource-provider-namespace"] value)))]
        (is (= :resource-provider-namespace (:cloazure.descriptor/reason data)))
        (is (= [:service :resource-provider-namespace] (:cloazure.descriptor/path data)))
        (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category data)))))))

(deftest rejects-invalid-json-and-versions
  (doseq [[reason text] [[:unsupported-version "{}"]
                         [:unsupported-version "{\"descriptor-version\":\"1\"}"]
                         [:unsupported-version "{\"descriptor-version\":2}"]
                         [:invalid-json "{\"descriptor-version\":}"]
                         [:invalid-json "{\"descriptor-version\":1} {}"]
                         [:invalid-json "{\"descriptor-version\":1,\"operations\":{},\"operations\":{}}"]]]
    (testing text
      (let [data (failure #(load/from-string text))]
        (is (= reason (:cloazure.descriptor/reason data)))
        (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category data)))
        (is (= :string (:cloazure.descriptor/source data)))))))

(deftest rejects-name-collisions-and-template-mismatches
  (let [data (raw "kv-secrets-mini")]
    (doseq [[reason path value]
            [[:name-mismatch ["types" "SecretBundle" "name"] "Other"]
             [:collision ["types" "SecretBundle" "properties" 1 "name"] "value"]
             [:collision ["types" "SecretBundle" "properties" 1 "wire"] "value"]
             [:collision ["operations" "set-secret" "body" "param" "name"] "secret-name"]
             [:collision ["operations" "get-secret" "params"]
              (conj (get-in data ["operations" "get-secret" "params"])
                    (assoc (get-in data ["clients" "secret-client" "params" 0])
                           "name" "other-version" "client-param" false))]
             [:collision ["operations" "get-secret" "responses" 0 "headers"]
              (conj (get-in data ["operations" "get-secret" "responses" 0 "headers"])
                    {"name" "other-tag" "wire" "etag" "type" {"kind" "string"}})]
             [:placeholder ["operations" "get-secret" "http" "path"] "/{secret-name}/{unbound}"]
             [:placeholder ["clients" "secret-client" "endpoint" "template"] "https://example.test"]
             [:api-version ["service" "api-version"] "not-listed"]]]
      (testing (pr-str path)
        (is (= reason (:cloazure.descriptor/reason
                       (failure #(load-data (assoc-in data path value))))))))))

(deftest rejects-invalid-references
  (doseq [[filename reason path value]
          [["kv-secrets-mini" :unknown-reference ["clients" "deleted-secrets" "parent"] "absent"]
           ["kv-secrets-mini" :cycle ["clients" "secret-client" "parent"] "deleted-secrets"]
           ["kv-secrets-mini" :inconsistent-reference ["clients" "secret-client" "operations"] ["get-secret"]]
           ["kv-secrets-mini" :unknown-reference ["operations" "get-deleted-secret" "params" 0 "name"] "absent"]
           ["kv-secrets-mini" :unknown-reference ["operations" "get-secret" "responses" 0 "type"]
            {"kind" "array" "items" {"kind" "ref" "name" "Absent"}}]
           ["paging-next-link" :unknown-reference ["operations" "list-items" "paging" "next-link-op"] "absent"]
           ["paging-next-link" :unknown-reference ["operations" "list-items" "paging" "next-link-reinject"] ["absent"]]
           ["paging-continuation" :unknown-reference
            ["operations" "list-items" "paging" "continuation" "request-param"] "absent"]
           ["lro-operation-location" :unknown-reference ["operations" "begin-job" "lro" "final-type" "name"] "Absent"]
           ["polymorphic" :unknown-reference ["types" "Pet" "discriminator" "property"] "absent"]
           ["polymorphic" :unknown-reference ["types" "Pet" "subtypes" "cat"] "Absent"]
           ["polymorphic" :cycle ["types" "Pet" "base"] "Cat"]
           ["polymorphic" :unflattened-model ["types" "Cat" "properties" 1 "wire"] "renamedWire"]]]
    (testing (pr-str path)
      (is (= reason (:cloazure.descriptor/reason
                     (failure #(load-data (assoc-in (raw filename) path value)))))))))

(deftest permits-recursive-model-refs-and-inherited-wire-overrides
  (let [data (raw "polymorphic")
        d (load-data (-> data
                         (assoc-in ["types" "Cat" "properties" 1 "name"] "custom-name")
                         (assoc-in ["types" "Cat" "properties" 2 "type"] {"kind" "ref" "name" "Cat"})))]
    (is (= :custom-name (get-in d [:cloazure/index :model-fields :Cat :wire->name "displayName"])))
    (is (= {:kind :ref :name :Cat} (get-in d [:types :Cat :properties 2 :type])))))
