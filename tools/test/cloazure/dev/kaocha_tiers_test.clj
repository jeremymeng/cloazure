(ns cloazure.dev.kaocha-tiers-test
  (:require [clojure.test :refer [deftest is testing]]
            [cloazure.dev.kaocha-tiers :as tiers]))

(set! *warn-on-reflection* true)

(deftest test-tier-comes-from-metadata
  (is (= :unit (tiers/test-tier {})))
  (is (= :unit (tiers/test-tier {:unit true})))
  (is (= :recorded (tiers/test-tier {:recorded true})))
  (is (= :live (tiers/test-tier {:live true :recorded true})))
  (is (= :integration (tiers/test-tier {:integration true}))))

(deftest configure-selects-tiers
  (testing "defaults to the configured tiers"
    (is (= #{:unit :recorded}
           (::tiers/selected (tiers/configure {::tiers/default [:unit :recorded]})))))
  (testing "tier keys in focus-meta select tiers and leave kaocha's filter"
    (let [config (tiers/configure {:kaocha.filter/focus-meta [:live :focus]
                                   :kaocha/cli-options {:focus-meta [:live]}})]
      (is (= #{:live} (::tiers/selected config)))
      (is (= [:focus] (:kaocha.filter/focus-meta config)))
      (is (= [] (get-in config [:kaocha/cli-options :focus-meta]))))))

(defn- skipped-ids
  [test-plan]
  (->> (tree-seq :kaocha.test-plan/tests :kaocha.test-plan/tests test-plan)
       (filter :kaocha.testable/skip)
       (map :kaocha.testable/id)
       (set)))

(def ^:private plan
  {:kaocha.test-plan/tests
   [{:kaocha.testable/id :suite
     :kaocha.test-plan/tests
     [{:kaocha.testable/id :live-ns
       :kaocha.testable/meta {:live true}
       :kaocha.test-plan/tests [{:kaocha.testable/id :live-ns/a}]}
      {:kaocha.testable/id :mixed-ns
       :kaocha.test-plan/tests [{:kaocha.testable/id :mixed-ns/unit}
                                {:kaocha.testable/id :mixed-ns/recorded
                                 :kaocha.testable/meta {:recorded true}}]}]}]})

(deftest apply-tiers-skips-other-tiers
  (is (= #{:live-ns/a}
         (skipped-ids (tiers/apply-tiers (assoc plan ::tiers/selected #{:unit :recorded})))))
  (is (= #{:mixed-ns/unit :mixed-ns/recorded}
         (skipped-ids (tiers/apply-tiers (assoc plan ::tiers/selected #{:live})))))
  (is (= #{:live-ns/a :mixed-ns/recorded}
         (skipped-ids (tiers/apply-tiers (assoc plan ::tiers/selected #{:unit}))))))
