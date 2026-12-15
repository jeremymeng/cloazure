(ns hooks.cloazure.test
  "clj-kondo macroexpand hooks for cloazure.test binding macros.")

(defmacro with-proxy
  [[proxy-sym opts] & body]
  `(let [~proxy-sym ~opts] ~@body))

(defmacro with-recording
  [[session-sym proxy opts] & body]
  `(let [~session-sym (do ~proxy ~opts)] ~@body))
