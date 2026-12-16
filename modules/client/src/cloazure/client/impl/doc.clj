(ns cloazure.client.impl.doc
  (:require [cloazure.core.anomaly :refer [check-keys! check-options! incorrect!]]
            [cloazure.core.suggest :as suggest])
  (:import (java.io FileNotFoundException)))

(set! *warn-on-reflection* true)

(defn root-client
  "Selects an explicitly named client or the descriptor's only root."
  [descriptor requested]
  (let [{:keys [roots]} (get-in descriptor [:cloazure/index :client-tree])]
    (cond
      requested (if (contains? (:clients descriptor) requested)
                  requested
                  (let [clients (vec (sort (keys (:clients descriptor))))
                        suggestions (suggest/suggestions requested clients)]
                    (incorrect! (str "Unknown client " (pr-str requested) (suggest/hint suggestions))
                                (merge {:cloazure.client/clients clients} (suggest/data suggestions)))))
      (= 1 (count roots)) (first roots)
      :else (incorrect! "The descriptor has several root clients; pass :client"
                        {:cloazure.client/clients roots}))))

(defn client-subtree
  "Names of a client and its descendants, the client first."
  [descriptor client-name]
  (let [children (get-in descriptor [:cloazure/index :client-tree :children])]
    (loop [todo [client-name] out []]
      (if-let [c (first todo)]
        (recur (into (subvec todo 1) (get children c)) (conj out c))
        out))))

(defn endpoint-params
  "The parameters in a descriptor client's endpoint template."
  [descriptor client-name]
  (get-in descriptor [:clients client-name :endpoint :params]))

(defn ops
  "Lists the sorted operation names of a checked descriptor client."
  [client]
  (vec (sort (:operations client))))

(defn operation!
  "Resolves a scoped operation name or throws with the valid names."
  [client op]
  (let [op (if (string? op) (keyword op) op)]
    (if (and (keyword? op) (contains? (:operations client) op))
      op
      (let [suggestions (suggest/suggestions op (ops client))]
        (incorrect! (str "Unknown operation " (pr-str op) (suggest/hint suggestions))
                    (merge {:cloazure.client/ops (ops client)} (suggest/data suggestions)))))))

(defn- param-doc
  [param]
  (-> (select-keys param [:name :wire :in :required :type :docs :default :client-param :style])
      (update :client-param boolean)))

(defn- malli-schemas
  "{:request form :result form} from cloazure.malli's schema provider, or nil
   when cloazure.malli is not on the classpath."
  [client op]
  (when-let [provider (try (requiring-resolve 'cloazure.malli/operation-schemas)
                           (catch FileNotFoundException _ nil))]
    (let [form (requiring-resolve 'malli.core/form)]
      (update-vals (provider (:descriptor client) op {:keys (get-in client [:opts :keys] :kebab)}) form))))

(defn doc
  "Describes an operation as data: its docs, HTTP method and path, request
   parameters (excluding constants, including client parameters and the body
   parameter), responses and error type. Parameter :name is the request map
   key. With cloazure.malli on the classpath, :malli holds
   {:request form :result form}: the Malli forms of the request map and the
   decoded result, keyed in the client's default :keys style (ADR 0025).
   Pass {:schema? false} to omit :malli without loading the optional module."
  ([client op] (doc client op nil))
  ([client op opts]
   (check-keys! opts #{:schema?} "doc option")
   (check-options! opts [[:schema? boolean? ":schema? must be a boolean"]])
   (let [op (operation! client op)
         {:keys [descriptor]} client
         operation (get-in descriptor [:operations op])
         by-name (get-in descriptor [:cloazure/index :operation-params op :by-name])
         body-param (when (= :param (get-in operation [:body :mode])) (get-in operation [:body :param]))
         params (concat (map #(get by-name (:name %)) (:params operation))
                        (endpoint-params descriptor (:client operation)))
         schemas (when-not (false? (:schema? opts)) (malli-schemas client op))]
     (cond-> {:op op
              :client (:client operation)
              :kind (:kind operation)
              :deprecated (boolean (:deprecated operation))
              :http (:http operation)
              :params (into [] (comp (remove #(contains? % :constant)) (map param-doc)) params)
              :responses (:responses operation)
              :error (get-in operation [:error :type])}
       (:docs operation) (assoc :docs (:docs operation))
       body-param (update :params conj (assoc (param-doc body-param) :in :body))
       (:body operation) (assoc :body (dissoc (:body operation) :param))
       schemas (assoc :malli schemas)))))

(defn example
  "Generates a synthetic request map for an operation in the client's scope
   and default :keys style. Requires cloazure.malli and org.clojure/test.check.
   Options: :seed (signed long, default 42) and :size (0 to 100, default 6).
   Some optional fields may appear; bound parameters and descriptor defaults
   are left to the client. No HTTP request is sent. Replace the sample values
   before invoking the operation."
  ([client op]
   (example client op {}))
  ([client op opts]
   (let [op (operation! client op)
         provider (try (requiring-resolve 'cloazure.malli/request-example)
                       (catch java.io.FileNotFoundException _ nil))]
     (when-not provider
       (incorrect! "example needs io.github.jeremymeng/cloazure-malli on the classpath"))
     (provider (:descriptor client) op (:client-params client)
               (get-in client [:opts :keys] :kebab) opts))))

(defn sub-clients
  "Lists the checked client's descendants in sorted order."
  [client]
  (vec (sort (rest (client-subtree (:descriptor client) (:client-name client))))))
