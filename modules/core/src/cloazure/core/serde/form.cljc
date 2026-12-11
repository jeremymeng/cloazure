(ns cloazure.core.serde.form
  "application/x-www-form-urlencoded codec (architecture section 4.6, ADR 0008).

  Encoding follows the WHATWG URL Standard serializer, as java.net.URLEncoder
  does: UTF-8, a space becomes +, and only ASCII letters, digits and *-._ are
  left unescaped. Keys are strings (keywords use their name) and are never
  case-converted."
  #?(:clj (:require [cloazure.core.anomaly :as anomaly]
                    [cloazure.core.serde.body :as body]
                    [clojure.string :as str]))
  #?(:clj (:import (java.net URLDecoder URLEncoder)
                   (java.nio.charset StandardCharsets))))

#?(:clj (set! *warn-on-reflection* true))

#?(:clj
   (do
     (defn- incorrect
       [message value]
       (ex-info message {:cognitect.anomalies/category anomaly/incorrect
                         :cognitect.anomalies/message message
                         :cloazure.serde/value value}))

     (defn- escape
       [s]
       (URLEncoder/encode ^String s StandardCharsets/UTF_8))

     (defn- unescape
       [s]
       (URLDecoder/decode ^String s StandardCharsets/UTF_8))

     (defn- key-string
       [k]
       (cond
         (string? k) k
         (keyword? k) (name k)
         :else (throw (incorrect "Form keys must be strings or keywords" k))))

     (defn- value-string
       [v]
       (cond
         (string? v) v
         (boolean? v) (str v)
         (decimal? v) (.toPlainString ^java.math.BigDecimal v)
         (number? v) (str v)
         :else (throw (incorrect "Form values must be strings, numbers or booleans" v))))

     (defn encode
       "Form params -> urlencoded string. params is a map, whose entries are
   written in sorted key order, or a sequence of [key value] pairs, written in
   order. A sequential value repeats its key once per element; nil values and
   nil elements are omitted."
       [params]
       (let [pairs (if (map? params)
                     (sort-by first (map (fn [[k v]] [(key-string k) v]) params))
                     (map (fn [[k v]] [(key-string k) v]) params))]
         (->> pairs
              (mapcat (fn [[k v]]
                        (for [v (if (sequential? v) v [v])
                              :when (some? v)]
                          (str (escape k) "=" (escape (value-string v))))))
              (str/join "&"))))

     (defn- decode-string
       [s]
       (reduce (fn [m pair]
                 (let [[k v] (str/split pair #"=" 2)
                       k (unescape k)
                       v (unescape (or v ""))]
                   (if-let [existing (get m k)]
                     (assoc m k (if (vector? existing) (conj existing v) [existing v]))
                     (assoc m k v))))
               {}
               (remove str/blank? (str/split s #"&"))))

     (defn decode
       "Reads an urlencoded wire body (or string) into a map of string keys to
   string values. A repeated key maps to a vector of its values in order. A
   pair without = has an empty value. nil or empty bodies give {}."
       [body]
       (if-let [bs (body/->bytes body)]
         (decode-string (String. ^bytes bs StandardCharsets/UTF_8))
         {}))))
