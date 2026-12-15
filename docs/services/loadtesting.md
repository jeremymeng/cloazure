# Azure Load Testing with cloazure

[Azure Load Testing](https://learn.microsoft.com/azure/load-testing/overview-what-is-azure-load-testing)
runs Apache JMeter or Locust scripts at scale. Its data-plane API defines
tests, uploads their scripts, starts test runs and reports their metrics.
cloazure calls it through the generic client and the `loadtesting`
descriptor.

The scenarios mirror the examples in the
[JavaScript](https://github.com/Azure/azure-sdk-for-js/blob/85a510fdf6b15c9d345ff3310f51ec06eed7702e/sdk/loadtesting/load-testing-rest/README.md#examples)
and
[Python](https://github.com/Azure/azure-sdk-for-python/blob/cd2ef4374febd00b1bfa4554caa4db5064df43f7/sdk/loadtesting/azure-developer-loadtesting/README.md#examples)
SDK READMEs.

- [Setup](#setup)
- [Create a test](#create-a-test)
- [Update a test with JSON Merge Patch](#update-a-test-with-json-merge-patch)
- [Upload a test script](#upload-a-test-script)
- [Run a test and read its metrics](#run-a-test-and-read-its-metrics)
- [List and delete tests and runs](#list-and-delete-tests-and-runs)
- [Handle errors](#handle-errors)

Every code block in this guide runs, in order, in
[`guide_test.clj`](../../services/loadtesting/test/cloazure/loadtesting/guide_test.clj)
against a disposable Load Testing resource. The sample script,
[`loadtesting-sample.jmx`](loadtesting-sample.jmx), uses JMeter Debug
Samplers, so its runs send no traffic anywhere.

## Setup

Add `cloazure-client` and `cloazure-identity` to your dependencies (see the
[root README](../../README.md#install)). The signed-in principal needs the
**Load Test Contributor** role on the Load Testing resource.

The Load Testing 2026-04-01 descriptor is in cloazure-descriptors release
`2026.12.3` and later, so pass `:ref`. The API has two clients, one to
administer tests and one for test runs. Both use the resource's data-plane
host, without `https://`; `az load show --name <resource> --resource-group
<group> --query dataPlaneURI` prints it.

```clojure
(require '[clojure.java.io :as io]
         '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])

(def load-testing
  (descriptor/load-descriptor {:service "loadtesting" :api-version "2026-04-01" :ref "2026.12.3"}))

(def credential (identity/default-credential))

(def endpoint "0123abcd-0000-0000-0000-000000000000.westus2.cnt-prod.loadtesting.azure.com")

(def admin (az/client {:descriptor load-testing :client :load-test-administration-client
                       :endpoint endpoint :credential credential}))

(def runs (az/client {:descriptor load-testing :client :load-test-run-client
                      :endpoint endpoint :credential credential}))
```

## Create a test

`create-or-update-test` is a `PATCH` with a JSON Merge Patch body: it creates
the test, or changes only the properties you send.

```clojure
(def created
  (az/invoke admin {:op :create-or-update-test
                    :request {:test-id "sample-test"
                              :body {:display-name "Sample test"
                                     :description "Created with cloazure"
                                     :load-test-configuration {:engine-instances 1}
                                     :environment-variables {"THREADS" "1" "DEBUG" "true"}}}}))

(:test-id created)
;; => "sample-test"
```

## Update a test with JSON Merge Patch

In a merge-patch body, an explicit `nil` removes a property or map entry,
while keys you leave out stay as they are:

```clojure
(:environment-variables
 (az/invoke admin {:op :create-or-update-test
                   :request {:test-id "sample-test"
                             :body {:display-name "Sample test"
                                    :environment-variables {"DEBUG" nil}}}}))
;; => {"THREADS" "1"}
```

## Upload a test script

`upload-test-file` sends the script's bytes. The service then validates the
script, which takes a minute or more; poll the file until validation
finishes. `az/begin` can't wait on a result field yet
([#111](https://github.com/jeremymeng/cloazure/issues/111)), so this helper
polls any read operation until its result is done:

```clojure
(defn poll-until
  "Calls f every interval-ms until (done? result), for at most timeout-ms."
  [f done? {:keys [interval-ms timeout-ms]}]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [result (f)]
        (cond
          (done? result) result
          (< (System/currentTimeMillis) deadline) (do (Thread/sleep (long interval-ms)) (recur))
          :else (throw (ex-info "Timed out waiting for Load Testing" {:last result})))))))

(def script (java.nio.file.Files/readAllBytes (.toPath (io/file "path/to/sample.jmx"))))

(:file-name (az/invoke admin {:op :upload-test-file
                              :request {:test-id "sample-test"
                                        :file-name "sample.jmx"
                                        :file-type "JMX_FILE"
                                        :body script}}))
;; => "sample.jmx"

(def validated
  (poll-until #(az/invoke admin {:op :get-test-file
                                 :request {:test-id "sample-test" :file-name "sample.jmx"}})
              (comp #{"VALIDATION_SUCCESS" "VALIDATION_FAILURE" "VALIDATION_NOT_REQUIRED"}
                    :validation-status)
              {:interval-ms 5000 :timeout-ms 900000}))

(:validation-status validated)
;; => "VALIDATION_SUCCESS"
```

## Run a test and read its metrics

`create-or-update-test-run` starts a run. It ends with a status of `DONE`,
`FAILED` or `CANCELLED`, after provisioning engines and running the script,
which takes a few minutes.

```clojure
(az/invoke runs {:op :create-or-update-test-run
                 :request {:test-run-id "sample-run-1"
                           :body {:test-id "sample-test" :display-name "First run"}}})

(def finished
  (poll-until #(az/invoke runs {:op :get-test-run :request {:test-run-id "sample-run-1"}})
              (comp #{"DONE" "FAILED" "CANCELLED"} :status)
              {:interval-ms 10000 :timeout-ms 1800000}))

(:status finished)
;; => "DONE"
```

`:test-result` is `PASSED` or `FAILED` for a test with pass/fail criteria,
and `:test-run-statistics` summarizes the samples.

Metrics are grouped in namespaces. `list-metrics` is paged and takes the
run's time span:

```clojure
(def metric-namespace
  (-> (az/invoke runs {:op :list-metric-namespaces :request {:test-run-id "sample-run-1"}})
      :value first :name))

metric-namespace
;; => "LoadTestRunMetrics"

(def metric-names
  (->> (az/invoke runs {:op :list-metric-definitions
                        :request {:test-run-id "sample-run-1" :metric-namespace metric-namespace}})
       :value
       (map :name)
       set))

(contains? metric-names "VirtualUsers")
;; => true

(->> (az/items runs {:op :list-metrics
                     :request {:test-run-id "sample-run-1"
                               :metric-namespace metric-namespace
                               :metricname "VirtualUsers"
                               :timespan (str (:start-date-time finished) "/" (:end-date-time finished))}})
     (mapcat :data)
     (map :value)
     (apply max))
;; => 1.0
```

## List and delete tests and runs

List operations page lazily. `az/invoke-async` and `az/page-async` return
`CompletableFuture`s, so independent reads can run concurrently:

```clojure
(let [test (az/invoke-async admin {:op :get-test :request {:test-id "sample-test"}})
      files (az/page-async admin {:op :list-test-files :request {:test-id "sample-test"}})]
  [(:display-name @test) (mapv :file-name (:items @files))])
;; => ["Sample test" ["sample.jmx"]]

(mapv :test-id (az/items admin {:op :list-tests}))
;; => ["sample-test"]

(mapv :test-run-id (az/items runs {:op :list-test-runs :request {:test-id "sample-test"}}))
;; => ["sample-run-1"]

(az/invoke runs {:op :delete-test-run :request {:test-run-id "sample-run-1"}})
;; => nil

(az/invoke admin {:op :delete-test :request {:test-id "sample-test"}})
;; => nil
```

## Handle errors

```clojure
(try
  (az/invoke admin {:op :get-test :request {:test-id "sample-test"}})
  (catch clojure.lang.ExceptionInfo e
    (select-keys (ex-data e) [:status :cognitect.anomalies/category])))
;; => {:status 404, :cognitect.anomalies/category :cognitect.anomalies/not-found}
```

Test IDs must be lowercase letters, digits, `_` and `-`. The service rejects
anything else with a 400, which throws with the `:cognitect.anomalies/incorrect`
category.

See the [`cloazure.client` docstrings](../../modules/client/src/cloazure/client.clj)
for every option, and [ADR 0033](../adr/0033-json-merge-patch.md) for how
merge-patch bodies are encoded.
