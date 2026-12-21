(ns toyokumo.commons.valkey.glide.ring.session
  "Ring SessionStore backed by the Valkey GLIDE client; the counterpart of carmine's
  `taoensso.carmine.ring/carmine-store`.

  Session values go through the codec attached to the client, so a product migrating from carmine can read its existing
  sessions by attaching the `carmine-compat` codec to the component (see `toyokumo.commons.valkey.glide.codec`).

  This namespace is also a reference implementation of building on the public building blocks: it only uses
  `glide/get`, `glide/set` and `glide/del`."
  (:require
   [ring.middleware.session.store :as ss]
   [toyokumo.commons.valkey.glide :as glide]))

(def ^:private default-expiration-secs
  (* 60 60 24 30)) ; 30 days

(def ^:private uuid-pattern
  #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

(defn- session-key?
  "Returns true when `k` has the form `<key-prefix>:<lowercase UUID>`, the form of the keys this store generates.
  Session keys come from cookies, which the client can set to anything, so the store must not touch any other key."
  [^String key-prefix k]
  (and (string? k)
       (let [prefix (str key-prefix ":")
             ^String k k]
         (and (.startsWith k prefix)
              (some? (re-matches uuid-pattern (subs k (count prefix))))))))

(defn- set-options
  [expiration-secs]
  (when expiration-secs
    {:ex expiration-secs}))

(defrecord GlideSessionStore [client key-prefix expiration-secs]
  ss/SessionStore
  (read-session [_ k]
    (when (session-key? key-prefix k)
      (glide/get client k)))
  (write-session [_ k data]
    (if (session-key? key-prefix k)
      (do
        ;; Only update an existing session (SET XX), so that a request that read the session before it was deleted
        ;; (e.g. on logout) or expired can not restore it.
        (glide/set client k data (assoc (set-options expiration-secs) :xx true))
        k)
      ;; A new session, or a key of another form, which is read as no session.
      (let [k (str key-prefix ":" (random-uuid))]
        (glide/set client k data (set-options expiration-secs))
        k)))
  (delete-session [_ k]
    (when (session-key? key-prefix k)
      (glide/del client k))
    nil))

(defn glide-store
  "Returns a Ring SessionStore backed by `client` (a `BaseClient` or a map with `:client`, such as the `Glide`
  component record).

  options:
    :key-prefix       required; prefix of generated session keys
    :expiration-secs  TTL for written sessions; default 30 days

  Passing an explicit nil :expiration-secs stores sessions without a TTL (persist until deleted).

  The store only uses keys of the form `<key-prefix>:<lowercase UUID>`, which is the form of the keys it generates.
  A session key of any other form is read as no session, and writing to it generates a new key. A write does not
  restore a session that was deleted or expired after it was read."
  [client {:keys [key-prefix expiration-secs]
           :or {expiration-secs default-expiration-secs}}]
  (when-not (string? key-prefix)
    (throw (ex-info ":key-prefix must be a string" {:key-prefix key-prefix})))
  (->GlideSessionStore client key-prefix expiration-secs))
