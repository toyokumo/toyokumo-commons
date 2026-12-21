(ns toyokumo.commons.db.hikari-cp-test
  (:require
   [clojure.test :refer :all]
   [clojure.tools.logging.test :as log.test]
   [com.stuartsierra.component :as component]
   [helper :as h]
   [next.jdbc.protocols :as jdbc.proto]
   [toyokumo.commons.db.hikari-cp :refer [map->HikariCP]]
   [toyokumo.commons.health :as health])
  (:import
   (java.sql
    SQLException)
   (javax.sql
    DataSource)))

(deftest map->HikariCP-test
  (testing "Not started"
    (let [hc (map->HikariCP {:opts h/test-db-opts})]
      (is (false? (health/alive? hc))
          "alive?")
      (is (nil? (jdbc.proto/get-datasource hc))
          "get-datasource")))

  (testing "started"
    (let [hc (-> (map->HikariCP {:opts h/test-db-opts})
                 (component/start))]
      (is (true? (health/alive? hc))
          "alive?")
      (is (some? (jdbc.proto/get-datasource hc))
          "get-datasource")

      (testing "Then stopped"
        (let [hc (component/stop hc)]
          (is (false? (health/alive? hc))
              "alive?")
          (is (nil? (jdbc.proto/get-datasource hc))
              "get-datasource"))))))

(deftest alive?-exception-test
  (testing "an exception is logged as a throwable"
    (let [ex (SQLException. "boom")
          hc (map->HikariCP {:datasource (reify DataSource
                                           (getConnection [_] (throw ex)))})]
      (log.test/with-log
        (is (false? (health/alive? hc)))
        (is (= [{:level :error
                 :throwable ex
                 :message "HikariCP is dead"}]
               (map #(select-keys % [:level :throwable :message]) (log.test/the-log))))))))
