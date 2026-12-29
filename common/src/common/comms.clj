; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns common.comms
  "A small messaging abstraction over NATS, backed by claxon.

  It covers the two communication patterns Bob needs:
  - durable work queues backed by JetStream workqueue streams + pull consumers
  - replayable fan-out/broadcast streams backed by JetStream limit streams

  All public functions take the conn returned by `setup`."
  (:refer-clojure :exclude [send])
  (:require
   [claxon.client :as nats]
   [clojure.data.json :as json]
   [clojure.string :as str]
   [clojure.tools.logging :as log]))

(def default-timeout-ms 5000)

(def default-ack-wait-ms
  "Default time in ms before an unacked queued message is redelivered."
  (* 30 60 1000))

(def default-retention-days 7)

(def default-broadcast-stream "bob_broadcast")

(def default-broadcast-subject "bob.events")

(def default-container-jobs-queue "bob_container_jobs")

(def control-subject-prefix "bob.control")

(defn control-subject
  "Returns the core NATS control subject for `node-id`."
  [node-id]
  (str control-subject-prefix "." node-id))

(defn- nats-name
  "NATS stream/consumer names only allow alphanumerics, dashes and underscores."
  [s]
  (str/replace (str s) #"[^a-zA-Z0-9_-]" "_"))

(defn- as-bytes
  ^bytes [v]
  (cond
    (nil? v) (byte-array 0)
    (bytes? v) v
    (string? v) (.getBytes ^String v "UTF-8")
    :else (.getBytes ^String (json/write-str v) "UTF-8")))

(defn- decode
  [^bytes body raw?]
  (let [s (if body (String. body "UTF-8") "")]
    (if raw?
      s
      (try
        (json/read-str s :key-fn keyword)
        (catch Exception _
          s)))))

(defn- parse-json
  [^bytes body]
  (when (and body (pos? (alength body)))
    (json/read-str (String. body "UTF-8") :key-fn keyword)))

(defn- frame-status
  [frame]
  (or (:status frame) (get-in frame [:headers :status])))

(defn- http-error?
  [frame]
  (when-let [status (frame-status frame)]
    (>= status 400)))

(defn- error-from-frame
  [frame]
  (when-let [status (frame-status frame)]
    (when (>= status 400)
      (ex-info (or (:description frame)
                   (get-in frame [:headers :description])
                   (str "NATS error status " status))
               {:status status
                :headers (get-in frame [:headers :headers])}))))

(defn- rpc
  "Sends a request to `subject` and returns the raw reply frame or :timeout."
  [conn subject body timeout-ms]
  (let [inbox (str "_INBOX." (random-uuid))
        p (promise)
        on-frame (fn [frame _] (deliver p frame))
        h-msg (nats/add-handler conn on-frame {:op "MSG" :args {:sid inbox}})
        h-hmsg (nats/add-handler conn on-frame {:op "HMSG" :args {:sid inbox}})]
    (try
      (nats/invoke conn {:op "SUB" :args {:subject inbox :sid inbox}})
      (nats/invoke conn {:op "PUB"
                         :args {:subject subject :reply-to inbox}
                         :payloads {:body body}})
      (deref p timeout-ms :timeout)
      (finally
        (nats/remove-handler conn h-msg)
        (nats/remove-handler conn h-hmsg)
        (try
          (nats/invoke conn {:op "UNSUB" :args {:sid inbox}})
          (catch Exception _ nil))))))

(defn- api
  "Makes a JetStream API request and returns the parsed response, throwing on errors."
  ([conn subject]
   (api conn subject nil))
  ([conn subject payload]
   (let [body (as-bytes payload)
         frame (rpc conn subject body (::timeout conn))]
     (when (= :timeout frame)
       (throw (ex-info "JetStream API request timed out"
                       {:subject subject
                        :payload payload})))
     (when-let [err (error-from-frame frame)]
       (throw err))
     (let [parsed (parse-json (:body frame))]
       (when-let [err (:error parsed)]
         (throw (ex-info (or (:description err) "JetStream API error")
                         {:error err
                          :code (:code err)
                          :subject subject})))
       (or parsed {})))))

(defn- put-ack
  "Publishes a payload to a JetStream subject and waits for the PubAck."
  [conn subject payload]
  (let [frame (rpc conn subject (as-bytes payload) (::timeout conn))]
    (when (= :timeout frame)
      (throw (ex-info "Timed out waiting for publish acknowledgement"
                      {:subject subject})))
    (when-let [err (error-from-frame frame)]
      (throw err))
    (let [parsed (parse-json (:body frame))]
      (when-let [err (:error parsed)]
        (throw (ex-info (or (:description err) "Publish failed")
                        {:error err
                         :subject subject})))
      (or parsed {}))))

(defn publish
  "Publishes `payload` to a JetStream-backed `subject` and waits for the PubAck.

  Maps and other EDN values are JSON encoded; strings and byte arrays are sent raw."
  [conn subject payload]
  (put-ack conn subject payload))

(defn send
  "Publishes `payload` to `subject` over core NATS without JetStream acknowledgement.

  Maps and other EDN values are JSON encoded; strings and byte arrays are sent raw."
  [conn subject payload]
  (nats/invoke conn {:op "PUB"
                     :args {:subject subject}
                     :payloads {:body (as-bytes payload)}})
  nil)

(defn broadcast
  "Publishes an event to the broadcast stream for fan-out and replay.

  With two args publishes to the configured default broadcast subject."
  ([conn msg]
   (broadcast conn (::broadcast-subject conn) msg))
  ([conn subject msg]
   (put-ack conn subject msg)))

(defn- stream-for-subject
  [conn subject]
  (let [resp (api conn "$JS.API.STREAM.NAMES" {"subject" subject})
        stream (first (:streams resp))]
    (when-not stream
      (throw (ex-info (str "No JetStream stream found for subject " subject)
                      {:subject subject})))
    stream))

(defn- ensure-stream!
  [conn stream config]
  (let [stream (nats-name stream)]
    (api conn (str "$JS.API.STREAM.CREATE." stream)
         (merge {"name" stream
                 "storage" "file"}
                config))
    stream))

(defn stream-info
  "Returns the JetStream info map for `stream`, including its `:state`."
  [conn stream]
  (api conn (str "$JS.API.STREAM.INFO." (nats-name stream))))

(defn stream-names
  "Returns names of JetStream streams matching `subject`."
  [conn subject]
  (:streams (api conn "$JS.API.STREAM.NAMES" {"subject" subject})))

(defn- ensure-consumer!
  [conn stream consumer config]
  (let [stream (nats-name stream)
        consumer (nats-name consumer)]
    (api conn (str "$JS.API.CONSUMER.CREATE." stream "." consumer)
         {"stream_name" stream
          "config" (merge {"durable_name" consumer
                           "ack_policy" "explicit"}
                          config)})
    consumer))

(defn- normalize-queues
  [queues]
  (cond
    (map? queues) queues
    (sequential? queues) (into {} (map (fn [q] [q {}]) queues))
    :else {}))

(defn- default-consumer-name
  [stream]
  (str (nats-name stream) "_consumers"))

(defn- setup-queue!
  [conn queue opts ack-wait-ms]
  (let [subjects (vec (or (:subjects opts)
                          [(str queue) (str queue ".>")]))
        stream (ensure-stream! conn
                               queue
                               (cond-> {"subjects" subjects
                                        "retention" "workqueue"}
                                 (:max-age opts) (assoc "max_age" (:max-age opts))))
        consumer (or (:consumer opts) (default-consumer-name stream))
        ack-wait (or (:ack-wait opts) ack-wait-ms)
        filter (when (not= (str queue) stream) (str queue))]
    (ensure-consumer! conn
                      stream
                      consumer
                      (cond-> {}
                        filter (assoc "filter_subject" filter)
                        ack-wait (assoc "ack_wait" (* ack-wait 1000000))))
    stream))

(defn- setup-broadcast!
  [conn {:keys [broadcast-stream broadcast-subjects retention-days]}]
  (let [subjects (or (seq broadcast-subjects) [default-broadcast-subject])
        stream (or broadcast-stream default-broadcast-stream)
        max-age-ns (* (or retention-days default-retention-days)
                      24 60 60 1000 1000000)]
    (ensure-stream! conn
                    stream
                    {"subjects" (vec subjects)
                     "retention" "limits"
                     "discard" "old"
                     "max_age" max-age-ns})))

(defn- connect-opts
  [{:keys [urls timeout name verify-tls ca-certs ssl-context]}]
  (let [urls (cond
               (string? urls) (mapv str/trim (str/split urls #","))
               (seq urls) (vec urls)
               :else ["nats://localhost:4222"])]
    (cond-> {:claxon/urls urls
             :claxon/timeout-ms (or timeout default-timeout-ms)
             :name (or name "bob")}
      (some? verify-tls) (assoc :claxon/verify-tls verify-tls)
      (some? ca-certs) (assoc :claxon/ca-certs ca-certs)
      (some? ssl-context) (assoc :claxon/ssl-context ssl-context))))

(defn setup
  "Connects to NATS and ensures all the configured streams and consumers exist.

  Options:
  - :urls               NATS URL(s), a vector or comma separated string
  - :timeout            request timeout in ms, defaults to 5000
  - :name               client name, defaults to \"bob\"
  - :queues             queue names (coll) or name -> opts map. Each queue gets a
                        workqueue stream with subjects [queue queue.>] and a durable
                        consumer <stream>_consumers.
                        opts: :subjects, :consumer, :ack-wait (ms), :max-age (ns)
  - :ack-wait           default ack wait in ms for queue consumers
  - :broadcast?         whether to set up the broadcast stream, defaults to true
  - :broadcast-stream   name of the broadcast stream, defaults to \"bob_broadcast\"
  - :broadcast-subjects subject patterns stored in the broadcast stream
  - :broadcast-subject  subject used by 2-arity `broadcast`, defaults to \"bob.events\"
  - :retention-days     retention for broadcast messages in days, defaults to 7
  - :verify-tls, :ca-certs, :ssl-context TLS options forwarded to claxon"
  [{:keys [urls timeout ack-wait broadcast? broadcast-subject broadcast-subjects]
    :or {broadcast? true}
    :as opts}]
  (let [conn (nats/connect (connect-opts opts))
        conn (assoc conn
                    ::timeout (or timeout default-timeout-ms)
                    ::ack-wait (or ack-wait default-ack-wait-ms)
                    ::broadcast-stream (or (:broadcast-stream opts)
                                           default-broadcast-stream)
                    ::broadcast-subject (or broadcast-subject
                                            (when-let [s (first broadcast-subjects)]
                                              (when-not (re-find #"[*>]" s)
                                                s))
                                            default-broadcast-subject)
                    ::subs (atom {}))]
    (try
      (doseq [[queue queue-opts] (normalize-queues (:queues opts))]
        (setup-queue! conn queue queue-opts (::ack-wait conn)))
      (when broadcast?
        (setup-broadcast! conn opts))
      conn
      (catch Throwable t
        (try
          (nats/close conn)
          (catch Exception _ nil))
        (throw t)))))

(defn ping
  "Pings the NATS connection and waits for a PONG. Returns true or throws."
  [conn]
  (let [p (promise)
        hid (nats/add-handler conn (fn [_ _] (deliver p true)) {:op "PONG"})]
    (try
      (nats/invoke conn {:op "PING"})
      (when (= :timeout (deref p (::timeout conn) :timeout))
        (throw (ex-info "NATS ping timed out" {})))
      true
      (finally
        (nats/remove-handler conn hid)))))

(defn- ack-subject
  [meta]
  (if (map? meta)
    (:reply-to meta)
    meta))

(defn ack
  "Acknowledges a JetStream message given its meta map or ack subject."
  [conn meta]
  (let [reply-to (ack-subject meta)]
    (when reply-to
      (nats/invoke conn {:op "PUB"
                         :args {:subject reply-to}
                         :payloads {:body ""}}))
    meta))

(defn nack
  "Negatively acknowledges a JetStream message so it gets redelivered.

  With opts `{:delay-ms n}` asks NATS to wait `n` milliseconds before redelivery."
  ([conn meta]
   (nack conn meta nil))
  ([conn meta {:keys [delay-ms]}]
   (let [reply-to (ack-subject meta)
         body (if delay-ms
                (str "-NAK " (json/write-str {:delay (* delay-ms 1000000)}))
                "-NAK")]
     (when reply-to
       (nats/invoke conn {:op "PUB"
                          :args {:subject reply-to}
                          :payloads {:body body}}))
     meta)))

(defn- message-meta
  [conn frame extras]
  (let [reply-to (get-in frame [:args :reply-to])]
    (merge {:subject (get-in frame [:args :subject])
            :reply-to reply-to
            :headers (get-in frame [:headers :headers])}
           extras
           (when reply-to
             {:ack #(ack conn reply-to)
              :nack (fn
                      ([] (nack conn reply-to))
                      ([opts] (nack conn reply-to opts)))}))))

(defn- invoke-queued-handler
  [conn handler frame {:keys [raw] :as extras}]
  (let [meta (message-meta conn frame extras)
        data (decode (:body frame) raw)]
    (future
      (try
        (handler data meta)
        (catch Throwable e
          (log/error e "Error handling queued message")
          (try
            (nack conn meta)
            (catch Exception _ nil)))))))

(defn- safe-unsub!
  [conn sid]
  (try
    (nats/invoke conn {:op "UNSUB" :args {:sid sid}})
    (catch Exception _ nil)))

(defn- subscribe-pull!
  [conn subject handler {:keys [stream durable ack-wait filter pull-timeout raw]}]
  (let [stream (nats-name (or stream (stream-for-subject conn subject)))
        durable (cond
                  (true? durable) (default-consumer-name stream)
                  (string? durable) (nats-name durable)
                  :else durable)]
    (when-not durable
      (throw (ex-info "Durable consumer name is required for pull subscriptions"
                      {:subject subject :stream stream})))
    (let [ack-wait (or ack-wait (::ack-wait conn))
          filter (or filter (when (not= subject stream) subject))]
      (ensure-consumer! conn
                        stream
                        durable
                        (cond-> {}
                          ack-wait (assoc "ack_wait" (* ack-wait 1000000))
                          filter (assoc "filter_subject" filter)))
      (let [sid (str "_INBOX." (random-uuid))
            next-subject (str "$JS.API.CONSUMER.MSG.NEXT." stream "." durable)
            stopped (atom false)
            pending (atom nil)
            on-frame (fn [frame _] (when-let [p @pending] (deliver p frame)))
            h-msg (nats/add-handler conn on-frame {:op "MSG" :args {:sid sid}})
            h-hmsg (nats/add-handler conn on-frame {:op "HMSG" :args {:sid sid}})
            pull-timeout-ms (or pull-timeout (::timeout conn))]
        (nats/invoke conn {:op "SUB" :args {:subject sid :sid sid}})
        (let [worker (future
                       (try
                         (loop []
                           (when-not @stopped
                             (let [p (promise)
                                   _ (reset! pending p)
                                   expires-ns (* pull-timeout-ms 1000000)
                                   request (json/write-str {"batch" 1
                                                            "expires" expires-ns})]
                               (nats/invoke conn
                                            {:op "PUB"
                                             :args {:subject next-subject
                                                    :reply-to sid}
                                             :payloads {:body request}})
                               (let [frame (deref p (+ pull-timeout-ms 1000) :timeout)]
                                 (cond
                                   @stopped nil
                                   (= :timeout frame) (recur)
                                   (http-error? frame) (recur)
                                   (get-in frame [:args :reply-to])
                                   (do
                                     (invoke-queued-handler conn
                                                            handler
                                                            frame
                                                            {:stream stream
                                                             :consumer durable
                                                             :subject subject
                                                             :filter filter
                                                             :raw raw})
                                     (recur))
                                   :else (recur))))))
                         (catch InterruptedException _ nil)
                         (catch Throwable e
                           (when-not @stopped
                             (log/error e "Error in pull consumer loop")))))]
          {:type :pull
           :sid sid
           :handlers [h-msg h-hmsg]
           :stopped stopped
           :worker worker
           :stream stream
           :consumer durable})))))

(defn- subscribe-push!
  [conn subject handler {:keys [stream deliver-policy raw]}]
  (let [stream (nats-name (or stream (stream-for-subject conn subject)))
        sid (str "_INBOX." (random-uuid))
        policy (cond
                 (keyword? deliver-policy) (str/replace (name deliver-policy) "-" "_")
                 (string? deliver-policy) deliver-policy
                 :else "all")
        invoke-handler (fn [frame _conn]
                         (try
                           (handler (decode (:body frame) raw)
                                    (message-meta conn frame {:stream stream :subject subject}))
                           (catch Throwable e
                             (log/error e "Error handling broadcast message"))))
        h-msg (nats/add-handler conn invoke-handler {:op "MSG" :args {:sid sid}})
        h-hmsg (nats/add-handler conn invoke-handler {:op "HMSG" :args {:sid sid}})]
    (nats/invoke conn {:op "SUB" :args {:subject sid :sid sid}})
    (try
      (let [resp (api conn
                      (str "$JS.API.CONSUMER.CREATE." stream)
                      {"stream_name" stream
                       "config" {"deliver_subject" sid
                                 "deliver_policy" policy
                                 "ack_policy" "none"
                                 "replay_policy" "instant"
                                 "filter_subject" subject}})]
        {:type :push
         :sid sid
         :handlers [h-msg h-hmsg]
         :stream stream
         :consumer (:name resp)})
      (catch Throwable t
        (run! #(nats/remove-handler conn %) [h-msg h-hmsg])
        (safe-unsub! conn sid)
        (throw t)))))

(defn- subscribe-core!
  [conn subject handler {:keys [group raw]}]
  (let [sid (str "_INBOX." (random-uuid))
        invoke-handler (fn [frame _conn]
                         (try
                           (handler (decode (:body frame) raw)
                                    (message-meta conn frame {}))
                           (catch Throwable e
                             (log/error e "Error handling message"))))
        h-msg (nats/add-handler conn invoke-handler {:op "MSG" :args {:sid sid}})
        h-hmsg (nats/add-handler conn invoke-handler {:op "HMSG" :args {:sid sid}})]
    (nats/invoke conn
                 {:op "SUB"
                  :args (cond-> {:subject subject :sid sid}
                          group (assoc :queue-group group))})
    {:type :core
     :sid sid
     :handlers [h-msg h-hmsg]}))

(defn sub
  "Subscribes to messages on `subject`.

  The handler is called as (handler data meta). `data` is the JSON decoded payload
  (or the raw string if it isn't JSON). For durable/pull subscriptions, meta has
  `:ack` and `:nack` functions plus `:reply-to`; the handler is responsible for
  acking or nacking the message. For other subscriptions no ack is required.

  Options:
  - :durable        durable pull consumer name (or true for <stream>_consumers).
                    Uses a JetStream workqueue/stream and runs a background pull loop.
  - :stream         JetStream stream name; looked up from the subject if omitted
  - :filter         filter subject for the pull consumer
  - :ack-wait       ack wait in ms for the pull consumer
  - :pull-timeout   long-poll expiry in ms for pulls
  - :raw            when true pass the raw string payload instead of decoded JSON
  - :group          core NATS queue group (for non-durable, non-stream subscriptions)
  - :deliver-policy replay policy for ephemeral broadcast subscriptions
                    (:all, :new, :last etc), defaults to :all when :stream is given
                    without :durable

  If :durable is given, a durable pull subscription is created. Else if :stream or
  :deliver-policy is given, an ephemeral replayable push subscription is created.
  Else a core NATS subscription (optionally in a queue group) is created.

  Returns an id to pass to `unsub`."
  [conn subject handler {:keys [durable stream deliver-policy] :as opts}]
  (let [id (str "sub-" (random-uuid))
        subscription (cond
                       durable (subscribe-pull! conn subject handler opts)
                       (or stream deliver-policy) (subscribe-push! conn subject handler opts)
                       :else (subscribe-core! conn subject handler opts))]
    (swap! (::subs conn) assoc id subscription)
    id))

(defn unsub
  "Cancels a subscription returned by `sub`."
  [conn id]
  (let [subs (::subs conn)
        subscription (get @subs id)]
    (when subscription
      (swap! subs dissoc id)
      (case (:type subscription)
        :pull (do
                (reset! (:stopped subscription) true)
                (future-cancel (:worker subscription))
                (run! #(nats/remove-handler conn %) (:handlers subscription))
                (safe-unsub! conn (:sid subscription)))
        (:core :push) (do
                        (run! #(nats/remove-handler conn %) (:handlers subscription))
                        (safe-unsub! conn (:sid subscription))
                        (when (and (= :push (:type subscription))
                                   (:consumer subscription))
                          (try
                            (api conn
                                 (str "$JS.API.CONSUMER.DELETE."
                                      (:stream subscription)
                                      "."
                                      (:consumer subscription)))
                            (catch Exception _ nil))))))
    nil))

(defn close
  "Cancels all active subscriptions and closes the NATS connection."
  [conn]
  (doseq [id (keys @(::subs conn))]
    (try
      (unsub conn id)
      (catch Exception _ nil)))
  (nats/close conn))

(comment
  (def conn (setup {:urls ["nats://localhost:4222"]
                    :queues [default-container-jobs-queue]}))

  (ping conn)

  (def sub-id (sub conn default-container-jobs-queue
                   (fn [msg meta]
                     (println "got:" msg)
                     (ack conn meta))
                   {:durable true}))

  (publish conn default-container-jobs-queue {:hello "world"})

  (unsub conn sub-id)

  (close conn))
