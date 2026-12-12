(ns cloazure.core.lro
  "The long-running operation (LRO) engine (architecture section 4.7,
   ADR 0024). It works on wire requests and responses only and knows nothing
   about clients or the model codec.

   An LRO spec is the descriptor's lro metadata (descriptor spec section 7)
   in core form:

     {:final-state-via     :operation-location | :azure-async-operation
                           | :location | :original-uri | nil
      :default-interval-ms 1000     ; delay between polls without Retry-After
      :final-get?          true     ; false when the operation has no final
                                    ; result, so no final GET is sent
      :poll                {:request          wire GET request
                            :pending-statuses #{404}
                            :success-statuses #{200}}  ; optional, see below
      :context             {...}}   ; EDN data kept in the resume token

   The strategy comes from the initial response's headers: Operation-Location,
   then Azure-AsyncOperation, then Location, then the resource's
   provisioningState for PUT and PATCH (`:resource`). A response without any
   of them is final (`:none`), except a 202 to anything but PUT or PATCH,
   which fails. With `:poll`, the operation is polled client-side instead
   (`:request`): the poll request is sent until its status is not pending;
   Key Vault's delete-secret polled with get-deleted-secret is the example.

   A poll state is plain data:

     {:strategy  :operation-location | :azure-async-operation | :location
                 | :resource | :request | :none
      :phase     :polling | :final | :done
      :status    :in-progress | :succeeded | :failed | :canceled
      :service-status \"Running\"   ; the last status string the service sent
      ...}

   plus, while in memory, :response (the last wire response, its body read
   into bytes), :final-from (:initial, :poll or :final: which response holds
   the result) and :retry-after-ms. `resume-token` keeps only data, as an EDN
   string, and `from-token` reads it back.

   Terminal service statuses are succeeded (or completed), failed and
   canceled/cancelled, case-insensitively. Failed and canceled operations fail with a fault
   anomaly whose ex-data has :cloazure.lro/status and the service error."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.errors :as errors]
            [cloazure.core.future :as future]
            [cloazure.core.serde.body :as body]
            [cloazure.core.serde.json :as json])
  (:import (java.net URI)
           (java.time ZonedDateTime)
           (java.time.format DateTimeFormatter DateTimeParseException)
           (java.util Locale)
           (java.util.concurrent CompletableFuture)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(def ^:private token-version 1)

(defn- fail!
  ([category message data] (fail! category message data nil))
  ([category message data cause]
   (throw (ex-info message (merge {:cognitect.anomalies/category category
                                   :cognitect.anomalies/message message}
                                  data)
                   cause))))

(defn- lower-case
  ^String [^String s]
  (.toLowerCase s Locale/ROOT))

(defn- header
  [response wire]
  (let [v (get (:headers response) wire)]
    (when (and (string? v) (not (str/blank? v))) (str/trim v))))

;; Spec ---------------------------------------------------------------------------

(def ^:private final-states
  #{:operation-location :azure-async-operation :location :original-uri})

(defn- statuses?
  [x]
  (and (set? x) (every? #(and (integer? %) (<= 100 % 599)) x)))

(defn check-spec!
  "Validates an LRO spec and returns it. Throws an incorrect anomaly."
  [{:keys [final-state-via default-interval-ms final-get? poll context] :as spec}]
  (let [bad #(fail! anomaly/incorrect (str "Invalid LRO spec: " %) {:cloazure.lro/spec (dissoc spec :poll)})]
    (when-not (map? spec) (bad "expected a map"))
    (when-not (or (nil? final-state-via) (contains? final-states final-state-via))
      (bad (str ":final-state-via must be one of " (pr-str (sort final-states)))))
    (when-not (or (nil? default-interval-ms) (nat-int? default-interval-ms))
      (bad ":default-interval-ms must be a non-negative integer"))
    (when-not (or (nil? final-get?) (boolean? final-get?))
      (bad ":final-get? must be a boolean"))
    (when poll
      (when-not (and (map? (:request poll)) (string? (get-in poll [:request :url])))
        (bad ":poll :request must be a wire request"))
      (when-not (statuses? (:pending-statuses poll))
        (bad ":poll :pending-statuses must be a set of HTTP statuses"))
      (when-not (or (nil? (:success-statuses poll)) (statuses? (:success-statuses poll)))
        (bad ":poll :success-statuses must be a set of HTTP statuses")))
    (when-not (or (nil? context) (map? context))
      (bad ":context must be a map"))
    spec))

;; Statuses and delays --------------------------------------------------------------

(defn- status-keyword
  [s]
  (case (some-> s str lower-case)
    ("succeeded" "completed") :succeeded
    "failed" :failed
    ("canceled" "cancelled") :canceled
    :in-progress))

(defn- provisioning-state
  [data]
  (let [s (when (map? data) (get-in data ["properties" "provisioningState"]))]
    (when (and (string? s) (not (str/blank? s))) s)))

(defn- parse-ms
  [value]
  (when (and (string? value) (re-matches #"\s*\d+(\.\d+)?\s*" value))
    (long (Math/ceil (Double/parseDouble (str/trim value))))))

(defn- parse-retry-after
  [value now-ms]
  (when (string? value)
    (if (re-matches #"\s*\d+\s*" value)
      (* 1000 (Long/parseLong (str/trim value)))
      (try
        (max 0 (- (.toEpochMilli (.toInstant (ZonedDateTime/parse (str/trim value)
                                                                  DateTimeFormatter/RFC_1123_DATE_TIME)))
                  now-ms))
        (catch DateTimeParseException _ nil)))))

(defn retry-after-ms
  "The delay a response asks for: retry-after-ms, then x-ms-retry-after-ms
   (milliseconds), then retry-after (seconds or an HTTP date), or nil."
  ([response] (retry-after-ms response (System/currentTimeMillis)))
  ([response now-ms]
   (let [headers (:headers response)]
     (or (parse-ms (get headers "retry-after-ms"))
         (parse-ms (get headers "x-ms-retry-after-ms"))
         (parse-retry-after (get headers "retry-after") now-ms)))))

(defn delay-ms
  "Milliseconds to wait before the next poll: the last response's
   Retry-After when it sent one, otherwise interval-ms (default: the
   state's :default-interval-ms, else 1000)."
  ([state] (delay-ms state nil))
  ([state interval-ms]
   (or (:retry-after-ms state) interval-ms (:default-interval-ms state) 1000)))

;; Requests -------------------------------------------------------------------------

(defn- resolve-url
  "link resolved against base, so relative polling links work."
  ^String [^String base ^String link]
  (try
    (str (.resolve (URI. base) (URI. link)))
    (catch Exception e
      (fail! anomaly/fault (str "Invalid polling link " (pr-str link)) {:cloazure.lro/link link} e))))

(defn- get-request
  [url query]
  {:method :get :url url :query (or query {}) :headers {}})

(defn request-for
  "The wire request the next poll sends, or nil when the state is done."
  [{:keys [phase strategy poll-url final-url original poll-request]}]
  (case phase
    :final (if (= final-url (:url original))
             (get-request (:url original) (:query original))
             (get-request final-url nil))
    :polling (case strategy
               (:operation-location :azure-async-operation :location) (get-request poll-url nil)
               :resource (get-request (:url original) (:query original))
               :request poll-request)
    nil))

;; State transitions ----------------------------------------------------------------

(defn- read-body
  "The response with its body read into bytes, and the body as JSON (nil
   when empty or not JSON)."
  [response]
  (let [bytes (body/->bytes (:body response))
        data (when (and bytes (pos? (alength ^bytes bytes)))
               (try (json/decode bytes) (catch Exception _ nil)))]
    [(assoc response :body bytes) data]))

(defn- strategy-for
  [{:keys [poll]} method response data]
  (let [put? (contains? #{:put :patch} method)]
    (cond
      poll [:request nil]
      (header response "operation-location") [:operation-location (header response "operation-location")]
      (header response "azure-asyncoperation") [:azure-async-operation (header response "azure-asyncoperation")]
      (header response "location") [:location (header response "location")]
      put? (if (or (#{201 202} (:status response)) (provisioning-state data))
             [:resource nil]
             [:none nil])
      (= 202 (:status response))
      (fail! anomaly/fault "The service accepted the operation (202) but sent no polling link"
             {:status 202 :cloazure/response (dissoc response :body)})
      :else [:none nil])))

(defn start
  "The poll state after the initial request and its successful wire
   response."
  [spec request response]
  (check-spec! spec)
  (let [[response data] (read-body response)
        method (:method request)
        [strategy link] (strategy-for spec method response data)
        original {:url (:url request) :query (or (:query request) {})}
        location (header response "location")
        resource-status (when (= :resource strategy)
                          (if-let [ps (provisioning-state data)] (status-keyword ps) :in-progress))
        done? (or (= :none strategy) (= :succeeded resource-status))]
    (cond-> {:cloazure.lro/version token-version
             :strategy strategy
             :method method
             :original original
             :final-state-via (:final-state-via spec)
             :final-get? (get spec :final-get? true)
             :default-interval-ms (get spec :default-interval-ms 1000)
             :phase (if done? :done :polling)
             :status (if done? :succeeded :in-progress)
             :response response
             :retry-after-ms (retry-after-ms response)}
      done? (assoc :final-from :initial)
      link (assoc :poll-url (resolve-url (:url request) link))
      location (assoc :location-url (resolve-url (:url request) location))
      (provisioning-state data) (assoc :service-status (provisioning-state data))
      (:poll spec) (assoc :poll-request (get-in spec [:poll :request])
                          :pending-statuses (get-in spec [:poll :pending-statuses]))
      (get-in spec [:poll :success-statuses]) (assoc :success-statuses (get-in spec [:poll :success-statuses]))
      (:context spec) (assoc :context (:context spec)))))

(defn- final-url
  "Where the result is read after a status monitor succeeds (the .NET and
   Python rules): nil means the last poll response holds it."
  [{:keys [strategy method final-state-via location-url original]} data]
  (let [original-url (:url original)
        resource-location (when (map? data)
                            (let [s (get data "resourceLocation")] (when (string? s) s)))]
    (case strategy
      (:operation-location :azure-async-operation)
      (cond
        (= :delete method) nil
        (and (= :location final-state-via) location-url) location-url
        (and (#{:operation-location :azure-async-operation} final-state-via) (= :post method)) nil
        (= :original-uri final-state-via) original-url
        resource-location (resolve-url original-url resource-location)
        (#{:put :patch} method) original-url
        (and (= :post method) location-url) location-url
        :else nil)
      :location (when (and (= :original-uri final-state-via) (not= :delete method)) original-url)
      nil)))

(defn- lro-failure
  [state response status service-status]
  (let [data (ex-data (errors/response->ex-info response))
        message (str "The long-running operation " (name status)
                     (when (:error-code data) (str " (" (:error-code data) ")"))
                     (when (:error data) (str ": " (:cognitect.anomalies/message data))))]
    (ex-info message
             (merge (dissoc data :cognitect.anomalies/message)
                    {:cognitect.anomalies/category anomaly/fault
                     :cognitect.anomalies/message message
                     :cloazure.lro/status status
                     :cloazure.lro/service-status service-status
                     :cloazure.lro/strategy (:strategy state)}))))

(defn- poll-status
  "[status service-status] of a poll response."
  [{:keys [strategy pending-statuses success-statuses]} response data]
  (let [code (:status response)]
    (case strategy
      (:operation-location :azure-async-operation)
      (let [s (when (map? data) (get data "status"))]
        (when-not (and (string? s) (not (str/blank? s)))
          (fail! anomaly/fault "The status monitor response has no status"
                 {:status code :cloazure/response response}))
        [(status-keyword s) s])

      (:location :resource)
      (let [ps (provisioning-state data)]
        (cond
          ps [(status-keyword ps) ps]
          (= 202 code) [:in-progress nil]
          (and (= :resource strategy) (= 201 code)) [:in-progress nil]
          :else [:succeeded nil]))

      :request
      (cond
        (contains? pending-statuses code) [:in-progress nil]
        (if success-statuses (contains? success-statuses code) (< code 300)) [:succeeded nil]
        :else (throw (errors/response->ex-info response))))))

(defn advance
  "The state after a poll's wire response. Throws the service error for an
   unexpected status, and a fault anomaly when the operation failed or was
   canceled."
  [state response]
  (let [[response data] (read-body response)
        code (:status response)
        state (assoc state :response response :retry-after-ms (retry-after-ms response))]
    (when (and (not= :request (:strategy state)) (not (<= 200 code 299)))
      (throw (errors/response->ex-info response)))
    (case (:phase state)
      :final (assoc state :phase :done :final-from :final)
      :polling
      (let [[status service-status] (poll-status state response data)
            state (cond-> (assoc state :status status)
                    service-status (assoc :service-status service-status)
                    (and (= :location (:strategy state)) (header response "location"))
                    (assoc :poll-url (resolve-url (:poll-url state) (header response "location"))))]
        (case status
          :in-progress state
          (:failed :canceled) (throw (lro-failure state response status service-status))
          :succeeded (let [url (final-url state data)]
                       (if (and url (:final-get? state))
                         (assoc state :phase :final :final-url url)
                         (assoc state :phase :done :final-from :poll)))))
      (fail! anomaly/incorrect "The operation is already done" {}))))

;; Resume tokens ------------------------------------------------------------------

(def ^:private token-keys
  [:cloazure.lro/version :strategy :method :original :poll-url :location-url :final-state-via
   :final-get? :default-interval-ms :final-url :phase :status :service-status
   :poll-request :pending-statuses :success-statuses :context])

(defn- token-state
  "The state to save. A done (or failed) state resumes by reading its result
   again; one that finished in its initial response can re-read only a PUT
   or PATCH resource."
  [state]
  (let [state (select-keys state token-keys)
        repoll #(assoc % :phase :polling :status :in-progress)]
    (if (or (= :done (:phase state)) (#{:failed :canceled} (:status state)))
      (cond
        (:final-url state) (assoc state :phase :final :status :succeeded)
        (#{:operation-location :azure-async-operation :location :resource :request} (:strategy state))
        (repoll state)
        (#{:put :patch} (:method state)) (repoll (assoc state :strategy :resource))
        :else (assoc state :phase :done :status :succeeded))
      state)))

(defn state-token
  "An EDN string that `from-token` turns back into the state, to resume
   polling later or elsewhere. It holds URLs and statuses, not credentials
   or response bodies."
  [state]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-namespace-maps* false]
    (pr-str (token-state state))))

(defn from-token
  "Reads a resume token from `resume-token`. Throws an incorrect anomaly for
   anything else."
  [token]
  (let [bad #(fail! anomaly/incorrect (str "Invalid LRO resume token: " %) {})
        _ (when-not (string? token) (bad "expected a string"))
        state (try (edn/read-string {:readers {} :default (fn [_ _] (bad "unknown tag"))} token)
                   (catch clojure.lang.ExceptionInfo e (throw e))
                   (catch Exception _ (bad "not EDN")))
        {:keys [strategy phase status original poll-url final-url poll-request]} state]
    (when-not (and (map? state) (= token-version (:cloazure.lro/version state))) (bad "unsupported version"))
    (when-not (#{:operation-location :azure-async-operation :location :resource :request :none} strategy)
      (bad "unknown strategy"))
    (when-not (#{:polling :final :done} phase) (bad "unknown phase"))
    (when-not (#{:in-progress :succeeded} status) (bad "unknown status"))
    (when-not (string? (:url original)) (bad "missing the original URL"))
    (when (and (#{:operation-location :azure-async-operation :location} strategy) (not (string? poll-url)))
      (bad "missing the polling link"))
    (when (and (= :final phase) (not (string? final-url))) (bad "missing the final link"))
    (when (and (= :request strategy) (not (and (map? poll-request) (statuses? (:pending-statuses state)))))
      (bad "missing the poll request"))
    state))

;; Async steps --------------------------------------------------------------------

(defn state-done?
  "True once the state's result is available."
  [state]
  (= :done (:phase state)))

(defn- close-body
  [response]
  (when-let [b (:body response)]
    (when (instance? java.io.Closeable b)
      (.close ^java.io.Closeable b))))

(defn- unwrap
  ^Throwable [^Throwable error]
  (if (and (or (instance? java.util.concurrent.CompletionException error)
               (instance? java.util.concurrent.ExecutionException error))
           (.getCause error))
    (recur (.getCause error))
    error))

(defn- follow
  "A future completed with (f value) when source succeeds, or with
   (on-error error) when it fails. Cancelling it cancels source. A response
   that arrives after cancellation is closed."
  (^CompletableFuture [source f] (follow source f identity))
  (^CompletableFuture [^CompletableFuture source f on-error]
   (let [result (CompletableFuture.)]
     (.whenComplete result (reify BiConsumer
                             (accept [_ _ _]
                               (when (.isCancelled result) (.cancel source true)))))
     (.whenComplete source
                    (reify BiConsumer
                      (accept [_ value error]
                        (cond
                          error (.completeExceptionally result (on-error (unwrap error)))
                          (.isDone result) (close-body value)
                          :else (try
                                  (.complete result (f value))
                                  (catch Throwable t
                                    (close-body value)
                                    (.completeExceptionally result (on-error t))))))))
     result)))

(defn- checked-future
  ^CompletableFuture [x]
  (if (instance? CompletableFuture x)
    x
    (fail! anomaly/incorrect "send-fn must return a CompletableFuture" {})))

(defn begin-async
  "Sends the initial request and returns a CompletableFuture of the first
   poll state. send-fn is (fn [wire-request] -> CompletableFuture<wire-
   response>), normally a client pipeline. Options:

     :success?  (fn [status]) -> true for a successful initial response; by
                default a status below 400. Other responses fail with
                cloazure.core.errors/response->ex-info.

   Cancelling the returned future cancels the request."
  ([send-fn spec request] (begin-async send-fn spec request nil))
  ([send-fn spec request {:keys [success?]}]
   (try
     (check-spec! spec)
     (let [success? (or success? #(< % 400))]
       (follow (checked-future (send-fn request))
               (fn [response]
                 (if (success? (:status response))
                   (start spec request response)
                   (throw (errors/response->ex-info response))))))
     (catch Exception e
       (future/failed e)))))

(defn step-async
  "Sends the state's next poll and returns a CompletableFuture of the next
   state (see `advance`). A done state completes at once. Cancelling the
   future cancels the in-flight request."
  [send-fn state]
  (try
    (if (state-done? state)
      (future/completed state)
      (follow (checked-future (send-fn (request-for state))) #(advance state %)))
    (catch Exception e
      (future/failed e))))

(defn- timed-out
  [ms]
  (let [message (str "Waiting for the long-running operation timed out after " ms " ms")]
    (ex-info message {:cognitect.anomalies/category anomaly/unavailable
                      :cognitect.anomalies/message message})))

(defn run-async
  "Polls from state until it is done and returns a CompletableFuture of the
   done state. Before each poll it waits (delay-ms state interval-ms).
   Options:

     :interval-ms  the delay when a response has no Retry-After
     :cancel       a cloazure.core.cancel token that stops waiting
     :timeout-ms   stop waiting after this long, with an unavailable anomaly
     :on-state     (fn [state]) called with every new state

   Cancelling the returned future, cancelling the token or timing out
   cancels the in-flight request and stops polling; the operation itself
   continues on the service."
  ([send-fn state] (run-async send-fn state nil))
  ([send-fn state {:keys [interval-ms cancel timeout-ms on-state]}]
   (let [result (CompletableFuture.)
         current (atom nil)
         unregister (cancel/on-cancel cancel (fn [reason] (.completeExceptionally result reason)))
         track! (fn [^CompletableFuture f]
                  (reset! current f)
                  (when (.isDone result) (.cancel f true))
                  f)
         step (fn step [state]
                (when on-state (on-state state))
                (if (state-done? state)
                  (.complete result state)
                  (let [^CompletableFuture pause (track! (future/delay (delay-ms state interval-ms)))]
                    (.whenComplete
                     pause
                     (reify BiConsumer
                       (accept [_ _ error]
                         (when-not (or error (.isDone result))
                           (let [^CompletableFuture poll (track! (step-async send-fn state))]
                             (.whenComplete poll
                                            (reify BiConsumer
                                              (accept [_ value error]
                                                (if error
                                                  (.completeExceptionally result (unwrap error))
                                                  (try
                                                    (step value)
                                                    (catch Throwable t
                                                      (.completeExceptionally result t)))))))))))))))]
     (.whenComplete result (reify BiConsumer
                             (accept [_ _ _]
                               (unregister)
                               (when-let [^CompletableFuture f @current]
                                 (when-not (.isDone f) (.cancel f true))))))
     (when timeout-ms
       (.whenComplete ^CompletableFuture (future/delay timeout-ms)
                      (reify BiConsumer
                        (accept [_ _ _] (.completeExceptionally result (timed-out timeout-ms))))))
     (try
       (cancel/throw-if-cancelled! cancel)
       (step state)
       (catch Throwable t (.completeExceptionally result t)))
     result)))

;; The poller -----------------------------------------------------------------------

(defrecord Poller [send-fn state finish])

(defmethod print-method Poller [p ^java.io.Writer w]
  (let [{:keys [strategy status]} @(:state p)]
    (.write w (str "#<cloazure.core.lro.Poller " strategy " " status ">"))))

(defn poller
  "A poller over a poll state (from `start`, `begin-async` or `from-token`).
   send-fn sends its polls. finish is (fn [done-state] -> result), which
   turns the final wire response (:response, :final-from) into the result;
   by default the done state itself. Use one poll or wait at a time."
  ([send-fn state] (poller send-fn state identity))
  ([send-fn state finish]
   (->Poller send-fn (atom state) finish)))

(defn poller?
  "True if x is a poller."
  [x]
  (instance? Poller x))

(defn- check-poller!
  [p]
  (when-not (poller? p)
    (fail! anomaly/incorrect "Expected an LRO poller (from cloazure.client/begin)" {})))

(defn poller-state
  "The poller's current poll state."
  [p]
  (check-poller! p)
  @(:state p))

(defn- record-failure!
  "Remembers an operation failure (not a request failure) on the poller."
  [p error]
  (when-let [status (:cloazure.lro/status (ex-data error))]
    (swap! (:state p) assoc :phase :done :status status :error error))
  error)

(defn status
  "The operation's status: :in-progress, :succeeded, :failed or :canceled."
  [p]
  (:status (poller-state p)))

(defn done?
  "True once the operation finished (successfully or not) and its result or
   failure is known."
  [p]
  (state-done? (poller-state p)))

(defn resume-token
  "An EDN string to resume this operation later with `from-token` (see
   `state-token`)."
  [p]
  (state-token (poller-state p)))

(defn result
  "The operation's result once it is done. Throws the failure of a failed or
   canceled operation, and an incorrect anomaly while it is still running."
  [p]
  (let [state (poller-state p)]
    (cond
      (:error state) (throw (:error state))
      (not (state-done? state)) (fail! anomaly/incorrect "The operation is not done yet; poll or wait for it" {})
      :else ((:finish p) state))))

(defn poll-async
  "Polls once (unless the operation is done) and returns a CompletableFuture
   of the new status. Cancelling the future cancels the request."
  [p]
  (try
    (let [{:keys [send-fn state]} p
          current (poller-state p)]
      (cond
        (:error current) (future/failed (:error current))
        (state-done? current) (future/completed (:status current))
        :else (follow (step-async send-fn current)
                      (fn [next] (reset! state next) (:status next))
                      #(record-failure! p %))))
    (catch Exception e
      (future/failed e))))

(defn wait-async
  "Polls until the operation is done and returns a CompletableFuture of its
   result. Options are those of `run-async` except :on-state. Cancelling the
   future stops polling; the operation itself continues on the service."
  ([p] (wait-async p nil))
  ([p opts]
   (try
     (let [{:keys [send-fn state finish]} p
           current (poller-state p)]
       (cond
         (:error current) (future/failed (:error current))
         (state-done? current) (future/completed (finish current))
         :else (follow (run-async send-fn current (assoc (dissoc opts :on-state) :on-state #(reset! state %)))
                       finish
                       #(record-failure! p %))))
     (catch Exception e
       (future/failed e)))))
