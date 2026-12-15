(ns cloazure.loadtesting.pilot-test
  (:require [clojure.test :as t :refer [deftest is testing]]
            [cloazure.client :as az]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.loadtesting.fixture :as fixture]
            [cloazure.loadtesting.sanitizers :as sanitizers]
            [cloazure.test :as ct])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def ^:private recording-file "services/loadtesting/recordings/loadtesting-merge-patch.json")
(def ^:private test-id "pilot-merge-patch")
(def ^:dynamic ^:private *playback?* false)

(defn- playback-credential []
  (reify credential/TokenCredential
    (get-token [_ _]
      (future/completed {:token "cloazure-playback-only"
                         :expires-on (.plusSeconds (Instant/now) 3600)}))))

(defn- body-capture
  "A :before-transport policy that records the method and body of each request."
  [bodies]
  {:name :capture-bodies :position :before-transport
   :policy (fn [next]
             (fn [request]
               (swap! bodies conj [(:method request) (:body request)])
               (next request)))})

(defn- run-scenario [scenario client bodies]
  (try
    (scenario client bodies)
    (catch Exception e
      ;; Client anomalies can include the original request headers and bodies.
      (let [{:keys [status error-code]} (ex-data e)
            ^Throwable safe-error
            (ex-info "Load Testing pilot request or scenario failed"
                     (cond-> {:type (.getSimpleName (class e))}
                       (integer? status) (assoc :status status)
                       (and (string? error-code) (re-matches #"[A-Za-z][A-Za-z0-9_]{0,48}" error-code))
                       (assoc :error-code error-code)))]
        (.setStackTrace safe-error (.getStackTrace e))
        (throw safe-error)))))

(defn- run-case [mode {:keys [endpoint credential]} scenario]
  (let [options (merge sanitizers/recording-options {:mode mode :recording-file recording-file})]
    (ct/with-proxy [proxy {:mode mode}]
      (ct/with-recording [session proxy options]
        (let [bodies (atom [])
              client (az/client
                      {:descriptor (fixture/descriptor) :client fixture/client-name
                       :endpoint endpoint :credential credential
                       :opts {:timeout-ms 30000 :validate :both}
                       :pipeline {:logging false
                                  :policies [(body-capture bodies) (ct/policy-entry session)]}})
              counters #(select-keys @t/*report-counters* [:fail :error])
              before (counters)]
          (run-scenario scenario client bodies)
          (when (and (= mode :record) (not= before (counters)))
            (throw (ex-info "Discarding the Load Testing recording because assertions failed" {}))))))))

(defn- run-pilot [scenario]
  (if *playback?*
    (run-case :playback {:endpoint sanitizers/playback-host :credential (playback-credential)} scenario)
    (let [mode (ct/test-mode (or (System/getenv "CLOAZURE_TEST_MODE") "live"))]
      (when (= :playback mode)
        (throw (ex-info "The live tier requires CLOAZURE_TEST_MODE=live or record" {})))
      (fixture/with-resource #(run-case mode % scenario)))))

(defn- patches [bodies]
  (keep (fn [[method body]] (when (= :patch method) body)) @bodies))

(defn- merge-patch-removes-a-map-entry-scenario
  [client bodies]
  (let [created (az/invoke client {:op :create-or-update-test
                                   :request {:test-id test-id
                                             :body {:display-name "cloazure pilot"
                                                    :description "merge-patch pilot"
                                                    :environment-variables {"KEEP" "keep" "REMOVE" "remove"}}}})]
    (try
      (testing "the seeded test has both entries"
        (is (= test-id (:test-id created)))
        (is (= "merge-patch pilot" (:description created)))
        (is (= {"KEEP" "keep" "REMOVE" "remove"} (:environment-variables created))))
      (let [patched (az/invoke client {:op :create-or-update-test
                                       :request {:test-id test-id
                                                 :body {:environment-variables {"REMOVE" nil}}}})
            current (az/invoke client {:op :get-test :request {:test-id test-id}})]
        (testing "an explicit nil sends JSON null and omitted members stay omitted"
          (is (= "{\"environmentVariables\":{\"REMOVE\":null}}" (second (patches bodies)))))
        (testing "the service removes the nil entry and keeps the omitted sibling and properties"
          (is (= {"KEEP" "keep"} (:environment-variables patched)))
          (is (= {"KEEP" "keep"} (:environment-variables current)))
          (is (= "cloazure pilot" (:display-name current))))
        (testing "the service clears description on any PATCH that omits it (observed; not merge-patch semantics)"
          (is (nil? (:description current)))))
      (finally
        (az/invoke client {:op :delete-test :request {:test-id test-id}})))))

(deftest ^:live merge-patch-removes-a-map-entry
  (run-pilot merge-patch-removes-a-map-entry-scenario))

(deftest ^:recorded merge-patch-removes-a-map-entry-playback
  (binding [*playback?* true]
    (run-pilot merge-patch-removes-a-map-entry-scenario)))
