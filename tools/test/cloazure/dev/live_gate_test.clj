(ns cloazure.dev.live-gate-test
  (:require [clojure.test :refer [deftest is testing]]
            [cloazure.dev.live-gate :as gate]))

(set! *warn-on-reflection* true)

(deftest parse-args
  (is (= {:kaocha-args []} (gate/parse-args [])))
  (is (= {:jars "0.1.0-alpha.1" :allow-dirty true :kaocha-args ["--focus" "x"]}
         (gate/parse-args ["--jars" "0.1.0-alpha.1" "--allow-dirty" "--" "--focus" "x"])))
  (is (= {:full true :jars "1.0.0" :kaocha-args []} (gate/parse-args ["--full" "--jars" "1.0.0"])))
  (testing "kaocha arguments need no -- separator"
    (is (= {:allow-existing true :kaocha-args ["--focus" "x" "--allow-dirty"]}
           (gate/parse-args ["--allow-existing" "--focus" "x" "--allow-dirty"]))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--jars needs a version"
                        (gate/parse-args ["--jars" "--allow-dirty"]))))

(deftest workers
  (testing "the default is one single-test worker per representative service"
    (let [ws (gate/workers {:kaocha-args []} {})]
      (is (= ["arm-resources" "keyvault-secrets" "contentsafety" "storage-blob"] (map :label ws)))
      (is (every? #(= 1 (:tests %)) ws))
      (is (= ["--focus" "cloazure.arm-resources.pilot-test/arm-resources-lifecycle"]
             (:kaocha-args (first ws))))
      (is (= ["--focus" "cloazure.storage-blob.pilot-test/blob-block-round-trip"]
             (:kaocha-args (last ws))))))
  (testing "--full runs every partition worker, expecting each namespace's live tests"
    (let [ws (gate/workers {:full true :kaocha-args []}
                           {'cloazure.appconfig.pilot-test 2 'cloazure.appconfig.guide-test 1})
          appconfig (first (filter #(= "appconfig" (:label %)) ws))]
      (is (= (map :label gate/full-partition) (map :label ws)))
      (is (= {:label "appconfig"
              :kaocha-args ["--focus" "cloazure.appconfig.pilot-test" "--focus" "cloazure.appconfig.guide-test"]
              :tests 3}
             appconfig))))
  (testing "kaocha arguments make one custom run, with or without --full"
    (is (= [{:label "custom" :kaocha-args ["--focus" "x"]}]
           (gate/workers {:kaocha-args ["--focus" "x"]} {})
           (gate/workers {:full true :kaocha-args ["--focus" "x"]} {})))))

(deftest parallel-option
  (is (= 2 (:parallel (gate/parse-args ["--parallel" "2" "--full"]))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--parallel needs a positive number"
                        (gate/parse-args ["--parallel" "0"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--parallel needs a positive number"
                        (gate/parse-args ["--parallel" "--full"]))))

(deftest source-live-tests
  (is (= ['a.b-test 3]
         (gate/source-live-tests
          "(ns a.b-test)\n(deftest ^:live x)\n(deftest ^{:live true :kaocha/pending (f)} y)\n(deftest ^:live z)\n(deftest ^:recorded r)\n(deftest u)")))
  (is (= ['a.c-test 2] (gate/source-live-tests "(ns ^:live a.c-test)\n(deftest x)\n(deftest y)")))
  (is (nil? (gate/source-live-tests "(ns a.d-test)\n(deftest ^:recorded r)\n{:live true}"))))

(deftest full-partition-covers-every-live-test-once
  (let [live (gate/live-tests)]
    (is (< 10 (count live)) "the scan finds the live namespaces")
    (is (empty? (gate/partition-problems gate/full-partition live))))
  (testing "unassigned, duplicated and stale namespaces are reported"
    (is (= ["a is in no --full worker" "b is in 2 --full workers" "c has no ^:live tests"]
           (gate/partition-problems [{:namespaces '[b c]} {:namespaces '[b]}] {'a 1 'b 2})))))

(deftest representative-tests-are-live
  (doseq [{:keys [service test]} gate/representative]
    (let [v (requiring-resolve test)]
      (is (some? v) (str test " exists"))
      (is (:live (meta v)) (str test " is ^:live"))
      (is (= (str "cloazure." service ".pilot-test") (namespace test))
          (str test " belongs to " service))))
  (is (apply distinct? (map :service gate/representative))))

(deftest kaocha-summary
  (is (= {:tests 1 :assertions 16 :errors 0 :failures 0}
         (gate/kaocha-summary "[(....)]\n1 tests, 16 assertions, 0 failures.")))
  (is (= {:tests 2 :assertions 3 :errors 1 :failures 2}
         (gate/kaocha-summary "x\n2 tests, 3 assertions, 1 errors, 1 pending, 2 failures.\n")))
  (is (nil? (gate/kaocha-summary "WARNING: All 100 tests were skipped."))))

(deftest worker-problem
  (let [one {:tests 1}
        ok "1 tests, 16 assertions, 0 failures."]
    (is (nil? (gate/worker-problem one {:exit 0 :output ok})))
    (is (nil? (gate/worker-problem {} {:exit 0 :output "40 tests, 900 assertions, 0 failures."})))
    (testing "a misspelled or untagged focus runs nothing, yet kaocha exits 0"
      (is (= "no kaocha summary (exit 0)"
             (gate/worker-problem one {:exit 0 :output "WARNING: All 100 tests were skipped."})))
      (is (= "ran 0 tests, expected exactly 1"
             (gate/worker-problem one {:exit 0 :output "0 tests, 0 assertions, 0 failures."})))
      (is (= "ran no tests"
             (gate/worker-problem {} {:exit 0 :output "0 tests, 0 assertions, 0 failures."}))))
    (is (= "ran 2 tests, expected exactly 1"
           (gate/worker-problem one {:exit 0 :output "2 tests, 9 assertions, 0 failures."})))
    (is (= "made no assertions"
           (gate/worker-problem one {:exit 0 :output "1 tests, 0 assertions, 0 failures."})))
    (is (= "kaocha exit 1: 1 errors, 0 failures"
           (gate/worker-problem one {:exit 1 :output "1 tests, 2 assertions, 1 errors, 0 failures."})))))

(deftest redact
  (is (= "sub <redacted> tenant <redacted> /subscriptions/<redacted>/x"
         (gate/redact "sub AB-12 tenant cd-34 /subscriptions/ab-12/x" ["ab-12" "CD-34" nil ""]))))

(deftest login-problem
  (testing "an expired refresh token asks for az login"
    (is (= "The az CLI sign-in is missing or expired (AADSTS70043). Run `az login` and re-run the gate."
           (gate/login-problem "ERROR: AADSTS70043: The refresh token has expired due to inactivity."))))
  (is (some? (gate/login-problem "Please run 'az login' to setup account.")))
  (is (nil? (gate/login-problem "ERROR: (ResourceGroupNotFound) Resource group 'x' could not be found."))))

(deftest new-leftovers-ignores-what-was-already-there
  (is (= {:resource-groups ["cloazure-test-kvsecrets-2"]}
         (gate/new-leftovers {:resource-groups ["cloazure-test-kvsecrets-1"] :deleted-key-vaults []}
                             {:resource-groups ["cloazure-test-kvsecrets-1" "cloazure-test-kvsecrets-2"]
                              :deleted-key-vaults []})))
  (is (= {} (gate/new-leftovers {} {:resource-groups []}))))

(deftest jars-alias-replaces-local-roots
  (is (= {:extra-deps {'io.github.jeremymeng/cloazure-client {:mvn/version "0.1.0-alpha.1"}
                       'io.github.jeremymeng/cloazure-core {:mvn/version "0.1.0-alpha.1"}}}
         (gate/jars-alias ["core" "client"] "0.1.0-alpha.1"))))
