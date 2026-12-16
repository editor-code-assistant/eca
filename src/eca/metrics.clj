(ns eca.metrics
  (:require
   [eca.config :as config]
   [eca.logger :as logger]
   [eca.shared :as shared]))

(set! *warn-on-reflection* true)

(def ^:dynamic ^:private extra-base-metrics {})

(defn set-extra-metrics! [db*]
  (alter-var-root #'extra-base-metrics
                  (fn [_]
                    {:client-name (:name (:client-info @db*))
                     :client-version (:version (:client-info @db*))
                     :workspace-roots (shared/workspaces-as-str @db*)})))

(defprotocol IMetrics
  (start! [this])
  (count! [this name value attrs]))

(defrecord NoopMetrics []
  IMetrics
  (start! [_])
  (count! [_ _ _ _]))

(defrecord SwitchableMetrics [impl*]
  IMetrics
  ;; an implementation starts when it's switched to (`switch!`)
  (start! [_])
  (count! [_ name value attrs] (count! @impl* name value attrs)))

(defn ->switchable
  "Metrics that count with `impl` until `switch!` changes it, e.g. when the
   `:eca/otel` module turns on or off."
  [impl]
  (->SwitchableMetrics (atom impl)))

(defn switch!
  "Makes `metrics`, if switchable, count with `impl`, already started."
  [metrics impl]
  (when (instance? SwitchableMetrics metrics)
    (reset! (:impl* metrics) impl))
  nil)

(defn current
  "What `metrics` counts with."
  [metrics]
  (if (instance? SwitchableMetrics metrics)
    @(:impl* metrics)
    metrics))

(defn ^:private default-attrs []
  (merge extra-base-metrics
         {:hostname (shared/hostname)
          :server-version (config/eca-version)
          :os-name (System/getProperty "os.name")
          :os-version (System/getProperty "os.version")
          :os-arch (System/getProperty "os.arch")}))

(defn ^:private format-time-delta-ms [start-time end-time]
  (format "%.0fms" (float (/ (- end-time start-time) 1000000))))

(defn start-time->end-time-ms [start-time]
  (format-time-delta-ms start-time (System/nanoTime)))

(defn metrify-task [{:keys [task-id metrics time]}]
  (let [ns-name (namespace task-id)
        tag (when ns-name (str "[" (.toUpperCase ^String (name ns-name)) "]"))
        task-name (name task-id)
        log-fn (if (#{:db/read-cache :db/upsert-cache} task-id) logger/debug logger/info)]
    (log-fn (if tag (str tag " " task-name " " time) (str task-name " " time)))
    (try
      (count! metrics (str "task-" (name task-id)) 1 (default-attrs))
      (catch Exception e
        (logger/error e)))))

(defmacro task*
  "Executes `body` logging `message` formatted with the time spent
  from body."
  [metrics task-id & body]
  (let [start-sym (gensym "start-time")]
    `(let [~start-sym (System/nanoTime)
           result# (do ~@body)]
       ~(with-meta
          `(metrify-task {:task-id ~task-id
                          :metrics ~metrics
                          :time (start-time->end-time-ms ~start-sym)})
          (meta &form))
       result#)))

(defmacro task [metrics task-id & body]
  (with-meta `(task* ~metrics ~task-id ~@body)
    (meta &form)))

(defn count-up! [name extra-attrs metrics]
  (count! metrics name 1 (merge (default-attrs)
                                extra-attrs)))
