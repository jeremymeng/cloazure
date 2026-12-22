# Azure Monitor Metrics Query

Use the `monitor.query-metrics` descriptor to read Azure Monitor platform
metrics for several resources in one request, with Microsoft Entra ID. Assign
**Monitoring Reader** on the resources (or their resource group or
subscription) to the identity running the examples. Sign in with `az login`
before running them. This corresponds to the JS
`@azure/monitor-query-metrics` `MetricsClient`; the management-plane
`Microsoft.Insights` metrics API is a different service.

## Connect to a regional endpoint

The endpoint is regional, `https://<region>.metrics.monitor.azure.com`, and
has no default: its region must match the region of the resources you query
(use `global` for global resources). One request covers resources of one
subscription, region and resource type. The client resolves the
`https://metrics.monitor.azure.com/.default` token scope for you; for a
sovereign cloud, pass that cloud's endpoint and its scope as `:scopes`.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])
(import '(java.time Duration Instant)
        '(java.time.temporal ChronoUnit))

(def metrics
  (az/client {:descriptor (descriptor/load-descriptor
                            {:service "monitor.query-metrics" :api-version "2024-02-01"})
              :endpoint "https://eastus.metrics.monitor.azure.com"
              :credential (identity/azure-cli-credential {})}))

(az/ops metrics)
;; => [:query-resources]
```

## Query metrics for resources

Replace the resource ID with one of yours. The request path names the
subscription; like the JS client, take it from the first resource ID.
`:metric-names` is a vector, sent comma-separated. The times are ISO 8601
strings, and `:interval` is the time grain as an ISO 8601 duration (the
service defaults to `PT1M`) or `FULL` for one point over the whole window.
Without `:aggregation`, the service returns each metric's default
aggregation; ask for several with a comma-separated string.

```clojure
(def resource-id
  "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/my-group/providers/Microsoft.Storage/storageAccounts/myaccount")
(def subscription-id (second (re-find #"(?i)^/subscriptions/([^/]+)" resource-id)))

(def end (.truncatedTo (Instant/now) ChronoUnit/HOURS))
(def result
  (az/invoke metrics {:op :query-resources
                      :request {:subscription-id subscription-id
                                :metric-namespace "Microsoft.Storage/storageAccounts"
                                :metric-names ["Transactions" "Ingress"]
                                :aggregation "total,average"
                                :interval "PT1H"
                                :start-time (str (.minus end (Duration/ofHours 3)))
                                :end-time (str end)
                                :batch-request {:resourceids [resource-id]}}}))

(count (:values result))
;; => 1
```

`:values` holds one entry per resource, with its `:resourceid`,
`:resourceregion`, the `:starttime`/`:endtime` window and `:interval` the
service used, and the metrics in `:value`.

## Read time series

Each metric has its name, unit and a `:timeseries` vector. Without a
`:filter`, there is at most one time series per metric; each data point has
an `Instant` `:time-stamp` and the requested aggregations. A resource without
activity in the window has an empty `:timeseries`, and metrics arrive with a
delay of a few minutes, so recent points can be missing or partial.

```clojure
(def metric-by-name
  (into {} (map (juxt (comp :value :name) identity)) (:value (first (:values result)))))

(sort (keys metric-by-name))
;; => ("Ingress" "Transactions")

(map (comp :unit metric-by-name) ["Transactions" "Ingress"])
;; => ("Count" "Bytes")

(:interval (first (:values result)))
;; => "PT1H"

(def transactions
  (for [series (:timeseries (metric-by-name "Transactions"))
        point (:data series)]
    [(:time-stamp point) (:total point)]))
```

## Split by dimension

A `:filter` on a dimension returns one time series per dimension value,
each labeled in `:metadatavalues`. `'*'` selects every value; `:top` and
`:order-by` (for example `"total desc"`) limit how many series come back,
and `:roll-up-by` merges series across a dimension. Without `:interval`,
the service uses a one-minute grain.

```clojure
(def by-api
  (az/invoke metrics {:op :query-resources
                      :request {:subscription-id subscription-id
                                :metric-namespace "Microsoft.Storage/storageAccounts"
                                :metric-names ["Transactions"]
                                :aggregation "total"
                                :filter "ApiName eq '*'"
                                :top 5
                                :order-by "total desc"
                                :batch-request {:resourceids [resource-id]}}}))

(:interval (first (:values by-api)))
;; => "PT1M"

(def totals-by-api
  (for [metric (:value (first (:values by-api)))
        series (:timeseries metric)]
    [(:value (first (:metadatavalues series)))
     (reduce + (keep :total (:data series)))]))
```
