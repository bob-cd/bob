; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns apiserver.metrics
  (:require
   [clojure.string :as str]
   [common.comms :as comms]
   [common.store :as store]
   [failjure.core :as f]
   [prometheus.core :as prom]))

(def registry (prom/new-registry))

(def status-count-map
  {:running :bob_running_jobs
   :initializing :bob_initializing_jobs
   :failed :bob_failed_jobs
   :passed :bob_passed_jobs
   :stopped :bob_stopped_jobs})

(defn count-statuses
  [db]
  (f/try-all [counts (->> (store/kv-list db store/pipeline-run-bucket)
                          (map :value)
                          (map :status)
                          (frequencies))]
    (doseq [[status count] counts]
      (when-let [metric (status-count-map status)]
        (prom/gauge registry metric {} count)))
    (f/when-failed [err] err)))

(defn job-queues
  [conn]
  (->> (comms/stream-names conn ">")
       (filter #(str/ends-with? % "_jobs"))))

(defn queued-messages
  [conn stream]
  (get-in (comms/stream-info conn stream) [:state :messages] 0))

(defn collect-metrics
  [queue db _queue-conn-opts]
  (f/try-all [_ (->> (job-queues queue)
                     (map #(queued-messages queue %))
                     (reduce + 0)
                     (prom/gauge registry :bob_queued_jobs {}))
              _ (count-statuses db)]
    (prom/serialize registry)
    (f/when-failed [err] err)))
