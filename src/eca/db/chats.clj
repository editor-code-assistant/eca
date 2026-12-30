(ns eca.db.chats
  "Chat files: each chat in a file of its own in its workspace's cache, and
   an index to list them; saving, loading, deleting and cleaning them up."
  (:require
   [clojure.java.io :as io]
   [babashka.fs :as fs]
   [eca.cache :as cache]
   [eca.db.images :as db.images]
   [eca.db.io :as db.io]
   [eca.logger :as logger]
   [eca.modules.data :as modules.data]
   [eca.shared :as shared])
  (:import
   [java.util.concurrent ConcurrentHashMap]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[DB]")

(defn stamp-chat-ids
  "Ensures every chat value carries its map key as :id, so readers can rely on
   it. Heals legacy rows persisted before chats were seeded with an :id."
  [chats]
  (reduce-kv (fn [m k v] (assoc m k (assoc v :id k))) {} chats))

(def ^:private chat-meta-keys
  "Chat keys persisted in the chats index and loaded eagerly at startup.
   Everything else (notably :messages) lives only in the per-chat file and is
   loaded on demand via `hydrate-chat!`."
  [:id :title :title-custom? :status :created-at :updated-at :model :variant
   :agent :trust :subagent :parent-chat-id :user-prompt-count :kind])

(def ^:private chat-computed-meta-keys
  "Message-derived index fields, precomputed on save so chat listings never
   need to load message history."
  [:message-count :user-message-count :flags])

(defn hydrated?
  "True when the in-memory `chat` is authoritative (created or already loaded
   in this session), false for index-only entries loaded lazily at startup.
   Keyed on the explicit `:index-only?` marker rather than the presence of
   `:messages`: a live chat legitimately has no `:messages` before the first
   token arrives, and its memory state must never be overwritten from disk."
  [chat]
  (not (:index-only? chat)))

(defn chat-list-meta
  "Small projection of `chat` used for chat listings and the on-disk chats
   index. For hydrated chats the message-derived fields are computed; for
   index-only entries the stored values pass through."
  [chat]
  (if (hydrated? chat)
    (let [messages (:messages chat)]
      (assoc (select-keys chat chat-meta-keys)
             :message-count (count messages)
             :user-message-count (count (filterv #(= "user" (:role %)) messages))
             :flags (into []
                          (comp (filter #(= "flag" (:role %)))
                                (map #(get-in % [:content :text])))
                          messages)))
    (select-keys chat (into chat-meta-keys chat-computed-meta-keys))))

(defn ^:private normalize-chat-for-write [chat-id chat]
  ;; Persist every chat that lives in memory, even with empty/absent
  ;; :messages: dropping them erased chats intentionally rolled back to empty
  ;; and chats that hit a provider error before any token arrived. Cleanup of
  ;; stale chats is handled by cleanup-old-chats! instead.
  (-> (apply dissoc chat :index-only? chat-computed-meta-keys)
      (dissoc :tool-calls :last-status-payload :unsent-user-messages :remembered-approvals :reason-group
              :text-run :turn-usage
              ;; for the running session only: a compaction a module asked for
              :compaction-request :compaction-blocked-prompt-id)
      (assoc :id chat-id)))

(defn ^:private read-history [file version metrics]
  ;; Distinguish a vanished file from an unreadable one. Only the former
  ;; can safely become an empty live chat.
  (when (fs/exists? file)
    (or (:chat (db.io/read-cache file version metrics))
        (throw (ex-info "Could not read chat history" {:file file})))))

(defn read-chat-file
  "Read a chat with inline images, or nil if it no longer exists."
  [workspaces chat-id metrics]
  (let [dir (db.io/chats-dir workspaces)]
    (db.io/with-chat-lock dir chat-id
      (fn [_]
        (let [[file version] (db.io/existing-chat-file dir chat-id)]
          (when-let [chat (read-history file version metrics)]
            (db.images/restore dir chat-id chat)))))))

(defn ^:private commit-chat! [dir chat-id chat locked? metrics]
  (let [dest (db.io/chat-file dir chat-id)
        [history unused] (db.images/externalize! dir (normalize-chat-for-write chat-id chat))]
    (when (db.io/upsert-cache! {:version db.io/chat-version :chat history} dest metrics)
      (db.io/record-workspace-write-attrs! dest)
      (fs/delete-if-exists (db.io/flat-chat-file dir chat-id))
      ;; Only the committed history decides which files may be unlinked.
      (when locked?
        (doseq [file unused] (fs/delete-if-exists file)))
      true)))

(defn write-chat-file!
  "Save a chat unless a peer advanced it. Migration also keeps the disk copy on ties."
  ([workspaces chat-id chat metrics] (write-chat-file! workspaces chat-id chat metrics nil))
  ([workspaces chat-id chat metrics mode]
   (logger/with-chat-context chat-id (:parent-chat-id chat)
     (let [dir (db.io/chats-dir workspaces)]
       (try
         (db.io/with-chat-lock dir chat-id
           (fn [locked?]
             (let [[file version] (db.io/existing-chat-file dir chat-id)
                   disk (when (or (= mode :migrate) (:index-only? chat) (db.io/workspace-cache-changed-on-disk? file))
                          (read-history file version metrics))]
               (cond
                 (and disk (= mode :migrate) (>= (db.io/chat-recency disk) (db.io/chat-recency chat))) true
                 (and disk (> (db.io/chat-recency disk) (db.io/chat-recency chat))) false
                 :else (commit-chat! dir chat-id (if (hydrated? chat) chat (merge disk chat)) locked? metrics)))))
         (catch Exception e
           (logger/warn logger-tag (str "Could not save chat " chat-id) e)
           false))))))

(defn db->index-entries [db]
  (stamp-chat-ids (update-vals (:chats db) chat-list-meta)))

(defn ^:private write-chats-index!
  "Persists `entries` ({chat-id meta}) to the workspace chats index, stamping
   the workspace root paths (`workspace-paths`) so offline readers can tell
   which workspace the chats belong to (the cache dir hash is one-way).

   Safe across processes sharing one cache dir (#558): when the index changed
   on disk since this process last wrote it, on-disk entries are merged in
   (newest recency wins per chat, ties keep this process's copy). Ids in
   `deleted-ids` are never resurrected by the merge. Runs under a
   cross-process file lock; if locking fails, falls back to a plain overwrite."
  [entries deleted-ids workspace-paths dest metrics]
  (let [write! (fn [entries]
                 (db.io/upsert-cache! {:version db.io/chats-version :workspaces workspace-paths :chats entries} dest metrics)
                 (db.io/record-workspace-write-attrs! dest))]
    (try
      (db.io/with-os-file-lock-fn
        (db.io/workspace-cache-lock-file dest)
        (fn []
          (let [disk-entries (when (db.io/workspace-cache-changed-on-disk? dest)
                               (:chats (db.io/read-cache dest db.io/chats-version metrics)))
                entries (cond-> entries
                          (seq disk-entries) (as-> $ (db.io/merge-chats [$ disk-entries]))
                          (seq deleted-ids) (as-> $ (apply dissoc $ deleted-ids)))]
            (write! entries))))
      (catch Throwable e
        (logger/warn logger-tag (str "Chats index lock failed, writing without merge: " (ex-message e)))
        (write! entries)))))

(defonce ^:private ^ConcurrentHashMap last-index-state
  ;; abs path of index file -> [entries deleted-ids] as of this process's last
  ;; write, so saves that did not change any chat meta skip the index write.
  (ConcurrentHashMap.))

(defn update-chats-index!
  "Derives the chats index from the in-memory `db` and persists it. Skips the
   write when nothing changed since this process's last index write."
  [db metrics]
  (let [workspaces (db.io/db-workspaces db)
        dest (db.io/chats-index-file workspaces)
        k (.getAbsolutePath dest)
        entries (db->index-entries db)
        deleted-ids (not-empty (:deleted-chat-ids db))
        workspace-paths (vec (cache/sorted-workspace-paths workspaces shared/uri->filename))
        state [entries deleted-ids]]
    ;; Skip only when nothing changed AND the file is still there, so a
    ;; deleted/lost index is always recreated.
    (when-not (and (= state (.get last-index-state k))
                   (fs/exists? dest))
      (write-chats-index! entries deleted-ids workspace-paths dest metrics)
      (.put last-index-state k state))))

(defn save-chat!
  "Save one chat and refresh the index. Returns true only if the chat was saved."
  [db chat-id metrics]
  (when-let [chat (get-in db [:chats chat-id])]
    (when (write-chat-file! (db.io/db-workspaces db) chat-id chat metrics)
      (update-chats-index! db metrics)
      true)))

(defn save-all-chats!
  "Persists every hydrated in-memory chat plus the chats index. Used as a
   final flush at lifecycle boundaries (shutdown); index-only entries are
   already on disk and are left untouched."
  [db metrics]
  (let [workspaces (db.io/db-workspaces db)]
    (doseq [[chat-id chat] (:chats db)
            :when (hydrated? chat)]
      (write-chat-file! workspaces chat-id chat metrics))
    (update-chats-index! db metrics)))

(defn ^:private delete-chat-file! [workspaces chat-id parent-chat-id]
  (logger/with-chat-context chat-id parent-chat-id
    (let [dir (db.io/chats-dir workspaces)]
      (try
        (db.io/with-chat-lock dir chat-id
          (fn [locked?]
            (fs/delete-if-exists (db.io/flat-chat-file dir chat-id))
            ;; Remove history first so a partial delete can't strand it without images.
            (fs/delete-if-exists (db.io/chat-file dir chat-id))
            (if locked?
              (fs/delete-tree (io/file dir (db.io/chat-stem chat-id)))
              (logger/warn logger-tag "Could not lock chat for image cleanup"))))
        (catch Exception e
          (logger/warn logger-tag (str "Could not delete chat cache for " chat-id) e))))))

(defn delete-chat-from-cache!
  "Delete a chat's files and refresh the index after the caller tombstoned its id."
  [db chat-id parent-chat-id metrics]
  (delete-chat-file! (db.io/db-workspaces db) chat-id parent-chat-id)
  (update-chats-index! db metrics))

(defn hydrate-chat!
  "Ensures `chat-id`'s message history is loaded into memory, reading its
   cache file when the in-memory copy is index-only. When the on-disk copy is
   strictly newer (a peer process advanced the chat), it wins entirely;
   otherwise in-memory metadata stays on top of the on-disk history. No-op for
   hydrated chats and ids without a cache file."
  [db* chat-id metrics]
  (let [db @db*
        chat (get-in db [:chats chat-id])]
    (when (and chat (not (hydrated? chat)))
      (let [disk-chat (read-chat-file (db.io/db-workspaces db) chat-id metrics)]
        (swap! db* update-in [:chats chat-id]
               (fn [mem-chat]
                 (cond
                   (or (nil? mem-chat) (hydrated? mem-chat))
                   ;; raced with a concurrent hydration/mutation; keep it
                   mem-chat

                   ;; file vanished: memory becomes authoritative
                   (nil? disk-chat)
                   (dissoc mem-chat :index-only?)

                   :else
                   (let [mem-meta (apply dissoc mem-chat :index-only? chat-computed-meta-keys)]
                     (if (> (db.io/chat-recency disk-chat) (db.io/chat-recency mem-meta))
                       (merge mem-meta disk-chat)
                       (merge disk-chat mem-meta))))))))))

(defn ^:private never-prompted?
  "True for a chat loaded from the chats index without timestamps, title or
   messages: never prompted, forked nor imported. ECA versions up to 0.180.0
   recorded one for each new chat whose agent or model changed before its
   first prompt, which chat listings showed as an untitled chat; having no
   age, retention never removed it. Only index entries qualify: a live chat
   may lack all of these for a moment while its first prompt starts."
  [chat]
  (and (:index-only? chat)
       (nil? (:updated-at chat))
       (nil? (:created-at chat))
       (nil? (:title chat))
       (= 0 (:message-count chat))))

(defn cleanup-old-chats!
  "Deletes chats not updated for retention-days (falling back to `:created-at`
   when `:updated-at` is missing), and those never prompted (see
   `never-prompted?`): removes them from memory and their per-chat cache
   files, then refreshes the chats index once. When retention-days is
   non-positive, cleanup is disabled."
  [db* metrics retention-days]
  (when (pos? retention-days)
    (let [retention-ms (* retention-days 24 60 60 1000)
          cutoff (- (System/currentTimeMillis) retention-ms)
          expired? (fn [[_ chat]]
                     (let [recency (or (:updated-at chat) (:created-at chat))]
                       (or (and recency (< recency cutoff)) (never-prompted? chat))))
          [before after] (swap-vals! db* update :chats #(into {} (remove expired?) %))
          removed (apply dissoc (:chats before) (keys (:chats after)))]
      (when-let [removed-ids (not-empty (set (keys removed)))]
        ;; Tombstone the ids so the index merge-on-write does not resurrect
        ;; them from an index file shared with another live server.
        (swap! db* update :deleted-chat-ids (fnil into #{}) removed-ids)
        (logger/info logger-tag (str "Cleaned up " (count removed-ids) " chat(s) not updated for " retention-days
                                     " days or never prompted"))
        (let [db @db*
              workspaces (db.io/db-workspaces db)]
          (doseq [chat-id removed-ids]
            (delete-chat-file! workspaces chat-id (:parent-chat-id (get removed chat-id)))
            ;; and the modules' files for it (eca.api/data-dir)
            (try
              (modules.data/delete-chat-dirs! db chat-id)
              (catch Exception e
                (logger/warn logger-tag "Could not delete the modules' files of chat" chat-id (ex-message e)))))
          (update-chats-index! db metrics))))))
