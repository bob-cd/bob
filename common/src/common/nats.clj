; Copyright 2018- Rahul De
;
; Use of this source code is governed by an MIT-style
; license that can be found in the LICENSE file or at
; https://opensource.org/licenses/MIT.

(ns common.nats
  (:require
   [claxon.client :as nats]
   [clojure.data.json :as json]))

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

(defn as-bytes
  "Encodes maps and other EDN values as JSON; strings and byte arrays are sent raw."
  ^bytes [v]
  (cond
    (nil? v) (byte-array 0)
    (bytes? v) v
    (string? v) (.getBytes ^String v "UTF-8")
    :else (.getBytes ^String (json/write-str v) "UTF-8")))

(defn- parse-json
  [^bytes body]
  (when (and body (pos? (alength body)))
    (json/read-str (String. body "UTF-8") :key-fn keyword)))

(defn- frame-status
  [frame]
  (or (:status frame) (get-in frame [:headers :status])))

(defn- error-from-frame
  [frame]
  (when-let [status (frame-status frame)]
    (when (>= status 400)
      (ex-info (or (:description frame)
                   (get-in frame [:headers :description])
                   (str "NATS error status " status))
               {:status status
                :headers (get-in frame [:headers :headers])}))))

(defn request
  "Sends a request to `subject` and returns the raw reply frame or :timeout.

  Options:
  - :timeout  request timeout in ms, defaults to `default-timeout-ms`
  - :op       NATS operation, defaults to \"PUB\"
  - :headers  optional headers map for HPUB requests"
  ([conn subject body]
   (request conn subject body {}))
  ([conn subject body {:keys [timeout op headers] :or {op "PUB"}}]
   (let [inbox (str "_INBOX." (random-uuid))
         p (promise)
         on-frame (fn [frame _] (deliver p frame))
         h-msg (nats/add-handler conn on-frame {:op "MSG" :args {:sid inbox}})
         h-hmsg (nats/add-handler conn on-frame {:op "HMSG" :args {:sid inbox}})]
     (try
       (nats/invoke conn {:op "SUB" :args {:subject inbox :sid inbox}})
       (nats/invoke conn (cond-> {:op op
                                  :args {:subject subject :reply-to inbox}
                                  :payloads {:body body}}
                           headers (assoc-in [:payloads :headers] {:headers headers})))
       (deref p (or timeout default-timeout-ms) :timeout)
       (finally
         (nats/remove-handler conn h-msg)
         (nats/remove-handler conn h-hmsg)
         (try
           (nats/invoke conn {:op "UNSUB" :args {:sid inbox}})
           (catch Exception _ nil)))))))

(defn js-api
  "Makes a JetStream API request and returns the parsed response, throwing on errors."
  ([conn subject]
   (js-api conn subject nil))
  ([conn subject payload]
   (let [frame (request conn subject (as-bytes payload) {:timeout (:bob/timeout conn)})]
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
