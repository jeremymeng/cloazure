(ns cloazure.core.util
  "Shared normalization and JVM utility functions."
  #?(:clj (:require [clojure.java.io :as io])
     :cljs (:require [clojure.string :as str]))
  #?(:clj (:import (java.io IOException InputStream)
                   (java.util HexFormat Locale Properties))))

#?(:clj (set! *warn-on-reflection* true))

(defn lower-case
  "Lowercases a string without using the JVM's default locale."
  #?(:clj ^String [^String s] :cljs [s])
  #?(:clj (.toLowerCase s Locale/ROOT)
     :cljs (str/lower-case s)))

#?(:clj
   (do
     (def ^:private ^HexFormat hex-format (HexFormat/of))

     (defn hex
       "Encodes bytes as lowercase hexadecimal."
       ^String [^bytes bytes]
       (.formatHex hex-format bytes))

     (defn module-version
       "Returns the published version of a cloazure artifact, or dev when
        running without readable Maven metadata."
       [artifact]
       (or (when-let [resource (io/resource (str "META-INF/maven/io.github.jeremymeng/" artifact "/pom.properties"))]
             (try
               (with-open [in (io/input-stream resource)]
                 (.getProperty (doto (Properties.) (.load ^InputStream in)) "version"))
               (catch IOException _ nil)
               (catch IllegalArgumentException _ nil)))
           "dev"))))
