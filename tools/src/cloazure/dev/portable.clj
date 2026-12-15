(ns cloazure.dev.portable
  "Checks that every .cljc namespace under modules/*/src loads and works in
   Babashka as well as on the JVM (CONTRIBUTING.md, Code).

     bb portable

   Babashka reads the :clj branch of reader conditionals unless a :bb branch
   comes first, so a .cljc namespace must only use host classes and
   libraries that Babashka includes. bb.edn puts the module source
   directories that hold .cljc files on the classpath."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.credential :as credential]
            [cloazure.core.errors :as errors]
            [cloazure.core.protocols :as protocols]
            [cloazure.core.util :as util]
            [cloazure.descriptor.index :as index]
            [cloazure.malli.impl.forms :as forms])
  (:import (java.io File)))

(set! *warn-on-reflection* true)

(defn- portable-namespaces
  "Every .cljc namespace under modules/*/src."
  []
  (for [^File module (sort (.listFiles (io/file "modules")))
        :let [src (io/file module "src")]
        :when (.isDirectory src)
        ^File f (sort (file-seq src))
        :when (str/ends-with? (.getName f) ".cljc")]
    (-> (str (.relativize (.toPath src) (.toPath f)))
        (str/replace #"\.cljc$" "")
        (str/replace File/separator ".")
        (str/replace "_" "-")
        (symbol))))

(defn- category [f]
  (try (f) nil
       (catch clojure.lang.ExceptionInfo e (:cognitect.anomalies/category (ex-data e)))))

(deftest every-cljc-namespace-loads
  (let [nses (portable-namespaces)]
    (is (seq nses))
    (doseq [ns-sym nses]
      (is (nil? (require ns-sym)) (str ns-sym)))))

(deftest anomaly-and-util
  (is (= anomaly/incorrect (category #(anomaly/incorrect! "bad"))))
  (is (= "title" (util/lower-case "TITLE")))
  (is (= "6869" (util/hex (.getBytes "hi")))))

(deftest credentials
  (let [key (credential/key-credential "secret")]
    (is (credential/key-credential? key))
    (is (= "KeyCredential[REDACTED]" (pr-str key)))
    (is (= "rotated" (credential/key-value (credential/update-key! key "rotated"))))
    (is (= anomaly/incorrect (category #(credential/key-credential "")))))
  (is (credential/token-credential?
       (with-meta {} {`credential/get-token (fn [_ _] nil)}))))

(deftest wire-contracts
  (is (protocols/http-client? (with-meta {} {`protocols/send! (fn [_ _] nil)})))
  (is (protocols/valid-request? {:method :get :url "https://example.test/x"
                                 :headers {"accept" "application/json"}}))
  (is (not (protocols/valid-request? {:method :get :url "not a url"}))))

(deftest service-errors
  (is (= {:error {:code "NotFound" :message "gone"} :code "NotFound" :message "gone"}
         (errors/parse-error {"error" {"code" "NotFound" "message" "gone"}})))
  (is (= [{:scheme "Bearer" :params {"authorization" "https://login.test"}}]
         (errors/parse-www-authenticate "Bearer authorization=\"https://login.test\"")))
  (let [data (ex-data (errors/response->ex-info
                       {:status 404
                        :headers {"content-type" "application/json; charset=utf-8"
                                  "x-ms-request-id" "id-1"}
                        :body "{\"error\":{\"code\":\"NotFound\",\"message\":\"gone\"}}"}))]
    (is (= anomaly/not-found (:cognitect.anomalies/category data)))
    (is (= "gone" (:cognitect.anomalies/message data)))
    (is (= "NotFound" (:error-code data)))
    (is (= "id-1" (:request-id data)))))

(deftest descriptor-derivation
  (let [descriptor {:service {:id "demo" :api-version "1" :api-versions ["1"]}
                    :clients {"Demo" {:name "Demo" :endpoint {:template "https://demo.test"
                                                              :params []}}}
                    :operations {}
                    :types {}}]
    (is (= ["Demo"] (get-in (index/build descriptor) [:client-tree :roots])))
    (is (= anomaly/incorrect
           (category #(index/build (assoc-in descriptor [:service :api-version] "2")))))
    (is (= [:sequential :string]
           (forms/type-schema-form descriptor {:kind :array :items {:kind :string}}
                                   :response :kebab)))))

(defn -main
  "Runs the checks and exits non-zero on failure."
  [& _]
  (let [{:keys [fail error]} (run-tests 'cloazure.dev.portable)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
