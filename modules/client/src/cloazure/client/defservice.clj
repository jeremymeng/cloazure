(ns cloazure.client.defservice
  "Function namespaces for descriptor clients (W6.1, ADR 0026):

    (require '[cloazure.client :as az])
    (az/defservice kv-ops kv)
    (kv-ops/get-secret {:secret-name \"foo\"})        ; (az/invoke kv {:op :get-secret ...})
    (kv-ops/get-secret {:secret-name \"foo\"} {:return :response})

  Each operation of the client (its own and its sub-clients', as `ops`
  lists them) becomes a var named after the operation keyword, holding a
  thin wrapper around cloazure.client/invoke. Paging, long-running and
  async variants go into sibling namespaces, one per wrapper kind, so their
  names can't collide with operation names:

    kv-ops.async/get-secret        ; invoke-async, every operation
    kv-ops.pages/list-secrets      ; pages, paging and lro-paging operations
    kv-ops.items/list-secrets      ; items, paging and lro-paging operations
    kv-ops.begin/delete-secret     ; begin, lro and lro-paging operations
    kv-ops.begin-async/delete-secret ; begin-async, lro and lro-paging operations

  A wrapper namespace is created only when it gets at least one var.

  With {:client-arg? true} the vars take the client as their first argument
  instead of closing over one, for applications that pass clients around
  (multi-tenant or dependency injection):

    (az/defservice kv-ops kv {:client-arg? true})
    (kv-ops/get-secret other-kv {:secret-name \"foo\"})

  Var metadata carries the operation's docs as the docstring, :arglists,
  :cloazure.client/op, :cloazure.client/wrapper and, when cloazure.malli is
  on the classpath, a :malli/schema function schema built from
  cloazure.malli/operation-schemas (ADR 0025)."
  (:require [clojure.string :as str]
            [cloazure.client.impl.client :as client]
            [cloazure.client.impl.doc :as docs]
            [cloazure.client.impl.invoke :as invoke]
            [cloazure.client.impl.lro :as lro]
            [cloazure.client.impl.paging :as paging]
            [cloazure.core.anomaly :refer [check-keys! check-options! incorrect!]]
            [cloazure.core.future :as future]
            [cloazure.core.paging :as core-paging])
  (:import (java.io FileNotFoundException)))

(set! *warn-on-reflection* true)

(defn- pages
  [c invocation]
  (core-paging/lazy-pages (paging/page-source c invocation) nil))

(def ^:private wrappers
  "Wrapper kinds in generation order. :suffix names the sibling namespace
   (nil for the operation namespace itself), :kinds the operation kinds it
   applies to (nil for all), :fn the cloazure.client function it wraps and
   :sync? whether :malli/schema can describe the decoded result."
  [{:wrapper :invoke :suffix nil :fn "invoke" :sync? true :call invoke/invoke}
   {:wrapper :async :suffix "async" :fn "invoke-async" :call invoke/invoke-async}
   {:wrapper :pages :suffix "pages" :fn "pages" :kinds #{:paging :lro-paging} :call pages}
   {:wrapper :items :suffix "items" :fn "items" :kinds #{:paging :lro-paging}
    :call (fn [c invocation] (core-paging/lazy-items (pages c invocation)))}
   {:wrapper :begin :suffix "begin" :fn "begin" :kinds #{:lro :lro-paging}
    :call (fn [c invocation] (future/deref-unwrapped (lro/begin-async c invocation)))}
   {:wrapper :begin-async :suffix "begin-async" :fn "begin-async" :kinds #{:lro :lro-paging}
    :call lro/begin-async}])

(def ^:private wrapper-kinds
  (into #{} (comp (map :wrapper) (remove #{:invoke})) wrappers))

(defn wrapper-ns-sym
  "The namespace symbol defservice uses for a wrapper kind (see the
   namespace docstring) under ns-sym, e.g. kv-ops.async for :async."
  [ns-sym wrapper]
  (if (= :invoke wrapper)
    ns-sym
    (let [{:keys [suffix]} (or (some #(when (= wrapper (:wrapper %)) %) wrappers)
                               (incorrect! (str "Unknown defservice wrapper " wrapper)
                                           {:cloazure.client/wrappers (mapv :wrapper wrappers)}))]
      (symbol (str ns-sym "." suffix)))))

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
  "The :malli/schema of an operation var: (f) and (f request) return the
   decoded result for :invoke and :any for the other wrappers; (f request
   opts) may change the result shape (:return, :throw?), so its result is
   :any. With client-arg? each arity takes a leading client."
  [[provider schema] descriptor op key-style client-arg? sync?]
  (let [{:keys [request result]} (provider descriptor op {:keys key-style})
        result (if sync? result :any)
        args (fn [& xs] (into (if client-arg? [:cat :any] [:cat]) xs))]
    (schema [:function
             [:=> (args) result]
             [:=> (args request) result]
             [:=> (args request :map) :any]])))

(defn- docstring
  [{:keys [docs http deprecated]} op client-arg? {f-name :fn}]
  (let [[c f] (if client-arg? ["client " "(f client"] ["" "(f"])]
    (str (or docs (str "Invokes " op "."))
         "\n\n  " (some-> (:method http) name str/upper-case) " " (:path http)
         (when deprecated "\n\n  Deprecated by the service.")
         "\n\n  " f ") uses an empty request map."
         "\n\n  " f " request) is (cloazure.client/" f-name " client {:op " op " :request request});"
         "\n  " f " request opts) also passes :opts. See (cloazure.client/doc " c "client " op ")."
         (when client-arg? "\n  client is any descriptor client whose scope has this operation."))))

(defn- generated?
  [x]
  (and (var? x) (contains? (meta x) :cloazure.client/op)))

(defn- operation-fn
  [call c op]
  (fn operation
    ([] (operation {}))
    ([request] (call c {:op op :request request}))
    ([request opts] (call c {:op op :request request :opts opts}))))

(defn- client-arg-operation-fn
  [call op]
  (fn operation
    ([c] (operation c {}))
    ([c request] (call c {:op op :request request}))
    ([c request opts] (call c {:op op :request request :opts opts}))))

(defn- plan
  "{ns-sym [[op wrapper] ...]} for every wrapper namespace under ns-sym,
   including those that get no vars (so stale vars are still removed)."
  [ns-sym descriptor ops selected]
  (into {}
        (map (fn [{:keys [wrapper kinds] :as w}]
               [(wrapper-ns-sym ns-sym wrapper)
                (if (contains? selected wrapper)
                  (into [] (comp (filter #(or (nil? kinds)
                                              (contains? kinds (get-in descriptor [:operations % :kind]))))
                                 (map (fn [op] [op w])))
                        ops)
                  [])]))
        wrappers))

(defn- check-conflicts!
  [entries]
  (doseq [[target-sym ops] entries
          :let [target (find-ns target-sym)
                mappings (if target (ns-map target) {})]
          [op] ops
          :let [sym (symbol (name op))
                existing (get mappings sym)]]
    (when (and existing (not (and (generated? existing) (= target (:ns (meta existing))))))
      (incorrect! (str "defservice won't replace " target-sym "/" sym ", which it didn't create")
                  {:cloazure.client/op op}))))

(defn- intern-ops*
  [ns-sym c client-arg? selected]
  (let [{:keys [descriptor]} c
        entries (plan ns-sym descriptor (docs/ops c) selected)
        key-style (get-in c [:opts :keys] :kebab)
        malli (schema-provider)]
    (check-conflicts! entries)
    (doseq [[target-sym ops] entries
            :let [names (into #{} (map (comp symbol name first)) ops)
                  target (if (or (seq ops) (= ns-sym target-sym))
                           (create-ns target-sym)
                           (find-ns target-sym))]
            :when target]
      (doseq [[sym v] (ns-interns target)
              :when (and (generated? v) (not (contains? names sym)))]
        (ns-unmap target sym))
      (doseq [[op {:keys [wrapper call sync?] :as w}] ops
              :let [operation (get-in descriptor [:operations op])
                    var-meta (cond-> {:doc (docstring operation op client-arg? w)
                                      :arglists (if client-arg?
                                                  '([client] [client request] [client request opts])
                                                  '([] [request] [request opts]))
                                      :cloazure.client/op op
                                      :cloazure.client/wrapper wrapper}
                               (:deprecated operation) (assoc :deprecated true)
                               malli (assoc :malli/schema
                                            (malli-schema malli descriptor op key-style client-arg? sync?)))]]
        (intern target (with-meta (symbol (name op)) var-meta)
                (if client-arg? (client-arg-operation-fn call op) (operation-fn call c op)))))
    (find-ns ns-sym)))

(defn intern-ops!
  "Interns one var per operation of descriptor client c into the namespace
   named ns-sym, creating it when missing, and returns the namespace. The
   paging, LRO and async wrappers go into the sibling namespaces that
   `wrapper-ns-sym` names, created when they get a var. See the namespace
   docstring. Re-running it (for example at the REPL) replaces the vars it
   interned before and removes those whose operation is gone. It throws an
   incorrect anomaly, before interning anything, rather than replace a var
   or mapping that it didn't create.

   Options:
     :client-arg?  true to generate (f client), (f client request) and
                   (f client request opts) instead of closing over c. c
                   then only supplies the operations, docs and the Malli
                   schemas' :keys style.
     :wrappers     the wrapper kinds to generate besides the operation vars,
                   a subset of #{:async :pages :items :begin :begin-async}
                   (all by default). Re-running with fewer kinds removes
                   the vars of the others."
  ([ns-sym c] (intern-ops! ns-sym c nil))
  ([ns-sym c options]
   (when-not (simple-symbol? ns-sym)
     (incorrect! "defservice needs an unqualified namespace symbol, e.g. kv-ops"))
   (check-keys! options #{:client-arg? :wrappers} "defservice option")
   (check-options! options [[:client-arg? boolean? ":client-arg? must be a boolean"]
                            [:wrappers #(and (coll? %) (every? wrapper-kinds %))
                             (str ":wrappers must be a collection of " (sort wrapper-kinds))]])
   (client/check-descriptor-client! c)
   (intern-ops* ns-sym c (boolean (:client-arg? options))
                (conj (set (or (:wrappers options) wrapper-kinds)) :invoke))))

(defmacro defservice
  "(defservice ns-sym client) interns one function var per operation of a
   descriptor client into the namespace ns-sym, and paging, LRO and async
   wrappers into ns-sym.async, ns-sym.pages, ns-sym.items, ns-sym.begin and
   ns-sym.begin-async; see intern-ops!. The client expression is evaluated
   once, at load time, and the vars close over its value: re-run defservice
   after redefining the client. (defservice ns-sym client {:client-arg? true})
   generates vars that take the client as their first argument instead."
  ([ns-sym client-expr]
   `(intern-ops! '~ns-sym ~client-expr))
  ([ns-sym client-expr options]
   `(intern-ops! '~ns-sym ~client-expr ~options)))
