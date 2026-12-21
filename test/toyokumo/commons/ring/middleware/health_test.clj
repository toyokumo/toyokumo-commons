(ns toyokumo.commons.ring.middleware.health-test
  (:require
   [clojure.test :refer :all]
   [clojure.tools.logging.test :as log.test]
   [com.stuartsierra.component :as component]
   [helper :as h]
   [toyokumo.commons.db.hikari-cp :as tc.hc]
   [toyokumo.commons.health :as tc.health]
   [toyokumo.commons.redis.carmine :as tc.car]
   [toyokumo.commons.ring.middleware.health :refer [wrap-health-check]]
   [toyokumo.commons.ring.response :as res]))

(deftest wrap-health-check-test
  (let [hc (component/start (tc.hc/map->HikariCP {:opts h/test-db-opts}))
        redis (component/start (tc.car/map->Carmine {:pool {}
                                                     :spec {:host "localhost"}}))
        handler (wrap-health-check identity "/health" hc redis)]
    (testing "health check path"
      (is (= (res/html (res/ok "ok"))
             (handler {:path-info "/health"}))))
    (testing "other path"
      (is (= {:path-info "/foo"}
             (handler {:path-info "/foo"})))
      (is (= {:path-info "/"}
             (handler {:path-info "/"}))))
    (testing "a component is dead"
      (component/stop hc)
      (component/stop redis)
      (is (= (res/html (res/internal-server-error "There is one or more dead component"))
             (handler {:path-info "/health"}))))))

(deftest wrap-health-check-exception-test
  (testing "an exception from a component is logged as a throwable"
    (let [ex (ex-info "boom" {})
          component (reify tc.health/HealthCheck
                      (-alive? [_] (throw ex)))
          handler (wrap-health-check identity "/health" component)]
      (log.test/with-log
        (is (= (res/html (res/internal-server-error "There is one or more dead component"))
               (handler {:path-info "/health"})))
        (is (= [{:level :error
                 :throwable ex
                 :message "A component throws exception"}]
               (map #(select-keys % [:level :throwable :message]) (log.test/the-log))))))))
