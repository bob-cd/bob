; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns common.system
  (:require
   [aero.core :as aero]
   [claxon.client :as nats]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.tools.logging :as log]
   [common.comms :as comms]
   [common.store :as store]
   [failjure.core :as f]
   [integrant.core :as ig])
  (:import
   [java.net ConnectException]))

(def config
  (-> "bob/common.edn"
      (io/resource)
      (aero/read-config)))

(defn try-connect
  ([conn-fn]
   (try-connect conn-fn (:bob/connection-retry-attempts config)))
  ([conn-fn n]
   (if (zero? n)
     (throw (ConnectException. "Cannot connect to system"))
     (let [res (f/try* (conn-fn))]
       (if (f/failed? res)
         (do
           (log/warnf "Connection failed with %s, retrying %d" (f/message res) n)
           (Thread/sleep ^Long (:bob/connection-retry-delay config))
           (recur conn-fn (dec n)))
         res)))))

(defn resource-resolver
  [_ file-path]
  (io/resource file-path))

(defmethod ig/init-key
  :bob/storage
  [_ {:keys [urls timeout max-history]}]
  (log/info "Connecting to DB")
  (try-connect
   #(store/setup {:conn (-> {:claxon/urls (str/split urls #",")}
                            (nats/connect)
                            (assoc :bob/timeout timeout))
                  :max-history max-history})))

(defmethod ig/halt-key!
  :bob/storage
  [_ conn]
  (log/info "Disconnecting DB")
  (store/close conn))

(defmethod ig/init-key
  :bob/queue
  [_ {:keys [url urls timeout conf node-id]}]
  (let [conn (try-connect
              #(comms/setup {:urls (or urls url)
                             :timeout timeout
                             :name (or node-id "bob")
                             :queues (:queues conf)
                             :ack-wait (:ack-wait conf)
                             :broadcast? false}))
        subscriptions (:subscriptions conf)]
    (log/info "Connected to NATS queue")
    (doseq [[queue subscriber] subscriptions]
      (log/infof "Subscribing to %s" queue)
      (let [queue-opts (get-in conf [:queues queue] {})
            sub-opts (merge (dissoc queue-opts :subjects :consumer)
                            (select-keys conf [:ack-wait :pull-timeout :filter :raw])
                            {:durable (or (:consumer queue-opts)
                                          (if (contains? queue-opts :durable)
                                            (:durable queue-opts)
                                            true))})]
        (comms/sub conn queue (subscriber conn) sub-opts)))
    {:conn conn :chan conn :conf conf}))

(defmethod ig/halt-key!
  :bob/queue
  [_ {:keys [conn conf]}]
  (log/info "Disconnecting Queue")
  (doseq [stream (:delete-streams conf)]
    (try
      (comms/delete-stream conn stream)
      (catch Throwable e
        (log/warn e (str "Could not delete queue stream " stream)))))
  (comms/close conn))

(defmethod ig/init-key
  :bob/stream
  [_ {:keys [url urls timeout name subject retention-days]}]
  (let [subject (or subject comms/default-broadcast-subject)
        name (or name comms/default-broadcast-stream)]
    (log/infof "Setting up NATS broadcast stream %s" name)
    (try-connect
     #(let [conn (comms/setup {:urls (or urls url)
                               :timeout timeout
                               :broadcast-stream name
                               :broadcast-subjects [subject]
                               :broadcast-subject subject
                               :retention-days retention-days})]
        {:producer conn
         :conn conn
         :name name
         :subject subject}))))

(defmethod ig/halt-key!
  :bob/stream
  [_ {:keys [conn]}]
  (log/info "Tearing down NATS broadcast stream")
  (comms/close conn))

(defmethod ig/init-key
  :bob/node-id
  [_ {:keys [node-type]}]
  (str node-type "-" (random-uuid)))

(defmethod aero/reader
  'ig/ref
  [_ _ value]
  (ig/ref value))

(comment
  (set! *warn-on-reflection* true))
