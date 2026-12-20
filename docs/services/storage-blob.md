# Azure Blob Storage

Use `storage.blob` with the Blob endpoint and Microsoft Entra ID. Sign in with
`az login` and assign **Storage Blob Data Contributor** to the caller at
account scope for this example, which creates and deletes its own container.
Use a scratch account and replace `my-account` in the endpoint.

## Connect and create a container

Bind each operation group to the URL of the resource. Percent-encode the
container and blob name components as needed, keeping `/` separators in
virtual directory names.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.core.serde.body :as body]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])

(def endpoint "https://my-account.blob.core.windows.net")
(def container-url (str endpoint "/cloazure-example"))
(def blob-url (str container-url "/sample.bin"))
(def storage
  (az/client {:descriptor (descriptor/load-descriptor
                            {:service "storage.blob" :api-version "2026-06-06"})
              :endpoint endpoint
              :credential (identity/azure-cli-credential {})}))

(defn target [group url]
  (-> storage (az/sub-client group) (az/with-defaults {:url url})))

(def service (target :service endpoint))
(def container (target :container container-url))
(def block (target :block-blob blob-url))
(def blob (target :blob blob-url))

(:status (az/invoke container {:op :container-create :opts {:return :response}}))
;; => 201

(mapv :name (az/items service {:op :service-list-containers
                              :request {:prefix "cloazure-example"}}))
;; => ["cloazure-example"]
```

## Stage, commit, and download bytes

For a single PUT, use `:block-blob-upload`. To upload blocks separately,
pass equal-length byte arrays as block IDs; the SDK Base64-encodes them
in both the stage query and commit XML. Commit in the order that the blocks
should appear in the blob. Large-upload chunking helpers are not provided.

```clojure
(def id (byte-array [1]))
(def payload (byte-array [0 1 -128 -1]))
(az/invoke block {:op :block-blob-stage-block
                  :request {:block-id id :content-length (alength payload) :body payload}})
(az/invoke block {:op :block-blob-commit-block-list
                  :request {:blocks {:latest [id]} :blob-content-type "application/octet-stream"}})

(def download (az/invoke blob {:op :blob-download
                              :request {:range "bytes=1-2"}
                              :opts {:return :response}}))
(:status download)
;; => 206
(vec (body/->bytes (:body download)))
;; => [1 -128]

(az/invoke blob {:op :blob-set-metadata :request {:metadata {"purpose" "example"}}})
(def properties (az/invoke blob {:op :blob-get-properties :opts {:return :response}}))
(:metadata (:cloazure/headers (meta properties)))
;; => {"purpose" "example"}
```

Omit `:range` for a full download. Setting metadata replaces the whole map.

## List blobs and clean up

Use `az/items` for flat listings. A hierarchical listing groups names by the
requested delimiter: use `az/pages` to read virtual directory prefixes from
the decoded page body, even on pages that contain no blob items. The SDK
follows the opaque markers. `:content` under `:name` is the returned name;
if `:encoded` is true, that content is still percent-encoded.

With [descriptor release `2026.12.7`](https://github.com/jeremymeng/cloazure-descriptors/blob/2026.12.7/descriptors/storage.blob/2026-06-06.json), use request-only validation
(`:opts {:validate :request}`) if you enable Malli validation on the Blob
list operations. The descriptor marks `Deleted` and `Snapshot` as required,
but Azure omits them for ordinary blobs. This does not affect XML decoding.

```clojure
(def nested-url (str container-url "/folder/child.bin"))
(def nested-block (target :block-blob nested-url))
(az/invoke nested-block {:op :block-blob-upload
                         :request {:content-length (alength payload) :body payload}})

(mapv #(get-in % [:name :content])
      (az/items container {:op :container-list-blobs}))
;; => ["folder/child.bin" "sample.bin"]

(def pages (az/pages container {:op :container-list-blob-hierarchy-segment
                                :request {:delimiter "/"}}))
(mapv #(get-in % [:name :content])
      (mapcat :items pages))
;; => ["sample.bin"]
(mapv #(get-in % [:name :content])
      (mapcat #(get-in % [:body :hierarchical-list :blob-prefixes]) pages))
;; => ["folder/"]

(az/invoke blob {:op :blob-delete})
(az/invoke (target :blob nested-url) {:op :blob-delete})
(az/invoke container {:op :container-delete})
```

Blob batch and quick query are not supported by this descriptor.
