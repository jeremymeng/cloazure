(ns ^:no-doc cloazure.core.serde.xml
  "Non-namespaced XML element trees for descriptor bodies and service errors."
  (:require [clojure.string :as str]
            [cloazure.core.util :as util])
  (:import (java.io ByteArrayInputStream StringWriter)
           (javax.xml XMLConstants)
           (javax.xml.stream XMLInputFactory XMLOutputFactory XMLResolver XMLStreamConstants
                             XMLStreamException XMLStreamReader XMLStreamWriter)))

(set! *warn-on-reflection* true)

(defn media?
  "True for XML HTTP media types, ignoring parameters."
  [content-type]
  (boolean (when content-type
             (re-matches #"(?:application|text)/(?:[^/\s;]+\+)?xml"
                         (util/lower-case (str/trim (first (str/split content-type #";" 2))))))))

(defn- reader
  ^XMLStreamReader [^bytes bytes]
  (let [factory (doto (XMLInputFactory/newDefaultFactory)
                  (.setProperty XMLInputFactory/SUPPORT_DTD false)
                  (.setProperty XMLInputFactory/IS_SUPPORTING_EXTERNAL_ENTITIES false)
                  (.setProperty XMLConstants/ACCESS_EXTERNAL_DTD "")
                  (.setXMLResolver (reify XMLResolver
                                     (resolveEntity [_ _ _ _ _]
                                       (throw (XMLStreamException. "External XML references are disabled"))))))]
    (.createXMLStreamReader factory (ByteArrayInputStream. bytes))))

(defn- read-element
  [^XMLStreamReader r depth]
  (when (> depth 256)
    (throw (XMLStreamException. "XML nesting exceeds 256 elements")))
  (let [tag (.getLocalName r)
        attrs (into {} (keep (fn [i]
                               (when-not (seq (.getAttributeNamespace r i))
                                 [(.getAttributeLocalName r i) (.getAttributeValue r i)])))
                    (range (.getAttributeCount r)))
        text (StringBuilder.)]
    (loop [children (transient [])]
      (let [event (.next r)]
        (cond
          (= event XMLStreamConstants/END_ELEMENT)
          {:tag tag :attrs attrs :children (persistent! children) :text (str text)}

          (= event XMLStreamConstants/START_ELEMENT)
          (recur (conj! children (read-element r (inc depth))))

          (or (= event XMLStreamConstants/CHARACTERS) (= event XMLStreamConstants/CDATA)
              (= event XMLStreamConstants/SPACE))
          (do (.append text (.getText r)) (recur children))

          (or (= event XMLStreamConstants/DTD) (= event XMLStreamConstants/ENTITY_REFERENCE))
          (throw (XMLStreamException. "DTD and custom entities are disabled"))

          :else (recur children))))))

(defn read-tree
  "Reads one complete document from bytes. Throws XMLStreamException for
   malformed XML, DTDs and entity declarations."
  [^bytes bytes]
  (when (and bytes (pos? (alength bytes)))
    (let [r (reader bytes)]
      (try
        (loop [root nil]
          (if (.hasNext r)
            (let [event (.next r)]
              (cond
                (= event XMLStreamConstants/DTD) (throw (XMLStreamException. "XML DTDs are disabled"))
                (= event XMLStreamConstants/START_ELEMENT) (recur (read-element r 1))
                :else (recur root)))
            root))
        (finally (.close r))))))

(def ^:private ncname
  ;; XML 1.0 NameStartChar and NameChar, without the namespace colon.
  (let [start "A-Z_a-z\\u00C0-\\u00D6\\u00D8-\\u00F6\\u00F8-\\u02FF\\u0370-\\u037D\\u037F-\\u1FFF\\u200C-\\u200D\\u2070-\\u218F\\u2C00-\\u2FEF\\u3001-\\uD7FF\\uF900-\\uFDCF\\uFDF0-\\uFFFD\\x{10000}-\\x{EFFFF}"]
    (re-pattern (str "[" start "][" start "0-9.\\-\\u00B7\\u0300-\\u036F\\u203F-\\u2040]*"))))

(defn- element-name
  [s]
  (when-not (re-matches ncname s)
    (throw (XMLStreamException. "Invalid non-namespaced XML name")))
  s)

(defn- xml-text
  [s]
  (when (re-find #"[^\x09\x0A\x0D\x20-\uD7FF\uE000-\uFFFD\x{10000}-\x{10FFFF}]" s)
    (throw (XMLStreamException. "Invalid XML text character")))
  s)

(defn- write-element
  [^XMLStreamWriter w {:keys [tag attrs text children]} depth]
  (when (> depth 256)
    (throw (XMLStreamException. "XML nesting exceeds 256 elements")))
  (.writeStartElement w ^String (element-name tag))
  (doseq [[k v] (sort-by key attrs)]
    (when (= "xmlns" k)
      (throw (XMLStreamException. "Cannot write a namespace declaration as an attribute")))
    (.writeAttribute w ^String (element-name k) ^String (xml-text v)))
  (when (seq text)
    (let [[head & tail] (str/split (xml-text text) #"\r" -1)]
      (.writeCharacters w ^String head)
      (doseq [^String part tail]
        (.writeEntityRef w "#xD")
        (.writeCharacters w part))))
  (doseq [child children]
    (write-element w child (inc depth)))
  (.writeEndElement w))

(defn write-tree
  "Writes an element tree as a compact XML document."
  [element]
  (let [out (StringWriter.)
        w (.createXMLStreamWriter (XMLOutputFactory/newDefaultFactory) out)]
    (try
      (write-element w element 1)
      (.flush w)
      (str out)
      (finally (.close w)))))

(defn element-value
  "Projects an untyped element into strings and nested maps, preserving repeats."
  [{:keys [attrs children text]}]
  (if (and (empty? attrs) (empty? children))
    text
    (into (cond-> attrs (not (str/blank? text)) (assoc "#text" text))
          (map (fn [[tag nodes]]
                 [tag (if (= 1 (count nodes))
                        (element-value (first nodes))
                        (mapv element-value nodes))]))
          (group-by :tag children))))
