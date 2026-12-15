(ns cloazure.dev.emitter-drift-test
  (:require [clojure.test :refer [deftest is testing]]
            [cloazure.dev.emitter-drift :as drift]
            [cloazure.descriptor.typespec :as typespec]
            [jsonista.core :as json]))

(set! *warn-on-reflection* true)

(def ^:private tree (apply str (repeat 40 "a")))
(def ^:private pin {:repo "jeremymeng/cloazure"
                    :commit (apply str (repeat 40 "b"))
                    :directory "emitter"})

(defn- run-check [event pinned]
  (let [calls (atom [])
        result (atom nil)
        output (with-out-str
                 (with-redefs-fn {#'drift/command!
                                  (fn [& args]
                                    (swap! calls conj (vec args))
                                    (cond
                                      (= "git" (first args)) tree
                                      (= "-H" (nth args 2)) (pr-str pin)
                                      :else (json/write-value-as-string
                                             {:tree [{:path "emitter" :type "tree" :sha pinned}]})))}
                   #(reset! result (drift/check! event))))]
    {:exit @result :output output :calls @calls}))

(deftest compares-trees-not-commit-ids
  (let [{:keys [exit output calls]} (run-check "push" tree)]
    (is (zero? exit))
    (is (re-find #"matches emitter tree" output))
    (is (= ["git" "rev-parse" "HEAD:emitter"] (second calls)))
    (is (= (str "repos/" typespec/default-descriptors-repo
                "/contents/toolchain/emitter.edn?ref=" typespec/default-ref)
           (last (first calls))))
    (is (= (str "repos/" (:repo pin) "/git/trees/" (:commit pin))
           (nth (last calls) 2)))))

(deftest drift-warns-on-prs-and-fails-otherwise
  (doseq [event ["pull_request" "push" "schedule" "workflow_dispatch"]]
    (testing event
      (let [{:keys [exit output]} (run-check event (:commit pin))
            pr? (= event "pull_request")]
        (is (= (if pr? 0 1) exit))
        (is (.startsWith ^String output (if pr? "::warning::" "::error::")))
        (is (re-find #"then bump default-ref" output))))))

(deftest missing-tree-is-not-a-match
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no emitter tree"
                        (run-check "push" ""))))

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
