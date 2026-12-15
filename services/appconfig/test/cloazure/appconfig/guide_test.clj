(ns cloazure.appconfig.guide-test
  "Runs the App Configuration guide against a disposable store, so its
   examples can't drift from the API (issue #108)."
  (:require [clojure.test :refer [deftest is]]
            [cloazure.appconfig.fixture :as fixture]
            [cloazure.dev.guide :as guide]))

(set! *warn-on-reflection* true)

(deftest ^:live app-configuration-guide
  (fixture/with-store
    (fn [{:keys [endpoint]}]
      (is (guide/run "docs/services/appconfig.md" {"https://my-store.azconfig.io" endpoint})))))
