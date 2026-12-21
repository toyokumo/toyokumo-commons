(ns toyokumo.commons.redis.carmine-test
  (:require
   [clojure.test :refer :all]
   [clojure.tools.logging.test :as log.test]
   [com.stuartsierra.component :as component]
   [toyokumo.commons.health :as health]
   [toyokumo.commons.redis.carmine :refer [map->Carmine]]))

(deftest map->Carmine-test
  (testing "alive?"
    (testing "incorrect spec"
      (let [c (map->Carmine {:pool {}
                             :spec {:host "localhost"
                                    :port 3333}})]
        (log.test/with-log
          (is (false? (health/alive? c)))
          (let [[entry :as entries] (log.test/the-log)]
            (is (= 1 (count entries)))
            (is (= :error (:level entry)))
            (is (instance? Exception (:throwable entry))
                "the exception is logged as a throwable")
            (is (= "Carmine is dead" (:message entry)))))))
    (testing "correct spec"
      (let [c (map->Carmine {:pool {}
                             :spec {:host "localhost"
                                    :port 6379}})]
        (is (true? (health/alive? c))))))
  (testing "Lifecycle"
    (let [c (component/start
             (map->Carmine {:pool {}
                            :spec {:host "localhost"
                                   :port 6379}}))]
      (is (true? (health/alive? c)))
      (is (= (map->Carmine {:pool nil :spec nil})
             (component/stop c))))))
