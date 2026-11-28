(ns eca.modules.remote.sse
  "SSE connection management for the remote web control server.
   Each connected client gets a core.async channel with a dropping buffer.
   A writer thread per client reads from the channel and writes SSE-formatted
   text to the Ring async response."
  (:require
   [cheshire.core :as json]
   [clojure.core.async :as async]
   [eca.logger :as logger])
  (:import
   [java.io OutputStream]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[REMOTE-SSE]")
(def ^:private buffer-size 256)
(def ^:private heartbeat-interval-ms 15000)

(defn create-connections
  "Creates a new SSE connections atom (set of client maps)."
  []
  (atom #{}))

(defn ^:private write-sse! [^OutputStream os ^String data]
  (.write os (.getBytes data "UTF-8"))
  (.flush os))

(defn ^:private format-sse-event [{:keys [event data]}]
  (str "event: " event "\n"
       "data: " (json/generate-string data) "\n\n"))

(def ^:private heartbeat
  "Put on a client's channel to write an SSE comment, which finds out
   whether the client is still there."
  ::heartbeat)

(defn ^:private start-writer-loop!
  "Starts a thread that reads events from the client channel and writes
   SSE-formatted text to the output stream; the only writer of it. Removes
   the client once a write fails, whatever the failure. Closes done-ch when
   the loop terminates (so callers can block on it).
   Uses async/thread (not go-loop) because write-sse! performs blocking I/O."
  [connections* {:keys [ch os done-ch] :as client}]
  (async/thread
    (try
      (loop []
        (when-let [event (async/<!! ch)]
          (let [ok? (try
                      (write-sse! os (if (= heartbeat event) ":\n\n" (format-sse-event event)))
                      true
                      ;; Not only IOException: Jetty fails writes to a dead
                      ;; connection with other exceptions too, and a client
                      ;; kept after one holds a server thread for good.
                      (catch Exception e
                        (logger/debug logger-tag "SSE write failed, removing client:" (.getMessage e))
                        false))]
            (when ok?
              (recur)))))
      (finally
        (swap! connections* disj client)
        (async/close! ch)
        (when done-ch
          (async/close! done-ch))))))

(defn add-client!
  "Adds a new SSE client. Returns the client map with :ch, :os, and optional :done-ch keys.
   Starts a writer loop for the client.
   done-ch, if provided, is closed when the writer loop terminates."
  ([connections* os] (add-client! connections* os nil))
  ([connections* ^OutputStream os done-ch]
   (let [ch (async/chan (async/dropping-buffer buffer-size))
         client (cond-> {:ch ch :os os}
                  done-ch (assoc :done-ch done-ch))]
     (swap! connections* conj client)
     (start-writer-loop! connections* client)
     client)))

(defn remove-client!
  "Removes a client from the connections set and closes its channel."
  [connections* client]
  (swap! connections* disj client)
  (async/close! (:ch client)))

(defn broadcast!
  "Puts an event on all connected client channels.
   event-type is a string like \"chat:content-received\".
   data is the payload map."
  [connections* event-type data]
  (let [event {:event event-type :data data}]
    (doseq [{:keys [ch]} @connections*]
      (async/offer! ch event))))

(defn start-heartbeat!
  "Starts a background thread that sends SSE comment lines to all clients
   every 15 seconds, through each client's writer, so a client that went
   away is found and dropped. Returns a channel that can be closed to stop
   the loop."
  [connections*]
  (let [stop-ch (async/chan)]
    (async/thread
      (loop []
        (let [[_ port] (async/alts!! [stop-ch (async/timeout heartbeat-interval-ms)])]
          (when-not (= port stop-ch)
            ;; Writing here too, alongside the writers, could fail in ways
            ;; that ended this loop and left dead clients holding threads.
            (doseq [{:keys [ch]} @connections*]
              (async/offer! ch heartbeat))
            (recur)))))
    stop-ch))

(defn close-all!
  "Closes all client channels and clears the connections set."
  [connections*]
  (doseq [{:keys [ch]} @connections*]
    (async/close! ch))
  (reset! connections* #{}))
