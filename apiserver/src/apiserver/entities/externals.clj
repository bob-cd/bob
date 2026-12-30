; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns apiserver.entities.externals
  (:require
   [clojure.tools.logging :as log]
   [common.events :as ev]
   [common.store :as store]))

(def as-id
  {"ResourceProvider" "resource-provider"
   "ArtifactStore" "artifact-store"
   "Logger" "logger"})

(defn create
  "Register with an unique name and an url supplied in a map."
  [db conn kind {:keys [name url]}]
  (log/infof "Creating %s at %s" kind url)
  (store/kv-put db (str "bob_" (as-id kind)) name {:url url :name name})
  (ev/emit conn
           {:type "Normal"
            :kind kind
            :reason (str kind "Create")
            :message (str kind " " name " created/updated")}))

(defn delete
  "Unregisters by its name supplied in a map."
  [db conn kind name]
  (log/infof "Deleting %s %s" kind name)
  (store/kv-del db (str "bob_" (as-id kind)) name)
  (ev/emit conn
           {:type "Normal"
            :kind kind
            :reason (str kind "Delete")
            :message (str kind " " name " deleted")}))
