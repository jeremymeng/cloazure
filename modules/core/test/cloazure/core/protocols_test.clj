(ns cloazure.core.protocols-test
  (:require [cloazure.core.protocols :as protocols]
            [clojure.test :refer [deftest is testing]])
  (:import (java.io ByteArrayInputStream)))

(set! *warn-on-reflection* true)

(deftest wire-request-shape
  (let [minimal {:method :get :url "https://example.test/items"}
        request (assoc minimal
                       :query {"flag" "true" "filter" ["first" "second"]}
                       :headers {"if-match" "\"etag\""}
                       :cloazure/ctx {:timeout-ms 1200}
                       :example/extension true)]
    (testing "Minimal requests and all wire body types"
      (is (true? (protocols/valid-request? minimal)))
      (doseq [body [nil "{}" (byte-array 2) (ByteArrayInputStream. (byte-array 2))
                    (fn [] (ByteArrayInputStream. (byte-array 2)))]]
        (is (true? (protocols/valid-request? (assoc request :body body))))))
    (testing "Model data and malformed wire fields are rejected"
      (doseq [invalid [nil '(:method :get :url "https://example.test") {}
                       (assoc minimal :method :GET)
                       (assoc minimal :method :http/get)
                       (assoc minimal :url "/items")
                       (assoc minimal :url "https:/items")
                       (assoc minimal :url "https://example.test/a b")
                       (assoc minimal :query {:api-version "1"})
                       (assoc minimal :query {"filter" ["x" 2]})
                       (assoc minimal :headers {"Accept" "*/*"})
                       (assoc minimal :headers {"accept" ["*/*"]})
                       (assoc minimal :body {:model "not serialized"})
                       (assoc minimal :cloazure/ctx [])]]
        (is (false? (protocols/valid-request? invalid)) (pr-str invalid))))))
