; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns common.dispatch
  (:require
   [clojure.tools.logging :as log]
   [common.comms :as comms]))

(defn- discard!
  [conn meta]
  (try
    (when (and conn meta (or (:ack meta) (:reply-to meta)))
      (if-let [ack-fn (:ack meta)]
        (ack-fn)
        (comms/ack conn meta)))
    (catch Throwable e
      (log/warn e "Could not acknowledge message"))))

(defn queue-msg-subscriber
  "Returns a comms subscription handler for the given config and routes.

  Unroutable messages and handler errors are logged and discarded."
  [config routes conn]
  (fn [msg meta]
    (try
      (log/infof "payload %s, meta: %s" msg meta)
      (if-let [routed-fn (some-> msg :type routes)]
        (routed-fn config conn msg meta)
        (do
          (log/error (str "Could not route message: " msg))
          (discard! conn meta)))
      (catch Throwable err
        (log/errorf "Could not handle '%s': %s" msg (.getMessage err))
        (discard! conn meta)))))
