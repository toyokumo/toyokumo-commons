(ns toyokumo.commons.transit-test
  (:require
   [clojure.java.shell :as shell]
   [clojure.test :refer :all]
   [cognitect.transit :as t]
   [toyokumo.commons.transit :refer [transit-encode transit-decode]])
  (:import
   (java.time
    Instant)
   (java.util
    UUID)))

(def instant-write-handler
  {Instant (t/write-handler
            (constantly "Instant") #(.toString %))})

(def instant-read-handler
  {"Instant" (t/read-handler
              #(Instant/parse %))})

(deftest transit-encode-test
  (testing "default encode"
    (let [uuid (UUID/randomUUID)]
      (is (= (format "[\"^ \",\"~:id\",1,\"~:uuid\",\"~u%s\",\"~:kw\",\"^2\",\"~:name\",\"foo\",\"~:some-key\",3.3]"
                     uuid)
             (transit-encode {:id 1
                              :uuid uuid
                              :kw :kw
                              :name "foo"
                              :some-key 3.3})))))
  (testing "type extension"
    (is (string? (transit-encode {:now (Instant/now)} {:opts {:handlers instant-write-handler}})))))

(deftest transit-decode-test
  (testing "default decode"
    (let [uuid (UUID/randomUUID)]
      (is (= {:id 1
              :uuid uuid
              :kw :kw
              :name "foo"
              :some-key 3.3}
             (transit-decode (transit-encode {:id 1
                                              :uuid uuid
                                              :kw :kw
                                              :name "foo"
                                              :some-key 3.3}))))))
  (testing "non-ASCII characters"
    (is (= "[\"^ \",\"~:name\",\"日本語\"]"
           (transit-encode {:name "日本語"})))
    (is (= {:name "日本語" :emoji "🍣"}
           (transit-decode (transit-encode {:name "日本語" :emoji "🍣"})))))
  (testing "type extension"
    (let [now (Instant/now)]
      (is (= {:now now}
             (transit-decode
              (transit-encode {:now now} {:opts {:handlers instant-write-handler}})
              {:opts {:handlers instant-read-handler}}))))))

(deftest non-utf-8-default-charset-test
  ;; The default charset can not be changed in a running JVM, so run another one.
  ;; The code has only ASCII characters so that it does not depend on how arguments are decoded.
  (let [code (str "(require '[toyokumo.commons.transit :as t])"
                  "(let [v {:name \"\\u65e5\\u672c\\u8a9e\"}]"
                  "  (print [(str (java.nio.charset.Charset/defaultCharset))"
                  "          (= v (t/transit-decode (t/transit-encode v)))]))")
        {:keys [exit out err]} (shell/sh (str (System/getProperty "java.home") "/bin/java")
                                         "-Dfile.encoding=US-ASCII"
                                         "-cp" (System/getProperty "java.class.path")
                                         "clojure.main" "-e" code)]
    (is (zero? exit) err)
    (is (= "[US-ASCII true]" out)
        "non-ASCII characters round-trip where the default charset is not UTF-8")))
