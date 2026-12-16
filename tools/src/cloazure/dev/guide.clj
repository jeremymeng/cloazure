(ns cloazure.dev.guide
  "Runs the Clojure code blocks of a Markdown guide, so the examples in the
  README and docs/services/*.md can't drift from the API (issue #108).

  Every ```clojure block is read in order and evaluated in one fresh
  namespace. A line `;; => <edn>` right after a form is an expectation: the
  form's value must equal it. `check` only compiles the forms (requires and
  imports run), which needs no Azure; `run` evaluates them for real."
  (:require [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (clojure.lang LineNumberingPushbackReader)
           (java.io StringReader)))

(set! *warn-on-reflection* true)

(def ^:private fence #"(?ms)^```clojure[^\n]*\n(.*?)^```")

(defn- block-steps
  "The forms of one code block as {:form :line [:expect]}."
  [code block]
  (let [rdr (LineNumberingPushbackReader. (StringReader. code))
        forms (loop [out []]
                (let [start (.getLineNumber rdr)
                      form (read {:eof ::eof :read-cond :allow} rdr)]
                  (if (= ::eof form)
                    out
                    (recur (conj out {:form form :block block
                                      :line (or (:line (meta form)) start)
                                      :end (.getLineNumber rdr)})))))
        expectations (keep-indexed (fn [i line]
                                     (when-let [[_ v] (re-matches #"\s*;; => (.+)" line)]
                                       [(inc i) (edn/read-string v)]))
                                   (str/split-lines code))]
    (reduce (fn [forms [line value]]
              (let [i (or (last (keep-indexed (fn [i {:keys [end]}] (when (<= end line) i)) forms))
                          (throw (ex-info "An expectation must follow a form" {:block block :line line})))]
                (when (contains? (nth forms i) :expect)
                  (throw (ex-info "A form has two expectations" {:block block :line line})))
                (assoc-in forms [i :expect] value)))
            forms
            expectations)))

(defn steps
  "The forms of every ```clojure block in markdown, in order, after replacing
  each key of replacements with its value. Every key must occur."
  ([markdown] (steps markdown {}))
  ([markdown replacements]
   (doseq [k (keys replacements)]
     (when-not (str/includes? markdown k)
       (throw (ex-info "A guide replacement doesn't occur in the guide" {:placeholder k}))))
   (let [text (reduce-kv str/replace markdown replacements)
         m (re-matcher fence text)]
     ;; :line is the Markdown line, so failures point into the guide.
     (loop [out [] block 1]
       (if (.find m)
         (let [offset (count (re-seq #"\n" (subs text 0 (.start m 1))))]
           (recur (into out (map #(update % :line + offset)) (block-steps (.group m 1) block))
                  (inc block)))
         out)))))

(defn- directive? [form]
  (and (seq? form) (contains? '#{require import ns} (first form))))

(defn- service-ns
  "The namespace symbol a (defservice ns-sym client) form creates, if form is one."
  [form]
  (when (and (seq? form) (symbol? (first form)) (= "defservice" (name (first form))))
    (second form)))

(defn- calls-into?
  "True if form calls into one of namespaces or a defservice wrapper
  namespace under one, e.g. kv-ops.async."
  [form namespaces]
  (some #(and (qualified-symbol? %)
              (let [n (namespace %)]
                (some (fn [s] (or (= n (str s)) (str/starts-with? n (str s ".")))) namespaces)))
        (tree-seq coll? seq form)))

(defn- safe-failure
  "Keeps the status, error code and anomaly category of a failure: client
  anomalies can hold request and response headers and bodies."
  [{:keys [block line]} ^Throwable e]
  (let [chain (take-while some? (iterate #(.getCause ^Throwable %) e))
        ^Throwable root (or (first (filter #(let [d (ex-data %)]
                                              (or (:cognitect.anomalies/category d) (:status d)))
                                           chain))
                            (last chain))
        {:keys [status error-code] :cognitect.anomalies/keys [category]} (ex-data root)
        message (some-> (ex-message root) (subs 0 (min 300 (count (ex-message root)))))
        ^Throwable safe (ex-info (str "Guide line " line " (block " block ") failed: "
                                      (.getSimpleName (class root)) (when message (str ": " message)))
                                 (cond-> {:block block :line line}
                                   (keyword? category) (assoc :category category)
                                   (integer? status) (assoc :status status)
                                   (string? error-code) (assoc :error-code error-code)))]
    (.setStackTrace safe (.getStackTrace root))
    safe))

(defn- evaluate [markdown {:keys [replace compile-only?]}]
  (let [target (create-ns (gensym "cloazure.guide-"))]
    (binding [*ns* target]
      (eval '(clojure.core/refer-clojure))
      (reduce
       (fn [services {:keys [form] :as step}]
         (let [value (try
                       (cond
                         (not compile-only?) (eval form)
                         (directive? form) (eval form)
                         ;; defservice namespaces exist only once it runs.
                         (calls-into? form services) nil
                         :else (eval (list 'fn [] form)))
                       (catch Throwable e (throw (safe-failure step e))))]
           (when (and (not compile-only?) (contains? step :expect) (not= (:expect step) value))
             (throw (ex-info (str "Guide line " (:line step) " (block " (:block step)
                                  ") returned an unexpected value")
                             {:expected (:expect step)
                              :actual (let [s (pr-str value)] (subs s 0 (min 300 (count s))))})))
           (cond-> services (service-ns form) (conj (service-ns form)))))
       #{}
       (steps markdown replace)))
    target))

(defn check
  "Compiles every form of the guide at path without running it, except
  require, import and ns forms. Catches unresolvable vars, namespaces and
  classes, arity-free syntax errors and malformed expectations offline.
  Calls into a namespace that a defservice form creates are only read.
  Returns the namespace the forms were compiled in."
  [path]
  (evaluate (slurp path) {:compile-only? true}))

(defn run
  "Evaluates every form of the guide at path in a fresh namespace and checks
  its expectations. replacements maps placeholder strings in the guide (for
  example a sample vault URL) to real values. Returns the namespace, so a
  test can inspect what the guide defined."
  ([path] (run path {}))
  ([path replacements]
   (evaluate (slurp path) {:replace replacements})))

(defn ops
  "The :op keywords used in the guide's map literals, including :poll ops."
  [path]
  (into (sorted-set)
        (comp (map :form)
              (mapcat #(tree-seq coll? seq %))
              (filter map?)
              (keep :op)
              (filter keyword?))
        (steps (slurp path))))
