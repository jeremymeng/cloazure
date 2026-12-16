(ns cloazure.core.suggest
  "\"Did you mean?\" suggestions for unknown names (ADR 0037).

  Names are compared case-insensitively by their `name` with the optimal
  string alignment distance (Levenshtein plus adjacent transpositions). A
  candidate is close when its distance is at most max(1, floor(n/3)), where n
  is the length of the unknown name. Only the closest candidates (ties at the
  smallest distance, at most three, in name order) are suggested. Only call
  these on error paths."
  (:require [clojure.string :as str]))

(set! *warn-on-reflection* true)

(def max-suggestions "The most suggestions returned." 3)

(defn- label
  ^String [x]
  (str/lower-case (if (or (keyword? x) (symbol? x)) (name x) (str x))))

(defn distance
  "The optimal string alignment distance between strings a and b."
  [^String a ^String b]
  (let [n (.length a) m (.length b)
        ^"[[J" d (make-array Long/TYPE (inc n) (inc m))]
    (dotimes [i (inc n)] (aset-long d i 0 i))
    (dotimes [j (inc m)] (aset-long d 0 j j))
    (doseq [i (range 1 (inc n)) j (range 1 (inc m))]
      (let [cost (if (= (.charAt a (dec i)) (.charAt b (dec j))) 0 1)
            best (min (inc (aget d (dec i) j)) (inc (aget d i (dec j))) (+ (aget d (dec i) (dec j)) cost))
            best (if (and (> i 1) (> j 1)
                          (= (.charAt a (dec i)) (.charAt b (- j 2)))
                          (= (.charAt a (- i 2)) (.charAt b (dec j))))
                   (min best (inc (aget d (- i 2) (- j 2))))
                   best)]
        (aset-long d i j best)))
    (aget d n m)))

(defn suggestions
  "Up to max-suggestions of the candidates closest to unknown, in name order.
   Only candidates tied at the smallest distance within the cutoff are kept.
   Returns [] when none is close or unknown is not a keyword, symbol or
   string."
  [unknown candidates]
  (if-not (or (keyword? unknown) (symbol? unknown) (string? unknown))
    []
    (let [u (label unknown)
          cutoff (max 1 (quot (count u) 3))]
      (->> (set candidates)
           (keep (fn [c]
                   (let [dist (distance u (label c))]
                     (when (<= dist cutoff) [dist (label c) c]))))
           (sort-by (juxt first second))
           (partition-by first)
           first
           (take max-suggestions)
           (mapv peek)))))

(defn hint
  "A message suffix such as \"; did you mean :a or :b?\", or \"\" when
   there are no suggestions."
  [suggestions]
  (if (seq suggestions)
    (str "; did you mean " (str/join " or " (map pr-str suggestions)) "?")
    ""))

(defn data
  "{:cloazure/suggestions s} when s is non-empty, otherwise nil."
  [suggestions]
  (when (seq suggestions) {:cloazure/suggestions suggestions}))
