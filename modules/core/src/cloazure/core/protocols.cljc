(ns cloazure.core.protocols
  "Wire contracts for transports and policies (architecture sections 4.1-4.3).

  A request has an unqualified lower-case :method keyword, a fully built
  HTTP(S) :url string and these optional fields:
    :query        map of string keys to strings or vectors of strings
    :headers      map of lower-case header names to strings
    :body         byte array, String, InputStream or nil
    :cloazure/ctx map of per-call context (e.g. :cancel, :try-timeout-ms,
                  :timeout-ms, :trace-ctx, :log-opts)

  A response has integer :status, :headers with lower-case string names and
  string values (join multiple values with \", \"), :body as InputStream,
  byte array or nil, and :request containing the wire request that was sent.

  A policy takes a send function and returns a send function:
    (fn [next] (fn [request] ...)) ; returns CompletableFuture<response>
  A pipeline is a vector of {:name keyword :position pos :policy policy}
  entries. Positions are :per-call (before retry), :per-retry (inside retry)
  and :before-transport (after logging); see cloazure.core.pipeline/assemble."
  #?(:clj (:import (java.io InputStream)
                   (java.net URI URISyntaxException))))

#?(:clj (set! *warn-on-reflection* true))

(defprotocol HttpClient
  "An asynchronous HTTP transport operating on wire request and response maps."
  (send! [this request]
    "Sends a wire request and returns a CompletableFuture of the wire response.
     HTTP statuses are returned as data; transport failures complete it exceptionally."))

#?(:clj
   (do
     (defn- lower-case-token? [x]
       (and (string? x) (boolean (re-matches #"[!#$%&'*+.^_`|~0-9a-z-]+" x))))

     (defn- http-url? [url]
       (and (string? url)
            (try
              (let [uri (URI. url)]
                (boolean (and (re-matches #"(?i)https?" (or (.getScheme uri) ""))
                              (.getHost uri))))
              (catch URISyntaxException _ false))))

     (defn- query-map? [query]
       (and (map? query)
            (every? (fn [[k v]]
                      (and (string? k)
                           (or (string? v) (and (vector? v) (every? string? v)))))
                    query)))

     (defn- header-map? [headers]
       (and (map? headers)
            (every? (fn [[k v]] (and (lower-case-token? k) (string? v))) headers)))

     (defn valid-request?
       "Checks the wire request shape without Malli. Ignores extension keys and
        does not validate the contents of :cloazure/ctx."
       [request]
       (and (map? request)
            (let [{:keys [method url body]} request]
              (and (simple-keyword? method)
                   (lower-case-token? (name method))
                   (http-url? url)
                   (or (not (contains? request :query)) (query-map? (:query request)))
                   (or (not (contains? request :headers)) (header-map? (:headers request)))
                   (or (nil? body) (bytes? body) (string? body) (instance? InputStream body))
                   (or (not (contains? request :cloazure/ctx)) (map? (:cloazure/ctx request)))))))))
