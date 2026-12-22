# Azure Monitor Logs Query

Use the `monitor.query-logs` descriptor to run Kusto (KQL) queries against
Log Analytics workspaces with Microsoft Entra ID. Assign **Log Analytics
Reader** on the workspace (or on the resources you query) to the identity
running the examples. Sign in with `az login` before running them. This
corresponds to the JS `@azure/monitor-query-logs` `LogsQueryClient`.

## Connect and query a workspace

Replace the workspace ID with the **Workspace ID** (a GUID) from the
workspace's overview page. The client sends queries to the public endpoint
`https://api.loganalytics.io` and the API's only version, `v1`, which is a
path segment rather than an `api-version` query parameter. For a sovereign
cloud, pass its endpoint as `:endpoint` and its token scope as `:scopes`.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])

(def workspace-id "00000000-0000-0000-0000-000000000000")
(def logs
  (az/client {:descriptor (descriptor/load-descriptor
                            {:service "monitor.query-logs" :api-version "v1"})
              :credential (identity/azure-cli-credential {})}))

(az/ops logs)
;; => [:query-batch :query-resource :query-workspace]

(def result
  (az/invoke logs {:op :query-workspace
                   :request {:workspace-id workspace-id
                             :body {:query "print answer = 42, name = 'cloazure'"
                                    :timespan "PT1H"}}}))

(mapv :name (:tables result))
;; => ["PrimaryResult"]
```

`:timespan` is an ISO 8601 duration (`"PT1H"`, `"P7D"`) or interval
(`"2026-01-01T00:00:00Z/2026-01-02T00:00:00Z"`) string. The service applies
it in addition to any time filter in the query itself.

## Read result tables

A result holds tables of columns and rows, as the service returns them. Each
row is a vector in column order; values keep their JSON types, so `datetime`
and `timespan` columns are strings, and `dynamic` columns are JSON text to
decode yourself. To work with rows as maps, zip them with the column names:

```clojure
(def table (first (:tables result)))

(:columns table)
;; => [{:name "answer", :type "long"} {:name "name", :type "string"}]

(defn table-rows [{:keys [columns rows]}]
  (mapv #(zipmap (map :name columns) %) rows))

(table-rows table)
;; => [{"answer" 42, "name" "cloazure"}]
```

## Statistics, visualization and server timeout

The `Prefer` header asks for query statistics (`include-statistics=true`),
visualization data (`include-render=true`) or a longer server timeout
(`wait=600`, in seconds). Combine them with commas.

```clojure
(def detailed
  (az/invoke logs {:op :query-workspace
                   :request {:workspace-id workspace-id
                             :prefer "include-statistics=true,wait=600"
                             :body {:query "print answer = 42"}}}))

(map? (:statistics detailed))
;; => true
```

## Partial failures

A query that fails outright, for example with invalid KQL, throws an
`ex-info` with the HTTP status and service error code. A query that
produces only part of its results, for example after exceeding a result
limit, succeeds with status 200 and carries an `:error` next to its
`:tables`. Check it before trusting the rows; the JS client reports the
same case as `PartialFailure`.

```clojure
(def failure
  (try
    (az/invoke logs {:op :query-workspace
                     :request {:workspace-id workspace-id
                               :body {:query "this is not kql"}}})
    (catch clojure.lang.ExceptionInfo e (ex-data e))))

[(:status failure) (:error-code failure)]
;; => [400 "BadArgumentError"]

(:error result)
;; => nil

(def truncated
  (az/invoke logs {:op :query-workspace
                   :request {:workspace-id workspace-id
                             :body {:query "set truncationmaxrecords = 1; range x from 1 to 3 step 1"}}}))

[(-> truncated :error :code) (-> truncated :tables first table-rows)]
;; => ["PartialError" [{"x" 1}]]
```

## Query a resource

`:query-resource` runs a query in the context of an Azure resource,
covering the logs that resource sends to any workspace you can read. As for
the [ARM Resources](arm-resources.md) `{resource-id}` parameter, pass the
ARM resource ID without its leading slash: the parameter follows the `/` in
the request path, and the service rejects the resulting `//` with a 403.

```clojure
(def resource-id
  "/subscriptions/my-subscription/resourceGroups/my-group/providers/Microsoft.OperationalInsights/workspaces/my-workspace")

(-> (az/invoke logs {:op :query-resource
                     :request {:resource-id (subs resource-id 1)
                               :body {:query "print answer = 42"}}})
    :tables first table-rows)
;; => [{"answer" 42}]
```

## Batch queries

`:query-batch` sends several workspace queries in one request. Give each
an `:id`, and set its `Prefer` options in its own `:headers`. Each response
carries its own `:status` and `:body`, and a failed query doesn't fail the
batch; match responses to requests by `:id`, since their order isn't
guaranteed.

```clojure
(def batch
  (az/invoke logs {:op :query-batch
                   :request {:body {:requests
                                    [{:id "answer" :workspace workspace-id
                                      :body {:query "print answer = 42"}}
                                     {:id "invalid" :workspace workspace-id
                                      :body {:query "this is not kql"}}]}}}))

(def by-id (into {} (map (juxt :id identity)) (:responses batch)))

(-> (by-id "answer") :body :tables first table-rows)
;; => [{"answer" 42}]

[(:status (by-id "invalid")) (-> (by-id "invalid") :body :error :code)]
;; => [400 "BadArgumentError"]
```
