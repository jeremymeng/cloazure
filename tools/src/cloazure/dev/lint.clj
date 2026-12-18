(ns cloazure.dev.lint
  "Repository lint gate (docs/architecture.md §12).

    clojure -M:lint       clj-kondo, reflection warnings in module src/,
                          services/*/test and docs/demo.clj, cljfmt check
                          (.cljfmt.edn) over modules, services/*/test, tools,
                          build.clj and docs/demo.clj, plus an :invalid-arity
                          check against the golden generated facade
    clojure -M:lint fix   rewrite misformatted files with cljfmt"
  (:require [cljfmt.config :as config]
            [cljfmt.core :as cljfmt]
            [clj-kondo.core :as kondo]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (clojure.lang Compiler DynamicClassLoader)
           (java.io File PrintWriter StringWriter)))

(set! *warn-on-reflection* true)

(def modules
  "Module directory names under modules/."
  ["core" "http-jdk" "identity" "identity-java" "descriptor"
   "client" "malli" "otel" "async" "test"])

(defn- existing
  [paths]
  (filterv #(.exists (io/file %)) paths))

(defn- src-dirs
  []
  (existing (map #(str "modules/" % "/src") modules)))

(defn- service-test-dirs
  []
  (->> (.listFiles (io/file "services"))
       (keep (fn [^File dir] (let [test (io/file dir "test")] (when (.isDirectory test) (str test)))))
       (sort)))

(def ^:private demo-file "docs/demo.clj")

(defn- lint-paths
  "Paths checked by clj-kondo and cljfmt."
  []
  (existing (concat (map #(str "modules/" % "/src") modules)
                    (map #(str "modules/" % "/test") modules)
                    (service-test-dirs)
                    ["tools/src" "tools/test" "build.clj" demo-file])))

(def ^:private cljfmt-options
  "Project cljfmt options from .cljfmt.edn, so CI matches editor formatting."
  (delay (config/load-config ".cljfmt.edn")))

(defn- reformat
  [s]
  (cljfmt/reformat-string s @cljfmt-options))

(defn- clojure-files
  [path]
  (->> (file-seq (io/file path))
       (filter (fn [^File f] (and (.isFile f) (re-find #"\.clj[cs]?$" (.getName f)))))
       (sort)))

(defn- run-kondo
  []
  (let [results (kondo/run! {:lint (lint-paths)})
        {:keys [error warning]} (:summary results)]
    (kondo/print! results)
    (zero? (+ (or error 0) (or warning 0)))))

(def ^:private facade-fixture "modules/client/test/cloazure/facade_fixture")

(defn- facade-arity-check
  "Lints a consumer of the golden generated facade: kondo must accept the
   three client-first arities and report a call without a client."
  []
  (let [consumer (str "(ns facade-consumer (:require [cloazure.facade-fixture.keyvault.secrets.v7-6 :as kv]))\n"
                      "(kv/get-secret nil)\n"
                      "(kv/get-secret nil {})\n"
                      "(kv/get-secret nil {} {})\n"
                      "(kv/get-secret)\n")
        result (with-in-str consumer
                 (kondo/run! {:lint [facade-fixture "-"] :filename "facade_consumer.clj"}))
        findings (filter #(#{:error :warning} (:level %)) (:findings result))]
    (if (= [{:type :invalid-arity :row 5}] (mapv #(select-keys % [:type :row]) findings))
      true
      (do (println "Expected only :invalid-arity on line 5 of the facade consumer")
          (kondo/print! result)
          false))))

(defn- file->ns
  [^File root ^File f]
  (-> (str (.relativize (.toPath root) (.toPath f)))
      (str/replace #"\.cljc?$" "")
      (str/replace File/separator ".")
      (str/replace "_" "-")
      (symbol)))

(defn- reflection-loader
  "A class loader that adds the service test roots, which aren't on the :lint
   classpath, so their namespaces (and the fixtures they require) can load."
  ^DynamicClassLoader [roots]
  (let [loader (DynamicClassLoader. (.getContextClassLoader (Thread/currentThread)))]
    (doseq [root roots]
      (.addURL loader (.toURL (.toURI (io/file root)))))
    loader))

(defn- reflection-warnings
  "Loads every module source and service test namespace, then docs/demo.clj,
   and returns their reflection warnings. Loading only compiles definitions:
   tests aren't run, and fixtures and the demo defer Azure, credential and
   process work to function calls."
  []
  (let [out (StringWriter.)
        err (PrintWriter. out true)
        test-roots (service-test-dirs)]
    (with-bindings {Compiler/LOADER (reflection-loader test-roots)
                    #'*err* err}
      (doseq [dir (concat (src-dirs) test-roots)
              ^File f (clojure-files dir)
              :when (not (str/ends-with? (.getName f) ".cljs"))]
        (require (file->ns (io/file dir) f)))
      (doseq [script (existing [demo-file])]
        (load-file script)))
    (.flush err)
    (filterv #(str/includes? % "Reflection warning") (str/split-lines (str out)))))

(defn- misformatted-files
  []
  (vec (for [path (lint-paths)
             ^File f (clojure-files path)
             :let [original (slurp f)]
             :when (not= original (reformat original))]
         f)))

(defn- check
  []
  (let [kondo-ok? (run-kondo)
        facade-ok? (facade-arity-check)
        reflection (reflection-warnings)
        unformatted (misformatted-files)]
    (doseq [warning reflection]
      (println warning))
    (println "Reflection warnings:" (count reflection))
    (doseq [f unformatted]
      (println "Needs formatting (run clojure -M:lint fix):" (str f)))
    (println "cljfmt misformatted files:" (count unformatted))
    (and kondo-ok? facade-ok? (empty? reflection) (empty? unformatted))))

(defn- fix
  []
  (doseq [^File f (misformatted-files)]
    (spit f (reformat (slurp f)))
    (println "Reformatted" (str f))))

(defn -main
  "Runs every lint check, or rewrites formatting when the first argument is \"fix\"."
  [& args]
  (let [ok? (if (= "fix" (first args))
              (do (fix) true)
              (check))]
    (shutdown-agents)
    (System/exit (if ok? 0 1))))
