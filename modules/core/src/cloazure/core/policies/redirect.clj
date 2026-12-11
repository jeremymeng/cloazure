(ns cloazure.core.policies.redirect
  "Opt-in bounded HTTP redirects. See ADR 0004 for replay and credential rules."
  (:require [cloazure.core.anomaly :as anomaly]
            [clojure.string :as str])
  (:import (java.io InputStream)
           (java.net URI URISyntaxException)
           (java.util.concurrent CompletableFuture)
           (java.util.function BiConsumer)))

(set! *warn-on-reflection* true)

(defn- failure [category message]
  (ex-info message {:cognitect.anomalies/category category
                    :cognitect.anomalies/message message}))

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
   downgrades and non-replayable bodies. Cancelling its future aborts the active
   downstream future. The fourth redirect response is returned unchanged."
  []
  (fn [next]
    (fn [request]
      (let [result (CompletableFuture.)
            active (atom nil)]
        (.whenComplete result
                       (reify BiConsumer
                         (accept [_ _ _]
                           (when (.isCancelled result)
                             (when-let [^CompletableFuture stage @active]
                               (.cancel stage true))))))
        (letfn [(send-next [current hops]
                  (when-not (.isDone result)
                    (try
                      (let [^CompletableFuture stage (next current)]
                        (reset! active stage)
                        (if (.isCancelled result)
                          (.cancel stage true)
                          (.whenComplete
                           stage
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
                                                          (finally
                                                            (when (instance? InputStream (:body response))
                                                              (.close ^InputStream (:body response)))))]
                                         (send-next redirected (inc hops)))
                                       (.complete result response)))
                                   (catch Exception cause
                                     (.completeExceptionally result cause)))))))))
                      (catch Exception error
                        (.completeExceptionally result error)))))]
          (send-next request 0))
        result))))
