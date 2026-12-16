(ns cloazure.dev.emitter-drift
  "Checks the local emitter's packed inputs against the default descriptors release."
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

(def packed-inputs
  "Top-level emitter/ entries that cloazure-descriptors' packEmitter (scripts/emitter.mjs)
   builds or packs: `npm ci && npm run build` (tsc -p tsconfig.build.json, which extends
   tsconfig.json and includes only src) then dist/src, README.md, LICENSE and package.json.
   Other entries (test/, eslint.config.js, ...) cannot change the pinned tarball."
  #{"src" "package.json" "package-lock.json" "tsconfig.json" "tsconfig.build.json"
    "README.md" "LICENSE"})

(defn- sha? [s] (and (string? s) (re-matches #"[0-9a-f]{40}" s)))

(defn- inputs
  "Maps each packed input present in `entries` ({:path :sha}) to its object SHA."
  [entries]
  (into (sorted-map) (keep (fn [{:keys [path sha]}]
                             (when (packed-inputs path)
                               (when-not (sha? sha)
                                 (throw (ex-info "Invalid emitter tree entry" {:path path :sha sha})))
                               [path sha])))
        entries))

(defn- local-entries []
  (for [line (str/split-lines (command! "git" "ls-tree" "HEAD:emitter"))
        :when (not (str/blank? line))
        :let [[meta path] (str/split line #"\t" 2)]]
    {:path path :sha (nth (str/split meta #" ") 2 nil)}))

(defn- tree-entries [repo sha]
  (:tree (json/read-value (command! "gh" "api" (str "repos/" repo "/git/trees/" sha))
                          json/keyword-keys-object-mapper)))

(defn check!
  "Returns 1 on drift (0 for a PR warning), or 0 when the packed inputs match.
   Only `packed-inputs` are compared; an input present on one side only is drift.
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
    (let [current (inputs (local-entries))
          tree (some #(when (and (= "emitter" (:path %)) (= "tree" (:type %))) (:sha %))
                     (tree-entries repo commit))
          _ (when-not (sha? tree)
              (throw (ex-info "Pinned commit has no emitter tree" {:pin pin :tree tree})))
          pinned (inputs (tree-entries repo tree))
          _ (when-not (and (contains? current "package.json") (contains? pinned "package.json"))
              (throw (ex-info "Emitter tree has no package.json" {:current current :pinned pinned})))
          changed (sort (filter #(not= (current %) (pinned %))
                                (into (set (keys current)) (keys pinned))))]
      (if (empty? changed)
        (do (println "Default descriptors release" ref "matches emitter packed inputs"
                     (str/join ", " (keys current)))
            0)
        (do
          (println (str "::" (if (= event "pull_request") "warning" "error")
                        "::Emitter drift: packed inputs " (str/join ", " changed)
                        " in HEAD:emitter differ from " ref "'s pin " commit
                        ". Release cloazure-descriptors with the updated emitter,"
                        " then bump default-ref in modules/descriptor/src/cloazure/descriptor/typespec.clj"
                        " and the release named in README.md (ADR 0022)."))
          (if (= event "pull_request") 0 1))))))

(defn -main
  "Checks drift using authenticated gh; PRs warn to allow emitter releases."
  [& _]
  (let [exit (check! (System/getenv "GITHUB_EVENT_NAME"))]
    (shutdown-agents)
    (System/exit exit)))
