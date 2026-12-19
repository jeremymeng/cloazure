# Azure Queue Storage

Use the `storage.queue` descriptor with Microsoft Entra ID. Assign **Storage
Queue Data Contributor** on the storage account to the identity running the
examples; an Azure management role alone does not grant queue data access.
Sign in with `az login` before running this example. SAS and Shared Key
authentication are not supported by this guide.

## Connect and create a queue

Replace `my-account` with your storage account name. Use a disposable account
or choose an unused queue name: these examples clear and delete the queue.
The descriptor sends `x-ms-version` and resolves the Storage token scope
for you.

```clojure
(require '[cloazure.client :as az]
         '[cloazure.descriptor :as descriptor]
         '[cloazure.identity :as identity])

(def endpoint "https://my-account.queue.core.windows.net")
(def queue-name "cloazure-guide")
(def storage
  (az/client {:descriptor (descriptor/load-descriptor
                            {:service "storage.queue" :api-version "2026-04-06"})
              :endpoint endpoint
              :credential (identity/azure-cli-credential {})}))
(def service (az/sub-client storage :service))
(def queue (-> storage
               (az/sub-client :queue)
               (az/with-defaults {:url (str endpoint "/" queue-name)})))

(:status (az/invoke queue {:op :queue-create
                          :request {:metadata {"purpose" "example"}}
                          :opts {:return :response}}))
;; => 201
```

The `:service` client uses the account endpoint; the `:queue` client uses
the full queue URL. `az/items` fetches more list pages as needed, sending
Azure's opaque `NextMarker` as the next request's marker.

```clojure
(mapv :name (az/items service {:op :service-get-queues
                             :request {:prefix queue-name}}))
;; => ["cloazure-guide"]

(az/invoke queue {:op :queue-set-metadata
                  :request {:metadata {"purpose" "demo"}}})

(def properties
  (az/invoke queue {:op :queue-get-properties :opts {:return :response}}))
(:metadata (:cloazure/headers (meta properties)))
;; => {"purpose" "demo"}
```

Setting metadata replaces the whole map. Queue properties, including metadata
and the approximate message count, are headers rather than a response body.

## Send and process a message

Pass message text in `:queue-message`. The descriptor serializes XML and
escapes text for you. It sets the XML `Content-Type` on send and update.
For binary data, encode it (for example with Base64)
before sending, and decode it at the consumer; the client does not do this
automatically.

```clojure
(az/invoke queue {:op :queue-send-message
                  :request {:queue-message {:message-text "hello & welcome"}}})

(-> (az/invoke queue {:op :queue-peek-messages}) :items first :message-text)
;; => "hello & welcome"

(def message
  (-> (az/invoke queue {:op :queue-receive-messages
                       :request {:visibility-timeout 60}})
      :items first))
(:message-text message)
;; => "hello & welcome"
```

Peeking leaves messages visible. Receiving hides them temporarily; an
empty `:items` collection means you received none. A message will become
visible again if it isn't deleted before its visibility timeout.

If you update a message, use the new pop receipt returned in the response
headers for subsequent updates or deletes. Update has no response body; use
`:return :response` to read the raw `x-ms-popreceipt` header. Treat the
receipt as opaque.

```clojure
(def updated
  (az/invoke queue {:op :queue-update-message
                    :request {:message-id (:message-id message)
                              :pop-receipt (:pop-receipt message)
                              :visibility-timeout 60
                              :queue-message {:message-text "processed"}}
                    :opts {:return :response}}))

(def receipt (get-in updated [:headers "x-ms-popreceipt"]))
(:status (az/invoke queue {:op :queue-delete-message
                          :request {:message-id (:message-id message) :pop-receipt receipt}
                          :opts {:return :response}}))
;; => 204
```

## Clean up

`queue-clear` removes all messages but keeps the queue. `queue-delete`
removes the queue itself.

```clojure
(az/invoke queue {:op :queue-clear})
(:status (az/invoke queue {:op :queue-delete :opts {:return :response}}))
;; => 204
```
