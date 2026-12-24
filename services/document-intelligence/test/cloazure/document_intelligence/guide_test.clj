(ns cloazure.document-intelligence.guide-test
  (:require [clojure.test :refer [deftest is]]
            [cloazure.dev.guide :as guide]
            [cloazure.document-intelligence.fixture :as fixture]
            [cloazure.identity :as identity]))

(set! *warn-on-reflection* true)

(deftest ^:live document-intelligence-guide
  (fixture/with-account
    (fn [{:keys [endpoint credential]}]
      (with-redefs [identity/azure-cli-credential (constantly credential)]
        (is (guide/run "docs/services/document-intelligence.md"
                       {"https://my-document-account.cognitiveservices.azure.com" endpoint}))))))
