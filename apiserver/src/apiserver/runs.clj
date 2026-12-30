; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns apiserver.runs
  (:require
   [common.capacity :as cp]
   [common.comms :as comms]
   [common.events :as ev]))

(defn dispatch-start
  [_db conn events-conn {:keys [group name logger]} run-id metadata]
  (let [runner-type (or (:runner/type metadata)
                        comms/default-runner-type)
        jobs-queue (comms/jobs-queue runner-type)
        cmd {:type "pipeline/start"
             :group group
             :name name
             :run-id run-id
             :logger logger}]
    (ev/emit events-conn
             {:kind "Pipeline"
              :type "Normal"
              :reason "PipelineStartDispatch"
              :message (format "Dispatching run %s to %s"
                               run-id
                               jobs-queue)})
    (comms/publish conn jobs-queue cmd)))

(defn dispatch-stop
  [db conn events-conn run-id]
  (let [node-id (->> (cp/cluster-info db)
                     (filter (fn [[_ info]]
                               (contains? (set (:bob/runs info)) run-id)))
                     (map first)
                     (first))]
    (when node-id
      (ev/emit events-conn
               {:kind "Pipeline"
                :type "Normal"
                :reason "PipelineStopDispatch"
                :message (format "Stopping run %s on node %s" run-id node-id)})
      (comms/send conn
                  (comms/control-subject node-id)
                  {:type "pipeline/stop"
                   :run-id run-id}))))
