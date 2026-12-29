; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns apiserver.runs
  (:require
   [clojure.tools.logging :as log]
   [common.capacity :as cp]
   [common.comms :as comms]
   [common.events :as ev]
   [common.store :as store]))

(defn- publish
  [conn subject msg]
  (comms/publish conn subject msg))

(defn dispatch-start
  ([db conn producer pipeline run-id]
   (dispatch-start db conn producer pipeline run-id 2000))
  ([db conn producer {:keys [group name quotas logger]} run-id backoff]
   (let [nodes (cp/runners-with-capacity db quotas)
         cmd {:type "pipeline/start"
              :group group
              :name name
              :run-id run-id
              :backoff backoff
              :logger logger}]
     (if (empty? nodes)
       ;; TODO: add reason for retry
       (publish conn
                "bob.dlq"
                cmd)
       (let [node-id (rand-nth nodes)] ; TODO: Probably needs fairer scheduling
         (ev/emit producer
                  {:kind "Pipeline"
                   :type "Normal"
                   :reason "PipelineStartDispatch"
                   :message (format "Starting run %s on node %s" run-id node-id)})
         (try
           (publish conn
                    (str "bob.jobs." node-id)
                    cmd)
           (catch Throwable e
             (log/warn e (format "Could not dispatch run %s to node %s, moving to DLQ"
                                 run-id
                                 node-id))
             (publish conn
                      "bob.dlq"
                      cmd))))))))

(defn dispatch-stop
  [db conn producer run-id]
  (let [node-id (->> (cp/cluster-info db)
                     (filter (fn [[_ info]]
                               (contains? (set (:bob/runs info)) run-id)))
                     (map first)
                     (first))]
    (when node-id
      (ev/emit producer
               {:kind "Pipeline"
                :type "Normal"
                :reason "PipelineStopDispatch"
                :message (format "Stopping run %s on node %s" run-id node-id)})
      (publish conn
               (str "bob.jobs." node-id)
               {:type "pipeline/stop"
                :run-id run-id}))))

(defn retry
  "Receives messages from the DLQ and retries with a backoff interval.

  Retries by requeueing to the job queue if still pending."
  [{:keys [database stream]} conn msg meta]
  (let [{:keys [group name run-id backoff]} msg
        {:keys [status]} (store/kv-get database store/pipeline-run-bucket run-id)
        producer (:producer stream)]
    (if (not= :pending status)
      (comms/ack conn meta) ; ack as it could be stopped (cancelled) by user
      (let [to-log (format "Retrying run %s in %dms" run-id backoff)]
        (log/info to-log)
        (ev/emit producer
                 {:kind "Pipeline"
                  :type "Normal"
                  :reason "PipelineRunRetry"
                  :message to-log})
        (future
          (Thread/sleep (or backoff 2000))
          (dispatch-start
           database
           conn
           producer
           (store/kv-get database store/pipeline-bucket (str group ":" name))
           run-id
           (* (or backoff 2000) 2))
          (comms/ack conn meta)))))) ; This ensures the message isn't lost if the retrying apiserver goes down
