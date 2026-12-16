(ns cloazure.malli-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.properties :as prop]
            [cloazure.core.serde.json :as json]
            [cloazure.descriptor.codec :as codec]
            [cloazure.descriptor.load :as load]
            [cloazure.malli :as cm]
            [cloazure.malli.impl.forms :as forms]
            [malli.core :as m]
            [malli.generator :as mg])
  (:import (clojure.lang ExceptionInfo)
           (java.io ByteArrayInputStream File)
           (java.time Duration Instant LocalDate LocalTime)))

(set! *warn-on-reflection* true)

(def ^:private fixtures (io/file "spec" "descriptor" "fixtures"))
(def ^:private goldens (io/file "emitter" "test" "goldens" "descriptors"))

(def ^:private readers
  {'cloazure/bytes #(byte-array (map unchecked-byte %))
   'cloazure/instant #(Instant/parse %)
   'cloazure/date #(LocalDate/parse %)
   'cloazure/time #(LocalTime/parse %)
   'cloazure/duration #(Duration/parse %)})

(defn- descriptor-files
  []
  (concat (filter #(str/ends-with? (.getName ^File %) ".json") (.listFiles ^File fixtures))
          (for [^File dir (.listFiles ^File goldens)
                ^File f (.listFiles dir)]
            f)))

(defn- comparable
  [x]
  (cond
    (bytes? x) [::bytes (vec x)]
    (map? x) (into {} (map (fn [[k v]] [k (comparable v)])) x)
    (sequential? x) (mapv comparable x)
    :else x))

(defn- failure
  [f]
  (try (f) nil (catch ExceptionInfo e (ex-data e))))

(defn- round-trip
  "Encodes a value to JSON text and decodes it back, as a request body is
   written and a response body read."
  [descriptor type-ref value key-style]
  (let [wire (json/encode-string (codec/encode-value descriptor type-ref value {:keys key-style}))]
    (codec/decode-value descriptor type-ref (json/decode wire {:bigdecimals? true}) {:keys key-style})))

(deftest generated-values-round-trip-through-the-codec
  (doseq [^File file (descriptor-files)
          :let [descriptor (load/from-file file)]
          type-name (sort (keys (:types descriptor)))
          key-style [:kebab :wire]
          :let [type-ref {:kind :ref :name type-name}
                generator (mg/generator (m/schema (forms/type-schema-form descriptor type-ref :round-trip key-style)
                                                  {:registry cm/registry}))
                request (cm/type-schema descriptor type-ref {:direction :request :keys key-style})
                result (tc/quick-check
                        15
                        (prop/for-all [value generator]
                                      (and (m/validate request value)
                                           (= (comparable value)
                                              (comparable (round-trip descriptor type-ref value key-style)))))
                        :seed 7 :max-size 12)]]
    (is (:pass? result) (str (.getName file) " " type-name " " key-style " "
                             (pr-str (get-in result [:shrunk :smallest]))))))

(deftest fixture-examples-match-their-schemas
  (doseq [^File file (filter #(str/ends-with? (.getName ^File %) ".examples.edn") (.listFiles ^File fixtures))
          :let [{:keys [examples] :as companion} (edn/read-string {:readers readers} (slurp file :encoding "UTF-8"))
                descriptor (load/from-file (io/file fixtures (:descriptor companion)))]
          {:keys [operation request result] :as example} examples]
    (testing (str (.getName file) ": " (:name example))
      (is (= request (cm/validate! descriptor operation :request request)))
      (is (= result (cm/validate! descriptor operation :response result))))))

(deftest request-schemas
  (let [kv (load/from-file (io/file fixtures "kv-secrets-mini.json"))
        edge (load/from-file (io/file fixtures "codec-edge-cases.json"))
        valid? (fn [d op request & [opts]] (m/validate (cm/request-schema d op opts) request))]
    (testing "required parameters are required; client, endpoint and defaulted ones are not"
      (is (valid? kv :get-secret {:secret-name "s"}))
      (is (valid? kv :get-secret {:secret-name "s" :api-version "7.4" :vault-base-url "https://v"}))
      (is (not (valid? kv :get-secret {})))
      (is (not (valid? kv :get-secret {:secret-name nil})) "nil only where the type is nullable"))
    (testing "unknown keys are rejected, as the codec rejects them"
      (is (not (valid? kv :get-secret {:secret-name "s" :typo 1})))
      (is (not (valid? kv :get-secret {:secret-name "s" "secret-version" "v"}))))
    (testing "read-only and required constant properties are optional in requests"
      (is (valid? kv :set-secret {:secret-name "s" :parameters {:value "v"}})))
    (testing ":keys :wire keys parameters and properties by wire name; the body by its name"
      (is (valid? kv :set-secret {:secret-name "s" :parameters {:value "v" :contentType "c"}} {:keys :wire}))
      (is (not (valid? kv :set-secret {:secret-name "s" :parameters {:content-type "c" :value "v"}} {:keys :wire}))))
    (testing "spread bodies take their properties at the top level and string keys as additional properties"
      (is (valid? edge :echo-spread {:display-name "d" :e-tag nil "x-extra" 1}))
      (is (not (valid? edge :echo-spread {:e-tag "e"}))))
    (testing "dictionary and unknown keys: strings or unqualified keywords in requests, strings in results"
      (let [request {:parameters {:labels {:k "v" "S" "w"} :opaque {:a [{:b 1}] "c" nil}}}]
        (is (valid? edge :echo-types request))
        (is (codec/encode-request edge :echo-types {} request) "the codec encodes what the schema accepts")
        (is (not (m/validate (cm/result-schema edge :echo-types) (:parameters request)))))
      (is (m/validate (cm/result-schema edge :echo-types) {:labels {"k" "v"} :opaque {"a" [{"b" 1}]}}))
      (is (not (valid? edge :echo-types {:parameters {:labels {:ns/k "v"}}})))
      (is (not (valid? edge :echo-types {:parameters {:opaque {:a 1 "a" 2}}}))
          "keys that collide after conversion to strings are rejected, as the codec rejects them"))
    (testing "binary bodies"
      (doseq [body [(byte-array 1) "text" (ByteArrayInputStream. (byte-array 0)) (fn [] nil)]]
        (is (valid? edge :echo-binary {:content body})))
      (is (m/validate (cm/result-schema edge :echo-binary) (ByteArrayInputStream. (byte-array 0)))))
    (testing "a response without a body is :nil"
      (is (= :nil (m/form (cm/result-schema edge :search)))))))

(deftest merge-patch-request-schemas
  (let [media "application/merge-patch+json"
        appconfig (load/from-file (io/file goldens "appconfig" "2026-04-01.json"))
        patch {:name "s" :content-type media :entity {:status nil}}
        schema (cm/request-schema appconfig :update-snapshot)
        valid? (m/validator (edn/read-string (pr-str (m/form schema))) {:registry cm/registry})]
    (is (valid? patch))
    (is (not (valid? (assoc patch :content-type "application/json"))))
    (is (not (valid? (assoc-in patch [:entity :status] 5))))
    (is (= patch (cm/validate! appconfig :update-snapshot :request patch)))
    (is (m/validate (cm/request-schema appconfig :update-snapshot {:keys :wire})
                    (-> patch (dissoc :content-type) (assoc :Content-Type media))))
    (let [d (assoc-in appconfig [:cloazure/index :operation-params :update-snapshot :by-name :content-type :client-param] true)
          request (dissoc patch :content-type)]
      (is (= request (cm/validate! d :update-snapshot :request request {:client-params {:content-type media}})))
      (is (failure #(cm/validate! d :update-snapshot :request request
                                  {:client-params {:content-type "application/json"}}))))
    (let [example (cm/request-example appconfig :update-snapshot {} :kebab {:seed 42})]
      (is (valid? example))))
  (let [edge (load/from-file (io/file fixtures "codec-edge-cases.json"))
        patch (-> edge
                  (assoc-in [:operations :echo-types :body :content-types] ["application/merge-patch+json"])
                  (assoc-in [:operations :echo-spread :body :content-types] ["application/merge-patch+json"])
                  (update-in [:types :EdgeTypes :properties] conj
                             {:name :objects :wire "objects" :type {:kind :array :items {:kind :ref :name :EdgeTypes}}}))
        request {:parameters {:text nil :extra {"remove" nil} :labels {"remove" nil}}}]
    (is (m/validate (cm/request-schema patch :echo-types) request))
    (is (not (m/validate (cm/request-schema edge :echo-types) request)))
    (is (m/validate (cm/request-schema patch :echo-spread) {:display-name nil}))
    (is (m/validate (cm/request-schema patch :echo-types) {:parameters {:items [nil]}}))
    (is (not (m/validate (cm/request-schema patch :echo-types) {:parameters {:objects [{:text nil}]}})))))

(deftest value-schemas
  (let [v (fn [k x] (m/validate k x {:registry cm/registry}))]
    (testing "integer kinds take any exact integer in range"
      (is (v :cloazure/int32 (int 5)))
      (is (v :cloazure/int32 5N))
      (is (not (v :cloazure/int32 2147483648)))
      (is (not (v :cloazure/int32 5.0)))
      (is (v :cloazure/uint64 18446744073709551615N))
      (is (v :cloazure/uint64 (biginteger 9223372036854775808N)))
      (is (not (v :cloazure/uint64 -1)))
      (is (not (v :cloazure/uint64 18446744073709551616N)))
      (is (v :cloazure/integer -100000000000000000000000000000N)))
    (testing "uint64 and integer generators cross the Long boundary"
      (doseq [k [:cloazure/uint64 :cloazure/integer]]
        (let [values (mg/sample (m/schema k {:registry cm/registry}) {:size 50 :seed 1})]
          (is (some #(instance? Long %) values))
          (is (some #(not (instance? Long %)) values)))))
    (testing "floats and decimals"
      (is (v :cloazure/float64 1))
      (is (v :cloazure/float64 1.5M))
      (is (not (v :cloazure/float64 Double/NaN)))
      (is (not (v :cloazure/float64 "1")))
      (is (v :cloazure/decimal 1.5M))
      (is (not (v :cloazure/decimal 1/3))))
    (testing "JSON data needs string keys; request JSON also takes unqualified keywords"
      (is (v :cloazure/json {"a" [1 2.5 nil true {"b" "c"}]}))
      (is (not (v :cloazure/json {:a 1})))
      (is (v :cloazure/request-json {:a [{:b 1} {"c" nil}]}))
      (is (not (v :cloazure/request-json {:x/a 1})))
      (is (not (v :cloazure/json (Instant/now)))))
    (testing "java.time values"
      (is (v :cloazure/instant (Instant/now)))
      (is (not (v :cloazure/instant (java.util.Date.))))
      (is (v :cloazure/duration (Duration/ofSeconds 1))))))

(deftest forms-are-data
  (let [kv (load/from-file (io/file fixtures "kv-secrets-mini.json"))
        {:keys [request result]} (cm/operation-schemas kv :get-secret)]
    (testing "forms re-parse with the registry and compare equal"
      (is (= (m/form result) (m/form (m/schema (m/form result) {:registry cm/registry}))))
      (is (= (m/form (cm/result-schema kv :get-secret)) (m/form (cm/result-schema kv "get-secret")))))
    (testing "descriptor types are local registry entries keyed by service id"
      (let [[tag {:keys [registry]} root] (m/form result)]
        (is (= :schema tag))
        (is (= [:ref :keyvault.secrets/SecretBundle] root))
        (is (= [:keyvault.secrets/SecretBundle] (keys registry)))))
    (is (= [:map {:closed true}
            [:api-version {:optional true} :string]
            [:secret-name :string]
            [:secret-version {:optional true} :string]
            [:vault-base-url {:optional true} :string]]
           (m/form request)))
    (testing "function schemas compose from the provider's schemas"
      (is (m/validate [:=> [:cat request] result] (fn [_] {}))))
    (testing "an unknown operation suggests close names"
      (is (= [:get-secret] (:cloazure/suggestions (failure #(cm/operation-schemas kv :get-secrte)))))
      (is (not (contains? (failure #(cm/operation-schemas kv :zzz)) :cloazure/suggestions))))))

(deftest schemas-are-cached-by-descriptor-identity
  (let [d (load/from-file (io/file fixtures "kv-secrets-mini.json"))
        equal-copy (with-meta d {:copy true})
        schema (cm/result-schema d :get-secret)]
    (is (identical? schema (cm/result-schema d :get-secret)))
    (is (= d equal-copy))
    (is (not (identical? schema (cm/result-schema equal-copy :get-secret))))))

(deftest validate!-reports-without-values
  (let [kv (load/from-file (io/file goldens "keyvault.secrets" "7.6.json"))
        secret "s3cr3t-value"]
    (testing "an invalid request is incorrect"
      (let [data (failure #(cm/validate! kv :set-secret :request {:secret-name "s" :parameters {:value 1}} nil))]
        (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category data)))
        (is (= [{:in [:parameters :value] :message "should be a string"}] (:cloazure.malli/errors data)))
        (is (= :set-secret (:cloazure.malli/op data)))
        (is (= :request (:cloazure.malli/direction data)))
        (is (= "keyvault.secrets" (get-in data [:cloazure.malli/service :id])))))
    (testing "an invalid response is a fault, and values stay out of the error"
      (let [data (failure #(cm/validate! kv :get-secret :response {:value secret :attributes {:enabled secret}}))]
        (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category data)))
        (is (= [[:attributes :enabled]] (map :in (:cloazure.malli/errors data))))
        (is (not (str/includes? (pr-str data) secret)))))
    (testing "unknown keys get a hint"
      (is (str/includes? (:cognitect.anomalies/message
                          (failure #(cm/validate! kv :set-secret :request {:secret-name "s" :parameters {:value "v" :valu 1}})))
                         "declared property")))
    (testing "bad arguments"
      (is (= :cognitect.anomalies/incorrect
             (:cognitect.anomalies/category (failure #(cm/validate! kv :get-secret :both {})))))
      (is (= :cognitect.anomalies/incorrect
             (:cognitect.anomalies/category (failure #(cm/validate! kv :nope :request {}))))))))
