(ns cloazure.core.credential
  "The credential contract shared by core, client, and identity modules.")

#?(:clj (set! *warn-on-reflection* true))

(defprotocol TokenCredential
  "Acquires access tokens asynchronously without requiring an identity module."
  (get-token [this request]
    "Takes {:scopes [String ...]} with optional :claims and :tenant-id strings.
     Returns a CompletableFuture of {:token String :expires-on java.time.Instant},
     optionally including :refresh-on as a java.time.Instant. Acquisition
     failures complete the future exceptionally."))
