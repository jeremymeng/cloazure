(ns cloazure.dev.lint
  "Repository lint gate (docs/architecture.md §12).

    clojure -M:lint       clj-kondo, reflection warnings in module src/, cljfmt check
                          (.cljfmt.edn) over modules, services/*/test, tools,
                          build.clj and docs/demo.clj
    clojure -M:lint fix   rewrite misformatted files with cljfmt"
  (:require [cljfmt.config :as config]
            [cljfmt.core :as cljfmt]
            [clj-kondo.core :as kondo]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io File PrintWriter StringWriter)))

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

(defn- lint-paths
  "Paths checked by clj-kondo and cljfmt. Service tests and the demo aren't
   loaded for reflection warnings: they need service fixtures and live Azure."
  []
  (existing (concat (map #(str "modules/" % "/src") modules)
                    (map #(str "modules/" % "/test") modules)
                    (service-test-dirs)
                    ["tools/src" "tools/test" "build.clj" "docs/demo.clj"])))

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

(defn- file->ns
  [^File root ^File f]
  (-> (str (.relativize (.toPath root) (.toPath f)))
      (str/replace #"\.cljc?$" "")
      (str/replace File/separator ".")
      (str/replace "_" "-")
      (symbol)))

(defn- reflection-warnings
  "Loads every module source namespace and returns its reflection warnings."
  []
  (let [out (StringWriter.)
        err (PrintWriter. out true)]
    (binding [*err* err]
      (doseq [dir (src-dirs)
              ^File f (clojure-files dir)
              :when (not (str/ends-with? (.getName f) ".cljs"))]
        (require (file->ns (io/file dir) f))))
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
        reflection (reflection-warnings)
        unformatted (misformatted-files)]
    (doseq [warning reflection]
      (println warning))
    (println "Reflection warnings:" (count reflection))
    (doseq [f unformatted]
      (println "Needs formatting (run clojure -M:lint fix):" (str f)))
    (println "cljfmt misformatted files:" (count unformatted))
    (and kondo-ok? (empty? reflection) (empty? unformatted))))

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
