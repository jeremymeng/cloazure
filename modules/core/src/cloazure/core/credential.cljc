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
    (let [message "API key must be a non-empty string of visible ASCII characters"]
      (throw (ex-info message {:cognitect.anomalies/category anomaly/incorrect
                               :cognitect.anomalies/message message}))))
  key)

(defn key-credential
  "Creates a header API-key credential whose value is not printed."
  [key]
  (KeyCredential. (atom (checked-key key))))

(defn update-key!
  "Atomically replaces the API key. Returns the credential, not the key."
  [^KeyCredential credential key]
  (reset! (.-state credential) (checked-key key))
  credential)

(defn ^:no-doc key-value
  "Returns the current API key. For auth policies only; never log it."
  [^KeyCredential credential]
  @(.-state credential))
