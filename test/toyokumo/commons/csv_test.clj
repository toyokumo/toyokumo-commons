(ns toyokumo.commons.csv-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [toyokumo.commons.csv :refer [csv-parser csv-printer read-all write-all]]
   [toyokumo.commons.io :as tc.io])
  (:import
   (java.io
    File
    StringReader)))

(def test-contents
  [["1" "2" "3" "4" "5"]
   ["a" "b" "c" "d" "e"]
   ["あ" "い" "う" "え" "お"]])

(deftest read-all-test
  (testing "Read utf-8 file"
    (is (= test-contents
           (with-open [parser (-> (io/resource "test/utf8.csv")
                                  (tc.io/excluding-bom-reader)
                                  (csv-parser {:format :rfc4180}))]
             (read-all parser)))))
  (testing "Read utf-8 with bom file"
    (is (= test-contents
           (with-open [parser (-> (io/resource "test/utf8_bom.csv")
                                  (tc.io/excluding-bom-reader :encoding "utf-8")
                                  (csv-parser {:format :rfc4180}))]
             (read-all parser)))))
  (testing "Read Shift_JIS file"
    (is (= test-contents
           (with-open [parser (-> (io/resource "test/sjis.csv")
                                  (tc.io/excluding-bom-reader :encoding "sjis")
                                  (csv-parser {:format :rfc4180}))]
             (read-all parser))))))

(deftest read-all-rows-test
  (testing "A row is an ordinary vector, whatever the number of columns is"
    (doseq [n [1 31 32 33 100]]
      (let [row (mapv str (range n))
            [res :as all] (read-all (StringReader. (str (str/join "," row) "\n")))]
        (is (= [row] all))
        (is (vector? res))
        (is (= (assoc (conj row "x") 0 0)
               (assoc (conj res "x") 0 0))))))
  (testing "Rows may have different numbers of columns"
    (is (= [["a" "b" "c"] ["d"] ["" ""]]
           (read-all (StringReader. "a,b,c\nd\n,\n")))))
  (testing "There are no rows"
    (is (= [] (read-all (StringReader. "")))))
  (testing "A null string is read as nil"
    (is (= [["a" nil]]
           (with-open [parser (csv-parser (StringReader. "a\t\\N\n") {:format :mysql})]
             (read-all parser))))))

(deftest write-all-test
  (testing "Write on memory test"
    (is (= (str (str/join "\r\n" (map #(str/join "," %) test-contents))
                "\r\n")
           (let [sb (StringBuilder.)
                 printer (csv-printer sb {:format :rfc4180})]
             (write-all printer test-contents)
             (str sb)))))

  (testing "Write to a file test"
    (let [f (File/createTempFile "test" ".csv")]
      (try
        (with-open [printer (-> f
                                (io/writer :encoding "utf-8")
                                (csv-printer {:format :rfc4180}))]
          (write-all printer test-contents))
        (is (= (str (str/join "\r\n" (map #(str/join "," %) test-contents))
                    "\r\n")
               (slurp f)))
        (finally
          (.delete f))))))
