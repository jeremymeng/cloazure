(ns cloazure.client.paging
  "Descriptor support for cloazure.client paging (W4.1, ADR 0023): turns an
   operation's descriptor paging metadata into a cloazure.core.paging spec and
   decodes wire pages with the model codec. Use it through
   cloazure.client/pages, items, page-async and page-fn."
  (:require [cloazure.core.anomaly :as anomaly :refer [fail!]]
            [cloazure.core.serde.xml :as xml]
            [cloazure.descriptor.codec :as codec]))

(set! *warn-on-reflection* true)

(defn- param-key
  [key-style {:keys [name wire]}]
  (if (= :wire key-style) (keyword wire) name))

(defn- op-params
  [descriptor op]
  (vals (get-in descriptor [:cloazure/index :operation-params op :by-name])))

(defn- op-param
  [descriptor op param-name]
  (get-in descriptor [:cloazure/index :operation-params op :by-name param-name]))

(defn- link-param
  "The next-link operation's parameter that takes the next link: its one
   required, caller-supplied parameter, preferring a url-format string."
  [descriptor next-op]
  (let [candidates (filter #(and (:required %) (not (:client-param %)) (not (contains? % :constant))
                                 (#{:query :path :header} (:in %)))
                           (op-params descriptor next-op))
        urls (filter #(and (= :string (get-in % [:type :kind])) (= :url (get-in % [:type :format])))
                     candidates)]
    (cond
      (= 1 (count urls)) (first urls)
      (= 1 (count candidates)) (first candidates)
      :else (fail! anomaly/unsupported
                   (str "Cannot tell which parameter of " (name next-op) " takes the next link")
                   {:cloazure.client/op next-op}))))

(defn operation-paging
  "The cloazure.core.paging spec for a descriptor operation, and the
   operation that fetches later pages:

     {:paging <core paging spec> :next-op op-or-nil}

   request is the caller's request map. wire-request is
   (fn [op request] -> wire request), encoding with the client's parameters.
   Throws an anomaly for an operation that isn't pageable here."
  [descriptor op request key-style wire-request]
  (let [{:keys [paging]} (get-in descriptor [:operations op])]
    (when (nil? paging)
      (fail! anomaly/incorrect (str "Operation " (name op) " is not pageable; use invoke")
             {:cloazure.client/op op}))
    (let [{:keys [item-path next-link-path next-link-op next-link-reinject continuation]} paging
          reinject (into [] (keep (fn [param-name]
                                    (let [p (op-param descriptor op param-name)]
                                      (when (= :query (:in p)) (:wire p)))))
                         next-link-reinject)
          next-request (when next-link-op
                         (let [link (link-param descriptor next-link-op)
                               accepted (into #{} (map #(param-key key-style %)) (op-params descriptor next-link-op))
                               base (select-keys request accepted)]
                           (fn [_ next-link]
                             (wire-request next-link-op (assoc base (param-key key-style link) next-link)))))]
      {:next-op next-link-op
       :paging (cond-> {:item-path item-path}
                 next-link-path (assoc :next-link-path next-link-path :next-link-reinject reinject)
                 next-request (assoc :next-link-request next-request)
                 continuation
                 (assoc :continuation
                        (let [p (op-param descriptor op (:request-param continuation))]
                          (when-not (#{:query :header} (:in p))
                            (fail! anomaly/unsupported
                                   (str "Continuation parameter " (name (:request-param continuation))
                                        " must be a query or header parameter")
                                   {:cloazure.client/op op}))
                          {:request {:in (:in p) :wire (:wire p)}
                           :response (:response continuation)})))})))

(defn- unwrap-nullable
  [type-ref]
  (if (= :nullable (:kind type-ref)) (recur (:type type-ref)) type-ref))

(defn- item-keys
  "The decoded-result key path for a wire item path, following the model
   properties of type-ref. Segments that no declared property matches stay
   wire strings, as the codec keeps undeclared keys."
  [descriptor type-ref item-path key-style]
  (loop [type-ref type-ref, path (seq item-path), out []]
    (if-not path
      out
      (let [{:keys [kind] model-name :name} (unwrap-nullable type-ref)
            property (when (= :ref kind)
                       (some #(when (= (first path) (:wire %)) %)
                             (get-in descriptor [:types model-name :properties])))]
        (if property
          (recur (:type property) (next path) (conj out (param-key key-style property)))
          (into out path))))))

(defn- client-page
  [items continuation body response]
  (with-meta {:items items :continuation continuation :body body}
    {:cloazure/response (select-keys response [:status :headers])}))

(defn ^:no-doc read-xml-page
  "Supplies logical wire data to core paging when the response uses XML."
  [descriptor op {:keys [status headers body]}]
  (let [declared (codec/declared-response descriptor op status)]
    (when (xml/media? (codec/response-content-type declared headers))
      [(codec/xml-wire-body descriptor (:type declared) body)])))

(defn decode-page
  "Decodes a core page that operation op returned into
   {:items [decoded items] :continuation string-or-nil :body decoded-page},
   with :cloazure/response {:status :headers} metadata. item-path is the
   paged operation's wire item path."
  [descriptor op item-path {:keys [response continuation body]} key-style]
  (let [declared (codec/declared-response descriptor op (:status response))
        opts (cond-> {:keys key-style}
               (xml/media? (codec/response-content-type declared (:headers response)))
               (assoc ::codec/xml-wire body))
        body (codec/decode-response descriptor op response opts)
        items (when (map? body)
                (get-in body (item-keys descriptor (:type declared) item-path key-style)))]
    (client-page (if (sequential? items) (vec items) []) continuation body response)))

(defn raw-page
  "A core page as a client page, with wire JSON items and body."
  [{:keys [response items continuation body]}]
  (client-page items continuation body response))

(defn decode-typed-page
  "Decodes a page of an lro-paging operation: data is the page's wire JSON
   (read with exact decimals), which decodes as type-ref, the operation's LRO
   final-type. The core page supplies the continuation and response."
  [descriptor type-ref item-path data {:keys [response continuation]} key-style]
  (let [body (codec/decode-value descriptor type-ref data {:keys key-style})
        items (when (map? body)
                (get-in body (item-keys descriptor type-ref item-path key-style)))]
    (client-page (if (sequential? items) (vec items) []) continuation body response)))
