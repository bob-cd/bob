; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns runner.system
  (:require
   [aero.core :as aero]
   [clojure.java.io :as io]
   [clojure.tools.logging :as log]
   [common.comms :as comms]
   [common.dispatch :as d]
   [common.heartbeat :as hb]
   [common.system :as cs]
   [integrant.core :as ig]
   [runner.pipeline :as p])
  (:import
   [java.util.concurrent Future]))

(def ^:private routes
  {"pipeline/start" p/start})

(def ^:private control-routes
  {"pipeline/stop" p/stop})

(def ^:private kind->queue
  {"container" comms/default-container-jobs-queue})

(def config
  (-> "bob/conf.edn"
      (io/resource)
      (aero/read-config {:resolver cs/resource-resolver})
      (dissoc :common)))

(defmethod ig/init-key
  :runner/queue-config
  [_ {:keys [queue kind] :as config}]
  (let [subscriber (fn [conn]
                     (d/queue-msg-subscriber config routes conn))
        kind-name (if (keyword? kind) (name kind) (str kind))
        jobs-queue (or (get kind->queue kind-name)
                       (throw (ex-info (str "Unsupported runner kind: " kind)
                                       {:kind kind})))]
    (merge-with merge
                queue
                {:queues {jobs-queue {}}
                 :subscriptions {jobs-queue subscriber}})))

(defmethod ig/init-key
  :runner/control
  [_ {:keys [queue node-id] :as config}]
  (let [conn (:chan queue)
        handler (d/queue-msg-subscriber (select-keys config [:database :stream])
                                        control-routes
                                        conn)
        sid (comms/sub conn (comms/control-subject node-id) handler {})]
    {:conn conn :sid sid}))

(defmethod ig/halt-key!
  :runner/control
  [_ {:keys [conn sid]}]
  (comms/unsub conn sid))

(defmethod ig/init-key
  :runner/heartbeat
  [_ {:keys [db freq node-id]}]
  (hb/schedule #(hb/beat-it db
                            freq
                            node-id
                            :bob/runs
                            (-> p/node-state
                                deref
                                :runs
                                keys
                                (or [])))
               "heartbeat"
               freq))

(defmethod ig/halt-key!
  :runner/heartbeat
  [_ task]
  (Future/.cancel task true))

(defonce system nil)

(defn start
  []
  (alter-var-root #'system
                  (constantly (do (ig/init config)
                                  (log/info "Ready")))))

(defn stop
  []
  (alter-var-root #'system #(when % (ig/halt! %))))

(defn reset
  []
  (stop)
  (start))

(comment
  (set! *warn-on-reflection* true)

  (reset))
