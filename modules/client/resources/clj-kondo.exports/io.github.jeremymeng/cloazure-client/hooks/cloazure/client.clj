(ns hooks.cloazure.client
  "clj-kondo macroexpand hooks for cloazure.client.")

(defmacro defservice
  "Lints (defservice kv-ops client options?) as requiring kv-ops, so kv-ops/op
   calls resolve, while still linting the client and options expressions."
  [ns-sym client-expr & [options]]
  `(do (clojure.core/require '~ns-sym) ~client-expr ~options))
