(ns cloazure.core.serde.form-test
  (:require [cloazure.core.serde.form :as form]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop])
  (:import (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def ^:private gen-params
  (gen/map gen/string
           (gen/one-of [gen/string (gen/vector gen/string 2 4)])
           {:max-elements 6}))

(defspec form-round-trips 300
  (prop/for-all [params gen-params]
                (let [^String s (form/encode params)]
                  (and (= params (form/decode s))
                       (= params (form/decode (.getBytes s StandardCharsets/UTF_8)))
                       (= params (form/decode (ByteArrayInputStream. (.getBytes s StandardCharsets/UTF_8))))))))

(deftest encoding
  (testing "WHATWG escaping: space is +, only *-._ and alphanumerics are left as is"
    (is (= "a+b=%2B%26%3D%7E*-._%C3%A9" (form/encode {"a b" "+&=~*-._é"}))))
  (testing "Maps are sorted by key; pairs keep their order"
    (is (= "a=1&b=2" (form/encode {"b" 2 "a" 1})))
    (is (= "b=2&a=1" (form/encode [["b" 2] ["a" 1]]))))
  (testing "Keywords, booleans, numbers, repeated keys and nil"
    (is (= "grant_type=client_credentials&n=1.5&ok=true&scope=a&scope=b"
           (form/encode {:grant_type "client_credentials" :ok true :n 1.5M
                         :scope ["a" nil "b"] :skipped nil}))))
  (is (= :cognitect.anomalies/incorrect
         (try (form/encode {"a" {"nested" 1}})
              (catch clojure.lang.ExceptionInfo e
                (:cognitect.anomalies/category (ex-data e)))))))

(deftest decoding
  (is (= {"a" "1" "b" "" "c" "x=y" "d" ["1" "2"]} (form/decode "a=1&b&c=x%3Dy&d=1&d=2&")))
  (is (= {"a b" "c+d"} (form/decode "a+b=c%2Bd")))
  (is (= {} (form/decode nil)))
  (is (= {} (form/decode ""))))
