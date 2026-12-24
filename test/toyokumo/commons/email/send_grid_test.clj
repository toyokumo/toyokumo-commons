(ns toyokumo.commons.email.send-grid-test
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer [deftest testing is]]
   [com.stuartsierra.component :as component]
   [toyokumo.commons.email :as tc.email]
   [toyokumo.commons.email.send-grid :as sut])
  (:import
   (com.sun.net.httpserver
    HttpHandler
    HttpServer)
   (java.net
    InetSocketAddress)
   (java.util.concurrent
    Executors
    Semaphore)))

(def ^:private pool-defaults
  {:max-connections 200
   :connection-ttl 300
   :idle-timeout 30
   :connection-timeout 10000
   :socket-timeout 30000
   :stop-timeout 10000})

(def ^:private stub-delay-msec
  "How long the stub waits before it responds"
  (atom 0))

(def ^:private stub-requests
  "Every request the stub received, as a map of :method, :path, :authorization and :body"
  (atom []))

(def ^:private stub-responses
  "Responses the stub returns in order, as maps of :status, :headers and :body.
  It returns 202 when this is empty.
  When :status is :drop, it closes the connection without a response."
  (atom []))

(defn- next-stub-response
  []
  (let [[old _] (swap-vals! stub-responses #(vec (rest %)))]
    (or (first old) {:status 202})))

(defn- with-stub-server
  "Run f with the base URL of a local stub of the SendGrid API and an atom which
  holds the remote port of every request the stub received.
  Requests from the same connection have the same remote port."
  [f]
  (let [remote-ports (atom [])
        executor (Executors/newFixedThreadPool 8)
        server (doto (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
                 (.createContext "/" (reify HttpHandler
                                       (handle [_ exchange]
                                         (swap! remote-ports conj (.getPort (.getRemoteAddress exchange)))
                                         (swap! stub-requests conj
                                                {:method (.getRequestMethod exchange)
                                                 :path (.getPath (.getRequestURI exchange))
                                                 :authorization (.getFirst (.getRequestHeaders exchange)
                                                                           "Authorization")
                                                 :body (slurp (.getRequestBody exchange))})
                                         (Thread/sleep (long @stub-delay-msec))
                                         (let [{:keys [status headers body]} (next-stub-response)]
                                           (when-not (= :drop status)
                                             (doseq [[k v] headers]
                                               (.add (.getResponseHeaders exchange) k v))
                                             (if body
                                               (let [bs (.getBytes ^String body "UTF-8")]
                                                 (.sendResponseHeaders exchange (int status) (alength bs))
                                                 (.write (.getResponseBody exchange) bs))
                                               (.sendResponseHeaders exchange (int status) -1))))
                                         (.close exchange))))
                 (.setExecutor executor)
                 (.start))]
    (reset! stub-requests [])
    (reset! stub-responses [])
    (try
      (f (str "http://127.0.0.1:" (.getPort (.getAddress server))) remote-ports)
      (finally
        (.stop server 0)
        (.shutdownNow executor)))))

(deftest new-send-grid-test
  (is (= (sut/map->SendGrid (merge pool-defaults
                                   {:api-token "SG.test"
                                    :max-retry 3
                                    :retry-wait 1000
                                    :api-base-url "https://api.sendgrid.com"}))
         (sut/new-send-grid {:api-token "SG.test"})))
  (is (= (sut/map->SendGrid (merge pool-defaults
                                   {:api-token "SG.test"
                                    :default-email-body {:from {:email "test@example.com"}}
                                    :max-retry 5
                                    :retry-wait 2000
                                    :rate-limit 300
                                    :api-base-url "https://api.sendgrid.com"}))
         (sut/new-send-grid {:api-token "SG.test"
                             :default-email-body {:from {:email "test@example.com"}}
                             :max-retry 5
                             :retry-wait 2000
                             :rate-limit 300})))
  (is (= 0 (:max-retry (sut/new-send-grid {:api-token "SG.test" :max-retry 0}))))
  (is (= (sut/map->SendGrid {:api-token "SG.test"
                             :max-retry 3
                             :retry-wait 1000
                             :api-base-url "https://api.sendgrid.com"
                             :max-connections 10
                             :connection-ttl 60
                             :idle-timeout 5
                             :connection-timeout 1000
                             :socket-timeout 2000
                             :stop-timeout 3000})
         (sut/new-send-grid {:api-token "SG.test"
                             :max-connections 10
                             :connection-ttl 60
                             :idle-timeout 5
                             :connection-timeout 1000
                             :socket-timeout 2000
                             :stop-timeout 3000})))
  (is (= 0 (:stop-timeout (sut/new-send-grid {:api-token "SG.test" :stop-timeout 0})))))

(deftest map->SendGrid-test
  (testing "start and stop test"
    (let [sg (sut/new-send-grid {:api-token "SG.test"})
          started (component/start sg)]
      (try
        (is (nil? (:rate-limiter started)))
        (is (some? (:conn-mgr started)))
        (let [restarted (component/start started)]
          (is (identical? (:conn-mgr started) (:conn-mgr restarted))
              "start does not create another pool"))
        (let [restarted (component/start (assoc started
                                                :rate-limit 100
                                                :api-base-url "http://localhost:1"))]
          (is (some? (:rate-limiter restarted)))
          (is (= "http://localhost:1/v3/mail/send" (:send-url restarted)))
          (is (= "http://localhost:1/v3/suppression/bounces" (:bounce-url restarted)))
          (is (identical? (:conn-mgr started) (:conn-mgr restarted))))
        (finally
          (let [stopped (component/stop started)]
            (is (nil? (:conn-mgr stopped)))
            (is (= stopped (component/stop stopped))
                "stop is idempotent")))))
    (let [sg (sut/new-send-grid {:api-token "SG.test"
                                 :rate-limit 300})
          started (component/start sg)]
      (try
        (is (some? (:rate-limiter started)))
        (finally
          (component/stop started)))))

  (testing "Email test"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :default-email-body {:from {:email "from@example.com"}}}))]
          (try
            (let [resp (tc.email/email sg {:body {:subject "test"}})]
              (is (= 202 (:status resp)))
              (is (true? (tc.email/success? sg resp))))
            (is (= [{:method "POST"
                     :path "/v3/mail/send"
                     :authorization "Bearer SG.test"
                     :body "{\"from\":{\"email\":\"from@example.com\"},\"subject\":\"test\"}"}]
                   @stub-requests))
            (finally
              (component/stop sg))))))))

(defn- email-with-elapsed-msec
  [sg]
  (let [start (System/nanoTime)
        resp (tc.email/email sg {:body {:subject "test"}})]
    [resp (quot (- (System/nanoTime) start) 1000000)]))

(deftest too-many-requests-test
  (testing "wait for retry-wait when 429 does not have X-RateLimit-Reset"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :retry-wait 300}))]
          (try
            (reset! stub-responses [{:status 429} {:status 429}])
            (let [[resp msec] (email-with-elapsed-msec sg)]
              (is (= 202 (:status resp)))
              (is (= 3 (count @stub-requests)))
              (is (<= 600 msec)
                  "waited for retry-wait before each retry"))
            (finally
              (component/stop sg)))))))

  (testing "wait for retry-wait when X-RateLimit-Reset is not a number or is in the past"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :retry-wait 300}))]
          (try
            (reset! stub-responses [{:status 429 :headers {"X-RateLimit-Reset" "soon"}}
                                    {:status 429 :headers {"X-RateLimit-Reset" "1"}}])
            (let [[resp msec] (email-with-elapsed-msec sg)]
              (is (= 202 (:status resp)))
              (is (= 3 (count @stub-requests)))
              (is (<= 600 msec)))
            (finally
              (component/stop sg)))))))

  (testing "wait until X-RateLimit-Reset when it is in the future"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :retry-wait 60000}))
              reset (+ 3 (quot (System/currentTimeMillis) 1000))]
          (try
            (reset! stub-responses [{:status 429 :headers {"X-RateLimit-Reset" (str reset)}}])
            (let [[resp msec] (email-with-elapsed-msec sg)]
              (is (= 202 (:status resp)))
              (is (= 2 (count @stub-requests)))
              (is (<= 1500 msec 10000)
                  "waited until the reset, not for retry-wait"))
            (finally
              (component/stop sg)))))))

  (testing "429 is returned without waiting for X-RateLimit-Reset when max-retry is used up"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :max-retry 1
                                                      :retry-wait 10}))
              reset (+ 60 (quot (System/currentTimeMillis) 1000))]
          (try
            (reset! stub-responses [{:status 429}
                                    {:status 429 :headers {"X-RateLimit-Reset" (str reset)}}])
            (let [[resp msec] (email-with-elapsed-msec sg)]
              (is (= 429 (:status resp)))
              (is (false? (tc.email/success? sg resp)))
              (is (= 2 (count @stub-requests)))
              (is (< msec 10000)))
            (finally
              (component/stop sg))))))))

(deftest connection-pool-test
  (testing "sequential requests reuse one connection"
    (with-stub-server
      (fn [url remote-ports]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url}))]
          (try
            (dotimes [_ 5]
              (let [resp (tc.email/email sg {:body {:subject "test"}})]
                (is (tc.email/success? sg resp))
                (is (= 202 (:status resp)))))
            (is (= 5 (count @remote-ports)))
            (is (= 1 (count (set @remote-ports))))
            (finally
              (component/stop sg)))))))

  (testing "bounce requests share the pool with email requests"
    (with-stub-server
      (fn [url remote-ports]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url}))]
          (try
            (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}}))))
            (is (= 202 (:status (tc.email/retrieve-all-bounces sg))))
            (is (= 202 (:status (tc.email/delete-bounces sg {:emails ["a@example.com"]}))))
            (is (= 1 (count (set @remote-ports))))
            (finally
              (component/stop sg)))))))

  (testing "concurrent requests never use more than max-connections"
    (with-stub-server
      (fn [url remote-ports]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :max-connections 2}))]
          (try
            (let [chans (mapv (fn [_] (tc.email/email-async sg {:body {:subject "test"}}))
                              (range 20))
                  ;; The requests used to hang on Java 21, so do not wait for them forever.
                  deadline (a/timeout 10000)]
              (doseq [c chans]
                (is (= 202 (:status (first (a/alts!! [c deadline])))))))
            (is (= 20 (count @remote-ports)))
            (is (<= (count (set @remote-ports)) 2))
            (finally
              (component/stop sg)))))))

  (testing "a connection which has been idle longer than idle-timeout is not reused"
    (with-stub-server
      (fn [url remote-ports]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :idle-timeout 1}))]
          (try
            (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}}))))
            (Thread/sleep 1500)
            (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}}))))
            (is (= 2 (count (set @remote-ports))))
            (finally
              (component/stop sg)))))))

  (testing "a connection older than connection-ttl is not reused even if it is not idle"
    (with-stub-server
      (fn [url remote-ports]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :connection-ttl 1
                                                      :idle-timeout 30}))]
          (try
            (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}}))))
            (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}}))))
            (is (= 1 (count (set @remote-ports)))
                "reused before the TTL")
            ;; Keep the connection busy so that it never gets idle for long
            (dotimes [_ 5]
              (Thread/sleep 300)
              (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}})))))
            (is (< 1 (count (set @remote-ports)))
                "replaced after the TTL")
            (finally
              (component/stop sg)))))))

  (testing "a request which takes longer than socket-timeout fails, and the pool keeps working"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :max-retry 0
                                                      :socket-timeout 200}))]
          (try
            (reset! stub-delay-msec 2000)
            (let [resp (tc.email/email sg {:body {:subject "test"}})]
              (is (instance? java.net.SocketTimeoutException resp))
              (is (false? (tc.email/success? sg resp))))
            (reset! stub-delay-msec 0)
            (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}}))))
            (finally
              (reset! stub-delay-msec 0)
              (component/stop sg)))))))

  (testing "a request after stop fails with an exception"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :retry-wait 10}))]
          (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}}))))
          (let [stopped (component/stop sg)]
            (doseq [sg [sg stopped]
                    :let [resp (tc.email/email sg {:body {:subject "test"}})]]
              (is (instance? Exception resp))
              (is (false? (tc.email/success? sg resp)))))
          (is (= 1 (count @stub-requests))))))))

(defn- wait-until
  "Wait until pred returns true, for up to 5 seconds"
  [pred]
  (loop [n 500]
    (cond
      (pred) true
      (zero? n) false
      :else (do (Thread/sleep 10)
                (recur (dec n))))))

(defn- email-async-n
  "Send n emails with one connection, and return their channels
  when the first one is running and the others wait for the connection."
  [sg n]
  (let [chans (mapv (fn [_] (tc.email/email-async sg {:body {:subject "test"}}))
                    (range n))]
    (is (true? (wait-until #(and (= 1 (count @stub-requests))
                                 (= (dec n) (.getQueueLength ^Semaphore (:semaphore sg)))))))
    chans))

(defn- take-all
  [chans]
  (let [deadline (a/timeout 10000)]
    (mapv #(first (a/alts!! [% deadline])) chans)))

(deftest stop-test
  (testing "stop waits for the emails which are running or wait for a connection"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :max-connections 1
                                                      :max-retry 0}))]
          (try
            (reset! stub-delay-msec 300)
            (let [chans (email-async-n sg 3)]
              (component/stop sg)
              (is (= 3 (count @stub-requests)))
              (is (= [202 202 202] (map :status (take-all chans)))))
            (finally
              (reset! stub-delay-msec 0)
              (component/stop sg)))))))

  (testing "stop waits for an email which waits for a retry"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :retry-wait 500}))]
          (try
            (reset! stub-responses [{:status 503}])
            (let [ch (tc.email/email-async sg {:body {:subject "test"}})]
              (is (true? (wait-until #(and (= 1 (count @stub-requests))
                                           (= 200 (.availablePermits ^Semaphore (:semaphore sg)))))))
              (component/stop sg)
              (is (= 2 (count @stub-requests)))
              (is (= [202] (map :status (take-all [ch])))))
            (finally
              (component/stop sg)))))))

  (testing "stop waits for the requests which have just been made"
    (with-stub-server
      (fn [url _]
        (doseq [request [#(tc.email/email-async % {:body {:subject "test"}})
                         tc.email/retrieve-all-bounces-async
                         #(tc.email/delete-bounces-async % {:delete-all true})]]
          (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                        :api-base-url url}))
                ch (request sg)]
            (component/stop sg)
            (is (= [202] (map :status (take-all [ch])))))))))

  (testing "stop waits for the emails which wait for rate-limit"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :rate-limit 4}))
              chans (mapv (fn [_] (tc.email/email-async sg {:body {:subject "test"}}))
                          (range 6))]
          (component/stop sg)
          (is (= (repeat 6 202) (map :status (take-all chans))))))))

  (testing "stop does not wait longer than stop-timeout for a retry"
    (with-stub-server
      (fn [url _]
        (doseq [[stop-timeout min-msec max-msec] [[0 0 400] [500 450 1500]]]
          (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                        :api-base-url url
                                                        :max-retry 1
                                                        :retry-wait 2000
                                                        :stop-timeout stop-timeout}))]
            (reset! stub-requests [])
            (reset! stub-responses [{:status 503}])
            (let [ch (tc.email/email-async sg {:body {:subject "test"}})
                  _ (is (true? (wait-until #(= 1 (count @stub-requests)))))
                  start (System/nanoTime)
                  _ (component/stop sg)
                  msec (quot (- (System/nanoTime) start) 1000000)]
              (is (<= min-msec msec max-msec))
              (is (instance? Exception (first (take-all [ch])))
                  "the email fails with an exception")
              (is (= 1 (count @stub-requests)))))))))

  (testing "stop does not wait longer than stop-timeout for running emails"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :max-connections 1
                                                      :max-retry 0
                                                      :socket-timeout 400
                                                      :stop-timeout 500}))]
          (try
            ;; Every email fails after socket-timeout, so all of them take 4 seconds.
            (reset! stub-delay-msec 1000)
            (let [chans (email-async-n sg 10)
                  start (System/nanoTime)
                  _ (component/stop sg)
                  msec (quot (- (System/nanoTime) start) 1000000)]
              (is (<= 450 msec 1500))
              (is (every? #(instance? Exception %) (take-all chans))
                  "the emails which are left fail with an exception"))
            (finally
              (reset! stub-delay-msec 0)
              (component/stop sg)))))))

  (testing "stop closes the pool without waiting when the thread is interrupted"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :max-connections 1
                                                      :max-retry 0}))]
          (try
            (reset! stub-delay-msec 2000)
            (let [chans (email-async-n sg 1)
                  _ (.interrupt (Thread/currentThread))
                  stopped (component/stop sg)
                  ;; Read it before any assertion, because the test runner may clear it.
                  ;; This also clears it for the rest of the tests.
                  interrupted? (Thread/interrupted)]
              (is (nil? (:conn-mgr stopped)))
              (is (true? interrupted?)
                  "the interrupt status is preserved")
              (is (instance? Exception (first (take-all chans)))
                  "the running email is aborted"))
            (finally
              (reset! stub-delay-msec 0)
              (component/stop sg)))))))

  (testing "stop does not wait when nothing is running"
    (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"}))
          start (System/nanoTime)]
      (component/stop sg)
      (component/stop sg)
      (is (< (quot (- (System/nanoTime) start) 1000000) 1000)))))

(deftest interrupted-caller-test
  (testing "email-async sends the email even if the calling thread is interrupted"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url}))]
          (try
            (.interrupt (Thread/currentThread))
            (let [ch (try
                       (tc.email/email-async sg {:body {:subject "test"}})
                       (finally
                         ;; Clear it for the rest of the tests.
                         (Thread/interrupted)))]
              (is (= [202] (map :status (take-all [ch])))))
            (finally
              (component/stop sg))))))))

(deftest error-response-test
  (testing "a client error is returned as a response and is not retried"
    (with-stub-server
      (fn [url remote-ports]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :max-retry 2
                                                      :retry-wait 10}))]
          (try
            (doseq [status [400 401 413]]
              (reset! stub-requests [])
              (reset! stub-responses [{:status status
                                       :headers {"Content-Type" "application/json"}
                                       :body "{\"errors\":[{\"message\":\"test\"}]}"}])
              (let [resp (tc.email/email sg {:body {:subject "test"}})]
                (is (= status (:status resp)))
                (is (= {:errors [{:message "test"}]} (:body resp)))
                (is (false? (tc.email/success? sg resp))))
              (is (= 1 (count @stub-requests))))
            (is (= 1 (count (set @remote-ports)))
                "the connection goes back to the pool")
            (finally
              (component/stop sg))))))))

(deftest malformed-json-test
  (testing "a response with a malformed JSON body is returned as it is and is not retried"
    (with-stub-server
      (fn [url _]
        (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                      :api-base-url url
                                                      :max-retry 2
                                                      :retry-wait 10}))]
          (try
            (doseq [[status success?] [[202 true] [400 false]]]
              (reset! stub-requests [])
              (reset! stub-responses [{:status status
                                       :headers {"Content-Type" "application/json"}
                                       :body "{\"errors\":"}])
              (let [resp (tc.email/email sg {:body {:subject "test"}})]
                (is (= status (:status resp)))
                (is (= "{\"errors\":" (:body resp)))
                (is (= success? (tc.email/success? sg resp))))
              (is (= 1 (count @stub-requests))))
            (finally
              (component/stop sg))))))))

(deftest retry-test
  (with-stub-server
    (fn [url _]
      (let [new-started #(component/start (sut/new-send-grid {:api-token "SG.test"
                                                              :api-base-url url
                                                              :max-retry %
                                                              :retry-wait 10}))]
        (testing "a request which fails without a response is retried up to max-retry"
          (let [sg (new-started 2)]
            (try
              (reset! stub-responses (repeat 2 {:status :drop}))
              (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}}))))
              (is (= 3 (count @stub-requests)))
              (reset! stub-requests [])
              (reset! stub-responses (repeat 3 {:status :drop}))
              (is (instance? java.io.IOException (tc.email/email sg {:body {:subject "test"}})))
              (is (= 3 (count @stub-requests)))
              (finally
                (component/stop sg)))))

        (testing "429 and a server error are retried up to max-retry"
          (let [sg (new-started 2)]
            (try
              (doseq [status [429 500 502 503 504]
                      :let [response {:status status
                                      :headers {"Content-Type" "application/json"}
                                      :body "{\"errors\":[{\"message\":\"test\"}]}"}]]
                (reset! stub-requests [])
                (reset! stub-responses (repeat 2 response))
                (is (= 202 (:status (tc.email/email sg {:body {:subject "test"}}))))
                (is (= 3 (count @stub-requests)))
                (reset! stub-requests [])
                (reset! stub-responses (repeat 3 response))
                (let [resp (tc.email/email sg {:body {:subject "test"}})]
                  (is (= status (:status resp))
                      "the last response is returned when the retries are used up")
                  (is (= {:errors [{:message "test"}]} (:body resp)))
                  (is (false? (tc.email/success? sg resp))))
                (is (= 3 (count @stub-requests))))
              (finally
                (component/stop sg)))))

        (testing "max-retry is shared by 429, server errors and failures without a response"
          (let [sg (new-started 2)]
            (try
              (reset! stub-requests [])
              (reset! stub-responses [{:status :drop} {:status 503} {:status 429}])
              (is (= 429 (:status (tc.email/email sg {:body {:subject "test"}}))))
              (is (= 3 (count @stub-requests)))
              (finally
                (component/stop sg)))))

        (testing "it waits for retry-wait only before a retry, not after the last failure"
          (doseq [response [{:status :drop} {:status 503} {:status 429}]
                  [max-retry min-msec max-msec] [[0 0 1000] [1 1000 2000]]]
            (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                          :api-base-url url
                                                          :max-retry max-retry
                                                          :retry-wait 1000}))]
              (try
                (reset! stub-responses (repeat (inc max-retry) response))
                (let [[resp msec] (email-with-elapsed-msec sg)]
                  (is (false? (tc.email/success? sg resp)))
                  (is (<= min-msec msec (dec max-msec))))
                (finally
                  (component/stop sg))))))

        (testing "nothing is retried when max-retry is 0, not even by the HTTP client"
          (let [sg (new-started 0)]
            (try
              (doseq [request [#(tc.email/email sg {:body {:subject "test"}})
                               #(tc.email/retrieve-all-bounces sg)
                               #(tc.email/delete-bounces sg {:delete-all true})]]
                (reset! stub-requests [])
                (reset! stub-responses [{:status :drop}])
                (is (instance? java.io.IOException (request)))
                (is (= 1 (count @stub-requests)))
                (doseq [status [429 503]]
                  (reset! stub-requests [])
                  (reset! stub-responses [{:status status}])
                  (is (= status (:status (request))))
                  (is (= 1 (count @stub-requests)))))
              (finally
                (component/stop sg)))))))))

(deftest rate-limit-test
  (with-stub-server
    (fn [url _]
      (let [sg (component/start (sut/new-send-grid {:api-token "SG.test"
                                                    :api-base-url url
                                                    :rate-limit 4}))]
        (try
          (let [start (System/nanoTime)
                chans (mapv (fn [_] (tc.email/email-async sg {:body {:subject "test"}}))
                            (range 6))
                resps (mapv a/<!! chans)
                msec (quot (- (System/nanoTime) start) 1000000)]
            (is (= (repeat 6 202) (map :status resps)))
            (is (<= 1400 msec)
                "the 6th email is sent about 1500 msec later at 4 emails per second"))
          (finally
            (component/stop sg)))))))
