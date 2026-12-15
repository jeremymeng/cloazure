# App Configuration with cloazure

[Azure App Configuration](https://learn.microsoft.com/azure/azure-app-configuration/overview)
stores application settings as key-values, optionally with labels, and takes
point-in-time snapshots of them. cloazure calls it through the generic client
and the `appconfig` descriptor, authenticating with Microsoft Entra ID.
Access keys (HMAC) aren't supported.

The scenarios mirror the examples in the
[Python](https://github.com/Azure/azure-sdk-for-python/blob/cd2ef4374febd00b1bfa4554caa4db5064df43f7/sdk/appconfiguration/azure-appconfiguration/README.md#examples)
and
[JavaScript](https://github.com/Azure/azure-sdk-for-js/blob/85a510fdf6b15c9d345ff3310f51ec06eed7702e/sdk/appconfiguration/app-configuration/README.md#examples)
SDK READMEs.

- [Setup](#setup)
- [Add, get and delete a setting](#add-get-and-delete-a-setting)
- [Conditional requests](#conditional-requests)
- [Make a setting read-only](#make-a-setting-read-only)
- [List settings, labels and revisions](#list-settings-labels-and-revisions)
- [Snapshots](#snapshots)
- [Handle errors](#handle-errors)
- [Async writes](#async-writes)

Every code block in this guide runs, in order, in
[`guide_test.clj`](../../services/appconfig/test/cloazure/appconfig/guide_test.clj)
against a disposable store.

## Setup

Add `cloazure-client` and `cloazure-identity` to your dependencies (see the
[root README](../../README.md#install)). The signed-in principal needs the
**App Configuration Data Owner** role on the store; role assignments can take
a few minutes to apply.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])

(def config
  (az/client {:descriptor (descriptor/load {:service "appconfig" :api-version "2026-04-01"})
              :endpoint "https://my-store.azconfig.io"
              :credential (identity/default-credential)}))
```

Operations that write a key-value or a snapshot accept several request
content types, so the request names one ([#112](https://github.com/jeremymeng/cloazure/issues/112)
tracks defaulting it). These are the service's own:

```clojure
(def kv-json "application/vnd.microsoft.appconfig.kv+json")
(def snapshot-json "application/vnd.microsoft.appconfig.snapshot+json")
(def merge-patch "application/merge-patch+json")
```

## Add, get and delete a setting

`put-key-value` creates or replaces a setting. With `:if-none-match "*"` it
only adds: it fails if the setting already exists.

```clojure
(def color
  (az/invoke config {:op :put-key-value
                     :request {:key "app/color" :label "dev"
                               :content-type kv-json
                               :entity {:value "blue" :tags {"team" "web"}}
                               :if-none-match "*"}}))

(select-keys color [:key :label :value :tags])
;; => {:key "app/color", :label "dev", :value "blue", :tags {"team" "web"}}

(:value (az/invoke config {:op :get-key-value :request {:key "app/color" :label "dev"}}))
;; => "blue"
```

`delete-key-value` returns the deleted setting:

```clojure
(az/invoke config {:op :put-key-value
                   :request {:key "app/legacy" :label "dev" :content-type kv-json
                             :entity {:value "remove me"}}})

(:value (az/invoke config {:op :delete-key-value :request {:key "app/legacy" :label "dev"}}))
;; => "remove me"
```

## Conditional requests

Every setting has an `:etag`. Send it back, quoted, in `:if-match` to update
only if nobody changed the setting since you read it (optimistic
concurrency), or in `:if-none-match` to skip downloading an unchanged one.

```clojure
(defn quoted [etag] (str "\"" etag "\""))

(def green
  (az/invoke config {:op :put-key-value
                     :request {:key "app/color" :label "dev" :content-type kv-json
                               :entity {:value "green"}
                               :if-match (quoted (:etag color))}}))

;; The first etag is stale now, so the service rejects this write.
(:status (az/invoke config {:op :put-key-value
                            :request {:key "app/color" :label "dev" :content-type kv-json
                                      :entity {:value "red"}
                                      :if-match (quoted (:etag color))}
                            :opts {:throw? false}}))
;; => 412

(:status (az/invoke config {:op :get-key-value
                            :request {:key "app/color" :label "dev"
                                      :if-none-match (quoted (:etag green))}
                            :opts {:throw? false}}))
;; => 304
```

## Make a setting read-only

A locked setting can't be changed or deleted until it is unlocked:

```clojure
(:locked (az/invoke config {:op :put-lock :request {:key "app/color" :label "dev"}}))
;; => true

(:status (az/invoke config {:op :put-key-value
                            :request {:key "app/color" :label "dev" :content-type kv-json
                                      :entity {:value "red"}}
                            :opts {:throw? false}}))
;; => 409

(:locked (az/invoke config {:op :delete-lock :request {:key "app/color" :label "dev"}}))
;; => false
```

## List settings, labels and revisions

List operations filter by key and label (`*` is a wildcard) and can select
fields. `az/items` pages lazily.

```clojure
(doseq [[k v] {"app/size" "large" "app/font" "mono"}]
  (az/invoke config {:op :put-key-value
                     :request {:key k :label "dev" :content-type kv-json :entity {:value v}}}))

(into (sorted-map) (map (juxt :key :value))
      (az/items config {:op :get-key-values :request {:key "app/*" :label "dev"}}))
;; => {"app/color" "green", "app/font" "mono", "app/size" "large"}

(mapv (comp set keys) (az/items config {:op :get-key-values
                                        :request {:key "app/c*" :label "dev" :select ["key" "value"]}}))
;; => [#{:key :value}]

(into (sorted-set) (map :name) (az/items config {:op :get-labels}))
;; => #{"dev"}
```

Revisions are a setting's history, newest first. The service indexes them
asynchronously, so a write can take a moment to appear.

```clojure
(map :value (az/items config {:op :get-revisions :request {:key "app/color" :label "dev"}}))
```

## Snapshots

A snapshot is an immutable copy of the settings that match its filters.
Creating one is a long-running operation:

```clojure
(def creating
  (az/begin config {:op :create-snapshot
                    :request {:name "release-1"
                              :content-type snapshot-json
                              :entity {:filters [{:key "app/*" :label "dev"}]
                                       :retention-period 3600}}}))

(select-keys @(az/wait creating) [:name :status :items-count])
;; => {:name "release-1", :status "ready", :items-count 3}
```

Read the snapshot's settings, which don't change when the live settings do,
and list snapshots:

```clojure
(az/invoke config {:op :put-key-value
                   :request {:key "app/size" :label "dev" :content-type kv-json
                             :entity {:value "small"}}})

(into (sorted-map) (map (juxt :key :value))
      (az/items config {:op :get-key-values :request {:snapshot "release-1"}}))
;; => {"app/color" "green", "app/font" "mono", "app/size" "large"}

(mapv :name (az/items config {:op :get-snapshots}))
;; => ["release-1"]
```

Archive a snapshot, and recover it before its retention period ends, by
patching its status:

```clojure
(:status (az/invoke config {:op :update-snapshot
                            :request {:name "release-1" :content-type merge-patch
                                      :entity {:status "archived"}}}))
;; => "archived"

(:status (az/invoke config {:op :update-snapshot
                            :request {:name "release-1" :content-type merge-patch
                                      :entity {:status "ready"}}}))
;; => "ready"
```

## Handle errors

Statuses the operation doesn't declare throw an `ex-info` with the status,
the error details and an anomaly category:

```clojure
(try
  (az/invoke config {:op :get-snapshot :request {:name "no-such-snapshot"}})
  (catch clojure.lang.ExceptionInfo e
    (select-keys (ex-data e) [:status :cognitect.anomalies/category])))
;; => {:status 404, :cognitect.anomalies/category :cognitect.anomalies/not-found}
```

## Async writes

`az/invoke-async` returns a `CompletableFuture`, so writes can run
concurrently. Here ten settings are written at once and gathered with
`cloazure.core.future/deref-unwrapped`, which rethrows the original
`ex-info` on failure:

```clojure
(require '[cloazure.core.future :as future])

(->> (range 10)
     (mapv #(az/invoke-async config {:op :put-key-value
                                     :request {:key (format "flags/%02d" %) :label "dev"
                                               :content-type kv-json :entity {:value "off"}}}))
     (mapv future/deref-unwrapped)
     count)
;; => 10

(count (az/items config {:op :get-key-values :request {:key "flags/*" :label "dev"}}))
;; => 10
```

See the [`cloazure.client` docstrings](../../modules/client/src/cloazure/client.clj)
for every option.
