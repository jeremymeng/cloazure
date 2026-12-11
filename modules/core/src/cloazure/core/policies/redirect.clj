(ns cloazure.core.policies.redirect
  "Opt-in bounded HTTP redirects. See ADR 0004 for replay and credential rules."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [clojure.string :as str])
  (:import (java.io InputStream)
           (java.net URI URISyntaxException)
           (java.util.concurrent CompletableFuture)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

(defn- close-body [response]
  (when (instance? InputStream (:body response))
    (.close ^InputStream (:body response))))

(defn- origin [^URI uri]
  [(str/lower-case (.getScheme uri))
   (str/lower-case (.getHost uri))
   (if (= -1 (.getPort uri))
     (if (= "https" (str/lower-case (.getScheme uri))) 443 80)
     (.getPort uri))])

(defn- redirected-request [request response location]
  (try
    (let [source (URI. ^String (:url request))
          reference (URI. ^String location)
          same-path? (and (nil? (.getScheme reference)) (nil? (.getRawAuthority reference))
                          (empty? (.getRawPath reference)))
          target (if (and same-path? (some? (.getRawQuery reference)))
                   (URI. (str (.getScheme source) "://" (.getRawAuthority source)
                              (.getRawPath source) "?" (.getRawQuery reference)))
                   (.resolve source reference))
          scheme (some-> (.getScheme target) str/lower-case)
          get? (or (and (= 303 (:status response)) (not= :head (:method request)))
                   (and (#{301 302} (:status response)) (= :post (:method request))))]
      (when-not (and (#{"http" "https"} scheme) (.getHost target)
                     (nil? (.getRawUserInfo target)))
        (throw (failure anomaly/incorrect "Redirect requires an absolute HTTP(S) target without user info")))
      (when (and (= "https" (str/lower-case (.getScheme source))) (= "http" scheme))
        (throw (failure anomaly/forbidden "HTTPS to HTTP redirects are not allowed")))
      (when (and (not get?) (instance? InputStream (:body request)))
        (throw (failure anomaly/incorrect "Cannot replay an InputStream request body on redirect")))
      (cond-> (assoc request :url (str/replace (str target) #"#.*$" ""))
        (not (and same-path? (nil? (.getRawQuery reference)))) (assoc :query {})
        (not= (origin source) (origin target))
        (update :headers (fnil dissoc {}) "authorization" "proxy-authorization" "cookie" "host")
        get? (assoc :method :get :body nil)
        get? (update :headers (fnil dissoc {}) "content-length" "content-type" "transfer-encoding")))
    (catch URISyntaxException error
      (throw (ex-info "Invalid redirect Location"
                      {:cognitect.anomalies/category anomaly/incorrect
                       :cognitect.anomalies/message "Invalid redirect Location"}
                      error)))))

(defn redirect-policy
  "Returns middleware following at most three 301/302/303/307/308 responses.
   Include explicitly after retry and before auth; omitted means no redirects.
   Resolves relative Location, replaces the original query, closes discarded
   response streams, and strips credentials on origin changes. Rejects HTTPS
   downgrades and body-preserving redirects of a plain InputStream body; a
   function body is replayed, because the transport calls it again for the
   redirected request. Checks the [:cloazure/ctx :cancel]
   token before each attempt, so it never follows a redirect after
   cancellation. The fourth redirect response is returned unchanged."
  []
  (fn [next]
    (fn [request]
      (let [result (CompletableFuture.)
            token (get-in request [:cloazure/ctx :cancel])]
        (letfn [(send-next [current hops]
                  (try
                    (cancel/throw-if-cancelled! token)
                    (.whenComplete
                     ^CompletableFuture (next current)
                     (reify BiConsumer
                       (accept [_ response error]
                         (if error
                           (.completeExceptionally result error)
                           (try
                             (let [location (get-in response [:headers "location"])]
                               (if (and (< hops 3) (#{301 302 303 307 308} (:status response))
                                        (not (str/blank? location)))
                                 (let [redirected (try
                                                    (redirected-request current response location)
                                                    (finally (close-body response)))]
                                   (send-next redirected (inc hops)))
                                 (when-not (.complete result response)
                                   (close-body response))))
                             (catch Exception cause
                               (.completeExceptionally result cause)))))))
                    (catch Exception error
                      (.completeExceptionally result error))))]
          (send-next request 0))
        result))))
