# Azure File Share Storage

Use `storage.file-share` with Microsoft Entra ID and the FileREST endpoint of
a classic SMB Azure file share. This example uses API version `2026-06-06`.
Sign in with `az login` and assign **Storage File Data Privileged Contributor**
to the calling identity for directory and file operations. The `backup` intent
explicitly opts in to permissions that bypass file and directory ACLs; set it
only on operations that need those permissions.

## Connect to a share

Replace `my-account` and `pilot-share` with your account and an existing share.
Use a scratch share: the example creates and deletes `example-dir` and its file.
The share itself is not deleted. Share-level operations like Create Share and
Get Share Properties use management permissions even when sent to FileREST:
`Microsoft.Storage/storageAccounts/fileServices/shares/write` or `shares/read`,
respectively. The privileged data role does not grant these. Bicep is one way
to provision the share, but it is not required: `:share-create` works with an
Entra identity that has `shares/write`. Neither of these share operations
needs backup intent.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.core.serde.body :as body]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])

(def endpoint "https://my-account.file.core.windows.net")
(def share-url (str endpoint "/pilot-share"))
(def directory-url (str share-url "/example-dir"))
(def storage
  (az/client {:descriptor (descriptor/load-descriptor
                            {:service "storage.file-share" :api-version "2026-06-06"})
              :endpoint endpoint
              :credential (identity/azure-cli-credential {})}))

(defn target [group url]
  (-> storage (az/sub-client group) (az/with-defaults {:url url})))

(def share (target :share share-url))
(def directory (target :directory directory-url))
(def file (target :file (str directory-url "/sample.bin")))
(def backup {:file-request-intent "backup"})

(:status (az/invoke share {:op :share-get-properties :opts {:return :response}}))
;; => 200

(:status (az/invoke directory {:op :directory-create
                              :request backup :opts {:return :response}}))
;; => 201
```

## Write and read a byte range

Create the file at its intended length, then upload bytes into an inclusive
range. `:content-length` on upload is the length of the uploaded slice, not
the allocated file length.

```clojure
(az/invoke file {:op :file-create :request (assoc backup :file-content-length 4)})

(def payload (byte-array [0 1 -128 -1]))
(az/invoke file {:op :file-upload-range
                 :request (assoc backup :range "bytes=0-3" :file-range-write "update"
                                 :content-length (alength payload) :optional-body payload)})

(def download (az/invoke file {:op :file-download
                              :request (assoc backup :range "bytes=1-2")
                              :opts {:return :response}}))
(:status download)
;; => 206
(vec (body/->bytes (:body download)))
;; => [1 -128]

(az/invoke file {:op :file-set-metadata :request (assoc backup :metadata {"purpose" "example"})})
(def properties (az/invoke file {:op :file-get-properties
                                :request backup :opts {:return :response}}))
(:metadata (:cloazure/headers (meta properties)))
;; => {"purpose" "example"}
```

Metadata updates replace the whole metadata map.

## List a directory and clean up

The list operation returns one page. When `:next-marker` is nonempty, pass it
unchanged as `:marker` in the next request and keep the other options.
Names are `StringEncoded` maps: `:content` holds the returned XML text, and
`:encoded`, when present, carries the XML `Encoded` attribute. The SDK does
not percent-decode those names.

```clojure
(defn list-page [marker]
  (az/invoke directory {:op :directory-list-files-and-directories-segment
                        :request (cond-> (assoc backup :maxresults 1)
                                   (seq marker) (assoc :marker marker))}))

(def page (list-page nil))
(mapv #(get-in % [:name :content]) (get-in page [:segment :file-items]))
;; => ["sample.bin"]

(when (seq (:next-marker page))
  (list-page (:next-marker page)))

(az/invoke file {:op :file-delete :request backup})
(az/invoke directory {:op :directory-delete :request backup})
```
