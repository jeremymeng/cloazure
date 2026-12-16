(ns cloazure.descriptor
  "cloazure-descriptor: loads, validates and resolves service descriptors and
  maps models between kebab-case keys and wire names (docs/architecture.md §6,
  docs/descriptor-spec.md)."
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.descriptor.impl.anomaly :as descriptor-anomaly]
            [cloazure.descriptor.resolve :as resolve]
            [cloazure.descriptor.typespec :as typespec]))

(set! *warn-on-reflection* true)

(defn load-descriptor
  "Loads a descriptor from one options map.

  Without :source, resolves a published descriptor by :service and
  :api-version from the classpath, the local cache or cloazure-descriptors
  (architecture §6.2); see cloazure.descriptor.resolve/load-descriptor for its options.
  With :source :typespec, compiles TypeSpec locally (architecture §6.3); see
  cloazure.descriptor.typespec/load-descriptor."
  [opts]
  (cond
    (not (map? opts))
    (descriptor-anomaly/fail! anomaly/incorrect :invalid-options "Expected an options map")

    (= :typespec (:source opts)) (typespec/load-descriptor opts)

    (contains? opts :source)
    (descriptor-anomaly/fail! anomaly/incorrect :invalid-options
                              "Expected :source to be absent (published descriptors) or :typespec"
                              {:cloazure.descriptor/value (:source opts)})

    :else (resolve/load-descriptor opts)))
