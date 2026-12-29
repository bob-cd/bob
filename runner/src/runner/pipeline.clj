; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns runner.pipeline
  (:require
   [babashka.http-client :as http]
   [clojure.spec.alpha :as spec]
   [clojure.tools.logging :as log]
   [common.capacity :as cp]
   [common.comms :as comms]
   [common.events :as ev]
   [common.schemas]
   [common.store :as store]
   [failjure.core :as f]
   [runner.artifact :as a]
   [runner.engine :as eng]
   [runner.resource :as r])
  (:import
   [java.time Instant]))

(defonce node-state
  (atom {:images-for-gc {}
         :runs {}}))

(defn save-log
  [logger-url run-id line]
  (http/put (str logger-url "/bob_logs/" run-id)
            {:body line}))

(defn log-event
  [logger-url run-id line]
  (save-log logger-url run-id (str "[bob] " line)))

(defn mark-image-for-gc
  [image run-id]
  (let [images (get-in @node-state [:images-for-gc run-id])
        new-images (if (some #{image} images)
                     images
                     (cons image images))] ; Should be collected in reverse due to dependency
    (swap! node-state
           update
           :images-for-gc
           assoc
           run-id
           (or new-images (list image)))))

(defn gc-images
  "garbage-collect images by run-id."
  [run-id]
  (log/debugf "Deleting all images for run %s" run-id)
  (run! eng/delete-image (get-in @node-state [:images-for-gc run-id]))
  (swap! node-state update :images-for-gc dissoc run-id))

(defn resourceful-step
  "Create a resource mounted image for a step if it needs it."
  [{:keys [database stream logger-url]}
   {:keys [group name image run-id]}
   step]
  (if-let [resource (:needs_resource step)]
    (f/try-all [_ (ev/emit (:producer stream)
                           {:type "Normal"
                            :reason "ResourceFetch"
                            :kind "Pipeline"
                            :message (str "Fetching resource for " run-id)})
                _ (log-event logger-url
                             run-id
                             (str "Fetching and mounting resource " resource))
                pipeline (store/kv-get database store/pipeline-bucket (str group ":" name))
                _ (when-not (spec/valid? :bob/pipeline pipeline)
                    (f/fail "Invalid pipeline: " pipeline))
                resource-info (->> pipeline
                                   :resources
                                   (filter #(= resource (:name %)))
                                   first)]
      (r/mounted-image-from database
                            resource-info
                            image)
      (f/when-failed [err] err))
    image))

(defn mount-needed?
  "Checks if the step needs a resource and if it needs to be mounted"
  [{:keys [mounted]} {:keys [:needs_resource]}]
  (and needs_resource (not (contains? mounted needs_resource))))

(defn clean-up-container
  [id run-id]
  (eng/delete-container id)
  (swap! node-state
         update-in
         [:runs run-id]
         dissoc
         :container-id))

(defn exec-step
  "Reducer function to excute a step from the previous build state.

  Build state:
  {:image current-image-id
   :mounted set-of-mounted-resources
   :run-id run-id
   :env env-vars
   :group pipeline-group
   :name pipeline-name}
  or a Failure shorting the reduce.

  Returns the final build state or a Failure."
  [{:keys [database stream logger-url] :as config}
   {:keys [image run-id env group name] :as build-state}
   step]
  (if (f/failed? build-state)
    (reduced build-state)
    (f/try-all [image (if (mount-needed? build-state step)
                        (resourceful-step config build-state step)
                        image)
                _ (mark-image-for-gc image run-id)
                id (eng/create-container image step env)
                ;; Globally note the current container id, useful for stopping/pausing
                _ (swap! node-state
                         update-in
                         [:runs run-id]
                         assoc
                         :container-id
                         id)
                _ (let [result (eng/start-container id #(save-log logger-url run-id %))]
                    (when (f/failed? result)
                      (log/debugf "Removing failed container %s" id)
                      (clean-up-container id run-id))
                    result)
                _ (when-let [artifact (:produces_artifact step)]
                    (log-event logger-url
                               run-id
                               (str "Uploading artifact " artifact))
                    (ev/emit (:producer stream)
                             {:type "Normal"
                              :reason "ArtifactUpload"
                              :kind "Pipeline"
                              :message (str "Uploading artifact for " run-id)})
                    (a/upload-artifact database
                                       group
                                       name
                                       run-id
                                       (:name artifact)
                                       id
                                       (str (get-in
                                             (eng/inspect-container id)
                                             [:Config :WorkingDir])
                                            "/"
                                            (:path artifact))
                                       (:store artifact)))
                image (eng/commit-container id)
                _ (mark-image-for-gc image run-id)
                _ (log/debugf "Removing successful container %s" id)
                _ (clean-up-container id run-id)]
      (merge build-state
             {:image image
              :mounted (if-let [resource (:needs_resource step)]
                         (conj (:mounted build-state) resource)
                         (:mounted build-state))})
      (f/when-failed [err]
        (log/errorf "Failed executing step %s with error %s"
                    step
                    (f/message err))
        err))))

(defn clean-up-run
  [run-id]
  (swap! node-state
         update
         :runs
         dissoc
         run-id))

(defn- get-pipeline
  [database group name]
  (f/try-all [pipeline (store/kv-get database store/pipeline-bucket (str group ":" name))
              _ (when-not pipeline
                  (f/fail (format "Unable to find pipeline %s/%s" group name)))
              _ (when-not (spec/valid? :bob/pipeline pipeline)
                  (f/fail (str "Invalid pipeline in DB: " pipeline)))]
    pipeline
    (f/when-failed [err] err)))

(defn- set-run-status
  [db run-id status time-key]
  (f/try-all [run (-> (store/kv-get db store/pipeline-run-bucket run-id)
                      (assoc :status status time-key (Instant/now)))
              _ (store/kv-put db store/pipeline-run-bucket run-id run)]
    :ok
    (f/when-failed [err] err)))

(defn- ack!
  [conn meta]
  (when (and conn meta (or (:ack meta) (:reply-to meta)))
    (if-let [ack-fn (:ack meta)]
      (ack-fn)
      (comms/ack conn meta))))

(defn- nack!
  ([conn meta]
   (nack! conn meta nil))
  ([conn meta opts]
   (when (and conn meta (or (:nack meta) (:reply-to meta)))
     (try
       (if-let [nack-fn (:nack meta)]
         (if opts
           (nack-fn opts)
           (nack-fn))
         (if opts
           (comms/nack conn meta opts)
           (comms/nack conn meta)))
       (catch Throwable e
         (log/warn e "Could not negatively acknowledge message"))))))

(defn- start*
  [{:keys [database stream logger-url] :as config} queue-chan group name run-id meta]
  (f/try-all [{:keys [image steps vars]} (get-pipeline database group name)
              _ (log/infof "Starting new run: %s" run-id)
              producer (:producer stream)
              _ (ev/emit producer {:type "Normal"
                                   :reason "StartPipelineRun"
                                   :kind "Pipeline"
                                   :message (format "Starting pipeline %s/%s with id %s" group name run-id)})
              _ (set-run-status database run-id :initializing :initiated-at)
              _ (ev/emit producer {:type "Normal"
                                   :reason "ImagePull"
                                   :kind "Pipeline"
                                   :message (format "Pulling image %s for %s" image run-id)})
              _ (eng/pull-image image)
              _ (set-run-status database run-id :initialized :initialized-at)
              _ (mark-image-for-gc image run-id)
              build-state {:image image
                           :mounted #{}
                           :run-id run-id
                           :env vars
                           :group group
                           :name name}
              _ (set-run-status database run-id :running :started-at)
              _ (ev/emit producer {:type "Normal"
                                   :reason "PipelineRunning"
                                   :kind "Pipeline"
                                   :message (str "Pipeline now running " run-id)})
              _ (reduce #(exec-step config %1 %2) build-state steps) ;; This is WHOLE of Bob!
              _ (gc-images run-id)
              _ (clean-up-run run-id)
              _ (set-run-status database run-id :passed :completed-at)
              _ (log/infof "Run successful %s" run-id)
              _ (log-event logger-url run-id "Run successful")
              _ (ev/emit producer {:type "Normal"
                                   :reason "PipelineSuccessful"
                                   :kind "Pipeline"
                                   :message (str "Pipeline successful " run-id)})
              _ (ack! queue-chan meta)]
    run-id
    (f/when-failed [err]
      (let [{:keys [status] :as run} (store/kv-get database store/pipeline-run-bucket run-id)
            error (f/message err)]
        (when (and (spec/valid? :bob.pipeline/run run)
                   (not= status :stopped))
          (log/infof "Marking run %s as failed with reason: %s"
                     run-id
                     error)
          (log-event logger-url run-id (str "Run failed: " error))
          (ev/emit (:producer stream)
                   {:type "Warning"
                    :reason "PipelineFailed"
                    :kind "Pipeline"
                    :message (format "Pipeline %s failed: %s" run-id error)})
          (set-run-status database run-id :failed :completed-at)))
      (gc-images run-id)
      (clean-up-run run-id)
      (ack! queue-chan meta)
      (f/fail run-id))))

(defn start
  "Attempts to asynchronously start a pipeline by group and name.

  Delays redelivery if there isn't any capacity on the current runner."
  [{:keys [database stream retry-delay] :as config}
   queue-chan
   {:keys [group name run-id logger] :as data}
   meta]
  (if-not (spec/valid? :bob.command.pipeline-start/data data)
    (do (log/error "Invalid pipeline start command: " data)
        (ack! queue-chan meta))
    (if (cp/has-capacity? (get-pipeline database group name))
      (let [{:keys [url]} (store/kv-get database store/logger-bucket logger)
            _ (when-not url
                (f/fail (str "Invalid logger: " logger)))
            run-ref (future (start* (assoc config :logger-url url) queue-chan group name run-id meta))]
        (swap! node-state
               update-in
               [:runs run-id]
               assoc
               :ref
               run-ref)
        run-ref)
      (let [msg (format "Rejected run %s due to insufficient capacity" run-id)]
        (nack! queue-chan meta {:delay-ms (or retry-delay 2000)})
        (log/warn msg)
        (ev/emit (:producer stream)
                 {:kind "Pipeline"
                  :type "Warning"
                  :reason "PipelineRunRejected"
                  :message msg})))))

(defn stop
  "Idempotently stops a pipeline by the run-id

  Sets the :status in Db to :stopped if pending or kills the container if present.
  This triggers a pipeline failure if running which is specially dealt with."
  [{:keys [database stream]} queue-chan {:keys [run-id] :as data} meta]
  (ack! queue-chan meta)
  (if-not (spec/valid? :bob.command.pipeline-stop/data data)
    (log/error "Invalid pipeline stop command: " data)
    (do
      (log/info "Stopping run" run-id)
      (ev/emit (:producer stream)
               {:type "Normal"
                :reason "PipelineStopping"
                :kind "Pipeline"
                :message (str "Stopping run " run-id)})
      (set-run-status database run-id :stopped :completed-at)
      (when-let [run (get-in @node-state [:runs run-id])]
        (when-let [container (:container-id run)]
          (eng/kill-container container)
          (eng/delete-container container)
          (gc-images run-id))
        (when-let [run (get-in @node-state [:runs run-id :ref])]
          (when-not (future-done? run)
            (future-cancel run)))))))

(comment
  (set! *warn-on-reflection* true)

  (reset! node-state
          {:images-for-gc {:run-id-1 (list "rabbitmq:3-alpine" "postgres:alpine")}
           :runs {}})

  (mark-image-for-gc "apline:latest" "r-1")

  (gc-images :run-id-1)

  (reset! node-state
          {:images-for-gc {}
           :runs {}})

  @node-state)
