(ns eca.modules.remote.push-store
  "Persists push subscriptions and the server VAPID identity under
   `<global-cache>/push/`, and dispatches sends per transport via the
   `send-push!` multimethod (:web-push today, :apns intended next)."
  (:require
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [eca.cache :as cache]
   [eca.db.io :as db.io]
   [eca.logger :as logger]
   [eca.modules.remote.push :as m.remote.push]
   [eca.shared :as shared])
  (:import
   [java.io File]
   [java.nio.file FileAlreadyExistsException Files LinkOption Path]
   [java.nio.file.attribute FileAttribute PosixFilePermission PosixFilePermissions]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[REMOTE-PUSH]")

(def ^:private default-vapid-sub
  "Default VAPID `sub` contact claim; operators can edit vapid-keys.json."
  "https://eca.dev")

;;;; Files

(defn push-dir ^File []
  (io/file (cache/global-dir) "push"))

(defn vapid-file ^File []
  (io/file (push-dir) "vapid-keys.json"))

(defn subscriptions-file ^File []
  (io/file (push-dir) "subscriptions.json"))

(defn ^:private posix?
  "Whether the file system of `path` has POSIX permissions."
  [^Path path]
  (contains? (.supportedFileAttributeViews (.getFileSystem path)) "posix"))

(defn ^:private lock-file
  "The store's lock file, created empty and owner-only if missing."
  ^File []
  (let [f (io/file (push-dir) "store.lock")
        path (.toPath f)]
    (when-not (.exists f)
      (io/make-parents f)
      (try
        (Files/createFile path (if (posix? path)
                                 (into-array FileAttribute [(PosixFilePermissions/asFileAttribute
                                                             (PosixFilePermissions/fromString "rw-------"))])
                                 (make-array FileAttribute 0)))
        (catch FileAlreadyExistsException _ nil)))
    f))

(defn ^:private with-store-lock
  "Runs `f` holding the store's lock: a JVM monitor and an OS file lock, so
   neither threads nor other ECA processes sharing the cache dir interleave
   their read-modify-writes of the store's files. Not reentrant: `f` must not
   take it again."
  [f]
  (db.io/with-os-file-lock-fn (lock-file) f))

(def ^:private owner-only-permissions
  #{PosixFilePermission/OWNER_READ PosixFilePermission/OWNER_WRITE})

(defn ^:private restrict-to-owner!
  "Makes `f` readable and writable by its owner only when, on POSIX, others
   may access it, e.g. when an older ECA wrote it or a user copied it in: it
   holds the VAPID private key or the subscriptions' keys."
  [^File f]
  (let [path (.toPath f)]
    (when (posix? path)
      (try
        (let [perms (Files/getPosixFilePermissions path (into-array LinkOption []))]
          (when (some (complement owner-only-permissions) perms)
            (Files/setPosixFilePermissions path (PosixFilePermissions/fromString "rw-------"))
            (logger/warn logger-tag "Restricted" (str f) "to its owner, others could read it")))
        (catch Exception e
          (logger/warn logger-tag "Could not check the permissions of" (str f) "-" (.getMessage e)))))))

(defn ^:private read-json-file
  "Parses `f`, nil when it doesn't exist. Throws when it doesn't parse."
  [^File f]
  (when (.exists f)
    (restrict-to-owner! f)
    (json/parse-string (slurp f) true)))

(defn ^:private write-json-file!
  "Writes `data` to `f` through a temp file moved over it, as the db cache is
   written: the file is never half-written, and it's readable only by its
   owner (the temp file's permissions), as it holds the VAPID private key or
   the subscriptions' keys."
  [^File f data]
  (io/make-parents f)
  (let [tmp (.toFile (Files/createTempFile (.toPath (.getParentFile f)) (str (.getName f) ".") ".tmp"
                                           (make-array FileAttribute 0)))]
    (try
      (spit tmp (json/generate-string data {:pretty true}))
      (db.io/atomic-move! tmp f)
      (finally
        (when (.exists tmp) (.delete tmp))))))

(defn ^:private origin-for-log
  "The origin of `endpoint` to log, never throwing on a malformed one."
  [endpoint]
  (try
    (m.remote.push/endpoint-origin endpoint)
    (catch Exception _ "<invalid endpoint>")))

;;;; VAPID identity

(defn ^:private read-vapid-keys
  "The stored VAPID identity, nil when there's no file yet. Throws when the
   file exists but holds no keypair (unparseable, empty, `null`...):
   replacing it would silently break every existing subscription, so the
   user must fix or delete it."
  []
  (when (.exists (vapid-file))
    (let [keys (try
                 (read-json-file (vapid-file))
                 (catch Exception e
                   (logger/error logger-tag "Can't parse" (str (vapid-file)) "-" (.getMessage e))
                   (throw (ex-info "Unreadable VAPID keys" {:file (str (vapid-file))} e))))]
      (when-not (and (map? keys) (string? (:public-key keys)) (string? (:private-key keys)))
        (logger/error logger-tag "No VAPID keypair in" (str (vapid-file)) "- fix or delete it")
        (throw (ex-info "Invalid VAPID keys" {:file (str (vapid-file))})))
      keys)))

(defn vapid-keys!
  "Returns the persisted VAPID identity {:public-key :private-key :sub},
   creating and persisting a fresh one on first use. Throws when the stored
   one can't be read, instead of replacing it (see `read-vapid-keys`)."
  []
  (or (read-vapid-keys)
      (with-store-lock
        (fn []
          ;; another thread or process may have created it meanwhile
          (or (read-vapid-keys)
              (let [keys (assoc (m.remote.push/gen-vapid-keys) :sub default-vapid-sub)]
                (write-json-file! (vapid-file) keys)
                (logger/info logger-tag "Generated new VAPID keypair")
                keys))))))

;;;; Subscriptions

(defn ^:private read-subscriptions
  "The stored subscriptions as written, [] when there are none or the file
   doesn't parse (its subscriptions are lost: their devices subscribe again)."
  []
  (let [subs (try
               (read-json-file (subscriptions-file))
               (catch Exception e
                 (logger/warn logger-tag "Ignoring unreadable" (str (subscriptions-file)) "-" (.getMessage e))
                 nil))]
    (if (sequential? subs) (vec subs) [])))

(defn subscriptions
  "All stored push subscriptions, `:transport` normalized to a keyword."
  []
  (mapv #(update % :transport (fn [t] (keyword (or t "web-push"))))
        (read-subscriptions)))

(def default-kinds
  "Push kinds a subscription without prefs is seeded with, unless the config
   sets `remote.push.kinds`."
  ["finished" "approval" "question"])

(defn kind-enabled?
  "Whether `subscription` wants pushes of `kind` (a string).
   Subscriptions without `:prefs` `:kinds` receive every kind; an explicitly
   empty list receives none."
  [subscription kind]
  (let [kinds (get-in subscription [:prefs :kinds])]
    (or (nil? kinds)
        (contains? (set kinds) kind))))

(defn add-subscription!
  "Adds (or replaces, keyed by :endpoint) a push subscription."
  [{:keys [endpoint] :as subscription}]
  (let [subscription (update subscription :transport #(name (or % "web-push")))]
    (with-store-lock
      (fn []
        (let [others (remove #(= endpoint (:endpoint %)) (read-subscriptions))]
          (write-json-file! (subscriptions-file) (conj (vec others) subscription)))))
    (logger/debug logger-tag "Subscription added for" (origin-for-log endpoint))))

(defn ^:private remove-subscriptions!
  "Removes the subscriptions with the given endpoints. Returns how many."
  [endpoints]
  (let [endpoints (set endpoints)]
    (with-store-lock
      (fn []
        (let [subs (read-subscriptions)
              remaining (vec (remove #(contains? endpoints (:endpoint %)) subs))
              removed (- (count subs) (count remaining))]
          (when (pos? removed)
            (write-json-file! (subscriptions-file) remaining))
          removed)))))

(defn remove-subscription!
  "Removes the subscription with the given endpoint. Returns true when removed."
  [endpoint]
  (when (pos? (long (remove-subscriptions! [endpoint])))
    true))

;;;; Transport dispatch

(defmulti send-push!
  "Delivers `payload` (string) to a single subscription. Dispatches on the
   subscription's :transport (:web-push today; :apns is the intended next).
   `opts` are the send's :ttl and :urgency, as `eca.modules.remote.push/send!`
   takes them. Implementations return {:status <int-or-nil> :gone? <bool>}."
  (fn [subscription _vapid _payload _opts] (:transport subscription :web-push)))

(defmethod send-push! :web-push
  [subscription vapid payload opts]
  (m.remote.push/send! subscription vapid payload opts))

(defmethod send-push! :default
  [subscription _vapid _payload _opts]
  (logger/warn logger-tag "Unknown push transport" (:transport subscription))
  {:status nil :gone? false})

(defn for-host?
  "Whether `subscription` belongs to the server at `host`: every ECA on the
   machine shares the store, so each pushes only to the devices it took.
   Subscriptions stored before they recorded their `:host` belong to all
   (their clients re-subscribe on connect, which records it); so does
   everything without a `host`."
  [subscription host]
  (let [owner (:host subscription)]
    (or (nil? host) (nil? owner) (= host owner))))

(defn notify-all!
  "Sends `payload` to every stored subscription, one after the other; prunes
   subscriptions the push service reports gone (404/410). Never throws.
   With `kind`, only subscriptions that want that kind are notified; with
   `host`, only those of the server at that host (see `for-host?`). `opts`
   go to each send (see `send-push!`)."
  ([payload] (notify-all! payload nil nil nil))
  ([payload kind] (notify-all! payload kind nil nil))
  ([payload kind opts] (notify-all! payload kind opts nil))
  ([payload kind opts host]
   (try
     (let [subs (cond->> (filterv #(for-host? % host) (subscriptions))
                  kind (filterv #(kind-enabled? % kind)))]
       (when (seq subs)
         (let [vapid (vapid-keys!)
               gone (into []
                          (keep (fn [{:keys [endpoint] :as sub}]
                                  (try
                                    (when (:gone? (send-push! sub vapid payload opts))
                                      endpoint)
                                    (catch Exception e
                                      (logger/warn logger-tag "Push notify failed -" (.getMessage e))
                                      nil))))
                          subs)]
           (when (seq gone)
             (remove-subscriptions! gone)
             (logger/debug logger-tag "Pruned gone subscriptions for"
                           (string/join ", " (map origin-for-log gone)))))))
     (catch Exception e
       (logger/warn logger-tag "Push notify failed -" (.getMessage e))))))

(def ^:private max-title
  "Longest chat title or workspace name a push carries, as the desktop app
   clips its notifications' titles."
  80)

(def ^:private max-detail
  "Longest detail a push carries (the tool call or the question), as the
   desktop app clips its notifications'."
  120)

(defn ^:private clip
  "`text` cut to `max` code points, its last one an ellipsis when cut. Counts
   code points, not chars, so it never splits a surrogate pair."
  [^String text max]
  (if (> (.codePointCount text 0 (.length text)) (long max))
    (str (subs text 0 (.offsetByCodePoints text 0 (dec (long max)))) "…")
    text))

(def ^:private send-opts
  "How each kind is sent: what needs an answer now is urgent and stale after
   an hour; a finished chat waits as long as push services keep messages."
  {"approval" {:urgency "high" :ttl (* 60 60)}
   "question" {:urgency "high" :ttl (* 60 60)}
   "finished" {:urgency "normal"}})

(defn notify-chat-event!
  "Fire-and-forget push about a chat that needs the user: `kind` is
   `:finished`, `:approval` or `:question`. The payload carries what a
   notification shows (the chat's title, the workspace, the tool call or the
   question, the server's host to open the chat on), encrypted for each
   subscription (RFC 8291): the push service only relays ciphertext. Only
   the subscriptions this server took (at `host`) are notified. Runs
   off-thread, as sends can block seconds, through `shared/future*`, so
   `config` {:env \"test\"} runs it inline. Returns what `shared/future*`
   returns."
  ([event] (notify-chat-event! nil event))
  ([config {:keys [chat-id kind title workspace detail host]}]
   (let [kind (name kind)
         payload (shared/assoc-some {:chatId chat-id :kind kind}
                                    :title (some-> title (clip max-title))
                                    :workspace (some-> workspace (clip max-title))
                                    :detail (some-> detail (clip max-detail))
                                    :host host)]
     (shared/future* config
       (notify-all! (json/generate-string payload) kind (send-opts kind) host)))))
