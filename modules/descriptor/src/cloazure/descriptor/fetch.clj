(ns cloazure.descriptor.fetch
  "HTTP access to the cloazure-descriptors repository (docs/architecture.md
  §6.2, ADR 0031): raw files at a commit, from GitHub or a mirror, and
  tag/branch to commit resolution from git's smart-HTTP ref advertisement."
  (:require [clojure.string :as str]
            [cloazure.core.anomaly :as anomaly])
  (:import (java.io IOException)
           (java.net URI)
           (java.net.http HttpClient HttpClient$Redirect HttpRequest HttpResponse
                          HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.time Duration)
           (java.util Base64)))

(set! *warn-on-reflection* true)

(def ^:private ^:dynamic *raw-url*
  "Base of raw files on GitHub: <raw-url>/<owner>/<repo>/<commit>/<path>."
  "https://raw.githubusercontent.com")

(def ^:private ^:dynamic *git-url*
  "Base of git remotes on GitHub: <git-url>/<owner>/<repo>.git."
  "https://github.com")

(defn- fail!
  [category reason message data cause]
  (throw (ex-info message
                  (assoc data
                         :cognitect.anomalies/category category
                         :cognitect.anomalies/message message
                         :cloazure.descriptor/reason reason)
                  cause)))

(def ^:private http-client
  (delay (-> (HttpClient/newBuilder)
             (.followRedirects HttpClient$Redirect/NORMAL)
             (.connectTimeout (Duration/ofSeconds 30))
             .build)))

(def ^:private ^:dynamic *getenv*
  (fn [k] (System/getenv ^String k)))

(defn- github-token
  []
  (not-empty (*getenv* "GITHUB_TOKEN")))

(defn- get-bytes
  "GETs url and returns its body bytes. authorization is a header value or nil."
  ^bytes [url authorization]
  (let [request (cond-> (HttpRequest/newBuilder (URI/create url))
                  true (.timeout (Duration/ofMinutes 2))
                  authorization (.header "Authorization" authorization)
                  true .build)
        ^HttpResponse response
        (try
          (.send ^HttpClient @http-client ^HttpRequest request (HttpResponse$BodyHandlers/ofByteArray))
          (catch IOException e
            (fail! anomaly/unavailable :fetch-failed (str "Could not fetch " url)
                   {:cloazure.descriptor/url url} e))
          (catch InterruptedException e
            (.interrupt (Thread/currentThread))
            (fail! anomaly/interrupted :fetch-failed (str "Interrupted fetching " url)
                   {:cloazure.descriptor/url url} e)))
        status (.statusCode response)]
    (when-not (= 200 status)
      (fail! (if (= 404 status) anomaly/not-found (anomaly/status->category status)) :fetch-failed
             (str "Could not fetch " url " (HTTP " status ")"
                  (when (and (nil? authorization) (#{403 429} status))
                    ". GitHub limits unauthenticated requests; set GITHUB_TOKEN and retry."))
             {:cloazure.descriptor/url url :status status} nil))
    ^bytes (.body response)))

(defn file-url
  "URL of path in repo at commit: <mirror-url>/<commit>/<path> with a mirror,
  else GitHub's raw host."
  [{:keys [repo mirror-url]} commit path]
  (str (if mirror-url
         (str/replace mirror-url #"/+$" "")
         (str *raw-url* "/" repo))
       "/" commit "/" path))

(defn file-bytes
  "Fetches path in repo at commit. GITHUB_TOKEN is sent to GitHub only, never
  to a mirror."
  ^bytes [{:keys [mirror-url] :as opts} commit path]
  (get-bytes (file-url opts commit path)
             (when-not mirror-url
               (some->> (github-token) (str "Bearer ")))))

(defn- pkt-lines
  "Payloads of git pkt-line data, without flush packets."
  [^String s]
  (loop [i 0 out []]
    (if (> (+ i 4) (count s))
      out
      (let [n (Long/parseLong (subs s i (+ i 4)) 16)]
        (cond
          (zero? n) (recur (+ i 4) out)
          (or (< n 4) (> (+ i n) (count s)))
          (fail! anomaly/fault :invalid-ref-advertisement "Malformed git ref advertisement" {} nil)
          :else (recur (+ i n) (conj out (subs s (+ i 4) (+ i n)))))))))

(defn parse-advertisement
  "Ref name -> object id from a git-upload-pack ref advertisement (protocol v0)."
  [^bytes body]
  (->> (pkt-lines (String. body StandardCharsets/ISO_8859_1))
       (remove #(str/starts-with? % "#"))
       (keep #(let [[sha ref-name] (str/split (first (str/split % #"\u0000" 2)) #" " 2)]
                (when (and sha ref-name) [(str/trimr ref-name) sha])))
       (into {})))

(defn remote-refs
  "Ref name -> object id of every ref in repo, from
  <git-url>/<repo>.git/info/refs. Plain HTTP, so neither a git executable nor
  the rate-limited REST API is needed."
  [{:keys [repo]}]
  (parse-advertisement
   (get-bytes (str *git-url* "/" repo ".git/info/refs?service=git-upload-pack")
              (some->> (github-token)
                       (str "x-access-token:")
                       (#(.encodeToString (Base64/getEncoder) (.getBytes ^String % StandardCharsets/UTF_8)))
                       (str "Basic ")))))

(defn ref-commit
  "The commit of tag (peeled) or branch ref in repo, as {:commit :tag?}; nil
  when there is neither. A tag wins over a branch."
  [opts ref]
  (let [refs (remote-refs opts)
        tag (str "refs/tags/" ref)
        tagged (or (refs (str tag "^{}")) (refs tag))
        branch (refs (str "refs/heads/" ref))]
    (cond tagged {:commit tagged :tag? true}
          branch {:commit branch :tag? false})))
