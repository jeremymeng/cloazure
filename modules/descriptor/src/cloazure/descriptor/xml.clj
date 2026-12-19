(ns ^:no-doc cloazure.descriptor.xml
  "Maps XML elements to and from the descriptor's canonical wire keys."
  (:require [cloazure.core.serde.scalar :as scalar]
            [cloazure.core.serde.xml :as xml])
  (:import (javax.xml.stream XMLStreamException)))

(defn- unwrap
  [type]
  (if (= :nullable (:kind type)) (recur (:type type)) type))

(defn- model
  [types type]
  (when (= :ref (:kind (unwrap type)))
    (let [definition (get types (:name (unwrap type)))]
      (when (= :model (:kind definition)) definition))))

(defn model-tag
  "The XML root name of a model reference, or nil for other types."
  [types type]
  (when-let [m (model types type)]
    (or (get-in m [:xml :name]) (name (:name m)))))

(defn- property-tag [{:keys [wire xml]}] (or (:name xml) wire))

(defn- item-tag
  [types item-type {:keys [item-name unwrapped]} tag]
  (or item-name (when unwrapped tag) (model-tag types item-type) "item"))

(defn- text-wire
  [properties]
  (let [[p extra] (filter (fn [{:keys [type xml]}]
                            (and (:unwrapped xml) (not (:attribute xml))
                                 (not= :array (:kind (unwrap type)))))
                          properties)]
    (when extra
      (throw (XMLStreamException. "An XML model can declare only one text property")))
    (:wire p)))

(defn- check-text-children
  [text-wire children]
  (when (and text-wire (seq children))
    (throw (XMLStreamException. "Expected XML text, not child elements"))))

(defn- text-value
  [v]
  (cond
    (string? v) v
    (boolean? v) (str v)
    (number? v) (scalar/wire-string v)
    :else (throw (XMLStreamException. "Expected a non-null scalar XML value"))))

(declare element)

(defn- model-element
  [types tag definition value]
  (let [properties (:properties definition)
        text-wire (text-wire properties)
        bindings (reduce
                  (fn [out {:keys [wire type xml] :as property}]
                    (if-let [entry (find value wire)]
                      (let [tag (property-tag property)
                            v (val entry)]
                        (cond
                          (:attribute xml) (assoc-in out [:attrs tag] (text-value v))
                          (= wire text-wire) (assoc out :text (text-value v))
                          (:unwrapped xml) (let [items (:items (unwrap type))]
                                             (update out :children into
                                                     (map #(element types items (item-tag types items xml tag) nil %) v)))
                          :else (update out :children conj (element types type tag xml v))))
                      out))
                  {:tag tag :children []}
                  properties)
        additional (apply dissoc value (map :wire properties))
        result (update bindings :children into
                       (map (fn [[k v]] (element types (:additional-properties definition) k nil v)))
                       (sort-by key additional))]
    (check-text-children text-wire (:children result))
    result))

(defn- element
  [types type tag xml value]
  (let [{:keys [kind items values]} (unwrap type)]
    (cond
      (model types type) (model-element types tag (model types type) value)
      (= :array kind)
      {:tag tag :children (mapv #(element types items (item-tag types items xml tag) nil %) value)}
      (map? value)
      {:tag tag :children (mapv (fn [[k v]] (element types values k nil v)) (sort-by key value))}
      :else {:tag tag :text (text-value value)})))

(defn- root-tag
  [types type]
  (or (model-tag types type)
      (throw (XMLStreamException. "An XML body must have a named model root"))))

(defn encode-wire
  "Writes a logical wire map as an XML model document."
  [types type value]
  (xml/write-tree (element types type (root-tag types type) nil value)))

(declare wire-value)

(defn- one
  [nodes]
  (when (next nodes)
    (throw (XMLStreamException. "Unexpected repeated XML element")))
  (first nodes))

(defn- array-value
  [types items tag nodes]
  (mapv (fn [node]
          (when-not (= tag (:tag node))
            (throw (XMLStreamException. "Unexpected XML array item name")))
          (wire-value types items nil node))
        nodes))

(defn- model-value
  [types definition {:keys [attrs children text]}]
  (let [properties (:properties definition)
        text-wire (text-wire properties)
        _ (check-text-children text-wire children)
        groups (group-by :tag children)
        known-tags (into #{} (keep (fn [{:keys [type xml] :as p}]
                                     (when-not (:attribute xml)
                                       (let [tag (property-tag p)]
                                         (if (:unwrapped xml)
                                           (item-tag types (:items (unwrap type)) xml tag)
                                           tag)))))
                         properties)
        wires (into #{} (map :wire) properties)
        unknown (reduce-kv (fn [out tag nodes]
                             (cond
                               (contains? known-tags tag) out
                               (contains? wires tag) (throw (XMLStreamException. "XML element collides with a declared wire name"))
                               :else
                               (assoc out tag
                                      (if-let [type (:additional-properties definition)]
                                        (wire-value types type nil (one nodes))
                                        (if (next nodes) (mapv xml/element-value nodes)
                                            (xml/element-value (first nodes)))))))
                           {} groups)]
    (reduce (fn [out {:keys [wire type xml] :as p}]
              (let [tag (property-tag p)
                    items (:items (unwrap type))]
                (cond
                  (:attribute xml) (if-let [v (get attrs tag)] (assoc out wire v) out)
                  (= wire text-wire) (assoc out wire text)
                  (:unwrapped xml) (let [item-tag (item-tag types items xml tag)]
                                     (assoc out wire (array-value types items item-tag (get groups item-tag))))
                  :else (if-let [node (one (get groups tag))]
                          (assoc out wire (wire-value types type xml node))
                          out))))
            unknown properties)))

(defn- wire-value
  [types type xml {:keys [tag children text] :as node}]
  (let [{:keys [kind items values]} (unwrap type)]
    (cond
      (model types type) (model-value types (model types type) node)
      (= :array kind) (array-value types items (item-tag types items xml tag) children)
      (= :dict kind) (into {} (map (fn [[k ns]] [k (wire-value types values nil (one ns))]))
                           (group-by :tag children))
      (#{nil :unknown} kind) (xml/element-value node)
      (seq children) (throw (XMLStreamException. "Expected XML text, not child elements"))
      :else text)))

(defn decode-wire
  "Reads an XML model document as a logical wire map."
  [types type bytes]
  (when-let [{:keys [tag] :as root} (xml/read-tree bytes)]
    (when-not (= (root-tag types type) tag)
      (throw (XMLStreamException. "Unexpected XML document root")))
    (wire-value types type nil root)))
