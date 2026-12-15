(ns cloazure.core.credential
  "The credential contracts shared by core, client, and identity modules."
  (:require [cloazure.core.anomaly :as anomaly]))

#?(:clj (set! *warn-on-reflection* true))

(defprotocol TokenCredential
  "Acquires access tokens asynchronously without requiring an identity module."
  (get-token [this request]
    "Takes {:scopes [String ...]} with optional :claims and :tenant-id strings.
     Returns a CompletableFuture of {:token String :expires-on java.time.Instant},
     optionally including :refresh-on as a java.time.Instant. Acquisition
     failures complete the future exceptionally."))

(deftype KeyCredential [state]
  Object
  (toString [_] "KeyCredential[REDACTED]"))

(defn key-credential?
  "True if x is a rotatable API-key credential."
  [x]
  (instance? KeyCredential x))

(defn- checked-key [key]
  (when-not (and (string? key) (re-matches #"[!-~]+" key))
    (anomaly/incorrect! "API key must be a non-empty string of visible ASCII characters"))
  key)

(defn key-credential
  "Creates a header API-key credential whose value is not printed."
  [key]
  (KeyCredential. (atom (checked-key key))))

(defn update-key!
  "Atomically replaces the API key. Returns the credential, not the key.
   Throws an incorrect anomaly if credential is not a KeyCredential."
  [^KeyCredential credential key]
  (when-not (key-credential? credential)
    (anomaly/incorrect! "Expected a KeyCredential"))
  (reset! (.-state credential) (checked-key key))
  credential)

(defn ^:no-doc key-value
  "Returns the current API key. For auth policies only; never log it."
  [^KeyCredential credential]
  @(.-state credential))
