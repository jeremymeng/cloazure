(ns cloazure.dev.emitter-drift
  "Checks the local emitter tree against the default descriptors release."
  (:require [clojure.edn :as edn]
            [clojure.java.process :as process]
            [clojure.string :as str]
            [cloazure.descriptor.typespec :as typespec]
            [jsonista.core :as json])
  (:import (java.nio.charset Charset)))

(set! *warn-on-reflection* true)

(defn- command! [& args]
  (let [child (apply process/start args)]
    (.close (process/stdin child))
    (with-open [stdout (process/stdout child)
                stderr (process/stderr child)]
      (let [out (future (slurp stdout :encoding "UTF-8"))
            err (future (slurp stderr :encoding (.name (Charset/defaultCharset))))
            exit @(process/exit-ref child)
            output @out
            errors @err]
        (when-not (zero? exit)
          (throw (ex-info (str "Command failed: " (str/join " " args) "\n" errors)
                          {:command args :exit exit})))
        (str/trim output)))))

(defn check!
  "Returns 1 on drift (0 for a PR warning), or 0 when the trees match.
   API/command failures throw rather than masquerading as a matching tree."
  [event]
  (let [ref typespec/default-ref
        pin (edn/read-string
             (command! "gh" "api" "-H" "Accept: application/vnd.github.raw+json"
                       (str "repos/" typespec/default-descriptors-repo
                            "/contents/toolchain/emitter.edn?ref=" ref)))
        {:keys [repo commit directory]} pin]
    (when-not (and (= "jeremymeng/cloazure" repo)
                   (string? commit) (re-matches #"[0-9a-f]{40}" commit)
                   (= "emitter" directory))
      (throw (ex-info "Invalid default release emitter pin" {:pin pin :ref ref})))
    (let [current (command! "git" "rev-parse" "HEAD:emitter")
          entries (:tree (json/read-value
                          (command! "gh" "api" (str "repos/" repo "/git/trees/" commit))
                          json/keyword-keys-object-mapper))
          pinned (some #(when (and (= "emitter" (:path %)) (= "tree" (:type %))) (:sha %)) entries)]
      (when-not (and (string? pinned) (re-matches #"[0-9a-f]{40}" pinned))
        (throw (ex-info "Pinned commit has no emitter tree" {:pin pin :tree pinned})))
      (if (= current pinned)
        (do (println "Default descriptors release" ref "matches emitter tree" current) 0)
        (do
          (println (str "::" (if (= event "pull_request") "warning" "error")
                        "::Emitter drift: HEAD:emitter " current
                        " differs from " ref "'s pinned tree " pinned
                        " at " commit ". Release cloazure-descriptors with the updated emitter,"
                        " then bump default-ref in modules/descriptor/src/cloazure/descriptor/typespec.clj"
                        " and update its tests/docs (ADR 0022)."))
          (if (= event "pull_request") 0 1))))))

(defn -main
  "Checks drift using authenticated gh; PRs warn to allow emitter releases."
  [& _]
  (let [exit (check! (System/getenv "GITHUB_EVENT_NAME"))]
    (shutdown-agents)
    (System/exit exit)))
