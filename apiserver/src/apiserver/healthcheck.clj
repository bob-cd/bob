; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns apiserver.healthcheck
  (:require
   [babashka.http-client :as http]
   [clojure.tools.logging :as log]
   [common.comms :as comms]
   [common.store :as store]
   [failjure.core :as f])
  (:import
   [java.util.concurrent ExecutorService Executors Future]))

(defn queue
  [{:keys [queue]}]
  (f/try-all [_ (comms/ping queue)]
    nil
    (f/when-failed [_]
      (f/fail "Queue is unreachable"))))

(defn db
  [{:keys [db]}]
  (f/try* (store/ping db)))

(defn check-entity
  [{:keys [name url]}]
  (f/try-all [{status :status} (http/get (str url "/ping") {:throw false})]
    (if (>= status 400)
      (f/fail (format "Error checking %s at %s" name url))
      "Ok")
    (f/when-failed [_]
      (f/fail (format "Error checking %s at %s" name url)))))

(defn check-entities
  [{db :db}]
  (let [artifact-stores (store/kv-list db store/artifact-store-bucket)
        resource-providers (store/kv-list db store/resource-provider-bucket)
        loggers (store/kv-list db store/logger-bucket)]
    (->> (concat artifact-stores resource-providers loggers)
         (map :value)
         (map check-entity)
         (filter f/failed?)
         (into []))))

(defn- safe-check
  [check-fn opts]
  (try
    (check-fn opts)
    (catch Throwable t
      (log/error t "Health check threw an exception")
      (f/fail (or (ex-message t) (str t))))))

(defn- run-checks
  [executor opts]
  (try
    (let [results (->> [queue db check-entities]
                       (map #(fn [] (safe-check % opts)))
                       (ExecutorService/.invokeAll executor)
                       (map Future/.get)
                       (flatten)
                       (filter f/failed?))]
      (when (seq results)
        (run! #(log/errorf "Health checks failing: %s" (f/message %)) results)
        (f/fail results)))
    (catch InterruptedException e
      (.interrupt (Thread/currentThread))
      (f/fail (str "Health check interrupted: " (or (ex-message e) (str e)))))
    (catch Throwable t
      (log/error t "Health check failed to run")
      (f/fail (or (ex-message t) (str t))))))

(defn check
  ([opts]
   (with-open [executor (Executors/newVirtualThreadPerTaskExecutor)]
     (run-checks executor opts)))
  ([executor opts]
   (run-checks executor opts)))

(comment
  (set! *warn-on-reflection* true)

  (->> (into (list {:name "a1" :url "https://httpbin.org/get"})
             (list {:name "r1" :url "http://localhost:8000/ping"}))
       (map check-entity)))
