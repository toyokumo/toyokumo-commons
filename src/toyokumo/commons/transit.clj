(ns toyokumo.commons.transit
  (:require
   [cognitect.transit :as t])
  (:import
   (java.io
    ByteArrayInputStream
    ByteArrayOutputStream)
   (java.nio.charset
    StandardCharsets)))

;; Transit reads and writes UTF-8, so the conversion between bytes and String must not depend on
;; the default charset of the JVM, which is not always UTF-8 on Java 17 or older.

(defn transit-encode
  ^String [x & [{:keys [type opts]}]]
  (let [out (ByteArrayOutputStream.)
        type (or type :json)
        opts (or opts {})
        writer (t/writer out type opts)]
    (t/write writer x)
    (.toString out "UTF-8")))

(defn transit-decode
  [^String s & [{:keys [type opts]}]]
  (let [in (ByteArrayInputStream. (.getBytes s StandardCharsets/UTF_8))
        type (or type :json)
        opts (or opts {})
        reader (t/reader in type opts)]
    (t/read reader)))
