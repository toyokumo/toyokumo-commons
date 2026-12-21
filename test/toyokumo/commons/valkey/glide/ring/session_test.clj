(ns toyokumo.commons.valkey.glide.ring.session-test
  (:require
   [clojure.test :refer :all]
   [ring.middleware.session.store :as ss]
   [toyokumo.commons.valkey.glide :as glide]
   [toyokumo.commons.valkey.glide.ring.session :as session])
  (:import
   (clojure.lang
    ExceptionInfo)
   (glide.api
    BaseClient)))

(def ^:private test-key-prefix "tc-glide-session-test")

(def ^:dynamic *client* nil)

(defn- cleanup! [client]
  (when-let [ks (seq (glide/scan client (str test-key-prefix "*")))]
    (apply glide/del client ks)))

(use-fixtures
  :once
  (fn [f]
    (let [c (glide/create-client {:host "localhost"
                                  :port 6379
                                  :request-timeout-ms 5000})]
      (binding [*client* c]
        (try
          (cleanup! c)
          (f)
          (finally
            (cleanup! c)
            (.close ^BaseClient c)))))))

(deftest glide-store-test
  (let [store (session/glide-store *client* {:key-prefix test-key-prefix})]
    (testing "write generates a prefixed key and read returns the data"
      (let [data {:user-id 1 :roles [:admin]}
            k (ss/write-session store nil data)]
        (is (string? k))
        (is (.startsWith ^String k (str test-key-prefix ":")))
        (is (= data (ss/read-session store k)))
        (testing "write with an existing key overwrites and keeps the key"
          (is (= k (ss/write-session store k {:user-id 2})))
          (is (= {:user-id 2} (ss/read-session store k))))
        (testing "the session key has a TTL"
          (is (pos? (glide/ttl *client* k))))
        (testing "delete removes the session and returns nil"
          (is (nil? (ss/delete-session store k)))
          (is (nil? (ss/read-session store k))))))
    (testing "read of nil / missing key returns nil"
      (is (nil? (ss/read-session store nil)))
      (is (nil? (ss/read-session store (str test-key-prefix ":" (random-uuid))))))))

(def ^:private foreign-key
  "A key that is not a session key of the store, but matches the cleanup pattern."
  (str test-key-prefix "-other"))

(def ^:private invalid-session-keys
  (let [uuid (str (random-uuid))]
    [foreign-key
     test-key-prefix
     (str test-key-prefix ":")
     (str test-key-prefix ":not-a-uuid")
     (str test-key-prefix ":" (.toUpperCase uuid))
     (str test-key-prefix ":" uuid ":suffix")
     (str test-key-prefix ":" uuid "\n")
     ;; another prefix; it starts with test-key-prefix only so that the fixture cleans it up
     (str test-key-prefix "-other:" uuid)]))

(deftest glide-store-only-uses-session-keys-test
  (let [store (session/glide-store *client* {:key-prefix test-key-prefix})
        foreign-value {:identity "admin"}]
    (doseq [k invalid-session-keys]
      (testing (pr-str k)
        (glide/set *client* foreign-key foreign-value)
        (when (not= k foreign-key)
          (glide/set *client* k foreign-value))
        (testing "read returns nil"
          (is (nil? (ss/read-session store k))))
        (testing "write generates a new key and leaves the given key alone"
          (let [new-k (ss/write-session store k {:user-id 1})]
            (is (not= k new-k))
            (is (.startsWith ^String new-k (str test-key-prefix ":")))
            (is (= {:user-id 1} (ss/read-session store new-k)))
            (is (= foreign-value (glide/get *client* k)))
            (is (= -1 (glide/ttl *client* k)))))
        (testing "delete leaves the given key alone"
          (is (nil? (ss/delete-session store k)))
          (is (= foreign-value (glide/get *client* k))))
        (glide/del *client* k foreign-key)))
    (testing "non-string keys are read as no session"
      (is (nil? (ss/read-session store :not-a-string)))
      (is (nil? (ss/delete-session store 1))))))

(deftest glide-store-does-not-restore-deleted-sessions-test
  (doseq [[label opts] [["with a TTL" {:key-prefix test-key-prefix}]
                        ["without a TTL" {:key-prefix test-key-prefix :expiration-secs nil}]]]
    (testing label
      (let [store (session/glide-store *client* opts)
            k (ss/write-session store nil {:user-id 1})]
        (testing "an update keeps the key and the expiration setting"
          (is (= k (ss/write-session store k {:user-id 2})))
          (is (= {:user-id 2} (ss/read-session store k)))
          (if (:expiration-secs opts :default)
            (is (pos? (glide/ttl *client* k)))
            (is (= -1 (glide/ttl *client* k)))))
        (testing "a write after delete does not restore the session"
          (ss/delete-session store k)
          (is (= k (ss/write-session store k {:user-id 2})))
          (is (nil? (ss/read-session store k)))
          (is (not (glide/exists? *client* k))))
        (testing "a write after expiry does not restore the session"
          (let [k (ss/write-session store nil {:user-id 3})]
            ;; Stands in for expiry: the key disappears on the server, not through the store.
            (glide/del *client* k)
            (ss/write-session store k {:user-id 3})
            (is (not (glide/exists? *client* k)))))))))

(deftest glide-store-update-refreshes-ttl-test
  (let [store (session/glide-store *client* {:key-prefix test-key-prefix :expiration-secs 3600})
        k (ss/write-session store nil {:user-id 1})]
    (glide/expire *client* k 10)
    (ss/write-session store k {:user-id 2})
    (is (< 10 (glide/ttl *client* k)))))

(deftest glide-store-validation-test
  (testing ":key-prefix is required"
    (is (thrown? ExceptionInfo
          (session/glide-store *client* {})))
    (is (thrown? ExceptionInfo
          (session/glide-store *client* {:key-prefix :not-a-string})))))
