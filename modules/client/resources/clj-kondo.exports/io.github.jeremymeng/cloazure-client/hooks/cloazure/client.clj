(ns hooks.cloazure.client
  "clj-kondo macroexpand hooks for cloazure.client.")

(defmacro defservice
  "Lints (defservice kv-ops client options?) as requiring kv-ops and its
   wrapper namespaces (kv-ops.async, kv-ops.pages, kv-ops.items,
   kv-ops.begin and kv-ops.begin-async), so calls into them resolve, while
   still linting the client and options expressions."
  [ns-sym client-expr & [options]]
  `(do (clojure.core/require
        ~@(map (fn [suffix] (list 'quote (if suffix (symbol (str ns-sym "." suffix)) ns-sym)))
               [nil "async" "pages" "items" "begin" "begin-async"]))
       ~client-expr ~options))
