(ns ^:no-doc toyokumo.commons.db.postgresql
  (:require
   [camel-snake-kebab.core :as csk]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [next.jdbc :as jdbc]
   [schema.core :as s]
   [toyokumo.commons.csv :as tc.csv])
  (:import
   (java.io
    InputStream
    Reader
    StringReader)
   (java.sql
    Connection
    SQLException)
   (org.postgresql.copy
    CopyManager
    PGCopyOutputStream)
   (org.postgresql.core
    BaseConnection)))

(def ^:dynamic *format-table*
  "How to format table name
  Caution!
    (->snake_case \"foo1\") => foo_1"
  (comp csk/->snake_case str/lower-case name))

(def ^:dynamic *format-column*
  "How to format column name
  Caution!
    (->snake_case \"foo1\") => foo_1"
  (comp csk/->snake_case str/lower-case name))

(defn- copy-in*
  [^Connection conn
   ^String sql
   ^Reader reader]
  (let [cm (CopyManager. (.unwrap conn BaseConnection))]
    (.copyIn cm sql reader)))

(defn- copy-in-rows
  "Write rows as CSV straight into COPY, so the whole CSV is never held in memory.

  Nothing here is closed by with-open on purpose.
  Closing the PGCopyOutputStream, or the writer or the printer on top of it, ends the COPY,
  which would copy the rows written so far even when making a later row failed.
  The unwrapped connection is the one the caller owns, so it is not closed either."
  [^Connection conn
   ^String sql
   rows]
  (let [base-conn ^BaseConnection (.unwrap conn BaseConnection)
        out (PGCopyOutputStream. (.copyIn (CopyManager. base-conn) sql))]
    (try
      (let [writer (.getEncodingWriter (.getEncoding base-conn) out)
            printer (tc.csv/csv-printer writer {:format :postgresql-csv})]
        (tc.csv/write-all printer rows)
        (.flush writer)
        (.endCopy out))
      (finally
        ;; COPY is still active when writing rows failed.
        ;; It must be cancelled, otherwise the connection is left in the middle of COPY.
        (when (.isActive out)
          (try
            (.cancelCopy out)
            ;; The exception which made writing fail is the one to throw
            (catch SQLException _)))))))

(s/defn copy-in :- s/Int
  "Use COPY FROM STDIN for very fast copying from a Reader into a database table

        ds      - implements next.jdbc.protocols/Sourceable or connection
        table   - table name. e.g. :my-data
        columns - column names. e.g. [:foo :bar :baz]
        values  - java.io.Reader, java.io.InputStream, String or sequence of sequences
                  which represents CSV data like [[1 \"abc\" \"def\"]]"
  [ds table columns values]
  (let [table (*format-table* table)
        columns (map *format-column* columns)
        sql (format "COPY %s (%s) FROM STDIN (FORMAT CSV)"
                    table (str/join "," columns))
        f* (fn [conn]
             (cond
               (instance? Reader values)
               (copy-in* conn sql values)

               (instance? InputStream values)
               (with-open [reader (io/reader values)]
                 (copy-in* conn sql reader))

               (string? values)
               (with-open [reader (StringReader. values)]
                 (copy-in* conn sql reader))

               :else
               (copy-in-rows conn sql values)))]
    (if (instance? Connection ds)
      (f* ds)
      (with-open [conn (jdbc/get-connection ds)]
        (f* conn)))))
