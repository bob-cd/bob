; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns common.dispatch
  (:require
   [clojure.tools.logging :as log]
   [common.comms :as comms]))

(defn- reject
  [conn payload meta]
  (try
    (comms/publish conn "bob.dlq" payload)
    (comms/ack conn meta)
    (catch Throwable e
      (log/error e "Could not send message to DLQ")
      (try
        (comms/nack conn meta)
        (catch Throwable _ nil)))))

(defn queue-msg-subscriber
  "Returns a comms subscription handler for the given config and routes."
  [config routes conn]
  (fn [msg meta]
    (try
      (log/infof "payload %s, meta: %s" msg meta)
      (if-let [routed-fn (some-> msg :type routes)]
        (routed-fn config conn msg meta)
        (do
          (log/error (str "Could not route message: " msg))
          (reject conn msg meta)))
      (catch Throwable err
        (log/errorf "Could not handle '%s': %s" msg (.getMessage err))
        (reject conn msg meta)))))

(comment
  (set! *warn-on-reflection* true))
