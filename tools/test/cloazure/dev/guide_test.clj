(ns cloazure.dev.guide-test
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [cloazure.dev.guide :as guide]
            [cloazure.descriptor.load :as load])
  (:import (java.io File)))

(set! *warn-on-reflection* true)

(defn- temp-guide ^File [text]
  (doto (File/createTempFile "guide" ".md")
    (.deleteOnExit)
    (spit text)))

(def ^:private fence "```")

(deftest steps-read-blocks-and-expectations
  (let [md (str "# Guide\n\n" fence "clojure\n(def a 1)\n\n(+ a 1)\n;; => 2\n" fence "\n\n"
                fence "edn\n{:not :run}\n" fence "\n\n"
                fence "clojure\n(str \"https://example\")\n;; => \"https://example\"\n" fence "\n")]
    (is (= ['(def a 1) '(+ a 1) '(str "https://example")] (map :form (guide/steps md))))
    (is (= [nil 2 "https://example"] (map :expect (guide/steps md))))
    (is (= "https://real" (:expect (last (guide/steps md {"https://example" "https://real"})))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"doesn't occur"
                          (guide/steps md {"https://missing" "x"})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must follow a form"
                          (guide/steps (str fence "clojure\n;; => 1\n(inc 0)\n" fence "\n"))))))

(deftest run-checks-expectations-and-check-only-compiles
  (let [ok (temp-guide (str fence "clojure\n(def a 41)\n(inc a)\n;; => 42\n" fence "\n"))
        wrong (temp-guide (str fence "clojure\n(inc 1)\n;; => 3\n" fence "\n"))
        side-effect (temp-guide (str fence "clojure\n(throw (ex-info \"ran\" {}))\n" fence "\n"))
        unresolved (temp-guide (str fence "clojure\n(no-such-fn 1)\n" fence "\n"))
        service (temp-guide (str fence "clojure\n(require '[cloazure.client :as az] '[cloazure.core.credential :as credential] '[cloazure.descriptor.load :as load])\n"
                                 "(def kv (az/client {:descriptor (load/from-file \"emitter/test/goldens/descriptors/keyvault.secrets/7.6.json\")\n"
                                 "                    :endpoint \"https://example.vault.azure.net\"\n"
                                 "                    :credential (reify credential/TokenCredential (get-token [_ _]))}))\n"
                                 "(az/defservice guide-test-ops kv)\n"
                                 "(:arglists (meta #'guide-test-ops/get-secret))\n;; => ([] [request] [request opts])\n"
                                 "(:cloazure.client/wrapper (meta #'guide-test-ops.async/get-secret))\n;; => :async\n" fence "\n"))]
    (is (= 41 @(ns-resolve (guide/run (str ok)) 'a)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unexpected value" (guide/run (str wrong))))
    (is (guide/check (str side-effect)) "check compiles without evaluating")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"line 2 \(block 1\) failed: .*no-such-fn"
                          (guide/check (str unresolved))))
    (is (guide/check (str service)) "check skips calls into a defservice namespace")
    (is (guide/run (str service)))))

(def ^:private guides
  "Each guide and the golden descriptors its operations come from, when the
   emitter has them."
  {"README.md" ["keyvault.secrets/7.6.json" "arm.resources/2025-04-01.json"]
   "docs/services/keyvault-secrets.md" ["keyvault.secrets/7.6.json"]
   "docs/services/keyvault-keys.md" []
   "docs/services/keyvault-certificates.md" []
   "docs/services/appconfig.md" ["appconfig/2026-04-01.json"]
   "docs/services/storage-queue.md" []
   "docs/services/storage-fileshare.md" []
   "docs/services/storage-blob.md" []
   "docs/services/storage-datalake.md" []
   "docs/services/arm-resources.md" ["arm.resources/2025-04-01.json"]
   "docs/services/loadtesting.md" []
   "docs/services/monitor-query-metrics.md" []
   "docs/services/monitor-query-logs.md" []
   "docs/services/document-intelligence.md" []})

(deftest guides-compile-against-the-current-api
  (is (= (set (keys guides))
         (into #{"README.md"} (map #(str "docs/services/" (.getName ^File %)))
               (filter #(.endsWith (.getName ^File %) ".md") (.listFiles (io/file "docs" "services")))))
      "Every service guide is checked")
  (doseq [[path goldens] guides]
    (testing path
      (is (guide/check path))
      (when (seq goldens)
        (let [ops (into #{} (mapcat #(keys (:operations (load/from-file (io/file "emitter" "test" "goldens" "descriptors" %)))))
                        goldens)]
          (is (= #{} (set/difference (guide/ops path) ops))
              "Every :op exists in a descriptor"))))))
