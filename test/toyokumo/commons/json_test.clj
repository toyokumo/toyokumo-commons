(ns toyokumo.commons.json-test
  (:require
   [clojure.test :refer :all]
   [helper :as h]
   [toyokumo.commons.json :as sut :refer [json-encode json-decode]])
  (:import
   (java.util
    UUID)))

(use-fixtures :once h/enable-validation-fixture)

(deftest json-encode-test
  (let [uuid (UUID/randomUUID)]
    (is (= (format "{\"id\":1,\"uuid\":\"%s\",\"kw\":\"kw\",\"name\":\"foo\",\"someKey\":3.3,\"jp\":\"\\u3042\\u3044\\u3046\\u3048\\u304A\"}"
                   uuid)
           (json-encode {:id 1
                         :uuid uuid
                         :kw :kw
                         :name "foo"
                         :some-key 3.3
                         :jp "あいうえお"})))))

(deftest json-decode-test
  (let [uuid (UUID/randomUUID)]
    (is (= {:id 1
            :uuid (str uuid)
            :kw "kw"
            :name "foo"
            :some-key 3.3
            :jp "あいうえお"}
           (json-decode (json-encode {:id 1
                                      :uuid uuid
                                      :kw :kw
                                      :name "foo"
                                      :some-key 3.3
                                      :jp "あいうえお"}))))))

(deftest key-conversion-test
  (testing "the result is the same when a key appears again"
    (dotimes [_ 2]
      (is (= "[{\"someKey\":1},{\"someKey\":2}]"
             (json-encode [{:some-key 1} {:some-key 2}])))
      (is (= [{:some-key 1} {:some-key 2}]
             (json-decode "[{\"someKey\":1},{\"some_key\":2}]")))))

  (testing "more keys than the cache can hold"
    (let [n (+ @#'sut/max-cached-keys 10)
          m (into {} (map (fn [i] [(keyword (str "key-" i)) i])) (range n))]
      (is (= m (json-decode (json-encode m)))))))

(deftest cache-key-fn-test
  (let [calls (atom [])
        f (#'sut/cache-key-fn (fn [k]
                                (swap! calls conj k)
                                (keyword k)))
        calls-of (fn [k] (count (filter #(= k %) @calls)))]
    (testing "a key is converted only once"
      (is (= :a (f "a") (f "a")))
      (is (= 1 (calls-of "a"))))

    (testing "a long key is not remembered"
      (let [k (apply str (repeat (inc @#'sut/max-cached-key-length) "x"))]
        (is (= (keyword k) (f k) (f k)))
        (is (= 2 (calls-of k)))))

    (testing "the cache is cleared when it is full"
      (dotimes [i @#'sut/max-cached-keys]
        (f (str i)))
      (is (= :a (f "a")))
      (is (= 2 (calls-of "a"))))))
