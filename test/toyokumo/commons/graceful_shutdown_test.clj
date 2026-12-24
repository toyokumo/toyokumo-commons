(ns toyokumo.commons.graceful-shutdown-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [toyokumo.commons.graceful-shutdown :as sut])
  (:import
   (java.util.concurrent
    TimeUnit)))

(defn- run-and-terminate
  "Run the forms in another JVM, and send SIGTERM to it when it prints ready.
  Return its output and the milliseconds from SIGTERM to the exit."
  [& forms]
  (let [code (->> (concat '[(require '[toyokumo.commons.graceful-shutdown
                                       :refer [shutting-down? with-graceful-shutdown]])
                            (defn say [s] (locking say (println s) (flush)))
                            (defn background [f]
                              (doto (Thread. ^Runnable f) (.setDaemon true) (.start)))
                            (defn wait-for-shutdown []
                              (while (not (shutting-down?)) (Thread/sleep 5)))
                            ;; Return after every body has started, so that SIGTERM never comes before
                            (defn start-bodies [n timeout-ms f]
                              (let [started (java.util.concurrent.CountDownLatch. n)]
                                (dotimes [i n]
                                  (background #(with-graceful-shutdown timeout-ms
                                                 (.countDown started)
                                                 (f i))))
                                (.await started)))]
                          forms
                          '[(say "ready")
                            (Thread/sleep 60000)])
                  (map pr-str)
                  (str/join "\n"))
        process (-> (ProcessBuilder. ^java.util.List
                     [(str (io/file (System/getProperty "java.home") "bin" "java"))
                      "-cp" (System/getProperty "java.class.path")
                      "clojure.main" "-e" code])
                    (.redirectErrorStream true)
                    (.start))
        ;; Process/destroy and destroyForcibly would also close the output
        handle (.toHandle process)
        ready? (promise)
        ;; Read in another thread, because the output does not end while the JVM hangs
        output (future
                 (with-open [reader (io/reader (.getInputStream process))]
                   (let [lines (reduce (fn [lines line]
                                         (when (= "ready" line)
                                           (deliver ready? true))
                                         (conj lines line))
                                       #{}
                                       (line-seq reader))]
                     (deliver ready? false)
                     lines)))]
    (try
      (when-not (deref ready? 60000 false)
        (.destroyForcibly handle)
        (throw (ex-info "The JVM did not get ready" {:output @output})))
      (let [started-at (System/nanoTime)
            _ (.destroy handle)
            exited? (.waitFor process 30 TimeUnit/SECONDS)
            msec (quot (- (System/nanoTime) started-at) 1000000)]
        (when-not exited?
          (.destroyForcibly handle))
        {:exit (when exited? (.exitValue process))
         :msec msec
         :output @output})
      (finally
        (.destroyForcibly handle)))))

(deftest with-graceful-shutdown-test
  (testing "returns the value of the body"
    (is (= 3 (sut/with-graceful-shutdown 1000
               (+ 1 1)
               (+ 1 2)))))

  (testing "throws the exception of the body"
    (is (thrown-with-msg? Exception #"test"
          (sut/with-graceful-shutdown 1000
            (throw (Exception. "test"))))))

  (testing "nothing is left after the body"
    (is (= 0 (count @#'sut/in-flight)))
    (sut/with-graceful-shutdown 1000
      (sut/with-graceful-shutdown 1000
        (is (= 2 (count @#'sut/in-flight))))
      (is (= 1 (count @#'sut/in-flight))))
    (is (= 0 (count @#'sut/in-flight)))))

(deftest shutting-down?-test
  (is (false? (sut/shutting-down?))))

(deftest shutdown-test
  (let [complete (future
                   (run-and-terminate
                    '(start-bodies 100 20000
                                   (fn [i]
                                     (wait-for-shutdown)
                                     (Thread/sleep (* 5 i))
                                     (say (str "completed " i))))))
        threads (future
                  (run-and-terminate
                   '(def thread-count
                      #(.getThreadCount (java.lang.management.ManagementFactory/getThreadMXBean)))
                   '(start-bodies 100 20000
                                  (fn [_]
                                    (wait-for-shutdown)
                                    (Thread/sleep 1000)))
                   '(def before (thread-count))
                   '(start-bodies 1 20000
                                  (fn [_]
                                    (wait-for-shutdown)
                                    (Thread/sleep 300)
                                    (say (if (< (- (thread-count) before) 20)
                                           "few threads"
                                           "many threads"))))))
        late (future
               (run-and-terminate
                '(start-bodies 1 20000
                               (fn [_]
                                 (wait-for-shutdown)
                                 (with-graceful-shutdown 20000
                                   (Thread/sleep 300)
                                   (say "late completed"))))))
        first-use (future
                    (run-and-terminate
                     '(.addShutdownHook (Runtime/getRuntime)
                                        (Thread. #(do (with-graceful-shutdown 1000
                                                        (say "first use completed"))
                                                      (say (str "shutting-down? " (shutting-down?))))))))
        timeout (future
                  (run-and-terminate
                   '(start-bodies 1 500
                                  (fn [_]
                                    (Thread/sleep 60000)
                                    (say "hung completed")))
                   '(start-bodies 1 20000
                                  (fn [_]
                                    (wait-for-shutdown)
                                    (Thread/sleep 1500)
                                    (say "slow completed")))))]
    (testing "waits for all bodies in flight"
      (let [{:keys [exit output msec]} @complete]
        (is (= 143 exit))
        (is (every? output (map #(str "completed " %) (range 100))))
        (is (< msec 15000) "it does not wait until the timeout")))

    (testing "does not start a thread for each body"
      (is (contains? (:output @threads) "few threads")))

    (testing "a body which starts after the shutdown started is executed"
      (is (contains? (:output @late) "late completed")))

    (testing "it can be used for the first time after the shutdown started"
      (let [{:keys [output]} @first-use]
        (is (contains? output "first use completed"))
        (is (contains? output "shutting-down? true"))))

    (testing "the timeout applies to each body"
      (let [{:keys [output msec]} @timeout]
        (is (contains? output "slow completed"))
        (is (not (contains? output "hung completed")))
        (is (<= 1500 msec 15000))))))
