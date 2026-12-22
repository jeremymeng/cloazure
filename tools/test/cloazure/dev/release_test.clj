(ns cloazure.dev.release-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [cloazure.dev.release :as release]))

(set! *warn-on-reflection* true)

(deftest release-versions
  (is (every? release/release-version? ["0.1.0" "0.1.0-alpha.1" "0.1.0-alpha.12" "1.0.0-beta.3"]))
  (is (not-any? release/release-version?
                [nil "" "0.1.0-SNAPSHOT" "0.1.0-alpha1" "0.1.0-alpha.0" "0.1.0-alpha.01"
                 "01.0.0" "v0.1.0" "0.1.0-rc.1" "0.1" "0.1.0-alpha.1 "]))
  (is (release/prerelease? "0.1.0-alpha.1"))
  (is (not (release/prerelease? "0.1.0")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not a release version"
                        (release/check-version! "0.1.0-SNAPSHOT"))))

(def ^:private changelog
  (str/join "\n" ["# Release History"
                  ""
                  "## 0.1.0-alpha.2 (Unreleased)"
                  ""
                  "### Features Added"
                  ""
                  "- Next."
                  ""
                  "## 0.1.0-alpha.1 (2026-12-20)"
                  ""
                  "### Features Added"
                  ""
                  "- First."
                  ""
                  "## 0.0.9 (Unreleased)"
                  ""]))

(deftest changelog-sections-follow-the-azure-format
  (is (= [{:version "0.1.0-alpha.2" :date nil :body "### Features Added\n\n- Next."}
          {:version "0.1.0-alpha.1" :date "2026-12-20" :body "### Features Added\n\n- First."}
          {:version "0.0.9" :date nil :body ""}]
         (release/changelog-sections changelog))))

(deftest release-notes-need-a-dated-section
  (is (= "### Features Added\n\n- First." (:body (release/release-notes changelog "0.1.0-alpha.1"))))
  (testing "Unreleased sections only pass dry runs"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"still Unreleased"
                          (release/release-notes changelog "0.1.0-alpha.2")))
    (is (= "### Features Added\n\n- Next."
           (:body (release/release-notes changelog "0.1.0-alpha.2" {:allow-unreleased? true})))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no section for 0.2.0"
                        (release/release-notes changelog "0.2.0")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is empty"
                        (release/release-notes changelog "0.0.9" {:allow-unreleased? true}))))

(deftest readme-problems-pin-the-release-version
  (let [readme (str "{:deps {io.github.jeremymeng/cloazure-client   {:mvn/version \"0.1.0-alpha.2\"}\n"
                    "        io.github.jeremymeng/cloazure-identity {:mvn/version \"0.1.0-alpha.1\"}}}\n"
                    "[docs](https://cljdoc.org/d/io.github.jeremymeng/cloazure-client/0.1.0-alpha.1/api/x).")]
    (is (= [] (release/readme-problems (str/replace readme "alpha.1" "alpha.2") "0.1.0-alpha.2")))
    (is (= ["README.md names cloazure-identity 0.1.0-alpha.1, expected 0.1.0-alpha.2: io.github.jeremymeng/cloazure-identity {:mvn/version \"0.1.0-alpha.1\"}"
            "README.md names cloazure-client 0.1.0-alpha.1, expected 0.1.0-alpha.2: cljdoc.org/d/io.github.jeremymeng/cloazure-client/0.1.0-alpha.1"]
           (release/readme-problems readme "0.1.0-alpha.2")))))

(defn- pom [{:keys [version tag deps]}]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
       "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">"
       "<groupId>io.github.jeremymeng</groupId><artifactId>cloazure-client</artifactId>"
       "<version>" version "</version>"
       "<dependencies>"
       (apply str (for [[g a v] deps]
                    (str "<dependency><groupId>" g "</groupId><artifactId>" a "</artifactId>"
                         "<version>" v "</version></dependency>")))
       "</dependencies>"
       "<scm><url>https://github.com/jeremymeng/cloazure</url>"
       (when tag (str "<tag>" tag "</tag>"))
       "</scm></project>"))

(deftest pom-problems-pin-siblings-to-the-release
  (let [ok {:version "0.1.0-alpha.1" :tag "abc"
            :deps [["org.clojure" "clojure" "1.12.0"]
                   ["io.github.jeremymeng" "cloazure-core" "0.1.0-alpha.1"]]}]
    (is (= [] (release/pom-problems (pom ok) "io.github.jeremymeng" "0.1.0-alpha.1")))
    (is (= ["pom version is 0.1.0-SNAPSHOT, expected 0.1.0-alpha.1"
            "pom has no <scm><tag>"
            "dependency io.github.jeremymeng/cloazure-core is at 0.1.0-SNAPSHOT, expected 0.1.0-alpha.1"
            "unexpected dependency io.github.jeremymeng/other"]
           (release/pom-problems (pom {:version "0.1.0-SNAPSHOT"
                                       :deps [["io.github.jeremymeng" "cloazure-core" "0.1.0-SNAPSHOT"]
                                              ["io.github.jeremymeng" "other" "0.1.0-alpha.1"]]})
                                 "io.github.jeremymeng" "0.1.0-alpha.1")))))

(deftest clojars-pom-url
  (is (= "https://repo.clojars.org/io/github/jeremymeng/cloazure-core/0.1.0-alpha.1/cloazure-core-0.1.0-alpha.1.pom"
         (release/clojars-pom-url "io.github.jeremymeng" "cloazure-core" "0.1.0-alpha.1"))))

(deftest cljdoc-articles-exist
  (let [config (edn/read-string (slurp "docs/cljdoc.edn"))
        files (->> (tree-seq coll? seq config)
                   (keep #(when (map? %) (:file %))))]
    (is (< 10 (count files)))
    (doseq [f files]
      (is (.isFile (io/file f)) (str "docs/cljdoc.edn names a missing file: " f)))))
