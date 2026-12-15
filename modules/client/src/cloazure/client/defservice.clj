(ns cloazure.client.defservice
  "Function namespaces for descriptor clients (W6.1, ADR 0026):

    (require '[cloazure.client :as az])
    (az/defservice kv-ops kv)
    (kv-ops/get-secret {:secret-name \"foo\"})        ; (az/invoke kv {:op :get-secret ...})
    (kv-ops/get-secret {:secret-name \"foo\"} {:return :response})

  Each operation of the client (its own and its sub-clients', as `ops`
  lists them) becomes a var named after the operation keyword, holding a
  thin wrapper around cloazure.client/invoke. Var metadata carries the
  operation's docs as the docstring, :arglists, :cloazure.client/op and,
  when cloazure.malli is on the classpath, a :malli/schema function schema
  built from cloazure.malli/operation-schemas (ADR 0025)."
  (:require [clojure.string :as str]
            [cloazure.client.impl.client :as client]
            [cloazure.client.impl.doc :as docs]
            [cloazure.client.impl.invoke :as invoke]
            [cloazure.core.anomaly :refer [incorrect!]])
  (:import (java.io FileNotFoundException)))

(set! *warn-on-reflection* true)

(defn- resolve-optional
  [sym]
  (try (requiring-resolve sym) (catch FileNotFoundException _ nil)))

(defn- schema-provider
  "cloazure.malli/operation-schemas and malli.core/schema as
   [provider schema-fn], or nil when cloazure.malli doesn't provide them."
  []
  (let [provider (resolve-optional 'cloazure.malli/operation-schemas)
        schema (when provider (resolve-optional 'malli.core/schema))]
    (when schema [provider schema])))

(defn- malli-schema
  "The :malli/schema of an operation var: (f) and (f request) return the decoded
   result; (f request opts) may change the result shape (:return, :throw?),
   so its result is :any."
  [[provider schema] descriptor op key-style]
  (let [{:keys [request result]} (provider descriptor op {:keys key-style})]
    (schema [:function
             [:=> :cat result]
             [:=> [:cat request] result]
             [:=> [:cat request :map] :any]])))

(defn- docstring
  [{:keys [docs http deprecated]} op]
  (str (or docs (str "Invokes " op "."))
       "\n\n  " (some-> (:method http) name str/upper-case) " " (:path http)
       (when deprecated "\n\n  Deprecated by the service.")
       "\n\n  (f) uses an empty request map."
       "\n\n  (f request) is (cloazure.client/invoke client {:op " op " :request request});"
       "\n  (f request opts) also passes :opts. See (cloazure.client/doc client " op ")."))

(defn- generated?
  [x]
  (and (var? x) (contains? (meta x) :cloazure.client/op)))

(defn- operation-fn
  [c op]
  (fn operation
    ([] (operation {}))
    ([request] (invoke/invoke c {:op op :request request}))
    ([request opts] (invoke/invoke c {:op op :request request :opts opts}))))

(defn intern-ops!
  "Interns one var per operation of descriptor client c into the namespace
   named ns-sym, creating it when missing, and returns the namespace. See
   the namespace docstring. Re-running it (for example at the REPL) replaces
   the vars it interned before and removes those whose operation is gone.
   It throws an incorrect anomaly rather than replace a var or mapping that
   it didn't create."
  [ns-sym c]
  (when-not (simple-symbol? ns-sym)
    (incorrect! "defservice needs an unqualified namespace symbol, e.g. kv-ops"))
  (client/check-descriptor-client! c)
  (let [ops (docs/ops c)
        target (create-ns ns-sym)
        mappings (ns-map target)
        {:keys [descriptor]} c
        key-style (get-in c [:opts :keys] :kebab)
        malli (schema-provider)
        names (into #{} (map (comp symbol name)) ops)]
    (doseq [sym names
            :let [existing (get mappings sym)]]
      (when (and existing (not (and (generated? existing) (= target (:ns (meta existing))))))
        (incorrect! (str "defservice won't replace " ns-sym "/" sym ", which it didn't create")
                    {:cloazure.client/op (keyword sym)})))
    (doseq [[sym v] (ns-interns target)
            :when (and (generated? v) (not (contains? names sym)))]
      (ns-unmap target sym))
    (doseq [op ops
            :let [operation (get-in descriptor [:operations op])
                  var-meta (cond-> {:doc (docstring operation op)
                                    :arglists '([] [request] [request opts])
                                    :cloazure.client/op op}
                             (:deprecated operation) (assoc :deprecated true)
                             malli (assoc :malli/schema (malli-schema malli descriptor op key-style)))]]
      (intern target (with-meta (symbol (name op)) var-meta) (operation-fn c op)))
    target))

(defmacro defservice
  "(defservice ns-sym client) interns one function var per operation of a
   descriptor client into the namespace ns-sym; see intern-ops!. The client
   expression is evaluated once, at load time, and the vars close over its
   value: re-run defservice after redefining the client."
  [ns-sym client-expr]
  `(intern-ops! '~ns-sym ~client-expr))
