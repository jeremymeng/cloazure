(ns cloazure.dev.live-gate-test
  (:require [clojure.test :refer [deftest is testing]]
            [cloazure.dev.live-gate :as gate]))

(set! *warn-on-reflection* true)

(deftest parse-args
  (is (= {:kaocha-args []} (gate/parse-args [])))
  (is (= {:jars "0.1.0-alpha.1" :allow-dirty true :kaocha-args ["--focus" "x"]}
         (gate/parse-args ["--jars" "0.1.0-alpha.1" "--allow-dirty" "--" "--focus" "x"])))
  (testing "kaocha arguments need no -- separator"
    (is (= {:allow-existing true :kaocha-args ["--focus" "x" "--allow-dirty"]}
           (gate/parse-args ["--allow-existing" "--focus" "x" "--allow-dirty"]))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"--jars needs a version"
                        (gate/parse-args ["--jars" "--allow-dirty"]))))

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
