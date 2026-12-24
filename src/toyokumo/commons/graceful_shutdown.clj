(ns toyokumo.commons.graceful-shutdown
  (:require
   [clojure.tools.logging :as log])
  (:import
   (java.util.concurrent
    ConcurrentHashMap
    CountDownLatch
    TimeUnit)))

;; The bodies which are running now. CountDownLatch -> timeout-ms
(defonce ^:private ^ConcurrentHashMap in-flight (ConcurrentHashMap.))

;; System/nanoTime when the shutdown started, or nil
(defonce ^:private shutdown-started-at (atom nil))

(defn- mark-shutdown-started! []
  (compare-and-set! shutdown-started-at nil (System/nanoTime)))

(defn- remaining-ms
  "How long the shutdown can still wait for a body with the timeout-ms"
  [timeout-ms]
  (- (long timeout-ms)
     (.toMillis TimeUnit/NANOSECONDS (- (System/nanoTime) (long @shutdown-started-at)))))

(defn- wait-for-in-flight!
  "Block until every body completes or its timeout-ms has passed since the
  shutdown started."
  []
  (mark-shutdown-started!)
  (when-not (.isEmpty in-flight)
    (log/infof "graceful-shutdown waiting. in-flight:%d" (.size in-flight))
    (loop []
      (when-let [[latch ms] (some (fn [[latch timeout-ms]]
                                    (let [ms (remaining-ms timeout-ms)]
                                      (when (pos? ms)
                                        [latch ms])))
                                  in-flight)]
        (.await ^CountDownLatch latch ms TimeUnit/MILLISECONDS)
        (recur)))
    (if (.isEmpty in-flight)
      (log/info "graceful-shutdown end")
      (log/infof "graceful-shutdown timeout. in-flight:%d" (.size in-flight)))))

;; One hook is shared by all bodies, because the JVM starts a thread for every hook.
;; It is never removed.
(defonce ^:private shutdown-hook
  (delay
   (try
     (.addShutdownHook (Runtime/getRuntime)
                       (Thread. ^Runnable wait-for-in-flight! "graceful-shutdown"))
     (catch IllegalStateException _
       ;; the shutdown sequence has already begun
       (mark-shutdown-started!)))))

(defn shutting-down?
  "true if the shutdown of the JVM has started, e.g. by SIGTERM.
  Check it before starting the next piece of work in a loop."
  []
  @shutdown-hook
  (some? @shutdown-started-at))

(defn ^:no-doc enter!
  "Implementation detail of with-graceful-shutdown"
  [timeout-ms]
  @shutdown-hook
  (let [latch (CountDownLatch. 1)]
    (.put in-flight latch (long timeout-ms))
    latch))

(defn ^:no-doc leave!
  "Implementation detail of with-graceful-shutdown"
  [^CountDownLatch latch]
  (.remove in-flight latch)
  (.countDown latch))

(defmacro with-graceful-shutdown
  "Executes the body with a graceful shutdown mechanism.
  When a shutdown signal (SIGTERM) is received, it waits for the body to complete
  before proceeding with the shutdown, for up to timeout-ms since the shutdown started.
  Notes:
  - It can be used with clojure.core.async/io-thread and go. Write it inside of them:

      (async/io-thread
        (with-graceful-shutdown 5000
          (work)))

    If the body only starts asynchronous work, as in the opposite order, it does not wait for
    the completion of the work before proceeding with the shutdown.
  - The body is also executed after the shutdown has started. The shutdown waits for it only
    while it is still waiting for another body, so it may be cut off. Check shutting-down?
    in a loop to not start the next one:

      (while (not (shutting-down?))
        (with-graceful-shutdown 5000
          (process-next-item)))
  - Other shutdown hooks run at the same time. They do not wait for the body."
  [timeout-ms & body]
  `(let [latch# (enter! ~timeout-ms)]
     (try
       ~@body
       (finally
         (leave! latch#)))))
