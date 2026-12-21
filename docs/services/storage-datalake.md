# Azure Data Lake Storage

Use `storage.datalake` with the DFS endpoint of a Storage account that has
hierarchical namespace enabled. Sign in with `az login` and give the caller
**Storage Blob Data Owner** at account scope for this example, which creates
and deletes a filesystem and changes a file's ACL. Use a scratch account and
replace `my-account` in the endpoint.

## Connect and create paths

Bind each operation group to the URL of its resource. Percent-encode individual
path segments as needed, preserving the `/` separators.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.core.serde.body :as body]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])

(def endpoint "https://my-account.dfs.core.windows.net")
(def fs-path "/cloazure-example")
(def dir-path (str fs-path "/incoming"))
(def file-path (str dir-path "/sample.bin"))
(def credential (identity/azure-cli-credential {}))
(def storage
  (az/client {:descriptor (descriptor/load-descriptor
                            {:service "storage.datalake" :api-version "2026-06-06"})
              :endpoint endpoint
              :credential credential}))

(defn target [group path]
  (-> storage (az/sub-client group) (az/with-defaults {:url (str endpoint path)})))

(defn invoke [client operation]
  (az/invoke client (assoc operation :opts {:return :response})))

(def filesystem (target :file-system fs-path))
(def directory (target :path dir-path))
(def file (target :path file-path))
(:status (invoke filesystem {:op :file-system-create :request {:resource "filesystem"}}))
;; => 201
(invoke directory {:op :path-create :request {:resource "directory"}})
(invoke file {:op :path-create :request {:resource "file"}})
```

## Write bytes, set permissions, and rename

Append at a byte offset and flush at the resulting file length to commit
the data. Use the dedicated append and flush operations; flush has no body.
Set the ACL as a comma-separated string of POSIX entries.

```clojure
(def payload (byte-array [0 1 -128 -1]))
(invoke file {:op :path-append-data
              :request {:position 0 :content-length (alength payload) :body payload}})
(invoke file {:op :path-flush-data
              :request {:position (alength payload) :content-type "application/octet-stream"}})

(def acl "user::rw-,group::r--,other::---")
(invoke file {:op :path-set-access-control :request {:acl acl}})
(def access (invoke file {:op :path-get-properties :request {:action "getAccessControl"}}))
(get-in access [:headers "x-ms-acl"])
;; => "user::rw-,group::r--,other::---"

(def renamed (target :path (str dir-path "/renamed.bin")))
(invoke renamed {:op :path-create :request {:rename-source file-path}})
(vec (body/->bytes (:body (invoke renamed {:op :path-read}))))
;; => [0 1 -128 -1]
```

Rename targets the destination URL; pass the percent-encoded
`/filesystem/path` of the source as `:rename-source`, not a full URL.

## List paths and clean up

`az/items` flattens the pages of the JSON response; `az/pages` exposes each
page and its opaque continuation. Both follow the continuation header
automatically. `:recursive true` includes descendants.

```clojure
(mapv :name (az/items filesystem {:op :file-system-list-paths
                                  :request {:recursive true :max-results 1}}))
;; => ["incoming" "incoming/renamed.bin"]

(invoke renamed {:op :path-delete})
(invoke directory {:op :path-delete :request {:recursive false}})
(invoke filesystem {:op :file-system-delete :request {:resource "filesystem"}})
```

## Use the Blob endpoint for Blob APIs

The descriptor's `:file-system-list-blob-hierarchy-segment` is an XML
listing on the Blob endpoint, not the DFS endpoint. If using that operation,
bind the `:file-system` sub-client to the filesystem's Blob URL. Only blobs
appear in `az/items`; use `az/pages` to read directory prefixes from
`[:body :segment :blob-prefixes]`.

For Blob features not exposed directly by Data Lake, such as Blob-style
metadata, tags, leases, or richer downloads, create a separate
[`storage.blob` client](storage-blob.md) with the same Entra credential.
Point it at `https://<account>.blob.core.windows.net`, not the DFS endpoint.
Data Lake properties use a single `x-ms-properties` header and are not the
Blob SDK's `x-ms-meta-*` header collection.
