(ns cloazure.dev.emitter-drift-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.dev.emitter-drift :as drift]
            [cloazure.descriptor.typespec :as typespec]
            [jsonista.core :as json]))

(set! *warn-on-reflection* true)

(defn- sha [c] (apply str (repeat 40 c)))
(def ^:private emitter-tree (sha "e"))
(def ^:private pin {:repo "jeremymeng/cloazure"
                    :commit (sha "b")
                    :directory "emitter"})
(def ^:private local {"src" (sha "1") "package.json" (sha "2") "package-lock.json" (sha "3")
                      "tsconfig.json" (sha "4") "tsconfig.build.json" (sha "5")
                      "README.md" (sha "6") "test" (sha "7") "eslint.config.js" (sha "8")})

(defn- ls-tree [entries]
  (str/join "\n" (for [[path s] entries]
                   (str (if (#{"src" "test"} path) "040000 tree " "100644 blob ") s "\t" path))))

(defn- run-check
  ([event pinned] (run-check event pinned emitter-tree))
  ([event pinned tree]
   (let [calls (atom [])
         result (atom nil)
         output (with-out-str
                  (with-redefs-fn {#'drift/command!
                                   (fn [& args]
                                     (swap! calls conj (vec args))
                                     (let [path (last args)]
                                       (cond
                                         (= "git" (first args)) (ls-tree local)
                                         (= "-H" (nth args 2)) (pr-str pin)
                                         (str/ends-with? path (:commit pin))
                                         (json/write-value-as-string
                                          {:tree [{:path "emitter" :type "tree" :sha tree}]})
                                         :else
                                         (json/write-value-as-string
                                          {:tree (for [[p s] pinned] {:path p :sha s})}))))}
                    #(reset! result (drift/check! event))))]
     {:exit @result :output output :calls @calls})))

(deftest compares-packed-inputs
  (let [{:keys [exit output calls]} (run-check "push" local)]
    (is (zero? exit))
    (is (re-find #"matches emitter packed inputs" output))
    (is (= ["git" "ls-tree" "HEAD:emitter"] (second calls)))
    (is (= (str "repos/" typespec/default-descriptors-repo
                "/contents/toolchain/emitter.edn?ref=" typespec/default-ref)
           (last (first calls))))
    (is (= [(str "repos/" (:repo pin) "/git/trees/" (:commit pin))
            (str "repos/" (:repo pin) "/git/trees/" emitter-tree)]
           (map last (drop 2 calls))))))

(deftest ignores-entries-outside-the-pack
  (let [{:keys [exit]} (run-check "push" (-> local
                                             (assoc "test" (sha "9"))
                                             (dissoc "eslint.config.js")
                                             (assoc "vitest.config.ts" (sha "9"))))]
    (is (zero? exit))))

(deftest drift-warns-on-prs-and-fails-otherwise
  (doseq [event ["pull_request" "push" "schedule" "workflow_dispatch"]]
    (testing event
      (let [{:keys [exit output]} (run-check event (assoc local "src" (sha "9")))
            pr? (= event "pull_request")]
        (is (= (if pr? 0 1) exit))
        (is (.startsWith ^String output (if pr? "::warning::" "::error::")))
        (is (re-find #"packed inputs src in HEAD:emitter" output))
        (is (re-find #"then bump default-ref" output))))))

(deftest input-on-one-side-only-is-drift
  (doseq [[label pinned expected] [["added locally" (dissoc local "tsconfig.build.json") "tsconfig.build.json"]
                                   ["removed locally" (assoc local "LICENSE" (sha "9")) "LICENSE"]]]
    (testing label
      (let [{:keys [exit output]} (run-check "push" pinned)]
        (is (= 1 exit))
        (is (re-find (re-pattern (str "packed inputs " expected " ")) output))))))

(deftest missing-tree-is-not-a-match
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no emitter tree"
                        (run-check "push" local ""))))

(deftest missing-package-json-is-not-a-match
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no package.json"
                        (run-check "push" {}))))

(deftest command-errors-are-not-drift
  (with-redefs-fn {#'drift/command! (fn [& _] (throw (ex-info "authentication failed" {:exit 1})))}
    #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"authentication failed"
                           (drift/check! "pull_request")))))

(deftest command-captures-output-and-reports-stderr
  (is (re-matches #"git version .+" (#'drift/command! "git" "--version")))
  (let [command ["git" "cloazure-no-such-command"]]
    (try
      (apply #'drift/command! command)
      (is false "expected an exception for an unsuccessful command")
      (catch clojure.lang.ExceptionInfo e
        (is (= command (:command (ex-data e))))
        (is (pos? (:exit (ex-data e))))
        (is (re-find #"\n.*cloazure-no-such-command" (ex-message e)))))))

(deftest readme-names-the-default-descriptors-release
  (let [expected (str "(currently `" typespec/default-ref "`)")]
    (is (true? (str/includes? (slurp "README.md" :encoding "UTF-8") expected))
        (str "README.md should say " expected "; update it when bumping typespec/default-ref"))))
