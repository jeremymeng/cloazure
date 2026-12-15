(ns cloazure.core.util
  "Shared normalization and host utility functions, for the JVM and Babashka."
  (:require [clojure.java.io :as io])
  (:import (java.io IOException InputStream)
           (java.util HexFormat Locale Properties)))

(set! *warn-on-reflection* true)

(defn lower-case
  "Lowercases a string without using the JVM's default locale."
  ^String [^String s]
  (.toLowerCase s Locale/ROOT))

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
      "dev"))