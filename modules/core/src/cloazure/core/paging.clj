(ns cloazure.core.paging
  "The paging engine (architecture section 4.7, ADR 0023). It works on wire
   requests and responses only and knows nothing about clients or the model
   codec.

   A paging spec is the descriptor's paging metadata (descriptor spec section
   6) with parameter names resolved to wire locations:

     {:item-path          [\"value\"]          ; wire path to the page's items
      :next-link-path     [\"nextLink\"]       ; wire path to the next link, or
      :next-link-reinject [\"api-version\"]    ; wire query names whose first-
                                               ; request values replace the
                                               ; next link's
      :next-link-request  (fn [request next-link] wire-request)  ; optional
      :continuation       {:request  {:in :query|:header :wire \"pageToken\"}
                           :response {:in :header :header \"x-ms-continuation\"}
                                   | {:in :body :path [\"@nextToken\"]}}}

   Next-link and continuation-token paging are mutually exclusive.

   A page's position is its continuation: nil for the first page, otherwise
   the next link (an absolute URL) or the continuation token, as a string.
   A page is

     {:response     the wire response, its :body read into a byte array
      :body         the body as JSON data with string keys (nil if empty)
      :items        the vector at :item-path ([] when absent)
      :continuation the next page's continuation, or nil on the last page}

   An empty page with a continuation is followed. A continuation equal to the
   one that fetched the page fails with a fault anomaly instead of looping.
   A failed page's ex-info carries :cloazure.paging/continuation, the
   position to resume from (nil for the first page)."
  (:require [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly]
            [cloazure.core.errors :as errors]
            [cloazure.core.future :as future]
            [cloazure.core.serde.body :as body]
            [cloazure.core.serde.json :as json]
            [cloazure.core.util :as util])
  (:import (java.net URI URLDecoder)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture)))

(set! *warn-on-reflection* true)

(defn- path?
  [x]
  (and (sequential? x) (seq x) (every? string? x)))

(defn check-paging!
  "Validates a paging spec and returns it. Throws an incorrect anomaly."
  [{:keys [item-path next-link-path continuation] :as paging}]
  (let [bad #(anomaly/incorrect! (str "Invalid paging spec: " %) {:cloazure.paging/paging paging})]
    (when-not (map? paging) (bad "expected a map"))
    (when-not (path? item-path) (bad ":item-path must be a non-empty vector of wire names"))
    (when (and next-link-path continuation) (bad "next-link and continuation paging cannot be combined"))
    (when-not (or next-link-path continuation) (bad "needs :next-link-path or :continuation"))
    (when (and next-link-path (not (path? next-link-path)))
      (bad ":next-link-path must be a non-empty vector of wire names"))
    (anomaly/check-options! paging
                            [[:next-link-reinject #(and (sequential? %) (every? string? %))
                              ":next-link-reinject must be wire query parameter names"]
                             [:next-link-request ifn? ":next-link-request must be a function"]]
                            (fn [message _ _] (bad message)))
    (when continuation
      (let [{:keys [request response]} continuation]
        (when-not (and (#{:query :header} (:in request)) (string? (:wire request)))
          (bad ":continuation :request must be {:in :query|:header :wire name}"))
        (when-not (case (:in response)
                    :header (string? (:header response))
                    :body (path? (:path response))
                    false)
          (bad ":continuation :response must be {:in :header :header name} or {:in :body :path [...]}"))))
    paging))

;; Next requests ------------------------------------------------------------------

(defn- param-name
  [^String pair]
  (URLDecoder/decode ^String (first (str/split pair #"=" 2)) StandardCharsets/UTF_8))

(defn- without-query-params
  "The URI's string with the named query parameters removed."
  ^String [^URI uri names]
  (let [s (str uri)
        raw (.getRawQuery uri)]
    (if (or (nil? raw) (empty? names))
      s
      (let [kept (remove #(contains? names (param-name %)) (remove str/blank? (str/split raw #"&")))
            [before after] (str/split s #"\?" 2)
            fragment (second (str/split after #"#" 2))]
        (str before
             (when (seq kept) (str "?" (str/join "&" kept)))
             (when fragment (str "#" fragment)))))))

(defn- absolute-link
  "The next link resolved against the first request's URL, so relative links
   work too."
  ^URI [request ^String link]
  (try
    (.resolve (URI. ^String (:url request)) (URI. link))
    (catch Exception e
      (anomaly/fail! anomaly/fault (str "Invalid next link " (pr-str link)) {:cloazure.paging/next-link link} e))))

(defn- next-link-request
  "GET of the next link with the first request's headers. Reinjected query
   parameters take the first request's values, replacing any the link
   carries."
  [{:keys [next-link-reinject]} request link]
  (let [uri (absolute-link request link)
        reinject (into {}
                       (keep (fn [wire]
                               (when-let [v (get (:query request) wire)] [wire v])))
                       next-link-reinject)]
    (cond-> {:method :get
             :url (without-query-params uri (set (keys reinject)))
             :query reinject
             :headers (dissoc (:headers request) "content-type" "content-length")}
      (contains? request :cloazure/ctx) (assoc :cloazure/ctx (:cloazure/ctx request)))))

(defn- token-request
  [{:keys [continuation]} request token]
  (let [{:keys [in wire]} (:request continuation)]
    (case in
      :query (assoc-in request [:query wire] token)
      :header (assoc-in request [:headers (util/lower-case wire)] token))))

(defn page-request
  "The wire request that fetches the page at continuation (nil for the first
   page) from the first page's wire request."
  [{:keys [next-link-path] :as paging} request continuation]
  (cond
    (nil? continuation) request
    next-link-path (if-let [f (:next-link-request paging)]
                     (f request (str (absolute-link request continuation)))
                     (next-link-request paging request continuation))
    :else (token-request paging request continuation)))

;; Pages --------------------------------------------------------------------------

(defn- present-string
  [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn- next-continuation
  [{:keys [next-link-path continuation]} response data]
  (present-string
   (cond
     next-link-path (get-in data next-link-path)
     (= :header (get-in continuation [:response :in]))
     (get (:headers response) (util/lower-case (get-in continuation [:response :header])))
     :else (get-in data (get-in continuation [:response :path])))))

(defn- items-at
  [data item-path]
  (let [items (when (map? data) (get-in data item-path))]
    (cond
      (nil? items) []
      (sequential? items) (vec items)
      :else (anomaly/fault! (str "The page's items at " (pr-str item-path) " are not an array")
                            {:cloazure.paging/item-path item-path}))))

(defn read-page
  "Reads a wire response into a page (see the namespace doc): its body into
   bytes, and the items and next continuation from logical wire data
   (JSON by default). path, when
   given, is the wire path of the page within the body, as an LRO's
   result-path for lro-paging. Fails with a fault when the continuation
   repeats the one that fetched the page."
  ([paging continuation response] (read-page paging continuation response nil))
  ([paging continuation response path] (read-page paging continuation response path nil))
  ([paging continuation response path read-body]
   (let [bytes (body/->bytes (:body response))
         response (assoc response :body bytes)
         data (cond-> (if-let [parsed (when read-body (read-body response continuation))]
                        (first parsed)
                        (json/decode bytes))
                (seq path) (get-in path))
         next (next-continuation paging response data)]
     (when (and next (= next continuation))
       (anomaly/fault! "The service returned the same continuation again; paging stopped"
                       {:cloazure.paging/continuation next}))
     {:response response
      :body data
      :items (items-at data (:item-path paging))
      :continuation next})))

(defn- with-continuation
  "Adds :cloazure.paging/continuation (the failed page's position, nil for
   the first page) to an ex-info failure, so the caller can resume from it."
  ^Throwable [error continuation]
  (let [error (future/unwrap error)]
    (if (and (instance? clojure.lang.ExceptionInfo error)
             (not (contains? (ex-data error) :cloazure.paging/continuation)))
      (doto ^Throwable (ex-info (ex-message error) (assoc (ex-data error) :cloazure.paging/continuation continuation)
                                (ex-cause error))
        (.setStackTrace (.getStackTrace error)))
      error)))

(defn page-async
  "Fetches one page and returns a CompletableFuture of it (see the namespace
   doc). send-fn is (fn [wire-request] -> CompletableFuture<wire-response>),
   normally a client pipeline. request is the first page's wire request;
   continuation is nil for the first page. Options:

     :success?  (fn [status continuation]) -> true for a page response; by
                default a status below 400. Other responses fail with
                cloazure.core.errors/response->ex-info.
     :decode    (fn [page continuation]) -> the value to complete with, for
                example a page with decoded items; by default the page.
     :read-body (fn [response continuation]) -> [logical wire data] to
                override JSON reading, or nil to use the default reader.

   Cancelling the returned future cancels the in-flight send-fn future."
  ([send-fn paging request continuation]
   (page-async send-fn paging request continuation nil))
  ([send-fn paging request continuation {:keys [success? decode read-body]}]
   (try
     (check-paging! paging)
     (when-not (or (nil? continuation) (string? continuation))
       (anomaly/incorrect! "A continuation must be a string or nil"))
     (let [success? (or success? (fn [status _] (< status 400)))
           decode (or decode (fn [page _] page))
           ^CompletableFuture source (send-fn (page-request paging request continuation))
           result (CompletableFuture.)]
       (when-not (instance? CompletableFuture source)
         (anomaly/incorrect! "send-fn must return a CompletableFuture"))
       (.whenComplete result (fn [_ _]
                               (when (.isCancelled result) (.cancel source true))))
       (.whenComplete source
                      (fn [response error]
                        (cond
                          error (.completeExceptionally result (with-continuation error continuation))
                          (.isDone result) (body/discard! response)
                          :else
                          (try
                            (if (success? (:status response) continuation)
                              (.complete result (decode (read-page paging continuation response nil read-body) continuation))
                              (throw (errors/response->ex-info response)))
                            (catch Throwable t
                              (body/discard! response)
                              (.completeExceptionally result (with-continuation t continuation)))))))
       result)
     (catch Exception e
       (future/failed e)))))

;; Lazy sequences -------------------------------------------------------------------

(defn lazy-pages
  "A lazy, unchunked seq of pages from (fetch continuation) ->
   CompletableFuture<page>, starting at continuation (nil for the first page)
   and following each page's :continuation until it is nil. A page is fetched
   only when the seq is realized that far; fetch failures are thrown then."
  [fetch continuation]
  (lazy-seq
   (let [page (future/deref-unwrapped (fetch continuation))]
     (cons page (when-let [next (:continuation page)]
                  (lazy-pages fetch next))))))

(defn lazy-items
  "A lazy seq of the :items of a seq of pages. The next page is realized only
   after the current page's items are consumed."
  [pages]
  (letfn [(step [pages items]
            (lazy-seq
             (loop [pages pages, items items]
               (if-let [items (seq items)]
                 (cons (first items) (step pages (rest items)))
                 (when-let [pages (seq pages)]
                   (recur (rest pages) (:items (first pages))))))))]
    (step pages nil)))

(defn pages-reducible
  "A Seqable and IReduceInit view of (fetch continuation). Each traversal
   fetches pages afresh; reduction stops without fetching ahead."
  [fetch continuation]
  (reify
    clojure.lang.Seqable
    (seq [_] (seq (lazy-pages fetch continuation)))
    clojure.lang.IReduceInit
    (reduce [_ rf init]
      (loop [acc init, position continuation]
        (let [page (future/deref-unwrapped (fetch position))
              acc (rf acc page)]
          (cond
            (reduced? acc) @acc
            (:continuation page) (recur acc (:continuation page))
            :else acc))))))

(defn items-reducible
  "A Seqable and IReduceInit view of the items of reducible pages. A reduced
   item accumulator stops both the item and page reductions."
  [pages]
  (reify
    clojure.lang.Seqable
    (seq [_] (seq (lazy-items pages)))
    clojure.lang.IReduceInit
    (reduce [_ rf init]
      (let [step (fn [acc item]
                   (let [acc (rf acc item)]
                     (if (reduced? acc) (reduced acc) acc)))]
        (reduce (fn [acc page] (reduce step acc (:items page))) init pages)))))

(defn pages
  "A lazy, unchunked seq of wire pages (see page-async), from continuation
   (default nil, the first page)."
  ([send-fn paging request] (pages send-fn paging request nil nil))
  ([send-fn paging request continuation opts]
   (check-paging! paging)
   (lazy-pages #(page-async send-fn paging request % opts) continuation)))

(defn items
  "A lazy seq of wire items across pages. See `pages`."
  ([send-fn paging request] (items send-fn paging request nil nil))
  ([send-fn paging request continuation opts]
   (lazy-items (pages send-fn paging request continuation opts))))
