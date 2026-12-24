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
                              (while (not (shutting-down?)) (Thread/sleep 5)))]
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
                    (.start))]
    (try
      (with-open [reader (io/reader (.getInputStream process))]
        (let [[before _] (split-with #(not= "ready" %) (line-seq reader))
              before (doall before)
              started-at (System/nanoTime)
              ;; Process/destroy would also close the output
              _ (.destroy (.toHandle process))
              after (doall (line-seq reader))
              exited? (.waitFor process 30 TimeUnit/SECONDS)]
          {:exit (when exited? (.exitValue process))
           :msec (quot (- (System/nanoTime) started-at) 1000000)
           :output (set (concat before after))}))
      (finally
        (.destroyForcibly process)))))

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
                    '(dotimes [i 100]
                       (background #(with-graceful-shutdown 20000
                                      (wait-for-shutdown)
                                      (Thread/sleep (* 5 i))
                                      (say (str "completed " i)))))))
        threads (future
                  (run-and-terminate
                   '(def thread-count
                      #(.getThreadCount (java.lang.management.ManagementFactory/getThreadMXBean)))
                   '(def started (java.util.concurrent.CountDownLatch. 100))
                   '(dotimes [_ 100]
                      (background #(with-graceful-shutdown 20000
                                     (.countDown started)
                                     (wait-for-shutdown)
                                     (Thread/sleep 1000))))
                   '(.await started)
                   '(background #(with-graceful-shutdown 20000
                                   (let [before (thread-count)]
                                     (wait-for-shutdown)
                                     (Thread/sleep 300)
                                     (say (if (< (- (thread-count) before) 20)
                                            "few threads"
                                            "many threads")))))
                   '(Thread/sleep 100)))
        late (future
               (run-and-terminate
                '(background #(with-graceful-shutdown 20000
                                (wait-for-shutdown)
                                (with-graceful-shutdown 20000
                                  (Thread/sleep 300)
                                  (say "late completed"))))
                '(Thread/sleep 100)))
        first-use (future
                    (run-and-terminate
                     '(.addShutdownHook (Runtime/getRuntime)
                                        (Thread. #(do (with-graceful-shutdown 1000
                                                        (say "first use completed"))
                                                      (say (str "shutting-down? " (shutting-down?))))))))
        timeout (future
                  (run-and-terminate
                   '(background #(with-graceful-shutdown 500
                                   (Thread/sleep 60000)
                                   (say "hung completed")))
                   '(background #(with-graceful-shutdown 20000
                                   (wait-for-shutdown)
                                   (Thread/sleep 1500)
                                   (say "slow completed")))
                   '(Thread/sleep 100)))]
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
