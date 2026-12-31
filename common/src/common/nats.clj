; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns common.nats
  (:require
   [claxon.client :as nats]))

(def default-timeout-ms 5000)

(defn ping
  "Pings the NATS connection and waits for a PONG. Returns true or throws."
  ([conn]
   (ping conn default-timeout-ms))
  ([conn timeout-ms]
   (let [p (promise)
         hid (nats/add-handler conn (fn [_ _] (deliver p true)) {:op "PONG"})]
     (try
       (nats/invoke conn {:op "PING"})
       (when (= :timeout (deref p (or timeout-ms default-timeout-ms) :timeout))
         (throw (ex-info "NATS ping timed out" {})))
       true
       (finally
         (nats/remove-handler conn hid))))))
