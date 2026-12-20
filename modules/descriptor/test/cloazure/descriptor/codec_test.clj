(ns cloazure.descriptor.codec-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [cloazure.core.serde.body :as body]
            [cloazure.core.serde.json :as json]
            [cloazure.descriptor.codec :as codec]
            [cloazure.descriptor.index :as index]
            [cloazure.descriptor.load :as load])
  (:import (clojure.lang BigInt ExceptionInfo)
           (java.io File InputStream)
           (java.net URLDecoder)
           (java.nio.charset StandardCharsets)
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

(defn- fixture
  [filename]
  (load/from-file (io/file fixtures filename)))

(defn- comparable
  "Byte arrays and streams compare by contents."
  [x]
  (cond
    (bytes? x) [::bytes (vec x)]
    (instance? InputStream x) [::bytes (vec (body/->bytes x))]
    (map? x) (into {} (map (fn [[k v]] [k (comparable v)])) x)
    (vector? x) (mapv comparable x)
    :else x))

(defn- url
  "Joins the encoded endpoint and path, as the client (W3.5) will."
  [{:keys [endpoint path]}]
  (str endpoint path))

(defn- failure
  [f]
  (try
    (f)
    nil
    (catch ExceptionInfo e (ex-data e))))

(defn- reason
  [f]
  (:cloazure.codec/reason (failure f)))

(deftest data-lake-path-listing-scalars
  (let [descriptor (fn [service]
                     (load/from-string
                      (json/encode-string
                       {:descriptor-version 1
                        :service {:id service :api-version "2026-06-06" :api-versions ["2026-06-06"]}
                        :clients {"root" {:name "root" :endpoint {:template "https://example.test"}}}
                        :operations {}
                        :types {"PathItem" {:kind "model" :name "PathItem"
                                            :properties [{:name "is-directory" :wire "isDirectory"
                                                          :type {:kind "boolean"}}
                                                         {:name "content-length" :wire "contentLength"
                                                          :type {:kind "int64"}}]}}})))
        type-ref {:kind :ref :name :PathItem}
        dfs (descriptor "storage.datalake")
        strings {"isDirectory" "true" "contentLength" "6"}]
    (is (= {:is-directory true :content-length 6} (codec/decode-value dfs type-ref strings)))
    (is (= {:is-directory false :content-length 0}
           (codec/decode-value dfs type-ref {"isDirectory" false "contentLength" 0})))
    (is (= :type-mismatch (reason #(codec/decode-value dfs type-ref {"isDirectory" "maybe"}))))
    (is (= :type-mismatch (reason #(codec/decode-value (descriptor "example") type-ref strings))))))

(deftest every-fixture-example
  (let [files (filter (fn [^File f] (str/ends-with? (.getName f) ".examples.edn")) (.listFiles ^File fixtures))]
    (is (= 8 (count files)))
    (doseq [^File file files
            :let [{:keys [examples] :as companion} (edn/read-string {:readers readers} (slurp file :encoding "UTF-8"))
                  descriptor (fixture (:descriptor companion))]
            {:keys [operation client-params request wire-request wire-response result result-meta] :as example} examples]
      (testing (str (.getName file) ": " (:name example))
        (let [encoded (codec/encode-request descriptor operation client-params request)]
          (is (= (select-keys wire-request [:method :url :query :headers])
                 (-> encoded (assoc :url (url encoded)) (select-keys [:method :url :query :headers]))))
          (is (= (contains? wire-request :body) (contains? encoded :body)))
          (is (= (comparable (:body wire-request)) (comparable (:body encoded)))))
        (let [decoded (codec/decode-response descriptor operation wire-response)]
          (is (= (comparable result) (comparable decoded)))
          (when result-meta
            (is (= result-meta (select-keys (meta decoded) [:cloazure/headers :cloazure/response]))))
          (when-not (map? decoded)
            (is (nil? (meta decoded)))))))))

(deftest xml-invalid-input
  (let [d (fixture "storage-xml.json")]
    (doseq [xml ["<!DOCTYPE EnumerationResults SYSTEM 'unreadable.dtd'><EnumerationResults/>"
                 "<!DOCTYPE EnumerationResults [<!ENTITY custom 'bad'>]><EnumerationResults><Tag>&custom;</Tag></EnumerationResults>"
                 "<EnumerationResults/><Unexpected/>"
                 "<EnumerationResults><Items><WrongItem/></Items></EnumerationResults>"
                 "<Unexpected/>"]]
      (let [e (failure #(codec/decode-response d :list-items {:status 200 :body xml}))]
        (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category e)))
        (is (= :invalid-xml (:cloazure.codec/reason e)))))
    (is (= :invalid-xml (reason #(codec/encode-request d :list-items {} {:page {:metadata {"bad key" "value"}}}))))
    (is (= :invalid-header-name
           (reason #(codec/encode-request d :list-items {} {:metadata {"bad key" "value"}}))))
    (is (= :ambiguous-key
           (reason #(codec/encode-request d :list-items {} {:metadata {"Owner" "a" "owner" "b"}}))))))

(deftest xml-text-round-trip
  (let [d (fixture "storage-xml.json")
        value {:tags ["line 1\r\nline 2" " \t " "a&b"]}
        {:keys [body]} (codec/encode-request d :list-items {} {:page value})]
    (is (= value (codec/decode-response d :list-items {:status 200 :body body})))))

(deftest xml-unwrapped-scalar-with-attribute
  (let [d (fixture "storage-xml.json")
        decode (fn [prefix]
                 (codec/decode-response d :list-items
                                        {:status 200 :body (str "<EnumerationResults>" prefix "</EnumerationResults>")}))
        encode (fn [prefix] (:body (codec/encode-request d :list-items {} {:page {:prefix prefix}})))]
    (is (= {:encoded true :content "%20a&b"}
           (:prefix (decode "<Prefix Encoded=\"true\">%20a&amp;b</Prefix>"))))
    (is (= {:encoded false :content " \t "}
           (:prefix (decode "<Prefix Encoded=\"false\"> \t </Prefix>"))))
    (is (= {:content ""} (:prefix (decode "<Prefix/>"))))
    (is (not (contains? (decode "") :prefix)))
    (is (= "<EnumerationResults><Prefix Encoded=\"false\">a&amp;b&#xD;</Prefix></EnumerationResults>"
           (encode {:encoded false :content "a&b\r"})))
    (is (= :invalid-xml
           (reason #(decode "<Prefix Encoded=\"true\">value<Unexpected/></Prefix>"))))
    (is (= :invalid-xml
           (reason #(encode {:content "value" "Unexpected" "child"}))))))

(deftest integer-boundaries
  (let [d (fixture "codec-edge-cases.json")
        t (fn [k] {:kind k})
        enc #(codec/encode-value d (t %1) %2)
        dec #(codec/decode-value d (t %1) %2)]
    (testing "exact values on both sides of the Long boundary"
      (is (= Long/MAX_VALUE (enc :uint64 Long/MAX_VALUE)))
      (is (= (biginteger 18446744073709551615N) (enc :uint64 18446744073709551615N)))
      (is (= (biginteger 9223372036854775808N) (enc :uint64 (biginteger 9223372036854775808N))))
      (is (= "{\"u\":18446744073709551615}"
             (json/encode-string {"u" (enc :uint64 18446744073709551615N)})))
      (is (instance? Long (dec :uint64 Long/MAX_VALUE)))
      (is (instance? BigInt (dec :uint64 (biginteger 9223372036854775808N))))
      (is (= 18446744073709551615N (dec :uint64 (biginteger 18446744073709551615N))))
      (is (instance? Long (dec :integer (biginteger Long/MIN_VALUE))))
      (is (= -9223372036854775809N (dec :integer (biginteger -9223372036854775809N))))
      (is (= 123456789012345678901234567890N (enc :integer 123456789012345678901234567890N))))
    (testing "boxed fixed-width integers stay exact"
      (doseq [n [(byte 37) (short 37) (int 37) (long 37)]]
        (is (= 37 (enc :integer n)))
        (is (= 37 (dec :integer n)))))
    (testing "ranges are rejected, not wrapped"
      (doseq [[kind value] [[:uint64 -1] [:uint64 18446744073709551616N] [:int32 2147483648]
                            [:int32 -2147483649] [:int64 9223372036854775808N]
                            [:safeint 9007199254740992] [:safeint -9007199254740992]]]
        (is (= :out-of-range (reason #(enc kind value))) (pr-str kind value)))
      (is (= 2147483647 (enc :int32 Integer/MAX_VALUE)))
      (is (= 9007199254740991 (enc :safeint 9007199254740991))))
    (testing "never coerced through double or decimal"
      (doseq [kind [:int32 :int64 :uint64 :integer]
              value [1.0 1.5 1.0M "1"]]
        (is (= :type-mismatch (reason #(enc kind value))) (pr-str kind value)))
      (is (= :type-mismatch (reason #(dec :int64 1.5M))))
      (is (= 2 (dec :int64 2.0M)))
      (is (= :type-mismatch (reason #(dec :int64 "2")))))
    (testing "floats and decimals"
      (is (= 1.5 (dec :float64 1.5M)))
      (is (= 12.5M (dec :decimal 12.5M)))
      (is (= 2.0 (dec :float32 2)))
      (is (= :out-of-range (reason #(enc :float64 Double/NaN))))
      (let [n 9223372036854775809N]
        (is (= (biginteger n) (enc :float64 n)))
        (is (= {"n" (biginteger n)} (enc :unknown {:n n})))
        (is (= (bigdec n) (enc :decimal n) (dec :decimal n)))))))

(deftest nullable-missing-default-and-constant
  (let [d (fixture "codec-edge-cases.json")
        edge {:kind :ref :name :EdgeTypes}
        spread #(:body (codec/encode-request d :echo-spread {} %))]
    (is (= {"nothing" nil} (codec/encode-value d edge {:nothing nil}))
        "nil for a nullable property is written as null")
    (is (= {} (codec/encode-value d edge {:text nil :labels nil}))
        "nil for a non-nullable property omits it")
    (is (= {} (codec/encode-value d edge {})) "optional constants are not filled in")
    (is (= {"always" true} (codec/encode-value d edge {:always true})))
    (is (= :constant-mismatch (reason #(codec/encode-value d edge {:always false}))))
    (is (= "{\"displayName\":\"demo\",\"eTag\":null}" (spread {:display-name "demo"}))
        "an omitted body property with a declared nil default is sent as null")
    (is (= "{\"displayName\":\"demo\",\"eTag\":\"x\"}" (spread {:display-name "demo" :e-tag "x"})))
    (is (= "{\"displayName\":\"demo\",\"eTag\":null}" (spread {:display-name "demo" :e-tag nil})))
    (is (= :missing-param (reason #(spread {:e-tag "x"}))))
    (is (= "{\"Extra\":[1],\"displayName\":\"demo\",\"eTag\":null}"
           (spread {:display-name "demo" "Extra" [1]}))
        "string keys in a spread request are additional properties")
    (is (= :ambiguous-key (reason #(spread {:display-name "demo" "displayName" "x"}))))
    (is (= {:items [nil]} (codec/decode-value d edge {"items" [nil]})))
    (is (= {} (codec/decode-value d edge {"text" nil "labels" nil}))
        "null for an optional non-nullable property decodes as absent")
    (is (= {:nothing nil :opaque nil} (codec/decode-value d edge {"nothing" nil "opaque" nil}))
        "null stays nil for nullable and unknown properties")
    (is (= {:display-name nil} (codec/decode-value d {:kind :ref :name :Spread} {"displayName" nil}))
        "null for a required property is kept, so validation reports it")
    (is (nil? (codec/decode-value d {:kind :string} nil)) "null decodes to nil outside models")))

(deftest model-keys-and-ambiguity
  (let [d (fixture "codec-edge-cases.json")
        edge {:kind :ref :name :EdgeTypes}]
    (is (= :unknown-key (reason #(codec/encode-value d edge {:not-a-property 1}))))
    (is (= [:unknown-key [:extra :future-count]]
           ((juxt :cloazure.codec/reason :cloazure.codec/path)
            (failure #(codec/encode-value d edge {:extra {:future-count 9}})))))
    (is (= :ambiguous-key (reason #(codec/encode-value d edge {"IPv6Address" "::1"})))
        "a string key equal to a declared wire name is ambiguous")
    (is (= {"Mixed" "x" "text" "t"} (codec/encode-value d edge {:text "t" "Mixed" "x"})))
    (is (= {"labels" {"env" "dev"}} (codec/encode-value d edge {:labels {:env "dev"}}))
        "unqualified keyword dictionary keys are written by name")
    (is (= :type-mismatch (reason #(codec/encode-value d edge {:labels {:a/b "x"}}))))
    (is (= :ambiguous-key (reason #(codec/encode-value d edge {:labels {:env "a" "env" "b"}}))))
    (is (= {:labels {"KeepCase" "yes"} :opaque {"a" {"B" 1.5}}}
           (codec/decode-value d edge {"labels" {"KeepCase" "yes"} "opaque" {"a" {"B" 1.5M}}}))
        "dict and unknown keys stay strings; unknown floats are Doubles")
    (testing ":keys :wire uses wire-name keywords for model properties"
      (let [opts {:keys :wire}]
        (is (= {"IPv6Address" "::1" "createdAt" "2024-01-02T03:04:05Z"}
               (codec/encode-value d edge {:IPv6Address "::1" :createdAt (Instant/parse "2024-01-02T03:04:05Z")} opts)))
        (is (= {:IPv6Address "::1" "other" 1}
               (codec/decode-value d edge {"IPv6Address" "::1" "other" 1} opts)))
        (is (= :unknown-key (reason #(codec/encode-value d edge {:i-pv6-address "::1"} opts))))))))

(deftest discriminators
  (let [d (fixture "polymorphic.json")
        pet {:kind :ref :name :Pet}]
    (is (= {"petKind" "cat" "displayName" "Milo" "livesLeft" 9}
           (codec/encode-value d pet {:pet-kind "cat" :display-name "Milo" :lives-left 9})))
    (is (= {"petKind" "cat" "displayName" "Milo"}
           (codec/encode-value d {:kind :ref :name :Cat} {:display-name "Milo"}))
        "a required constant discriminator is filled in")
    (is (= :unknown-key (reason #(codec/encode-value d pet {:pet-kind "bird" :lives-left 9})))
        "an unknown discriminator encodes against the base model")
    (is (= {"petKind" "bird"} (codec/encode-value d pet {:pet-kind "bird"})))))

(deftest read-only-and-request-parameters
  (let [d (fixture "kv-secrets-mini.json")
        client {:vault-base-url "https://v.vault.azure.net"}
        set-secret #(codec/encode-request d :set-secret client %)]
    (is (= "{\"value\":\"x\"}" (:body (set-secret {:secret-name "s" :parameters {:value "x" :id "ignored"}})))
        "read-only properties are not sent")
    (is (= :missing-param (reason #(set-secret {:secret-name "s"}))))
    (is (= :missing-param (reason #(set-secret {:parameters {:value "x"}}))))
    (is (= :unknown-key (reason #(set-secret {:secret-name "s" :parameters {:value "x"} :bogus 1}))))
    (is (= :constant-param (reason #(set-secret {:secret-name "s" :parameters {:value "x"}
                                                 :content-type "text/plain"}))))
    (is (= :missing-param (reason #(codec/encode-request d :get-secret {} {:secret-name "s"})))
        "a required client endpoint parameter without a value")
    (is (= "https://other" (:endpoint (codec/encode-request d :get-secret client
                                                            {:secret-name "s" :vault-base-url "https://other"}))))
    (is (= "7.5" (get-in (codec/encode-request d :get-secret client {:secret-name "s" :api-version nil})
                         [:query "api-version"]))
        "nil for a non-nullable parameter falls back to the client value or default")
    (is (= "/secrets/a%2Fb%20c%25%C3%A9/" (:path (codec/encode-request d :get-secret client {:secret-name "a/b c%é"}))))
    (is (= :unknown-operation (reason #(codec/encode-request d :absent client {}))))
    (is (= :invalid-option (reason #(codec/encode-request d :get-secret client {} {:keys :camel}))))))

(deftest did-you-mean-hints
  (let [d (fixture "kv-secrets-mini.json")
        client {:vault-base-url "https://v.vault.azure.net"}
        hint (juxt :cloazure.codec/reason :cloazure.codec/path :cloazure/suggestions)]
    (is (= [:unknown-operation [:get-secrte] [:get-secret]]
           (hint (failure #(codec/encode-request d :get-secrte client {})))))
    (is (= [:unknown-key [:secret-nmae] [:secret-name]]
           (hint (failure #(codec/encode-request d :get-secret client {:secret-nmae "s"})))))
    (is (= [:unknown-key [:parameters :valeu] [:value]]
           (hint (failure #(codec/encode-request d :set-secret client {:secret-name "s" :parameters {:valeu "x"}})))))
    (is (= [:unknown-key [:parameters :contnetType] [:contentType]]
           (hint (failure #(codec/encode-request d :set-secret client
                                                 {:secret-name "s" :parameters {:value "x" :contnetType "t"}}
                                                 {:keys :wire}))))
        ":keys :wire suggests wire-name keywords")
    (is (= "Unknown parameter of operation get-secret at [:secret-nmae]; did you mean :secret-name?"
           (try (codec/encode-request d :get-secret client {:secret-nmae "s"})
                (catch ExceptionInfo e (ex-message e)))))
    (let [data (failure #(codec/encode-request d :get-secret client {:secret-name "s" :bogus 1}))]
      (is (= :unknown-key (:cloazure.codec/reason data)))
      (is (not (contains? data :cloazure/suggestions)) "a far-off name gets no suggestion"))))

(deftest path-encoding-and-styles
  (let [arm (fixture "arm-resource-group-mini.json")
        edge (fixture "codec-edge-cases.json")
        client {:subscription-id "sub"}]
    (is (= "/sub/rg/x%2Fy:@!$&'()*+,;=%41"
           (:path (codec/encode-request arm :delete-resource client {:resource-id "sub/rg/x%2Fy:@!$&'()*+,;=%41"})))
        "allow-reserved keeps reserved characters and percent-encoded triplets")
    (is (= "/a%20b%25zz" (:path (codec/encode-request arm :delete-resource client {:resource-id "a b%zz"}))))
    (is (= "/search/a%2Cb,c%20d"
           (:path (codec/encode-request edge :search {} {:segments ["a,b" "c d"]})))
        "array items are escaped individually and joined with a literal comma")
    (is (= "/search/%C3%A9%2F"
           (:path (codec/encode-request edge :search {} {:segments ["\u00e9/"]})))
        "each UTF-8 byte is escaped using two uppercase hex digits")
    (let [{:keys [query headers]} (codec/encode-request edge :search {} {:segments [] :csv [] :multi [] :enabled false})]
      (is (= {"csv" "" "multi" [] "enabled" "false"} query))
      (is (= {} headers)))
    (is (= :null-value (reason #(codec/encode-request edge :search {} {:segments ["a" nil]}))))
    (is (= :type-mismatch (reason #(codec/encode-request edge :search {} {:segments "a"}))))))

(deftest wire-key-requests
  (let [d (fixture "kv-secrets-mini.json")
        client {:vault-base-url "https://v.vault.azure.net"}]
    (is (= {:method :put :endpoint "https://v.vault.azure.net" :path "/secrets/s"
            :query {"api-version" "7.5"} :headers {"content-type" "application/json"}
            :body "{\"contentType\":\"text/plain\",\"value\":\"x\"}"}
           (codec/encode-request d :set-secret client
                                 {:secret-name "s" :parameters {:value "x" :contentType "text/plain"}}
                                 {:keys :wire})))
    (let [result (codec/decode-response d :get-secret
                                        {:status 200 :headers {"etag" "e"} :body "{\"contentType\":\"t\"}"}
                                        {:keys :wire})]
      (is (= {:contentType "t"} result))
      (is (= {:ETag "e"} (:cloazure/headers (meta result))))))
  (is (= {"x-request-id" "1"}
         (:headers (codec/encode-request (fixture "codec-edge-cases.json") :search {} {:segments ["a"] :request-id "1"}))))
  ;; Rename the X-Request-ID header's wire name to "csv" so it collides with the csv query parameter.
  (let [data (-> (json/decode (slurp (io/file fixtures "codec-edge-cases.json") :encoding "UTF-8") {:bigdecimals? true})
                 (assoc-in ["operations" "search" "params" 8 "wire"] "csv"))
        d (load/from-string (json/encode-string data))]
    (is (= :ambiguous-key (reason #(codec/encode-request d :search {} {:segments ["a"] :csv ["b"]} {:keys :wire})))
        "a query and a header with the same wire name cannot be addressed by wire key")
    (is (= [{"csv" "b"} {"csv" "1"}]
           ((juxt :query :headers) (codec/encode-request d :search {} {:segments ["a"] :csv ["b"] :request-id "1"})))
        "kebab keys still address the colliding query and header separately")))

(deftest unions-headers-and-bodies
  (let [d (fixture "codec-edge-cases.json")
        choice {:kind :union :variants [{:kind :int32} {:kind :string}]}]
    (is (= "7" (codec/decode-value d choice "7")) "JSON strings never decode as numbers in bodies")
    (is (= 7 (codec/decode-value d choice 7)))
    (is (= :no-union-variant (reason #(codec/encode-value d choice true))))
    (is (= :cognitect.anomalies/fault
           (:cognitect.anomalies/category (failure #(codec/decode-value d choice true)))))
    (testing "variants are tried in order and the first match wins"
      (let [numbers {:kind :union :variants [{:kind :int32} {:kind :int64} {:kind :float64}]}
            widest {:kind :union :variants [{:kind :float64} {:kind :int32}]}]
        (is (= 1099511627776 (codec/encode-value d numbers 1099511627776))
            "an int32 range failure falls through to int64")
        (is (= 1.5 (codec/encode-value d numbers 1.5)))
        (is (= 7.0 (codec/decode-value d widest 7)) "float64 listed first decodes before int32")
        (is (= ["a"] (codec/encode-value d {:kind :union :variants [{:kind :string}
                                                                    {:kind :dict :values {:kind :string}}
                                                                    {:kind :array :items {:kind :string}}]}
                                         ["a"])))))
    (testing "nil only matches nullable variants"
      (is (nil? (codec/encode-value d {:kind :union :variants [{:kind :string} {:kind :nullable :type {:kind :int32}}]} nil)))
      (is (nil? (codec/encode-value d {:kind :union :variants [{:kind :boolean} {:kind :unknown}]} nil)))
      (is (= :no-union-variant (reason #(codec/encode-value d choice nil))))
      (is (= {"a" 1} (codec/encode-value d {:kind :union :variants [{:kind :nullable :type {:kind :string}}
                                                                    {:kind :dict :values {:kind :int32}}]}
                                         {"a" 1}))
          "a nullable wrapper is skipped by its inner kind"))
    (is (= :unsupported-media-type
           (reason #(codec/encode-request (assoc-in d [:operations :echo-types :body :content-types] ["application/yaml"])
                                          :echo-types {} {:parameters {}}))))
    (is (= "text" (codec/decode-body d {:kind :string} "text" "text/plain; charset=utf-8")))
    (is (= "text" (codec/decode-body d {:kind :string} "\"text\"" "application/json")))
    (is (nil? (codec/decode-body d nil "ignored" "application/json")))
    (is (= :undeclared-status (reason #(codec/decode-response d :search {:status 200 :headers {} :body nil}))))
    (is (= :cognitect.anomalies/fault
           (:cognitect.anomalies/category
            (failure #(codec/decode-response d :echo-types {:status 200 :headers {} :body "{\"flag\":\"yes\"}"})))))))

(deftest json-merge-patch-bodies
  (let [media "application/merge-patch+json"
        edge (fixture "codec-edge-cases.json")
        patch (-> edge
                  (assoc-in [:operations :echo-types :body :content-types] [media])
                  (assoc-in [:operations :echo-spread :body :content-types] [media])
                  (update-in [:types :EdgeTypes :properties] conj
                             {:name :nested :wire "nested" :type {:kind :ref :name :EdgeTypes}}
                             {:name :objects :wire "objects" :type {:kind :array :items {:kind :ref :name :EdgeTypes}}}))
        encode #(codec/encode-request (assoc %1 :cloazure/index (index/build %1))
                                      :echo-types {} {:parameters %2})]
    (is (= {"text" nil "flag" false "labels" {"keep" "x" "remove" nil}
            "nested" {"text" nil} "objects" [{"flag" false}] "extra" {"remove" nil}}
           (json/decode (:body (encode patch {:text nil :flag false :labels {"keep" "x" :remove nil}
                                              :nested {:text nil} :objects [{:text nil :flag false}]
                                              :extra {"remove" nil}})))))
    (is (= "{}" (:body (encode patch {}))))
    (let [literal {:name :kind :wire "kind" :required true :type {:kind :constant :value "edge"}}]
      (is (= "{\"kind\":\"edge\"}"
             (:body (encode (update-in patch [:types :EdgeTypes :properties] conj literal) {:kind nil})))))
    (is (= :null-value (reason #(encode patch {:objects [nil]}))))
    (is (= "{\"flag\":false}" (:body (encode edge {:text nil :flag false}))))
    (is (= :null-value (reason #(encode edge {:labels {"remove" nil}}))))
    (is (= "{\"displayName\":null,\"extra\":null}"
           (:body (codec/encode-request patch :echo-spread {} {:display-name nil "extra" nil}))))
    (is (= "{\"displayName\":null,\"eTag\":null}"
           (:body (codec/encode-request patch :echo-spread {} {:display-name nil :e-tag nil}))))
    (let [kv (-> (fixture "kv-secrets-mini.json")
                 (update-in [:cloazure/index :operation-params :set-secret :by-name :content-type]
                            assoc :constant media))]
      (is (= "{\"value\":null}"
             (:body (codec/encode-request kv :set-secret {:vault-base-url "https://v"}
                                          {:secret-name "s" :parameters {:value nil :id nil}})))))
    (let [d (load/from-file (io/file goldens "appconfig" "2026-04-01.json"))
          patch-snapshot #(codec/encode-request d :update-snapshot {:endpoint "https://test.azconfig.io"}
                                                {:name "s" :content-type % :entity {:status nil}})]
      (is (= [media "application/json"] (get-in d [:operations :update-snapshot :body :content-types])))
      (is (= "{\"status\":null}" (:body (patch-snapshot "Application/Merge-Patch+Json; charset=utf-8"))))
      (is (= "{}" (:body (patch-snapshot "application/json")))))))

(deftest response-header-types
  (let [d (-> (fixture "paging-continuation.json")
              (assoc-in [:operations :list-items :responses 0 :headers]
                        [{:name :count :wire "x-count" :type {:kind :int64}}
                         {:name :ok :wire "X-OK" :type {:kind :boolean}}
                         {:name :at :wire "Date" :type {:kind :datetime :encoding :rfc7231}}
                         {:name :ids :wire "x-ids" :type {:kind :array :items {:kind :int32}}}]))
        result (codec/decode-response d :list-items
                                      {:status 200
                                       :headers {"x-count" "18446744073709551615" "x-ok" "TRUE"
                                                 "date" "Tue, 02 Jan 2024 03:04:05 GMT" "x-ids" "1, 2"}
                                       :body "{\"value\":[]}"})]
    (is (= {:count 18446744073709551615N :ok true :at (Instant/parse "2024-01-02T03:04:05Z") :ids [1 2]}
           (:cloazure/headers (meta result))))))

(deftest response-metadata-on-array
  (let [d (update-in (fixture "paging-continuation.json") [:operations :list-items :responses 0]
                     assoc :type {:kind :array :items {:kind :string}}
                     :headers [{:name :count :wire "x-count" :type {:kind :int32}}])
        response {:status 200 :headers {"x-count" "1"} :body "[\"first\"]"}
        result (codec/decode-response d :list-items response)]
    (is (= ["first"] result))
    (is (= {:count 1} (:cloazure/headers (meta result))))
    (is (= (select-keys response [:status :headers]) (:cloazure/response (meta result))))))

(deftest golden-descriptors
  (testing "Key Vault set-secret/get-secret round-trip the live acceptance values offline"
    (let [d (load/from-file (io/file goldens "keyvault.secrets" "7.6.json"))
          client {:vault-base-url "https://v.vault.azure.net/"}
          attrs {:enabled true :expires (Instant/parse "2030-01-02T03:04:05Z")
                 :not-before (Instant/parse "2024-01-02T03:04:05Z") :created (Instant/parse "2024-01-01T00:00:00Z")}
          request (codec/encode-request d :set-secret client
                                        {:secret-name "s" :parameters {:value "v" :content-type "text/plain"
                                                                       :tags {"Owner" "fixture" "env" "dev"}
                                                                       :secret-attributes attrs}})
          wire-body "{\"attributes\":{\"created\":1704067200,\"enabled\":true,\"exp\":1893553445,\"nbf\":1704164645,\"recoveryLevel\":\"Recoverable\"},\"contentType\":\"text/plain\",\"id\":\"https://v.vault.azure.net/secrets/s/1\",\"tags\":{\"Owner\":\"fixture\",\"env\":\"dev\"},\"value\":\"v\"}"]
      (is (= {:method :put :endpoint "https://v.vault.azure.net/" :path "/secrets/s"
              :query {"api-version" "7.6"} :headers {"accept" "application/json" "content-type" "application/json"}
              :body "{\"attributes\":{\"enabled\":true,\"exp\":1893553445,\"nbf\":1704164645},\"contentType\":\"text/plain\",\"tags\":{\"Owner\":\"fixture\",\"env\":\"dev\"},\"value\":\"v\"}"}
             request))
      (is (= "/secrets/s/" (:path (codec/encode-request d :get-secret client {:secret-name "s"}))))
      (is (= {:value "v" :content-type "text/plain" :id "https://v.vault.azure.net/secrets/s/1"
              :tags {"Owner" "fixture" "env" "dev"}
              :attributes {:enabled true :expires (:expires attrs) :not-before (:not-before attrs)
                           :created (:created attrs) :recovery-level "Recoverable"}}
             (codec/decode-response d :get-secret {:status 200 :headers {"content-type" "application/json"}
                                                   :body wire-body})))))
  (testing "ARM resource group create keeps the envelope and drops read-only fields"
    (let [d (load/from-file (io/file goldens "arm.resources" "2025-04-01.json"))
          request (codec/encode-request d :resource-groups-create-or-update {:subscription-id "sub"}
                                        {:resource-group-name "rg" :parameters {:location "westus" :id "x" :name "rg"
                                                                                :tags {"a" "b"}}})]
      (is (= ["https://management.azure.com" "/subscriptions/sub/resourcegroups/rg" "2025-04-01"]
             [(:endpoint request) (:path request) (get-in request [:query "api-version"])]))
      (is (= "{\"location\":\"westus\",\"tags\":{\"a\":\"b\"}}" (:body request)))))
  (testing "App Configuration vendor JSON media types, multi tags and csv enum arrays"
    (let [d (load/from-file (io/file goldens "appconfig" "2024-09-01.json"))
          get-kv (codec/encode-request d :get-key-value {:endpoint "https://c.azconfig.io"}
                                       {:key "a/b" :select ["key" "value"] :tags ["t=1" "u=2"]})
          put-kv (codec/encode-request d :put-key-value {:endpoint "https://c.azconfig.io"}
                                       {:key "k" :content-type "application/vnd.microsoft.appconfig.kv+json"
                                        :entity {:value "v"}})
          result (codec/decode-response d :get-key-value
                                        {:status 200
                                         :headers {"content-type" "application/vnd.microsoft.appconfig.kv+json"
                                                   "etag" "\"e\""}
                                         :body "{\"key\":\"k\",\"value\":\"v\"}"})]
      (is (= "/kv/a%2Fb" (:path get-kv)))
      (is (= {"$Select" "key,value" "tags" ["t=1" "u=2"]} (dissoc (:query get-kv) "api-version")))
      (is (= "{\"value\":\"v\"}" (:body put-kv)))
      (is (= "application/vnd.microsoft.appconfig.kv+json" (get-in put-kv [:headers "content-type"])))
      (is (= {:key "k" :value "v"} result))))
  (testing "every golden operation's declared response types decode an empty object"
    (doseq [^File file (filter (fn [^File f] (str/ends-with? (.getName f) ".json")) (file-seq goldens))
            :let [d (load/from-file file)]
            [op {:keys [responses]}] (:operations d)
            {:keys [status type]} responses
            :when (and type (= :ref (:kind type)) (= :model (get-in d [:types (:name type) :kind])))]
      (is (= {} (codec/decode-response d op {:status (first status) :headers {} :body "{}"}))
          (str file " " op)))))

;; Property tests -----------------------------------------------------------------

(def ^:private trials 200)

(def ^:private gen-text
  "Strings over every Unicode scalar value, not only ASCII."
  (gen/fmap (fn [code-points] (String. (int-array code-points) 0 (count code-points)))
            (gen/vector (gen/one-of [(gen/choose 0 0xD7FF) (gen/choose 0xE000 0x10FFFF)]))))

(def ^:private gen-instant
  (gen/let [seconds (gen/large-integer* {:min (.getEpochSecond (Instant/parse "0000-01-01T00:00:00Z"))
                                         :max (.getEpochSecond (Instant/parse "9999-12-31T23:59:59Z"))})
            nanos (gen/choose 0 999999999)]
    (Instant/ofEpochSecond seconds nanos)))

(def ^:private scalar-gens
  "Generators for scalar TypeRefs whose values survive a JSON round trip."
  {{:kind :string} gen-text
   {:kind :boolean} gen/boolean
   {:kind :int32} (gen/large-integer* {:min Integer/MIN_VALUE :max Integer/MAX_VALUE})
   {:kind :int64} gen/large-integer
   {:kind :float64} (gen/double* {:infinite? false :NaN? false})
   {:kind :datetime :encoding :rfc3339} gen-instant
   {:kind :duration :encoding :iso8601} (gen/fmap (fn [[s n]] (Duration/ofSeconds s n))
                                                  (gen/tuple gen/large-integer (gen/choose 0 999999999)))
   {:kind :date} (gen/fmap #(LocalDate/ofEpochDay %) (gen/choose -719528 2932896))
   {:kind :time} (gen/fmap #(LocalTime/ofNanoOfDay %) (gen/large-integer* {:min 0 :max 86399999999999}))
   {:kind :bytes :encoding :base64} gen/bytes
   {:kind :bytes :encoding :base64url} gen/bytes})

(def ^:private gen-type-ref
  (gen/recursive-gen
   (fn [inner]
     (gen/one-of [(gen/fmap #(hash-map :kind :array :items %) inner)
                  (gen/fmap #(hash-map :kind :dict :values %) inner)
                  (gen/fmap #(hash-map :kind :nullable :type %) inner)]))
   (gen/elements (keys scalar-gens))))

(defn- gen-value
  [{:keys [kind] :as type-ref}]
  (case kind
    :array (gen/vector (gen-value (:items type-ref)) 0 4)
    :dict (gen/map gen-text (gen-value (:values type-ref)) {:max-elements 4})
    :nullable (gen/one-of [(gen/return nil) (gen-value (:type type-ref))])
    (scalar-gens type-ref)))

(defspec values-round-trip-through-json trials
  (let [d (fixture "codec-edge-cases.json")]
    (prop/for-all [[type-ref value] (gen/bind gen-type-ref #(gen/tuple (gen/return %) (gen-value %)))]
                  (let [wire (-> (codec/encode-value d type-ref value)
                                 (json/encode-string)
                                 (json/decode {:bigdecimals? true}))]
                    (= (comparable value) (comparable (codec/decode-value d type-ref wire)))))))

(defspec path-parameters-percent-encode-every-utf8-byte trials
  (let [d (fixture "kv-secrets-mini.json")
        client {:vault-base-url "https://v.vault.azure.net"}]
    (prop/for-all [s (gen/not-empty gen-text)]
                  (let [path (:path (codec/encode-request d :get-secret client {:secret-name s}))
                        segment (subs path (count "/secrets/") (dec (count path)))]
                    (and (re-matches #"(?:[A-Za-z0-9._~-]|%[0-9A-F]{2})+" segment)
                         (= s (URLDecoder/decode segment StandardCharsets/UTF_8)))))))
