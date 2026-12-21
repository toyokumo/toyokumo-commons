(ns toyokumo.commons.email.send-grid
  (:require
   [clj-http.client :as http]
   [clj-http.conn-mgr :as http.conn]
   [clj-http.core :as http.core]
   [clojure.core.async :as a]
   [clojure.tools.logging :as log]
   [com.stuartsierra.component :as component]
   [diehard.rate-limiter :as dh.rl]
   [jsonista.core :as json]
   [toyokumo.commons.email :as tc.email]
   [toyokumo.commons.json :as tc.json])
  (:import
   (org.apache.http.conn
    ConnectionKeepAliveStrategy)
   (org.apache.http.impl.nio.client
    CloseableHttpAsyncClient
    HttpAsyncClientBuilder)))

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
  [response]
  (if (and (map? response)
           (= (get-in response [:headers "Content-Type"]) "application/json"))
    (update response :body #(when (seq %) (tc.json/json-decode json-mapper %)))
    response))

(defn- request*
  "Call request until it succeeds or max-retry is used up.
  When rate-limiter is given, every call waits for its permit. The rate limiter only tells
  how long to wait and the waiting is done here, so a waiting request does not block a thread."
  [{:keys [:max-retry
           :retry-wait]}
   rate-limiter
   request]
  (a/go-loop [remaining (inc max-retry)
              result nil]
    (if-not (pos? remaining)
      (format-response result)
      (let [wait-msec (if rate-limiter
                        (dh.rl/acquire! rate-limiter)
                        0)
            _ (when (pos? wait-msec)
                (a/<! (a/timeout wait-msec)))
            c (a/chan 1)
            handler (fn [resp]
                      (a/put! c resp)
                      (a/close! c))
            _ (request handler)
            resp (a/<! c)]
        (cond
          ;; too many request
          ;; https://sendgrid.com/docs/API_Reference/Web_API_v3/How_To_Use_The_Web_API_v3/rate_limits.html
          (and (not (instance? Throwable resp))
               (= (:status resp) 429))
          ;; It is retried without consuming max-retry. Always wait before the retry,
          ;; otherwise requests are sent without a break while SendGrid keeps returning 429.
          (do (a/<! (a/timeout (or (calc-sleep-msec resp) retry-wait)))
              (recur remaining
                     resp))

          (not (instance? Throwable resp))
          (format-response resp)

          ;; unexpected error
          :else
          (do (a/<! (a/timeout retry-wait))
              (recur (dec remaining)
                     resp)))))))

(defn- base-request
  "Request options shared by every call.
  conn-mgr and http-client must be passed together: with http-client alone clj-http
  creates a throwaway connection manager per request and sends Connection: close."
  [{:keys [:api-token
           :conn-mgr
           :http-client
           :connection-timeout
           :socket-timeout]}]
  (cond-> {:headers {"Authorization" (str "Bearer " api-token)}
           :content-type :json
           :async? true
           :throw-exceptions false}
    connection-timeout (assoc :connection-timeout connection-timeout)
    socket-timeout (assoc :socket-timeout socket-timeout)
    (and conn-mgr http-client) (assoc :connection-manager conn-mgr
                                      :http-client http-client)))

(defn- make-conn-mgr
  [{:keys [:max-connections :connection-ttl :io-thread-count]}]
  (http.conn/make-reusable-async-conn-manager
   {:timeout connection-ttl
    :threads max-connections
    ;; every request goes to the same host, so the per-route limit is the total limit
    :default-per-route max-connections
    :io-config {:io-thread-count io-thread-count}}))

(defn- make-http-client
  "Build the client that is shared by every request.
  An idle connection is not leased again once idle-timeout has passed, so that
  a connection the server has already closed is not picked up."
  ^CloseableHttpAsyncClient
  [{:keys [:idle-timeout]} conn-mgr]
  (let [keep-alive (when idle-timeout
                     (let [msec (* 1000 (long idle-timeout))]
                       (reify ConnectionKeepAliveStrategy
                         (getKeepAliveDuration [_ _ _] msec))))
        client ^CloseableHttpAsyncClient
        (http.core/build-async-http-client
         {:async-http-builder-fns
          [(fn [^HttpAsyncClientBuilder builder _]
             (when keep-alive
               (.setKeepAliveStrategy builder keep-alive)))]}
         conn-mgr)]
    (.start client)
    client))

(defn- email*
  "Send a email asynchronously"
  [{:as this
    :keys [:default-email-body
           :rate-limiter
           :send-url]}
   {:keys [:body]}]
  (let [body (tc.json/json-encode json-mapper (merge default-email-body body))
        req (assoc (base-request this) :body body)
        request (fn [handler]
                  (http/post send-url req handler handler))]
    (request* this rate-limiter request)))

(defn- retrieve-all-bounces*
  [{:as this :keys [:bounce-url]}]
  (let [req (base-request this)
        request (fn [handler]
                  (http/get bounce-url req handler handler))]
    (request* this nil request)))

(defn- delete-bounces*
  [{:as this :keys [:bounce-url]}
   {:keys [:delete-all :emails]}]
  (let [body (->> (if delete-all
                    {:delete_all true}
                    {:emails emails})
                  (tc.json/json-encode json-mapper))
        req (assoc (base-request this) :body body)
        request (fn [handler]
                  (http/delete bounce-url req handler handler))]
    (request* this nil request)))

(defrecord SendGrid
  [api-token default-email-body max-retry retry-wait rate-limit rate-limiter
   api-base-url send-url bounce-url
   max-connections connection-ttl idle-timeout io-thread-count
   connection-timeout socket-timeout conn-mgr http-client]
  component/Lifecycle
  (start [this]
    ;; The pool and the client are created only once to make start idempotent.
    ;; The others are cheap, so they always follow the current settings.
    (let [conn-mgr (or conn-mgr (make-conn-mgr this))]
      (assoc this
             ;; With identity as sleep-fn, acquire! returns how long to wait instead of sleeping.
             :rate-limiter (when rate-limit
                             (dh.rl/rate-limiter {:rate rate-limit
                                                  :sleep-fn identity}))
             :send-url (str api-base-url "/v3/mail/send")
             :bounce-url (str api-base-url "/v3/suppression/bounces")
             :conn-mgr conn-mgr
             :http-client (or http-client (make-http-client this conn-mgr)))))
  (stop [this]
    (when http-client
      (.close ^CloseableHttpAsyncClient http-client))
    (when conn-mgr
      (http.conn/shutdown-manager conn-mgr))
    (assoc this
           :rate-limiter nil
           :send-url nil
           :bounce-url nil
           :conn-mgr nil
           :http-client nil))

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

  A started instance keeps a connection pool and a HTTP client which are shared by
  every request. They own non-daemon threads, so you must call component/stop,
  otherwise the JVM does not exit.

  api-token          -  token that you get from SendGrid
                        required
  default-email-body -  a map such as {:from {:email \"...\" :name \"...\"}} which is merged
                        with mail send parameters
                        See https://sendgrid.api-docs.io/v3.0/mail-send/v3-mail-send
                        optional, default nil
  max-retry          -  the number of retries that run when a send request fails unexpectedly
                        optional, default 0
  retry-wait         -  milliseconds between retry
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
  io-thread-count    -  the number of I/O dispatch threads
                        optional, default 2
  connection-timeout -  milliseconds to wait for a connection to be established
                        optional, default 10000
  socket-timeout     -  milliseconds to wait for data from SendGrid
                        Timed out connections are looked for only about once a second,
                        so a request can take a few seconds longer than this to fail.
                        optional, default 30000"
  [{:keys [:api-token
           :default-email-body
           :max-retry
           :retry-wait
           :rate-limit
           :api-base-url
           :max-connections
           :connection-ttl
           :idle-timeout
           :io-thread-count
           :connection-timeout
           :socket-timeout]}]
  (map->SendGrid {:api-token api-token
                  :default-email-body default-email-body
                  :max-retry (or max-retry 0)
                  :retry-wait (or retry-wait 1000)
                  :rate-limit rate-limit
                  :api-base-url (or api-base-url "https://api.sendgrid.com")
                  :max-connections (or max-connections 200)
                  :connection-ttl (or connection-ttl 300)
                  :idle-timeout (or idle-timeout 30)
                  :io-thread-count (or io-thread-count 2)
                  :connection-timeout (or connection-timeout 10000)
                  :socket-timeout (or socket-timeout 30000)}))
