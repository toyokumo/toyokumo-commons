(ns toyokumo.commons.email.send-grid
  (:require
   [clj-http.client :as http]
   [clj-http.conn-mgr :as http.conn]
   [clojure.core.async :as a]
   [clojure.tools.logging :as log]
   [com.stuartsierra.component :as component]
   [diehard.rate-limiter :as dh.rl]
   [jsonista.core :as json]
   [toyokumo.commons.email :as tc.email]
   [toyokumo.commons.json :as tc.json])
  (:import
   (clojure.lang
    ExceptionInfo)
   (com.fasterxml.jackson.core
    JsonProcessingException)
   (java.util.concurrent
    Semaphore
    TimeUnit)
   (org.apache.http.impl.conn
    PoolingHttpClientConnectionManager)))

(def json-mapper
  (json/object-mapper {:escape-non-ascii true
                       :decode-key-fn keyword}))

(defn- get-x-rate-limit-reset
  "The UNIX timestamp in seconds at which the rate limit is reset,
  or nil if the response does not have a usable one"
  [resp]
  (some-> (get-in resp [:headers "X-RateLimit-Reset"])
          (parse-long)))

(defn- calc-sleep-msec
  [resp]
  (let [unix-timestamp (int (/ (System/currentTimeMillis) 1000))
        reset (get-x-rate-limit-reset resp)]
    (log/infof "429 TOO MANY REQUESTS X-RateLimit-Reset:%s" reset)
    (when (and reset (> reset unix-timestamp))
      (* (- reset unix-timestamp) 1000))))

(defn- format-response
  "Decode a JSON body. A body which can not be decoded is left as a string, because SendGrid
  has already processed the request: an exception would make it look like a failed request,
  and the same email would be sent again."
  [response]
  (if (and (map? response)
           (= (get-in response [:headers "Content-Type"]) "application/json"))
    (try
      (update response :body #(when (seq %) (tc.json/json-decode json-mapper %)))
      (catch JsonProcessingException e
        (log/warn e "SendGrid returned a malformed JSON body")
        response))
    response))

(def ^:private retryable-status?
  "Server errors which may be temporary, and 429 (the rate limit of SendGrid).
  The server errors are the ones that the official C# library of SendGrid retries.
  It does not retry 429, but we do, because SendGrid tells when the limit is reset.
  https://github.com/sendgrid/sendgrid-csharp/blob/main/USE_CASES.md#transient-faults"
  #{429 500 502 503 504})

(defn- request-with-retry
  "Call request until it succeeds or max-retry is used up.
  When rate-limiter is given, every call waits for its permit.
  Return the response, or the exception when there is none."
  [{:keys [:max-retry
           :retry-wait
           :semaphore]}
   rate-limiter
   request]
  (loop [remaining max-retry]
    (when rate-limiter
      (dh.rl/acquire! rate-limiter))
    (let [result (try
                   ;; Wait for a connection here and not in the pool. The pool waits inside
                   ;; synchronized, so a waiting virtual thread keeps its carrier thread on
                   ;; Java 21 to 23, and every request hangs when no carrier thread is left.
                   (.acquire ^Semaphore semaphore)
                   (format-response (try
                                      (request)
                                      (finally
                                        (.release ^Semaphore semaphore))))
                   ;; clj-http throws when the status is 400 or above. ex-data is the response.
                   (catch ExceptionInfo e
                     (let [{:as resp :keys [:status]} (ex-data e)]
                       (if (and (retryable-status? status)
                                (pos? remaining))
                         ;; 429 tells when the rate limit is reset.
                         ;; https://www.twilio.com/docs/sendgrid/api-reference/how-to-use-the-sendgrid-v3-api/rate-limits
                         (do (Thread/sleep (long (or (when (= status 429)
                                                       (calc-sleep-msec resp))
                                                     retry-wait)))
                             ::retry)
                         (format-response resp))))
                   ;; unexpected error
                   (catch Exception e
                     (if (pos? remaining)
                       (do (Thread/sleep (long retry-wait))
                           ::retry)
                       e)))]
      (if (= result ::retry)
        (recur (dec remaining))
        result))))

(def ^:private max-in-flight
  "The number of permits of in-flight. It is never reached, because in-flight only counts
  the requests and does not limit them."
  Integer/MAX_VALUE)

(defn- request*
  "Run request-with-retry on an I/O thread (a virtual thread on Java 21+), so request and
  the waits block only that thread.
  Return a channel that receives its result and then closes.
  The request holds a permit of in-flight until its last retry ends, so that stop can wait
  for it. An instance which is not started has no in-flight."
  [{:as this :keys [:in-flight]} rate-limiter request]
  (let [release (fn []
                  (when in-flight
                    (.release ^Semaphore in-flight)))]
    ;; Count it on the calling thread, or stop may miss a request which has just been made.
    ;; acquire would throw when the calling thread is interrupted.
    (when in-flight
      (.acquireUninterruptibly ^Semaphore in-flight))
    (try
      (a/io-thread
       (try
         (request-with-retry this rate-limiter request)
         (finally
           (release))))
      ;; The thread could not be started.
      (catch Throwable e
        (release)
        (throw e)))))

(defn- no-retry
  "Turn off the automatic retry of Apache HttpClient, which sends a GET request again
  up to 3 times by default, so that max-retry is the only thing that decides retries."
  [_ex _count _context]
  false)

(defn- base-request
  "Request options shared by every call."
  [{:keys [:api-token
           :conn-mgr
           :connection-timeout
           :socket-timeout]}]
  (cond-> {:headers {"Authorization" (str "Bearer " api-token)}
           :content-type :json
           :retry-handler no-retry}
    connection-timeout (assoc :connection-timeout connection-timeout)
    socket-timeout (assoc :socket-timeout socket-timeout)
    conn-mgr (assoc :connection-manager conn-mgr)))

(defn- make-conn-mgr
  ^PoolingHttpClientConnectionManager
  [{:keys [:max-connections :connection-ttl]}]
  (http.conn/make-reusable-conn-manager
   {:timeout connection-ttl
    :threads max-connections
    ;; every request goes to the same host, so the per-route limit is the total limit
    :default-per-route max-connections}))

(defn- close-idle-connections
  "Close the connections which have been idle for idle-timeout, so that a connection
  the server has already closed is not picked up.
  The pool has no thread of its own, so this is called before every request."
  [{:keys [:idle-timeout :conn-mgr]}]
  (when (and idle-timeout conn-mgr)
    (.closeIdleConnections ^PoolingHttpClientConnectionManager conn-mgr
                           (long idle-timeout)
                           TimeUnit/SECONDS)))

(defn- shutdown-conn-mgr
  "Close the pool after every request finishes, including its retries.
  It waits for up to stop-timeout, or until the thread is interrupted, and then closes
  the pool anyway."
  [{:keys [:conn-mgr :in-flight :stop-timeout]}]
  (let [;; No request is left when every permit is here.
        finished? (try
                    (.tryAcquire ^Semaphore in-flight max-in-flight (long stop-timeout) TimeUnit/MILLISECONDS)
                    (catch InterruptedException _
                      (.interrupt (Thread/currentThread))
                      false))]
    (if finished?
      ;; A later request must fail with an exception instead of waiting for a permit forever.
      (.release ^Semaphore in-flight max-in-flight)
      (log/warn "Stop waiting for the requests to SendGrid. The ones which are left fail."))
    (http.conn/shutdown-manager conn-mgr)))

(defn- email*
  "Send a email asynchronously"
  [{:as this
    :keys [:default-email-body
           :rate-limiter
           :send-url]}
   {:keys [:body]}]
  (let [body (tc.json/json-encode json-mapper (merge default-email-body body))
        req (assoc (base-request this) :body body)
        request (fn []
                  (close-idle-connections this)
                  (http/post send-url req))]
    (request* this rate-limiter request)))

(defn- retrieve-all-bounces*
  [{:as this :keys [:bounce-url]}]
  (let [req (base-request this)
        request (fn []
                  (close-idle-connections this)
                  (http/get bounce-url req))]
    (request* this nil request)))

(defn- delete-bounces*
  [{:as this :keys [:bounce-url]}
   {:keys [:delete-all :emails]}]
  (let [body (->> (if delete-all
                    {:delete_all true}
                    {:emails emails})
                  (tc.json/json-encode json-mapper))
        req (assoc (base-request this) :body body)
        request (fn []
                  (close-idle-connections this)
                  (http/delete bounce-url req))]
    (request* this nil request)))

(defrecord SendGrid
  [api-token default-email-body max-retry retry-wait rate-limit rate-limiter
   api-base-url send-url bounce-url
   max-connections connection-ttl idle-timeout
   connection-timeout socket-timeout stop-timeout conn-mgr semaphore in-flight]
  component/Lifecycle
  (start [this]
    (assoc this
           :rate-limiter (when rate-limit
                           (dh.rl/rate-limiter {:rate rate-limit}))
           :send-url (str api-base-url "/v3/mail/send")
           :bounce-url (str api-base-url "/v3/suppression/bounces")
           ;; The pool and the semaphores are created only once to make start idempotent.
           ;; The others are cheap, so they always follow the current settings.
           :conn-mgr (or conn-mgr (make-conn-mgr this))
           :semaphore (or semaphore (Semaphore. max-connections true))
           ;; It must not be fair. If it were, new requests would block their calling threads
           ;; while stop waits.
           :in-flight (or in-flight (Semaphore. max-in-flight))))
  (stop [this]
    (when conn-mgr
      (shutdown-conn-mgr this))
    (assoc this
           :rate-limiter nil
           :send-url nil
           :bounce-url nil
           :conn-mgr nil
           :semaphore nil
           :in-flight nil))

  tc.email/Email
  (email [this params]
    (a/<!! (email* this params)))
  (email-async [this params]
    (email* this params))

  tc.email/EmailResponse
  (success? [_ response]
    (cond
      (instance? Throwable response) false
      (<= 200 (:status response) 299) true
      :else false))

  tc.email/BounceManagement
  (retrieve-all-bounces [this]
    (a/<!! (retrieve-all-bounces* this)))
  (retrieve-all-bounces-async [this]
    (retrieve-all-bounces* this))
  (delete-bounces [this params]
    (a/<!! (delete-bounces* this params)))
  (delete-bounces-async [this params]
    (delete-bounces* this params)))

(defn new-send-grid
  "Create a SendGrid instance

  A started instance keeps a connection pool which is shared by every request.
  Call component/stop to close its connections. It waits until every request finishes,
  including the ones which wait for rate-limit, a retry or a connection, for up to
  stop-timeout. The requests which are left then fail with an exception, although SendGrid
  may have accepted the ones which were running.
  Call it on shutdown, after you stop sending emails: while new ones keep coming, it waits
  for the whole stop-timeout and then aborts the running ones.

  Every request runs with blocking I/O on clojure.core.async/io-thread, so the async
  functions return immediately. Java 21 or later is recommended: a request uses
  a virtual thread there, but a platform thread on older versions, also while it waits
  for the rate limit, a retry or a connection.

  api-token          -  token that you get from SendGrid
                        required
  default-email-body -  a map such as {:from {:email \"...\" :name \"...\"}} which is merged
                        with mail send parameters
                        See https://sendgrid.api-docs.io/v3.0/mail-send/v3-mail-send
                        optional, default nil
  max-retry          -  the number of retries that run when a request fails without a response,
                        such as a timeout, or with the status 429, 500, 502, 503 or 504
                        When they are used up, the last exception or response is returned.
                        The synchronous functions block until then. With the default options
                        that is up to about 3 minutes when every request times out.
                        Set 0 to turn off the retries.
                        The same email may be delivered twice: SendGrid does not document
                        whether it may have accepted the email of a failed request, and
                        offers no way to mark a request as a retry.
                        An outage can last much longer than the retries, so send the email
                        again later by yourself if it must be delivered.
                        optional, default 3
  retry-wait         -  milliseconds between retry
                        After 429, it waits until the time of the X-RateLimit-Reset header
                        instead when the response has one in the future.
                        optional, default 1000
  rate-limit         -  send limit per second
                        optional, default nil
  api-base-url       -  SendGrid API base URL
                        optional, default https://api.sendgrid.com
  max-connections    -  maximum number of connections in the pool
                        A request over the limit waits until a connection is released.
                        SendGrid speaks HTTP/1.1, so one connection carries one request
                        at a time. Connections are opened on demand.
                        optional, default 200
  connection-ttl     -  seconds after which a connection is no longer reused,
                        so that changes of SendGrid IP addresses are followed
                        optional, default 300
  idle-timeout       -  seconds after which an idle connection is no longer reused
                        It must be shorter than the idle timeout of SendGrid,
                        which was about 57 seconds when measured in 2026-12.
                        optional, default 30
  connection-timeout -  milliseconds to wait for a connection to be established
                        optional, default 10000
  socket-timeout     -  milliseconds to wait for data from SendGrid
                        optional, default 30000
  stop-timeout       -  milliseconds for which component/stop waits for the requests
                        Make it shorter than the time your platform gives the process
                        before it is killed, minus the time the other components need to stop.
                        The default covers the default retries when SendGrid fails quickly,
                        but not the ones after a timeout or a long wait after 429.
                        Set 0 to not wait.
                        optional, default 10000"
  [{:keys [:api-token
           :default-email-body
           :max-retry
           :retry-wait
           :rate-limit
           :api-base-url
           :max-connections
           :connection-ttl
           :idle-timeout
           :connection-timeout
           :socket-timeout
           :stop-timeout]}]
  (map->SendGrid {:api-token api-token
                  :default-email-body default-email-body
                  :max-retry (or max-retry 3)
                  :retry-wait (or retry-wait 1000)
                  :rate-limit rate-limit
                  :api-base-url (or api-base-url "https://api.sendgrid.com")
                  :max-connections (or max-connections 200)
                  :connection-ttl (or connection-ttl 300)
                  :idle-timeout (or idle-timeout 30)
                  :connection-timeout (or connection-timeout 10000)
                  :socket-timeout (or socket-timeout 30000)
                  :stop-timeout (or stop-timeout 10000)}))
