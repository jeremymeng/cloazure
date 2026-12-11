(ns cloazure.core.serde.json-test
  (:require [cloazure.core.serde.json :as json]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop])
  (:import (java.io ByteArrayInputStream FilterInputStream)
           (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:private gen-json
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of [(gen/vector inner 0 4)
                  (gen/map gen/string inner {:max-elements 4})]))
   (gen/one-of [gen/string
                gen/large-integer
                (gen/double* {:infinite? false :NaN? false})
                gen/boolean
                (gen/return nil)])))

(defn- closing-stream
  "[stream closed?-atom] over the UTF-8 bytes of s."
  [^String s]
  (let [closed? (atom false)]
    [(proxy [FilterInputStream] [(ByteArrayInputStream. (.getBytes s StandardCharsets/UTF_8))]
       (close []
         (reset! closed? true)
         (let [^FilterInputStream this this]
           (proxy-super close))))
     closed?]))

(defn- anomaly
  [f & args]
  (try
    (apply f args)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:cognitect.anomalies/category (ex-data e)))))

(defspec json-round-trips-through-every-body-type 300
  (prop/for-all [data gen-json]
                (let [bs (json/encode data)
                      s (json/encode-string data)]
                  (and (= s (String. bs StandardCharsets/UTF_8))
                       (= data (json/decode bs))
                       (= data (json/decode s))
                       (= data (json/decode (ByteArrayInputStream. bs)))
                       (= data (json/decode (fn [] (ByteArrayInputStream. bs))))
                       (= data (json/decode s {:bigdecimals? false}))))))

(deftest string-keys-and-sorted-output
  (is (= "{\"Z\":1,\"a\":{\"B\":[1.5,null,true],\"a\":\"x\"},\"b\":\"é\"}"
         (json/encode-string {"b" "é" "a" {"a" "x" "B" [1.5 nil true]} "Z" 1})))
  (is (= {"KeepCase" {"Nested_Wire" [1 {"StillWire" true}]}}
         (json/decode "{\"KeepCase\":{\"Nested_Wire\":[1,{\"StillWire\":true}]}}")))
  (testing "BigDecimals are written without exponent notation"
    (is (= "[1000,0.0000015]" (json/encode-string [1E+3M 1.5E-6M])))))

(deftest numbers
  (is (= [1.5 9007199254740993 123456789012345678901234567890N]
         (json/decode "[1.5,9007199254740993,123456789012345678901234567890]")))
  (is (instance? Double (first (json/decode "[1.5]"))))
  (is (= [0.1M 12.5M 1] (json/decode "[0.1,12.5,1]" {:bigdecimals? true}))))

(deftest empty-and-invalid-bodies
  (doseq [body [nil "" "  \n" (byte-array 0) (ByteArrayInputStream. (byte-array 0))]]
    (is (nil? (json/decode body)) (pr-str body)))
  (is (nil? (json/decode "null")))
  (doseq [body ["{" "{} x" "{}{}" "[1,]" "{'a':1}"]]
    (is (= :cognitect.anomalies/fault (anomaly json/decode body)) body))
  (is (= :cognitect.anomalies/incorrect (anomaly json/decode 42))))

(deftest streams-are-closed
  (let [[in closed?] (closing-stream "{\"a\":1}")]
    (is (= {"a" 1} (json/decode in)))
    (is @closed?))
  (let [[in closed?] (closing-stream "{\"a\":")]
    (is (= :cognitect.anomalies/fault (anomaly json/decode in)))
    (is @closed?)))
