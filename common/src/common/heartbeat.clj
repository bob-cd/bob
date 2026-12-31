; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns common.heartbeat
  (:require
   [clojure.tools.logging :as log]
   [common.store :as store]
   [failjure.core :as f])
  (:import
   [com.sun.management OperatingSystemMXBean] ;; TODO: Maybe something other than com.sun.*?
   [java.lang.management ManagementFactory]
   [java.util.concurrent Executors TimeUnit]))

(defn get-node-info
  [extras]
  (let [bean ^OperatingSystemMXBean (ManagementFactory/getOperatingSystemMXBean)]
    (merge {:cpu/count (Runtime/.availableProcessors (Runtime/getRuntime))
            :cpu/load (.getSystemCpuLoad bean)
            :mem/free (.getFreePhysicalMemorySize bean)
            :mem/total (.getTotalPhysicalMemorySize bean)}
           extras)))

(defn beat-it
  [db timeout node-id stale-cutoff-factor & {:as extra-data}]
  (f/try-all [now (System/currentTimeMillis)
              node-info {node-id (assoc (get-node-info extra-data) :last-seen now)}
              cluster (-> (store/kv-get db store/cluster-bucket "info")
                          (get :data {}))
              stale-cutoff (- now (* stale-cutoff-factor timeout))
              cleaned (into {}
                            (filter (fn [[_ info]]
                                      (>= (or (:last-seen info) 0) stale-cutoff)))
                            cluster)]
    (store/kv-put db store/cluster-bucket "info" {:data (merge cleaned node-info)})
    (f/when-failed [err]
      (log/errorf "Error sending heartbeat: %s" (f/message err)))))

(defn schedule
  [the-fn kind freq]
  (let [vfactory (.. (Thread/ofVirtual)
                     (name (str kind "-vthread-") 0)
                     (factory))
        guarded-fn (fn []
                     (try
                       (the-fn)
                       (catch Throwable t
                         (log/error t (format "Error in %s scheduled task" kind)))))]
    (.scheduleAtFixedRate (Executors/newSingleThreadScheduledExecutor vfactory)
                          guarded-fn
                          0
                          freq
                          TimeUnit/MILLISECONDS)))

(comment
  (set! *warn-on-reflection* true)

  (get-node-info {}))
