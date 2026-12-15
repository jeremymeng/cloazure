(ns cloazure.client.impl.lro
  (:require [cloazure.client.impl.client :as client]
            [cloazure.client.impl.doc :as docs]
            [cloazure.client.impl.invoke :as invoke]
            [cloazure.client.lro :as client-lro]
            [cloazure.core.anomaly :refer [check-keys! incorrect!]]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.errors :as errors]
            [cloazure.core.future :as future]
            [cloazure.core.lro :as core-lro]))

(set! *warn-on-reflection* true)

(defn- lro-opts
  [client opts]
  (when (some #(contains? opts %) [:return :throw?])
    (incorrect! "LROs return decoded results and throw service errors; :return and :throw? don't apply"))
  (dissoc (client/call-opts client opts) :return :throw?))

(defn- poll-sender
  "Sends polls through the pipeline with the call's context options but not
   its :headers, which belong to the initial request. Polls carry the LRO's
   operation identity, if any."
  [client opts operation]
  (let [opts (dissoc opts :headers)]
    #(client/dispatch client (invoke/with-ctx % opts operation))))

(defn- raw-result
  [{:keys [response]}]
  (when response
    (invoke/with-response-meta (invoke/decode-raw-body response) response)))

(defn- check-poll!
  [poll]
  (check-keys! poll #{:op :request :pending-statuses} ":poll")
  (when-not (contains? poll :op)
    (incorrect! ":poll needs :op, the operation that polls"))
  (when-not (or (nil? (:request poll)) (map? (:request poll)))
    (incorrect! ":poll :request must be a map"))
  (when-not (or (nil? (:pending-statuses poll))
                (and (coll? (:pending-statuses poll)) (every? pos-int? (:pending-statuses poll))))
    (incorrect! ":poll :pending-statuses must be a collection of HTTP statuses")))

(defn- operation-lro
  "{:spec :wire :success? :finish} for beginning a descriptor operation."
  [client invocation opts]
  (client/check-descriptor-client! client)
  (check-keys! invocation #{:op :request :opts :poll} "LRO invocation")
  (when-not (or (nil? (:request invocation)) (map? (:request invocation)))
    (incorrect! ":request must be a map"))
  (let [{:keys [descriptor client-params]} client
        op (docs/operation! client (:op invocation))
        key-style (get opts :keys :kebab)
        request (or (:request invocation) {})
        _ (invoke/validate! opts :request descriptor op request client-params)
        poll (:poll invocation)
        poll-op (when poll (check-poll! poll) (docs/operation! client (:op poll)))
        spec (cond-> (assoc (client-lro/operation-spec descriptor op (some? poll))
                            :context (cond-> {:service (get-in descriptor [:service :id]) :op op}
                                       poll-op (assoc :poll-op poll-op)))
               poll (assoc :poll {:request (invoke/encode-wire client poll-op (or (:request poll) {}) key-style)
                                  :pending-statuses (set (or (:pending-statuses poll) [404]))
                                  :success-statuses (client-lro/declared-statuses descriptor poll-op)}))]
    {:spec spec
     :operation (invoke/operation-ctx client op)
     :wire (invoke/encode-wire client op request key-style)
     :success? #(invoke/declared-status? (get-in descriptor [:operations op]) %)
     :finish #(client-lro/decode-result descriptor % key-style)}))

(defn- request-lro
  [client invocation]
  (check-keys! invocation (conj invoke/request-keys :lro) "LRO request")
  (let [lro (:lro invocation)]
    (check-keys! lro #{:final-state-via} ":lro")
    {:spec (core-lro/check-spec! {:final-state-via (:final-state-via lro) :context {:raw true}})
     :wire (invoke/raw-wire-request client invocation)
     :success? #(< % 400)
     :finish raw-result}))

(defn- resume
  [client {:keys [resume-token op] :as invocation} opts]
  (check-keys! invocation #{:resume-token :op :opts} "LRO resume invocation")
  (let [state (core-lro/from-token resume-token)
        context (:context state)]
    (if (:raw context)
      (core-lro/poller (poll-sender client opts nil) state raw-result)
      (let [{:keys [descriptor]} client
            _ (client/check-descriptor-client! client)
            _ (when-not (= (:service context) (get-in descriptor [:service :id]))
                (incorrect! "The resume token belongs to another service"
                            {:cloazure.client/service (:service context)}))
            token-op (docs/operation! client (:op context))]
        (when (:poll-op context) (docs/operation! client (:poll-op context)))
        (when (and (some? op) (not= token-op (docs/operation! client op)))
          (incorrect! (str "The resume token is for operation " (name token-op))))
        (core-lro/poller (poll-sender client opts (invoke/operation-ctx client token-op)) state
                         #(client-lro/decode-result descriptor % (get opts :keys :kebab)))))))

(defn start-poller-async
  "Starts a prepared raw or typed operation and completes with the poller."
  [client opts {:keys [spec wire success? finish operation]}]
  (let [send-fn (poll-sender client opts operation)]
    (invoke/send-async client wire opts operation
                       (fn [response]
                         (if (success? (:status response))
                           (core-lro/poller send-fn (core-lro/start spec wire response) finish)
                           (throw (errors/response->ex-info response)))))))

(defn begin-async
  "Prepares and sends an LRO invocation or restores a poller from a resume token."
  [client invocation]
  (try
    (client/check-client! client)
    (when-not (map? invocation)
      (incorrect! "The LRO invocation must be a map"))
    (let [opts (lro-opts client (:opts invocation))]
      (if (contains? invocation :resume-token)
        (future/completed (resume client invocation opts))
        (start-poller-async client opts (if (contains? invocation :op)
                                          (operation-lro client invocation opts)
                                          (request-lro client invocation)))))
    (catch Exception error
      (future/failed error))))

(defn wait-async
  "Validates the wait options before handing off to the polling engine."
  [poller opts]
  (try
    (check-keys! opts #{:interval-ms :timeout-ms :cancel} "wait option")
    (let [{:keys [interval-ms timeout-ms cancel]} opts]
      (when-not (or (nil? interval-ms) (nat-int? interval-ms))
        (incorrect! ":interval-ms must be a non-negative integer"))
      (when-not (or (nil? timeout-ms) (pos-int? timeout-ms))
        (incorrect! ":timeout-ms must be a positive integer"))
      (when-not (or (nil? cancel) (cancel/token? cancel))
        (incorrect! ":cancel must be a cloazure.core.cancel token")))
    (core-lro/wait-async poller opts)
    (catch Exception error
      (future/failed error))))
