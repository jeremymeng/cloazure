(ns hooks.cloazure.client
  "clj-kondo macroexpand hooks for cloazure.client.")

(defmacro defservice
  "Lints (defservice kv-ops client) as requiring kv-ops, so kv-ops/op calls
   resolve, while still linting the client expression."
  [ns-sym client-expr]
  `(do (clojure.core/require '~ns-sym) ~client-expr))
