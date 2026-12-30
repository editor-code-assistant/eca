(ns eca.db.io
  "The cache files: where they are, transit reads and writes, atomic moves
   and file locks."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [cognitect.transit :as transit]
   [eca.cache :as cache]
   [eca.digest :as digest]
   [eca.logger :as logger]
   [eca.metrics :as metrics]
   [eca.shared :as shared])
  (:import
   [java.io OutputStream RandomAccessFile]
   [java.nio.channels FileChannel FileLock]
   [java.nio.file AtomicMoveNotSupportedException CopyOption Files LinkOption StandardCopyOption]
   [java.nio.file.attribute BasicFileAttributes FileAttribute]
   [java.util.concurrent ConcurrentHashMap]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[DB]")

(def version
  "Schema version of the global cache (`~/.cache/eca/db.transit.json`) and of
   the legacy whole-workspace chat blobs read only for migration. Kept at 6 on
   purpose: the global (auth) schema did not change with the per-chat layout,
   so rolling back to an older ECA does not log users out."
  6)

(def chats-version
  "Schema of `chats/index.transit.json`."
  7)

(def flat-chat-version 7)

(def chat-version
  "Schema of `chats/<id>/chat.transit.json`, with images stored separately."
  8)

(defn ^:private no-flush-output-stream [^OutputStream os]
  (proxy [java.io.BufferedOutputStream] [os]
    (flush [])
    (close []
      (let [^java.io.BufferedOutputStream this this]
        (proxy-super flush)
        (proxy-super close)))))

(defn transit-global-db-file []
  (io/file (cache/global-dir) "db.transit.json"))

(defn legacy-workspace-db-file
  "Pre-v7 whole-workspace chat blob (every chat in one file). Only read to
   migrate it into the per-chat layout; never written anymore (#557)."
  ^java.io.File [workspaces]
  (cache/workspace-cache-file workspaces "db.transit.json" shared/uri->filename))

(defn db-workspaces
  "Workspace set keying this session's cache dir. Prefers the folders the
   session initialized with so mid-session workspace folder changes do not
   retarget the cache dir."
  [db]
  (or (:initial-workspace-folders db)
      (:workspace-folders db)))

(defn chats-dir
  ^java.io.File [workspaces]
  (io/file (cache/workspace-cache-dir workspaces shared/uri->filename) "chats"))

(defn chats-index-file
  ^java.io.File [workspaces]
  (io/file (chats-dir workspaces) "index.transit.json"))

(defn chat-stem
  "Filesystem-safe name shared by a chat's directory and legacy file."
  ^String [chat-id]
  ;; Client ids may contain separators, collide with the index or differ only in case.
  (let [chat-id (str chat-id)]
    (if (and (re-matches #"[a-z0-9][a-z0-9_-]{7,127}" chat-id)
             (not (string/starts-with? chat-id "index")))
      chat-id
      (digest/sha-256-hex chat-id))))

(defn flat-chat-file ^java.io.File [dir chat-id]
  (io/file dir (str (chat-stem chat-id) ".transit.json")))

(defn chat-file ^java.io.File [dir chat-id]
  (io/file dir (chat-stem chat-id) "chat.transit.json"))

(defn existing-chat-file [dir chat-id]
  (let [file (chat-file dir chat-id)]
    (if (fs/exists? file)
      [file chat-version]
      [(flat-chat-file dir chat-id) flat-chat-version])))

(defn read-transit-file
  "Read and return the transit+json data from a cache file.
   Returns nil when the file does not exist. Throws on I/O or parse errors."
  [^java.io.File cache-file]
  (when (fs/exists? cache-file)
    (with-open [is (io/input-stream cache-file)]
      (transit/read (transit/reader is :json)))))

(defn read-cache [cache-file expected-version metrics]
  (try
    (metrics/debug-task metrics :db/read-cache
      (if-let [cache (read-transit-file cache-file)]
        (when (= expected-version (:version cache))
          cache)
        (logger/debug logger-tag "No existing DB cache found for" cache-file)))
    (catch Throwable e
      (logger/error logger-tag (str "Could not load cache from " cache-file) e))))

(defn atomic-move!
  "Rename `src` to `dest`. Tries an atomic move first so a crash mid-rename
   cannot leave the destination half-written; falls back to a non-atomic
   replace on filesystems that do not support ATOMIC_MOVE."
  [^java.io.File src ^java.io.File dest]
  (try
    (Files/move (.toPath src)
                (.toPath dest)
                (into-array CopyOption
                            [StandardCopyOption/ATOMIC_MOVE
                             StandardCopyOption/REPLACE_EXISTING]))
    (catch AtomicMoveNotSupportedException _
      (Files/move (.toPath src)
                  (.toPath dest)
                  (into-array CopyOption
                              [StandardCopyOption/REPLACE_EXISTING])))))

(defonce ^:private ^ConcurrentHashMap file-locks (ConcurrentHashMap.))

(defn ^:private file-lock
  "Return a process-wide JVM monitor keyed by the absolute path of `f`.
   Concurrent writers targeting the same cache file synchronize on this
   monitor so they cannot race on the temp-file rename."
  ^Object [^java.io.File f]
  (let [^ConcurrentHashMap m file-locks
        k (.getAbsolutePath f)]
    (or (.get m k)
        (let [o (Object.)]
          (or (.putIfAbsent m k o) o)))))

(defn atomic-write!
  "Write to a unique sibling temp file and replace `dest` only after a successful close."
  [^java.io.File dest write!]
  (io/make-parents dest)
  (let [tmp (.toFile (Files/createTempFile (.toPath (.getParentFile dest))
                                           (str (.getName dest) ".") ".tmp"
                                           (make-array FileAttribute 0)))]
    (try
      (write! tmp)
      (atomic-move! tmp dest)
      true
      (finally
        (when (.exists tmp)
          (.delete tmp))))))

(defn upsert-cache!
  "Persist `cache` atomically, returning true only after the rename."
  [cache ^java.io.File cache-file metrics]
  (try
    (metrics/debug-task metrics :db/upsert-cache
      ;; `file-lock` interns the lock object in `file-locks`.
      #_{:clj-kondo/ignore [:locking-suspicious-lock]}
      (locking (file-lock cache-file)
        ;; Clean up fixed-name temps from before we used unique names.
        (let [legacy-tmp (io/file (str (.getPath cache-file) ".tmp"))]
          (when (.exists legacy-tmp)
            (try (.delete legacy-tmp) (catch Throwable _))))
        (atomic-write! cache-file
                       (fn [tmp]
                         ;; https://github.com/cognitect/transit-clj/issues/43
                         (with-open [os ^OutputStream (no-flush-output-stream (io/output-stream tmp))]
                           (transit/write (transit/writer os :json) cache))))))
    (catch Throwable e
      (logger/error logger-tag (str "Could not upsert db cache to " cache-file) e)
      false)))

(defn read-global-cache [metrics]
  (read-cache (transit-global-db-file) version metrics))

(defn chat-recency [chat]
  (or (:updated-at chat) (:created-at chat) 0))

(defn merge-chats
  "Merges chat maps into one. On a duplicate chat id, keeps the entry with the
   greater recency (`:updated-at`, falling back to `:created-at`), so a newer
   chat is never clobbered by a staler copy living in another cache dir."
  [chat-maps]
  (reduce (fn [acc chats]
            (reduce-kv (fn [m id chat]
                         (if-let [existing (get m id)]
                           (if (> (chat-recency chat) (chat-recency existing))
                             (assoc m id chat)
                             m)
                           (assoc m id chat)))
                       acc
                       chats))
          {}
          chat-maps))

(defn with-os-file-lock-fn
  "Run `f` while holding both a JVM monitor for `lock-file` and an OS advisory
   exclusive lock on it. The JVM monitor avoids `OverlappingFileLockException`
   when two threads in the same ECA server race; the file lock serializes
   across `eca server` processes that share the same cache dir. Blocks until
   both are acquired."
  [^java.io.File lock-file f]
  ;; `file-lock` interns the lock object in `file-locks`, so it is
  ;; not actually local to this scope; suppress the false positive.
  #_{:clj-kondo/ignore [:locking-suspicious-lock]}
  (locking (file-lock lock-file)
    (io/make-parents lock-file)
    (let [^RandomAccessFile raf (RandomAccessFile. lock-file "rw")
          ^FileChannel channel (.getChannel raf)
          lock-ref (volatile! nil)]
      (try
        (vreset! lock-ref ^FileLock (.lock channel))
        (f)
        (finally
          (when-let [^FileLock lock @lock-ref]
            (try (.release lock)
                 (catch Throwable e
                   (logger/warn logger-tag "Could not release cache lock" e))))
          (try (.close channel) (catch Throwable _))
          (try (.close raf) (catch Throwable _)))))))

(defn workspace-cache-lock-file ^java.io.File [^java.io.File cache-file]
  (io/file (str (.getPath cache-file) ".lock")))

(defn with-chat-lock
  "Call `f` with whether a cross-process lock was acquired. Never prune without it."
  [dir chat-id f]
  ;; Never unlink a locked file: a peer may already be waiting on it. Use a
  ;; bounded set of locks outside the directories we delete.
  (let [stripe (mod (hash (chat-stem chat-id)) 64)
        lock-file (io/file dir (str ".chat-" stripe ".lock"))
        acquired? (volatile! false)]
    (try
      (with-os-file-lock-fn lock-file #(do (vreset! acquired? true) (f true)))
      (catch java.io.IOException e
        ;; Read-only caches and filesystems without advisory locks. Never retry f.
        (if @acquired?
          (throw e)
          #_{:clj-kondo/ignore [:locking-suspicious-lock]}
          (locking (file-lock lock-file) (f false)))))))

(defonce ^:private ^ConcurrentHashMap last-workspace-write-attrs (ConcurrentHashMap.))

(defn ^:private cache-file-attrs
  "Returns [last-modified-time size] for `f`, or nil when it does not exist."
  [^java.io.File f]
  (try
    (when (.exists f)
      (let [^BasicFileAttributes attrs (Files/readAttributes
                                        (.toPath f)
                                        BasicFileAttributes
                                        ^"[Ljava.nio.file.LinkOption;" (into-array LinkOption []))]
        [(.lastModifiedTime attrs) (.size attrs)]))
    (catch Throwable _ nil)))

(defn record-workspace-write-attrs!
  "Remembers the on-disk attributes of `f` right after this process wrote it,
   so the next write can cheaply detect whether another process wrote in
   between (see `workspace-cache-changed-on-disk?`)."
  [^java.io.File f]
  (if-let [attrs (cache-file-attrs f)]
    (.put last-workspace-write-attrs (.getAbsolutePath f) attrs)
    (.remove last-workspace-write-attrs (.getAbsolutePath f))))

(defn workspace-cache-changed-on-disk?
  "True when `f` exists with different attributes than the last write this
   process made to it - i.e. another process wrote it (or this process never
   wrote it yet), so its content must be merged instead of overwritten."
  [^java.io.File f]
  (let [attrs (cache-file-attrs f)]
    (boolean (and attrs (not= attrs (.get last-workspace-write-attrs (.getAbsolutePath f)))))))
