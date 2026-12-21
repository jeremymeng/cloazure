(ns cloazure.dev.release
  "Release checks used by build.clj and .github/workflows/release.yml
  (docs/adr/0038-release-versioning.md).

  Pure functions over versions, CHANGELOG.md and module poms, plus a Clojars
  lookup, so they can be tested without tools.build on the classpath."
  (:require [clojure.string :as str])
  (:import (java.io ByteArrayInputStream)
           (java.net URI)
           (java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.time Duration)
           (javax.xml.parsers DocumentBuilderFactory)
           (org.w3c.dom Element Node NodeList)))

(set! *warn-on-reflection* true)

(def ^:private version-re
  #"(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-(alpha|beta)\.([1-9]\d*))?")

(defn release-version?
  "True for a version that may be published: X.Y.Z, X.Y.Z-alpha.N or
  X.Y.Z-beta.N, with no leading zeros. SNAPSHOTs and other qualifiers are not
  release versions."
  [version]
  (boolean (and (string? version) (re-matches version-re version))))

(defn prerelease?
  "True for an -alpha.N or -beta.N release version."
  [version]
  (boolean (some-> (re-matches version-re (str version)) (nth 4))))

(defn check-version!
  "Returns version, or throws when it is not a release version."
  [version]
  (when-not (release-version? version)
    (throw (ex-info (str "Not a release version: " (pr-str version)
                         "; expected X.Y.Z, X.Y.Z-alpha.N or X.Y.Z-beta.N")
                    {:version version})))
  version)

(def ^:private heading-re #"## (\S+) \((Unreleased|\d{4}-\d{2}-\d{2})\)\s*")

(defn changelog-sections
  "Parses CHANGELOG.md text into [{:version :date :body}] in file order.
  Sections are `## <version> (<Unreleased|YYYY-MM-DD>)` headings, as in the
  Azure SDK changelog format; :date is nil for Unreleased."
  [text]
  (let [finish #(update % :body (fn [lines] (str/trim (str/join "\n" lines))))
        {:keys [sections current]}
        (reduce (fn [{:keys [current] :as acc} line]
                  (if-let [[_ version date] (re-matches heading-re line)]
                    (cond-> (assoc acc :current {:version version
                                                 :date (when-not (= "Unreleased" date) date)
                                                 :body []})
                      current (update :sections conj (finish current)))
                    (cond-> acc current (update-in [:current :body] conj line))))
                {:sections [] :current nil}
                (str/split-lines text))]
    (cond-> sections current (conj (finish current)))))

(defn release-notes
  "Returns the CHANGELOG.md section for version, or throws when it is missing,
  empty or still Unreleased. With :allow-unreleased? an Unreleased section is
  accepted (dry runs)."
  ([text version] (release-notes text version {}))
  ([text version {:keys [allow-unreleased?]}]
   (let [section (first (filter #(= version (:version %)) (changelog-sections text)))]
     (cond
       (nil? section)
       (throw (ex-info (str "CHANGELOG.md has no section for " version) {:version version}))

       (and (nil? (:date section)) (not allow-unreleased?))
       (throw (ex-info (str "CHANGELOG.md section " version " is still Unreleased; set its release date")
                       {:version version}))

       (str/blank? (:body section))
       (throw (ex-info (str "CHANGELOG.md section " version " is empty") {:version version}))

       :else section))))

(def ^:private readme-version-res
  [#"io\.github\.jeremymeng/(cloazure-[\w-]+)\s+\{:mvn/version \"([^\"]+)\"\}"
   #"cljdoc\.org/d/io\.github\.jeremymeng/(cloazure-[\w-]+)/([^/\s)]+)"])

(defn readme-problems
  "Returns a message for each cloazure dependency coordinate or cljdoc link in
  README text that names a version other than version. cljdoc renders the
  README from the tagged commit, so it must name the release it ships with."
  [text version]
  (vec (for [re readme-version-res
             [match artifact v] (re-seq re text)
             :when (not= version v)]
         (str "README.md names " artifact " " v ", expected " version ": " match))))

(defn- child-text [^Element el tag]
  (let [^NodeList nodes (.getChildNodes el)]
    (some (fn [i]
            (let [n (.item nodes (int i))]
              (when (and (= Node/ELEMENT_NODE (.getNodeType n)) (= tag (.getNodeName n)))
                (str/trim (.getTextContent n)))))
          (range (.getLength nodes)))))

(defn- parse-pom [^String xml]
  (let [factory (doto (DocumentBuilderFactory/newInstance)
                  (.setFeature "http://apache.org/xml/features/disallow-doctype-decl" true))]
    (.getDocumentElement
     (.parse (.newDocumentBuilder factory)
             (ByteArrayInputStream. (.getBytes xml StandardCharsets/UTF_8))))))

(defn pom-problems
  "Checks a module pom against the release rules: the module's own version is
  version, every io.github.jeremymeng dependency is a cloazure module at
  exactly version, and <scm><tag> is set. Returns a vector of problem strings,
  empty when the pom is fine."
  [xml group version]
  (let [^Element project (parse-pom xml)
        ^NodeList deps (.getElementsByTagName project "dependency")
        ^NodeList scms (.getElementsByTagName project "scm")
        own (child-text project "version")
        tag (when (pos? (.getLength scms)) (child-text (.item scms 0) "tag"))]
    (into (cond-> []
            (not= version own) (conj (str "pom version is " own ", expected " version))
            (str/blank? tag) (conj "pom has no <scm><tag>"))
          (keep (fn [i]
                  (let [dep (.item deps (int i))
                        g (child-text dep "groupId")
                        a (child-text dep "artifactId")
                        v (child-text dep "version")]
                    (when (= group g)
                      (cond
                        (not (str/starts-with? (str a) "cloazure-"))
                        (str "unexpected dependency " g "/" a)

                        (not= version v)
                        (str "dependency " g "/" a " is at " v ", expected " version))))))
          (range (.getLength deps)))))

(defn clojars-pom-url
  "URL of a published pom on the Clojars Maven repository."
  [group artifact version]
  (format "https://repo.clojars.org/%s/%s/%s/%s-%s.pom"
          (str/replace group "." "/") artifact version artifact version))

(defn published?
  "True when group/artifact at version is already on Clojars, false when it
  is not; throws on any other response. Clojars versions are immutable, so
  deploy-all skips modules that are already there."
  [group artifact version]
  (let [client (-> (HttpClient/newBuilder) (.connectTimeout (Duration/ofSeconds 30)) .build)
        request (-> (HttpRequest/newBuilder (URI. (clojars-pom-url group artifact version)))
                    (.method "HEAD" (HttpRequest$BodyPublishers/noBody))
                    (.timeout (Duration/ofSeconds 30))
                    .build)
        status (.statusCode (.send client request (HttpResponse$BodyHandlers/discarding)))]
    (case (int status)
      200 true
      404 false
      (throw (ex-info (str "Unexpected Clojars status " status " for " group "/" artifact " " version)
                      {:status status})))))
