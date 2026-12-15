(ns cloazure.identity.cli-test
  (:require [cloazure.core.anomaly :as anomaly]
            [cloazure.core.cancel :as cancel]
            [cloazure.core.credential :as credential]
            [cloazure.core.future :as future]
            [cloazure.core.serde.json :as json]
            [cloazure.identity.azd :as azd]
            [cloazure.identity.cli :as cli]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (clojure.lang ExceptionInfo)
           (java.lang ProcessHandle)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files)
           (java.time Instant LocalDateTime ZoneId)
           (java.util Base64)
           (java.util.concurrent CompletableFuture Executor Executors TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private scopes ["https://management.azure.com/.default"])
(def ^:private expiry "2099-01-02T03:04:05Z")
(def ^:private cli-output {"accessToken" "fake-secret" "expires_on" 4071006245})
(def ^:private azd-output {"token" "fake-secret" "expiresOn" expiry})

(defn- result [pending]
  (future/deref-unwrapped (future/timeout pending 15000)))

(defn- error [pending]
  (try (result pending) nil (catch ExceptionInfo e e)))

(defn- fake-runner [calls response]
  (fn [request]
    (swap! calls conj request)
    (future/completed response)))

(defn- success [output]
  {:exit 0 :out (json/encode-string output) :err ""})

(defn- acquire [constructor options response request]
  (let [calls (atom [])
        cred (constructor (assoc options :process-runner (fake-runner calls response)))]
    [(credential/get-token cred request) calls]))

(deftest command-and-options
  (doseq [[constructor output tool expected]
          [[cli/azure-cli-credential cli-output "az"
            ["account" "get-access-token" "--output" "json" "--resource" "https://management.azure.com"]]
           [azd/azure-developer-cli-credential azd-output "azd"
            ["auth" "token" "--output" "json" "--no-prompt" "--scope" (first scopes)]]]]
    (let [[pending calls] (acquire constructor {:tenant-id "example.org" :process-timeout-ms 1234}
                                   (success output) {:scopes scopes})
          expected (into expected [(if (= tool "az") "--tenant" "--tenant-id") "example.org"])]
      (is (= "fake-secret" (:token (result pending))))
      (is (= (cli/command tool expected) (:command (first @calls))))
      (is (= 1234 (:timeout-ms (first @calls))))
      (is (cancel/token? (:cancel (first @calls))))
      (is (.isAbsolute ^java.io.File (:directory (first @calls))))))
  (let [[pending calls] (acquire cli/azure-cli-credential
                                 {:subscription "Test Subscription"}
                                 (success cli-output) {:scopes scopes})]
    (result pending)
    (is (= ["--subscription" "Test Subscription"]
           (take-last 2 (:command (first @calls))))))
  (let [claims "{\"access_token\":{\"xms_cc\":{\"values\":[\"cp1\"]}}}"
        [pending calls] (acquire azd/azure-developer-cli-credential {}
                                 (success azd-output)
                                 {:scopes (conj scopes "https://vault.azure.net/.default")
                                  :tenant-id "example.org" :claims claims})
        args (:command (first @calls))]
    (result pending)
    (is (= 2 (count (filter #{"--scope"} args))))
    (is (= "--claims" (last (butlast args))))
    (is (= claims (String. (.decode (Base64/getDecoder) ^String (last args))
                           StandardCharsets/UTF_8)))))

(deftest invalid-input-never-starts-a-process
  (doseq [constructor [cli/azure-cli-credential azd/azure-developer-cli-credential]
          request [{:scopes []} {:scopes nil} {:scopes [""]} {:scopes ["--help"]}
                   {:scopes ["https://safe/;echo"]} {:scopes ["https://safe/%PATH%"]}
                   {:scopes ["https://safe/\""]} {:scopes ["https://safe/&calc"]}
                   {:scopes ["https://safe/$(id)"]} {:scopes ["https://safe/é"]}
                   {:scopes scopes :tenant-id "--help"} {:scopes scopes :tenant-id "x & calc"}
                   {:scopes scopes :tenant-id "x\nbad"} {:scopes scopes :claims 1}
                   {:scopes scopes :cloazure/ctx {:cancel :invalid}}]]
    (let [[pending calls] (acquire constructor {} (success cli-output) request)]
      (is (= anomaly/incorrect (:cognitect.anomalies/category (ex-data (error pending)))))
      (is (empty? @calls))))
  (doseq [options [{:process-timeout-ms 0} {:process-timeout-ms -1}
                   {:process-timeout-ms 1.5} {:process-runner 1}
                   {:tenant-id "bad%PATH%"} {:subscription "bad\""}
                   {:subscription "bad&calc"} {:subscription "--help"}
                   {:tenant-id "example.org" :subscription "Test Subscription"}
                   {:additionally-allowed-tenants "*"}]]
    (is (thrown? ExceptionInfo (cli/azure-cli-credential options))))
  (is (thrown? ExceptionInfo (azd/azure-developer-cli-credential {:subscription "id"})))
  (doseq [request [{:scopes (conj scopes "https://vault.azure.net/.default")}
                   {:scopes ["/.default"]}]]
    (let [[pending calls] (acquire cli/azure-cli-credential {} (success cli-output) request)]
      (is (= anomaly/incorrect (:cognitect.anomalies/category (ex-data (error pending)))))
      (is (empty? @calls))))

  (let [[pending calls] (acquire cli/azure-cli-credential {} (success cli-output)
                                 {:scopes scopes :claims "{}"})]
    (is (= anomaly/unsupported (:cognitect.anomalies/category (ex-data (error pending)))))
    (is (empty? @calls))))

(deftest request-tenant-and-subscription-are-mutually-exclusive
  (let [[pending calls] (acquire cli/azure-cli-credential {:subscription "Test Subscription"}
                                 (success cli-output) {:scopes scopes :tenant-id "example.org"})]
    (is (= anomaly/incorrect (:cognitect.anomalies/category (ex-data (error pending)))))
    (is (empty? @calls))))

(deftest tenant-opt-in
  (doseq [[options allowed?]
          [[{:tenant-id "one.org"} false]
           [{:tenant-id "one.org" :additionally-allowed-tenants ["two.org"]} true]
           [{:tenant-id "one.org" :additionally-allowed-tenants ["*"]} true]
           [{} true]
           [{:tenant-id "TWO.org"} true]]]
    (let [[pending calls] (acquire cli/azure-cli-credential options (success cli-output)
                                   {:scopes scopes :tenant-id "two.org"})]
      (if allowed?
        (do (result pending) (is (= "two.org" (last (:command (first @calls))))))
        (do
          (is (= anomaly/incorrect (:cognitect.anomalies/category (ex-data (error pending)))))
          (is (empty? @calls)))))))

(deftest expiry-formats-and-redaction
  (testing "epoch wins even when local fallback is invalid"
    (let [[pending _] (acquire cli/azure-cli-credential {}
                               (success (assoc cli-output "expiresOn" "invalid")) {:scopes scopes})]
      (is (= (Instant/ofEpochSecond 4071006245) (:expires-on (result pending))))))
  (testing "epoch strings and local-time legacy CLI"
    (doseq [data [(assoc cli-output "expires_on" "4071006245")
                  {"accessToken" "fake-secret" "expiresOn" "2099-01-02 03:04:05.123456"}]]
      (let [[pending _] (acquire cli/azure-cli-credential {} (success data) {:scopes scopes})]
        (is (= (if (contains? data "expires_on")
                 (Instant/ofEpochSecond 4071006245)
                 (.toInstant (.atZone (LocalDateTime/parse "2099-01-02T03:04:05.123456")
                                      (ZoneId/systemDefault))))
               (:expires-on (result pending)))))))
  (testing "azd RFC3339 offsets and fractions"
    (let [[pending _] (acquire azd/azure-developer-cli-credential {}
                               (success (assoc azd-output "expiresOn" "2099-01-02T05:04:05.123+02:00"))
                               {:scopes scopes})]
      (is (= (Instant/parse "2099-01-02T03:04:05.123Z") (:expires-on (result pending))))))
  (doseq [[constructor output] [[cli/azure-cli-credential cli-output]
                                [azd/azure-developer-cli-credential azd-output]]
          data [(dissoc output "accessToken" "token")
                (assoc output "expires_on" "fake-secret" "expiresOn" "fake-secret")
                (assoc output "expires_on" 0 "expiresOn" "2000-01-01T00:00:00Z")]]
    (let [[pending _] (acquire constructor {} (success data) {:scopes scopes})
          e (error pending)]
      (is (= anomaly/fault (:cognitect.anomalies/category (ex-data e))))
      (is (not (str/includes? (pr-str e) "fake-secret")))
      (is (nil? (ex-cause e)))))
  (let [[pending _] (acquire cli/azure-cli-credential {}
                             {:exit 0 :out "{\"accessToken\":\"fake-secret\",bad" :err ""} {:scopes scopes})]
    (is (not (str/includes? (pr-str (error pending)) "fake-secret")))))

(deftest helpful-errors-without-raw-output
  (doseq [[constructor exit stderr category hint]
          [[cli/azure-cli-credential 9009 "'az' is not recognized" anomaly/unavailable "PATH"]
           [cli/azure-cli-credential 127 "az: not found" anomaly/unavailable "PATH"]
           [cli/azure-cli-credential 1 "Please run 'az login'" anomaly/unavailable "az login"]
           [cli/azure-cli-credential 1 "Please use az account set" anomaly/unavailable "az login"]
           [cli/azure-cli-credential 1 "AADSTS700082 run az login" anomaly/forbidden "AADSTS700082"]
           [cli/azure-cli-credential 1 "unknown failure fake-secret" anomaly/forbidden "authentication failed"]
           [azd/azure-developer-cli-credential 1 "{\"error\":\"not logged in, run azd auth login\"}" anomaly/unavailable "azd auth login"]
           [azd/azure-developer-cli-credential 1 "{\"type\":\"consoleMessage\",\"data\":{\"message\":\"not logged in\"}}" anomaly/unavailable "azd auth login"]
           [azd/azure-developer-cli-credential 1 "{\"error\":{\"message\":\"AADSTS123 fake-secret\"}}" anomaly/forbidden "AADSTS123"]]]
    (let [[pending _] (acquire constructor {} {:exit exit :out "fake-secret" :err stderr} {:scopes scopes})
          e (error pending)]
      (is (= category (:cognitect.anomalies/category (ex-data e))))
      (is (= (= category anomaly/unavailable) (true? (:cloazure/credential-unavailable (ex-data e)))))
      (is (str/includes? (ex-message e) hint))
      (is (not (str/includes? (pr-str e) "fake-secret")))
      (is (nil? (ex-cause e)))))
  (doseq [runner [(fn [_] (throw (ex-info "fake-secret" {:output "fake-secret"})))
                  (fn [_] (future/failed (ex-info "fake-secret" {:output "fake-secret"})))
                  (fn [_] (future/completed {:exit 0 :out "fake-secret"}))]]
    (let [e (error (credential/get-token (cli/azure-cli-credential {:process-runner runner})
                                         {:scopes scopes}))]
      (is (some? e))
      (is (not (str/includes? (pr-str e) "fake-secret"))))))

(deftest direct-cancellation
  (let [signal (cancel/token)
        calls (atom [])
        pending-process (CompletableFuture.)
        cred (cli/azure-cli-credential
              {:process-runner #(do (swap! calls conj %) pending-process)})
        pending (credential/get-token cred {:scopes scopes :cloazure/ctx {:cancel signal}})]
    (cancel/cancel! signal)
    (is (= anomaly/interrupted (:cognitect.anomalies/category (ex-data (error pending)))))
    (is (cancel/cancelled? (:cancel (first @calls)))))
  (let [signal (cancel/token)
        calls (atom [])
        cred (cli/azure-cli-credential {:process-runner (fake-runner calls (success cli-output))})]
    (cancel/cancel! signal)
    (is (= anomaly/interrupted
           (:cognitect.anomalies/category
            (ex-data (error (credential/get-token cred {:scopes scopes :cloazure/ctx {:cancel signal}}))))))
    (is (empty? @calls)))
  (let [calls (atom [])
        cred (cli/azure-cli-credential {:process-runner #(do (swap! calls conj %) (CompletableFuture.))})
        pending (credential/get-token cred {:scopes scopes})]
    (.cancel ^CompletableFuture pending true)
    (is (cancel/cancelled? (:cancel (first @calls))))))

(defn- java-command [expression]
  (let [classpath (->> (str/split (System/getProperty "java.class.path")
                                  (re-pattern java.io.File/pathSeparator))
                       (filter #(re-matches #"(?:clojure|spec\.alpha|core\.specs\.alpha)-[0-9].*\.jar"
                                            (.getName (io/file %))))
                       (str/join java.io.File/pathSeparator))]
    [(str (io/file (System/getProperty "java.home") "bin" "java"))
     "-cp" classpath "clojure.main" "-e" expression]))

(defn- await-file [file ^CompletableFuture pending]
  (let [deadline (+ (System/nanoTime) (* 10 1000000000))]
    (loop []
      (let [pid (when (.exists ^java.io.File file) (not-empty (slurp file)))]
        (cond
          pid (Long/parseLong pid)
          (.isDone pending) (throw (ex-info "Test child exited before writing PID" (result pending)))
          (> (System/nanoTime) deadline) (throw (ex-info "Child did not start" {}))
          :else (do (Thread/sleep 20) (recur)))))))

(deftest real-process-drains-both-streams-and-fails-safely
  (let [pool (Executors/newSingleThreadExecutor)
        submitted (atom 0)
        executor (reify Executor
                   (execute [_ task]
                     (swap! submitted inc)
                     (.execute pool task)))]
    (try
      (let [response (result (cli/run-process
                              {:command (java-command "(do (print (apply str (repeat 100000 \\x))) (flush) (binding [*out* *err*] (print (apply str (repeat 100000 \\y))) (flush)))")
                               :directory (io/file (System/getProperty "java.io.tmpdir"))
                               :timeout-ms 10000 :cancel (cancel/token) :executor executor}))]
        (is (zero? (:exit response)))
        (is (= 100000 (count (:out response))))
        (is (= 100000 (count (:err response))))
        (is (= 1 @submitted)))
      (finally (.shutdownNow pool))))
  (let [e (error (cli/run-process {:command ["cloazure-nonexistent-executable"]
                                   :directory (io/file (System/getProperty "java.io.tmpdir"))
                                   :timeout-ms 10000 :cancel (cancel/token)}))]
    (is (= anomaly/unavailable (:cognitect.anomalies/category (ex-data e))))
    (is (true? (:cloazure/credential-unavailable (ex-data e))))
    (let [missing (error (credential/get-token
                          (cli/azure-cli-credential {:process-runner (fn [_] (future/failed e))})
                          {:scopes scopes}))]
      (is (true? (:cloazure/credential-unavailable (ex-data missing))))))
  (let [timeout (error (credential/get-token
                        (cli/azure-cli-credential
                         {:process-runner (fn [_] (future/failed (ex-info "timed out" {:cognitect.anomalies/category anomaly/unavailable})))})
                        {:scopes scopes}))]
    (is (= anomaly/unavailable (:cognitect.anomalies/category (ex-data timeout))))
    (is (nil? (:cloazure/credential-unavailable (ex-data timeout)))))
  (let [e (error (cli/run-process
                  {:command (java-command "(loop [] (print (apply str (repeat 8192 \\x))) (flush) (recur))")
                   :directory (io/file (System/getProperty "java.io.tmpdir"))
                   :timeout-ms 10000 :cancel (cancel/token)}))]
    (is (= anomaly/fault (:cognitect.anomalies/category (ex-data e))))
    (is (nil? (ex-cause e)))))

(deftest real-process-preserves-directory-environment-and-stdin
  (let [directory (.getCanonicalFile (io/file (System/getProperty "java.io.tmpdir")))
        command (java-command
                 "(prn [(System/getProperty (str (name :user) \\. (name :dir)))
                        (System/getenv (name :AZURE_CORE_NO_COLOR))
                        (System/getenv (name :NO_COLOR))
                        (.read System/in)])")
        response (result (cli/run-process {:command command :directory directory
                                           :timeout-ms 10000 :cancel (cancel/token)}))]
    (is (zero? (:exit response)))
    (is (= [(.getPath directory) "true" "true" -1]
           (edn/read-string (:out response))))))

(deftest real-process-is-killed-on-cancel-or-timeout
  (doseq [mode [:cancel :timeout]]
    (let [dir (Files/createTempDirectory "cloazure-cli-test" (make-array java.nio.file.attribute.FileAttribute 0))
          pid-file (io/file (.toFile dir) "pid")
          signal (cancel/token)
          child-command (java-command
                         "(do (spit (apply str [\\p \\i \\d]) (str (.pid (java.lang.ProcessHandle/current)))) (Thread/sleep 60000))")
          pending (cli/run-process
                   {:command (cli/command (first child-command) (rest child-command))
                    :directory (.toFile dir) :timeout-ms (if (= mode :timeout) 5000 15000)
                    :cancel signal})]
      (try
        (let [pid (await-file pid-file pending)
              handle (.orElseThrow (ProcessHandle/of pid))]
          (when (= mode :cancel) (cancel/cancel! signal))
          (is (= (if (= mode :cancel) anomaly/interrupted anomaly/unavailable)
                 (:cognitect.anomalies/category (ex-data (error pending)))))
          (.get (.onExit ^ProcessHandle handle) 5 TimeUnit/SECONDS)
          (is (not (.isAlive ^ProcessHandle handle))))
        (finally
          (cancel/cancel! signal)
          (Files/deleteIfExists (.toPath pid-file))
          (.deleteOnExit (.toFile dir)))))))
