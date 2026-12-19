(ns cloazure.client.impl.paging
  (:require [cloazure.client.impl.client :as client]
            [cloazure.client.impl.doc :as docs]
            [cloazure.client.impl.invoke :as invoke]
            [cloazure.client.impl.lro :as lro]
            [cloazure.client.lro :as client-lro]
            [cloazure.client.paging :as client-paging]
            [cloazure.core.anomaly :refer [check-keys! incorrect!]]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.future :as future]
            [cloazure.core.lro :as core-lro]
            [cloazure.core.paging :as core-paging]))

(set! *warn-on-reflection* true)

(defn- paging-opts
  [client opts]
  (when (some #(contains? opts %) [:return :throw?])
    (incorrect! "Paging returns decoded pages and throws service errors; :return and :throw? don't apply"))
  (dissoc (client/call-opts client opts) :return :throw?))

(defn- check-continuation!
  [invocation]
  (when-not (or (nil? (:continuation invocation)) (string? (:continuation invocation)))
    (incorrect! ":continuation must be a string from a page's :continuation")))

(defn- operation-page-source
  [client invocation]
  (client/check-descriptor-client! client)
  (check-keys! invocation #{:op :request :opts :continuation} "paging invocation")
  (when-not (or (nil? (:request invocation)) (map? (:request invocation)))
    (incorrect! ":request must be a map"))
  (let [{:keys [descriptor client-params]} client
        op (docs/operation! client (:op invocation))
        opts (paging-opts client (:opts invocation))
        key-style (get opts :keys :kebab)
        request (or (:request invocation) {})
        _ (invoke/validate! opts :request descriptor op request client-params)
        wire-request #(invoke/encode-wire client %1 %2 key-style)
        {:keys [paging next-op]} (client-paging/operation-paging descriptor op request key-style wire-request)
        first-request (wire-request op request)
        page-op #(if (and % next-op) next-op op)
        operation (invoke/operation-ctx client op)
        declared? #(invoke/declared-status? (get-in descriptor [:operations op]) %)
        lro (when (= :lro-paging (get-in descriptor [:operations op :kind]))
              (get-in descriptor [:operations op :lro]))
        initial-lro (when lro
                      {:spec (assoc (client-lro/operation-spec descriptor op false)
                                    :context {:service (get-in descriptor [:service :id]) :op op})
                       :wire first-request :operation operation :success? declared? :finish identity})
        typed-page (fn [page data]
                     (client-paging/decode-typed-page descriptor (:final-type lro) (:item-path paging)
                                                      data page key-style))
        page-opts (if lro
                    {:success? (fn [status _] (<= 200 status 299))
                     :decode (fn [page _] (typed-page page (client-lro/final-data (get-in page [:response :body]) nil)))}
                    {:success? (fn [status continuation]
                                 (invoke/declared-status? (get-in descriptor [:operations (page-op continuation)]) status))
                     :read-body (fn [response continuation]
                                  (client-paging/read-xml-page descriptor (page-op continuation) response))
                     :decode (fn [page continuation]
                               (let [op (page-op continuation)
                                     result (client-paging/decode-page descriptor op (:item-path paging) page key-style)]
                                 (invoke/validate! opts :response descriptor op (:body result))
                                 result))})]
    (fn [continuation cancel-token]
      (let [opts (cond-> opts cancel-token (assoc :cancel cancel-token))]
        (if (and lro (nil? continuation))
          (future/then (lro/start-poller-async client opts initial-lro)
                       (fn [poller]
                         (future/then (core-lro/wait-async poller (select-keys opts [:cancel]))
                                      (fn [{:keys [response]}]
                                        (let [page (core-paging/read-page paging nil response (:result-path lro))]
                                          (typed-page page (client-lro/final-data (:body (:response page))
                                                                                  (:result-path lro))))))))
          (core-paging/page-async #(client/dispatch client (invoke/with-ctx % opts operation))
                                  paging first-request continuation page-opts))))))

(defn- request-page-source
  [client invocation]
  (check-keys! invocation (conj invoke/request-keys :paging :continuation) "paging request")
  (let [opts (paging-opts client (:opts invocation))
        paging (core-paging/check-paging! (or (:paging invocation)
                                              {:item-path ["value"] :next-link-path ["nextLink"]}))
        first-request (invoke/raw-wire-request client invocation)]
    (fn [continuation cancel-token]
      (let [opts (cond-> opts cancel-token (assoc :cancel cancel-token))]
        (core-paging/page-async #(client/dispatch client (invoke/with-ctx % opts))
                                paging first-request continuation
                                {:decode (fn [page _] (client-paging/raw-page page))})))))

(defn page-source
  "Prepares an invocation or throws if it is invalid. The returned function
   fetches a continuation with an optional per-page cancel token."
  [client invocation]
  (client/check-client! client)
  (when-not (map? invocation)
    (incorrect! "The paging invocation must be a map"))
  (check-continuation! invocation)
  (let [source (if (contains? invocation :op)
                 (operation-page-source client invocation)
                 (request-page-source client invocation))]
    (fn fetch
      ([continuation] (fetch continuation nil))
      ([continuation cancel-token]
       (try
         (check-continuation! {:continuation continuation})
         (when (and (some? cancel-token) (not (cancel/token? cancel-token)))
           (incorrect! ":cancel must be a cloazure.core.cancel token"))
         (source continuation cancel-token)
         (catch Exception error
           (future/failed error)))))))
