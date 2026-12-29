; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns common.events
  (:require
   [clojure.spec.alpha :as spec]
   [clojure.tools.logging :as log]
   [common.comms :as comms]
   [common.schemas])
  (:import
   [java.time Instant]))

(defn emit
  [producer event]
  (let [conn (or (:producer producer) producer)
        timestamped (assoc event :at (.toEpochMilli (Instant/now)))]
    (if-not (spec/valid? :bob.cluster/event timestamped)
      (log/errorf "Event didn't match expected shape, ignoring %s" timestamped)
      (try
        (comms/broadcast conn timestamped)
        (catch Throwable e
          (log/warn e (str "Could not send message to stream " timestamped)))))))

(comment
  (set! *warn-on-reflection* true))
