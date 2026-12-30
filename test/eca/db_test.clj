(ns eca.db-test
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]
   [cognitect.transit :as transit]
   [eca.cache :as cache]
   [eca.db :as db]
   [eca.db.chats :as db.chats]
   [eca.db.global-cache :as db.global-cache]
   [eca.db.io :as db.io]
   [eca.db.migration :as db.migration]
   [eca.shared :as shared]
   [eca.test-helper :as h])
  (:import
   [java.io File]))

(set! *warn-on-reflection* true)

(defn ^:private read-transit-file ^Object [^File f]
  (with-open [is (io/input-stream f)]
    (transit/read (transit/reader is :json))))

(defn ^:private write-transit! [^File f data]
  (io/make-parents f)
  (with-open [os (io/output-stream f)]
    (transit/write (transit/writer os :json) data)))

(defn ^:private chat-cache-file ^File [workspaces chat-id]
  (db.io/chat-file (db.io/chats-dir workspaces) chat-id))

(defn ^:private chats-index-file ^File [workspaces]
  (io/file (cache/workspace-cache-dir workspaces shared/uri->filename)
           "chats" "index.transit.json"))

(defn ^:private read-index [workspaces]
  (:chats (read-transit-file (chats-index-file workspaces))))

(defn ^:private read-chat-cache [workspaces chat-id]
  (:chat (read-transit-file (chat-cache-file workspaces chat-id))))

(deftest chat-stem-test
  (testing "uuid-like ids are used as-is"
    (let [id "aaaaaaaa-1111-2222-3333-444444444444"]
      (is (= id (db.io/chat-stem id)))))
  (testing "path-hostile, short, uppercase, or index-colliding ids fall back to a digest"
    (doseq [id ["../../evil" "short" "MyChat-12345" "index-collision" nil]]
      (is (re-matches #"[0-9a-f]{64}" (db.io/chat-stem id)))))
  (testing "the same id always yields the same file name"
    (is (= (db.io/chat-stem "../../evil") (db.io/chat-stem "../../evil")))))

(deftest chat-list-meta-test
  (testing "hydrated chats compute message-derived fields"
    (is (= {:id "a" :title "A" :message-count 3 :user-message-count 1 :flags ["pin"]}
           (db.chats/chat-list-meta {:id "a" :title "A"
                                     :tool-calls {"t" {:status :completed}}
                                     :messages [{:role "user" :content "hi"}
                                                {:role "assistant" :content "yo"}
                                                {:role "flag" :content {:text "pin"}}]}))))
  (testing "index-only entries pass stored fields through (marker itself is not projected)"
    (is (= {:id "a" :message-count 7 :user-message-count 2 :flags []}
           (db.chats/chat-list-meta {:id "a" :index-only? true
                                     :message-count 7 :user-message-count 2 :flags []}))))
  (testing "runtime-only keys are never included"
    (is (not (contains? (db.chats/chat-list-meta {:id "a" :messages [] :prompt-cache {:x 1}})
                        :prompt-cache)))))

(deftest normalize-chat-for-write-test
  (let [normalize @#'db.chats/normalize-chat-for-write]
    (testing ":tool-calls and :last-status-payload runtime state is stripped and :id stamped"
      (is (= {:id "a" :title "A" :messages []}
             (normalize "a" {:title "A" :messages []
                             :tool-calls {"t" {:status :completed}}
                             :last-status-payload {:x 1}}))))
    (testing "remembered approvals are never persisted (#639)"
      (is (= {:id "a" :messages []}
             (normalize "a" {:messages []
                             :remembered-approvals {"eca__write_file" {:remember-to-approve? true}}}))))
    (testing "the open reasoning display group is never persisted (#643)"
      (is (= {:id "a" :messages []}
             (normalize "a" {:messages []
                             :reason-group {:id "r1" :total-time-ms 0 :open {"r1" 1}}}))))
    (testing "chats with empty or absent :messages are preserved (e.g. after rollback or early provider error)"
      (is (= {:id "a" :messages []} (normalize "a" {:messages []})))
      (is (= {:id "a"} (normalize "a" {}))))))

(deftest save-chat!-writes-per-chat-file-and-index-test
  (let [tmpdir (str (fs/create-temp-dir))]
    (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
      (try
        (let [workspaces [{:uri "file:///home/user/save"}]
              db {:workspace-folders workspaces
                  :chats {"a" {:id "a" :title "A" :updated-at 100
                               :messages [{:role "user" :content "hi"}]
                               :tool-calls {"t1" {:status :completed}}}}}]
          (db.chats/save-chat! db "a" nil)
          (let [chat (read-chat-cache workspaces "a")]
            (is (= "A" (:title chat)))
            (is (not (fs/exists? (fs/path (fs/parent (chat-cache-file workspaces "a")) "images"))))
            (is (= 1 (count (:messages chat))))
            (is (not (contains? chat :tool-calls)) ":tool-calls runtime state is stripped"))
          (is (= {"a" {:id "a" :title "A" :updated-at 100
                       :message-count 1 :user-message-count 1 :flags []}}
                 (read-index workspaces))))
        (finally (fs/delete-tree tmpdir))))))

(deftest chat-images-test
  (fs/with-temp-dir [root {}]
    (with-redefs [cache/global-dir (constantly (fs/file root))]
      (let [ws [{:uri (h/file-uri "file:///project")}]
            id "image-chat"
            dir (db.io/chats-dir ws)
            flat (db.io/flat-chat-file dir id)
            images (io/file dir id "images")
            image {:type :image :media-type "image/png" :base64 "YWJj"}
            messages [{:role "user" :content [image]}
                      {:role "compact_marker" :content {}}
                      {:role "tool_call_output" :content {:output {:contents [(assoc image :type "image")]}}}
                      {:role "image_generation_call" :content {:id "generated" :base64 "ZGVm"}}]
            db* (atom {:workspace-folders ws})
            save! #(db.chats/save-chat! @db* id nil)]
        (testing "an old flat file is converted only on successful save"
          (write-transit! flat {:version 7 :chat {:id id :messages messages}})
          (db.migration/load-db-from-cache! db* {} nil)
          (db.chats/hydrate-chat! db* id nil)
          (is (= messages (get-in @db* [:chats id :messages])))
          (is (not (fs/exists? images)))
          (with-redefs [db.io/upsert-cache! (constantly false)] (is (not (save!))))
          (is (fs/exists? flat))
          (is (save!))
          (is (not (fs/exists? flat))))
        (testing "images deduplicate across roles and survive compaction"
          (is (= #{"abc" "def"} (set (map #(slurp (fs/file %)) (fs/list-dir images)))))
          (is (not (re-find #"YWJj|ZGVm" (slurp (chat-cache-file ws id)))))
          (is (= messages (:messages (db.chats/read-chat-file ws id nil)))))
        (testing "missing files leave readable history and recoverable references"
          (let [backup (fs/path root "offline")]
            (fs/move images backup)
            (let [chat (db.chats/read-chat-file ws id nil)]
              (is (= "[Image unavailable]" (get-in chat [:messages 0 :content 0 :text])))
              (is (= "assistant" (get-in chat [:messages 3 :role])))
              (is (db.chats/write-chat-file! ws id chat nil)))
            (fs/move backup images)
            (is (= messages (:messages (db.chats/read-chat-file ws id nil))))))
        (testing "only committed changes can release the last reference"
          (swap! db* assoc-in [:chats id :messages] (subvec messages 0 1))
          (with-redefs [db.io/upsert-cache! (constantly false)] (is (not (save!))))
          (is (= messages (:messages (db.chats/read-chat-file ws id nil))))
          (is (save!))
          (is (= ["abc"] (map #(slurp (fs/file %)) (fs/list-dir images))))
          (swap! db* assoc-in [:chats id :messages] [])
          (with-redefs [db.io/with-os-file-lock-fn (fn [& _] (throw (java.io.IOException. "no locks")))]
            (is (save!))
            (is (= [] (:messages (db.chats/read-chat-file ws id nil))))
            (is (seq (fs/list-dir images)) "no pruning without an OS lock"))
          (is (save!))
          (is (empty? (fs/list-dir images))))))))

(deftest save-chat!-peer-recency-guard-test
  (testing "a stale save never clobbers a chat file a peer process advanced (#558)"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/peer-guard"}]
                db {:workspace-folders workspaces
                    :chats {"a" {:id "a" :title "mem" :updated-at 100
                                 :messages [{:role "user" :content "hi"}]}}}]
            (db.chats/save-chat! db "a" nil)
            ;; peer process advances the chat on disk
            (write-transit! (chat-cache-file workspaces "a")
                            {:version db.io/chat-version
                             :chat {:id "a" :title "peer" :updated-at 200
                                    :messages [{:role "user" :content "hi"}
                                               {:role "assistant" :content "newer"}]}})
            (db.chats/save-chat! db "a" nil)
            (let [chat (read-chat-cache workspaces "a")]
              (is (= "peer" (:title chat)) "strictly newer peer copy is kept")
              (is (= 2 (count (:messages chat)))))
            ;; on equal recency this process's copy wins (mid-prompt mutations)
            (write-transit! (chat-cache-file workspaces "a")
                            {:version db.io/chat-version
                             :chat {:id "a" :title "peer-tie" :updated-at 100 :messages []}})
            (db.chats/save-chat! db "a" nil)
            (is (= "mem" (:title (read-chat-cache workspaces "a")))))
          (finally (fs/delete-tree tmpdir)))))))

(deftest save-chat!-does-not-clobber-unreadable-file-test
  (testing "a meta-only save skips the file write when the existing chat file cannot be read"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/unreadable"}]
                f (chat-cache-file workspaces "a")]
            (io/make-parents f)
            (spit f "garbage from a corrupted write")
            (db.chats/save-chat! {:workspace-folders workspaces
                                  :chats {"a" {:id "a" :title "Renamed" :updated-at 100
                                               :index-only? true :message-count 3}}}
                                 "a" nil)
            (is (= "garbage from a corrupted write" (slurp f))
                "original bytes stay recoverable"))
          (finally (fs/delete-tree tmpdir)))))))

(deftest save-chat!-hydration-safe-test
  (testing "saving an index-only copy merges its meta over the on-disk chat instead of clobbering messages"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/hydration-safe"}]
                messages [{:role "user" :content [{:type :image :base64 "YWJj"}]}]]
            (db.chats/save-chat! {:workspace-folders workspaces
                                  :chats {"a" {:id "a" :title "A" :updated-at 100
                                               :messages messages}}}
                                 "a" nil)
            ;; a later session renames the chat without ever loading its messages
            (db.chats/save-chat! {:workspace-folders workspaces
                                  :chats {"a" {:id "a" :title "Renamed" :updated-at 200
                                               :index-only? true
                                               :message-count 1 :user-message-count 1 :flags []}}}
                                 "a" nil)
            (let [chat (db.chats/read-chat-file workspaces "a" nil)]
              (is (= "Renamed" (:title chat)))
              (is (= messages (:messages chat)) "images survive a meta-only save")
              (is (not (contains? chat :message-count)) "computed index fields never leak into the chat file")))
          (finally (fs/delete-tree tmpdir)))))))

(deftest hydrate-chat!-test
  (let [tmpdir (str (fs/create-temp-dir))]
    (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
      (try
        (let [workspaces [{:uri "file:///home/user/hydrate"}]
              chat {:id "a" :title "A" :updated-at 100
                    :messages [{:role "user" :content "hi"}
                               {:role "assistant" :content "yo"}]}]
          (db.chats/save-chat! {:workspace-folders workspaces :chats {"a" chat}} "a" nil)
          (testing "loads messages for an index-only entry, dropping computed keys and the marker"
            (let [db* (atom {:workspace-folders workspaces
                             :chats {"a" (assoc (db.chats/chat-list-meta chat) :index-only? true)}})]
              (db.chats/hydrate-chat! db* "a" nil)
              (let [hydrated (get-in @db* [:chats "a"])]
                (is (= 2 (count (:messages hydrated))))
                (is (not (contains? hydrated :message-count)))
                (is (not (contains? hydrated :index-only?)))
                (is (= "A" (:title hydrated))))))
          (testing "in-memory meta wins on equal recency (e.g. renamed before hydration)"
            (let [db* (atom {:workspace-folders workspaces
                             :chats {"a" (assoc (db.chats/chat-list-meta chat)
                                                :index-only? true :title "Renamed")}})]
              (db.chats/hydrate-chat! db* "a" nil)
              (is (= "Renamed" (get-in @db* [:chats "a" :title])))
              (is (= 2 (count (get-in @db* [:chats "a" :messages]))))))
          (testing "a strictly newer disk copy wins entirely"
            (let [db* (atom {:workspace-folders workspaces
                             :chats {"a" {:id "a" :title "Stale-mem" :updated-at 50
                                          :index-only? true}}})]
              (db.chats/hydrate-chat! db* "a" nil)
              (is (= "A" (get-in @db* [:chats "a" :title])))))
          (testing "live chats are authoritative: never overwritten from disk even without :messages"
            (let [db* (atom {:workspace-folders workspaces
                             :chats {"a" {:id "a" :title "Live" :updated-at 1}}})]
              (db.chats/hydrate-chat! db* "a" nil)
              (is (= "Live" (get-in @db* [:chats "a" :title])))
              (is (not (contains? (get-in @db* [:chats "a"]) :messages)))))
          (testing "an index-only entry whose file vanished becomes authoritative memory"
            (let [db* (atom {:workspace-folders workspaces
                             :chats {"gone" {:id "gone" :title "G" :index-only? true}}})]
              (db.chats/hydrate-chat! db* "gone" nil)
              (is (= {:id "gone" :title "G"} (get-in @db* [:chats "gone"])))))
          (testing "no-op for unknown ids"
            (let [db* (atom {:workspace-folders workspaces :chats {}})]
              (db.chats/hydrate-chat! db* "missing" nil)
              (is (= {} (:chats @db*))))))
        (finally (fs/delete-tree tmpdir))))))

(deftest save-all-chats!-test
  (testing "persists every hydrated chat and one index covering index-only entries too"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/save-all"}]
                db {:workspace-folders workspaces
                    :chats {"h1" {:id "h1" :updated-at 1 :messages [{:role "user" :content "a"}]}
                            "h2" {:id "h2" :updated-at 2 :messages []}
                            "cold" {:id "cold" :title "Cold" :updated-at 3
                                    :index-only? true :message-count 9}}}]
            (db.chats/save-all-chats! db nil)
            (is (fs/exists? (chat-cache-file workspaces "h1")))
            (is (fs/exists? (chat-cache-file workspaces "h2")))
            (is (not (fs/exists? (chat-cache-file workspaces "cold")))
                "index-only entries are not rewritten")
            (let [idx (read-index workspaces)]
              (is (= #{"h1" "h2" "cold"} (set (keys idx))))
              (is (= 9 (get-in idx ["cold" :message-count]))
                  "stored meta passes through for index-only entries")))
          (finally (fs/delete-tree tmpdir)))))))

(deftest delete-chat-from-cache!-test
  (let [tmpdir (str (fs/create-temp-dir))]
    (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
      (try
        (let [workspaces [{:uri "file:///home/user/delete"}]
              db {:workspace-folders workspaces
                  :chats {"a" {:id "a" :updated-at 1 :messages []}
                          "b" {:id "b" :updated-at 2 :messages []}}}]
          (db.chats/save-chat! db "a" nil)
          (db.chats/save-chat! db "b" nil)
          (let [db (-> db
                       (update :chats dissoc "b")
                       (assoc :deleted-chat-ids #{"b"}))]
            (db.chats/delete-chat-from-cache! db "b" nil nil))
          (is (not (fs/exists? (chat-cache-file workspaces "b"))))
          (is (fs/exists? (chat-cache-file workspaces "a")))
          (is (= #{"a"} (set (keys (read-index workspaces))))))
        (finally (fs/delete-tree tmpdir))))))

(deftest update-chats-index!-merges-peer-writes-test
  (testing "an index write over a file another process changed merges entries instead of clobbering"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/merge-peer"}]
                db-a {:workspace-folders workspaces
                      :chats {"a" {:id "a" :updated-at 100 :title "mem-a"
                                   :messages [{:role "user" :content "hi"}]}}}]
            ;; this process saves, then a peer process writes a newer "a" and a new "b"
            (db.chats/save-chat! db-a "a" nil)
            (write-transit! (chats-index-file workspaces)
                            {:version db.io/chats-version
                             :chats {"a" {:id "a" :updated-at 200 :title "peer-a"}
                                     "b" {:id "b" :updated-at 150 :title "peer-b"}}})
            (db.chats/update-chats-index! (assoc-in db-a [:chats "a" :title] "mem-a2") nil)
            (let [idx (read-index workspaces)]
              (is (= #{"a" "b"} (set (keys idx))) "peer's chat is not clobbered")
              (is (= "peer-a" (get-in idx ["a" :title])) "peer's strictly newer copy wins")))
          (finally (fs/delete-tree tmpdir)))))))

(deftest update-chats-index!-tie-keeps-memory-test
  (testing "on equal recency the in-memory entry wins, so mid-prompt mutations are never dropped"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/merge-tie"}]
                db-a {:workspace-folders workspaces
                      :chats {"a" {:id "a" :updated-at 100 :title "mem-a" :messages []}}}]
            (db.chats/save-chat! db-a "a" nil)
            (write-transit! (chats-index-file workspaces)
                            {:version db.io/chats-version
                             :chats {"a" {:id "a" :updated-at 100 :title "stale-peer-a"}}})
            (db.chats/update-chats-index! (assoc-in db-a [:chats "a" :title] "mem-a2") nil)
            (is (= "mem-a2" (get-in (read-index workspaces) ["a" :title]))))
          (finally (fs/delete-tree tmpdir)))))))

(deftest update-chats-index!-first-write-merges-existing-file-test
  (testing "the first index write of a session merges entries a peer wrote since this process loaded"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/merge-first-save"}]]
            (write-transit! (chats-index-file workspaces)
                            {:version db.io/chats-version
                             :chats {"b" {:id "b" :updated-at 50 :title "peer-b"}}})
            (db.chats/update-chats-index! {:workspace-folders workspaces
                                           :chats {"a" {:id "a" :updated-at 100 :title "mem-a" :messages []}}}
                                          nil)
            (is (= #{"a" "b"} (set (keys (read-index workspaces))))))
          (finally (fs/delete-tree tmpdir)))))))

(deftest update-chats-index!-does-not-resurrect-deleted-chats-test
  (testing "chats deleted in this session are excluded from the merge with the on-disk index"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/merge-tombstone"}]]
            (write-transit! (chats-index-file workspaces)
                            {:version db.io/chats-version
                             :chats {"a" {:id "a" :updated-at 100 :title "deleted-elsewhere"}
                                     "b" {:id "b" :updated-at 50 :title "b"}}})
            (db.chats/update-chats-index! {:workspace-folders workspaces
                                           :chats {"b" {:id "b" :updated-at 50 :title "b" :messages []}}
                                           :deleted-chat-ids #{"a"}}
                                          nil)
            (is (= #{"b"} (set (keys (read-index workspaces))))
                "the deleted chat is not resurrected from disk"))
          (finally (fs/delete-tree tmpdir)))))))

(deftest migrate-legacy-workspace-caches!-test
  (testing "splits legacy blobs (canonical + redundant dirs) into per-chat files, newest chat wins"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/projX"}]
                canonical ^File (cache/workspace-cache-file workspaces "db.transit.json" shared/uri->filename)
                ws-hash (cache/workspaces-hash workspaces shared/uri->filename)
                hash-only-dir (io/file (cache/global-dir) ws-hash)
                hash-only-file (io/file hash-only-dir "db.transit.json")]
            ;; canonical holds an older copy of chat "a"
            (write-transit! canonical
                            {:version db.io/version
                             :chats {"a" {:id "a" :updated-at 100 :title "old-a" :messages []}}})
            ;; a legacy hash-only dir holds a newer "a" plus an extra chat "b"
            (write-transit! hash-only-file
                            {:version db.io/version
                             :chats {"a" {:id "a" :updated-at 200 :title "new-a" :messages []}
                                     "b" {:id "b" :updated-at 50 :title "b" :messages []}}})
            (#'db.migration/migrate-legacy-workspace-caches! workspaces nil)
            (is (= "new-a" (:title (read-chat-cache workspaces "a"))) "newest :updated-at wins on conflict")
            (is (= "b" (:title (read-chat-cache workspaces "b"))))
            (is (= #{"a" "b"} (set (keys (read-index workspaces)))))
            (is (not (fs/exists? canonical)) "legacy blob is renamed away")
            (is (fs/exists? (io/file (str (.getPath canonical) ".bak"))) "legacy blob is kept as rollback insurance")
            (is (not (fs/exists? hash-only-dir)) "redundant dir is removed"))
          (finally (fs/delete-tree tmpdir))))))
  (testing "chats with invalid ids (e.g. nil key from old bugs) are dropped instead of aborting the migration"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/projNil"}]
                canonical (cache/workspace-cache-file workspaces "db.transit.json" shared/uri->filename)]
            (write-transit! canonical
                            {:version db.io/version
                             :chats {nil {:title "nil-keyed garbage" :updated-at 10 :messages []}
                                     "aaaaaaaa-1111-2222-3333-444444444444"
                                     {:id "aaaaaaaa-1111-2222-3333-444444444444"
                                      :title "good" :updated-at 100 :messages []}}})
            (#'db.migration/migrate-legacy-workspace-caches! workspaces nil)
            (is (= "good" (:title (read-chat-cache workspaces "aaaaaaaa-1111-2222-3333-444444444444")))
                "valid chats still migrate")
            (is (= #{"aaaaaaaa-1111-2222-3333-444444444444"} (set (keys (read-index workspaces)))))
            (is (not (fs/exists? canonical)) "migration completes and renames the blob")
            (is (fs/exists? (io/file (str (.getPath ^File canonical) ".bak")))))
          (finally (fs/delete-tree tmpdir))))))
  (testing "a newer per-chat file is not clobbered by a stale legacy blob copy"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/projY"}]
                canonical (cache/workspace-cache-file workspaces "db.transit.json" shared/uri->filename)]
            (db.chats/save-chat! {:workspace-folders workspaces
                                  :chats {"a" {:id "a" :updated-at 300 :title "newer-per-chat" :messages []}}}
                                 "a" nil)
            (write-transit! canonical
                            {:version db.io/version
                             :chats {"a" {:id "a" :updated-at 100 :title "stale-blob" :messages []}}})
            (#'db.migration/migrate-legacy-workspace-caches! workspaces nil)
            (is (= "newer-per-chat" (:title (read-chat-cache workspaces "a"))))
            (is (= "newer-per-chat" (get-in (read-index workspaces) ["a" :title]))))
          (finally (fs/delete-tree tmpdir)))))))

(deftest load-db-from-cache!-loads-index-only-entries-test
  (let [tmpdir (str (fs/create-temp-dir))]
    (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
      (try
        (let [workspaces [{:uri "file:///home/user/load"}]]
          (db.chats/save-chat! {:workspace-folders workspaces
                                :chats {"a" {:id "a" :title "A" :updated-at 100
                                             :messages [{:role "user" :content "hi"}
                                                        {:role "flag" :content {:text "pin"}}]}}}
                               "a" nil)
          (let [db* (atom (assoc db/initial-db :workspace-folders workspaces))]
            (db.migration/load-db-from-cache! db* {} nil)
            (let [a (get-in @db* [:chats "a"])]
              (is (some? a))
              (is (not (contains? a :messages)) "history is not loaded eagerly")
              (is (= 2 (:message-count a)))
              (is (= 1 (:user-message-count a)))
              (is (= ["pin"] (:flags a)))
              (is (= "a" (:id a))))))
        (finally (fs/delete-tree tmpdir))))))

(deftest load-db-from-cache!-reconciles-index-test
  (testing "orphan chat files are re-indexed after index loss"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/heal"}]]
            (db.chats/save-chat! {:workspace-folders workspaces
                                  :chats {"a" {:id "a" :title "A" :updated-at 100
                                               :messages [{:role "user" :content "hi"}]}}}
                                 "a" nil)
            (fs/delete (chats-index-file workspaces))
            (let [db* (atom (assoc db/initial-db :workspace-folders workspaces))]
              (db.migration/load-db-from-cache! db* {} nil)
              (is (= "A" (get-in @db* [:chats "a" :title])) "entry rebuilt from the chat file")
              (is (fs/exists? (chats-index-file workspaces)) "index rewritten after reconciliation")))
          (finally (fs/delete-tree tmpdir))))))
  (testing "index entries whose chat file vanished are dropped and tombstoned"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri "file:///home/user/heal2"}]
                db {:workspace-folders workspaces
                    :chats {"a" {:id "a" :updated-at 1 :messages []}
                            "b" {:id "b" :updated-at 2 :messages []}}}]
            (db.chats/save-chat! db "a" nil)
            (db.chats/save-chat! db "b" nil)
            (fs/delete (chat-cache-file workspaces "b"))
            (let [db* (atom (assoc db/initial-db :workspace-folders workspaces))]
              (db.migration/load-db-from-cache! db* {} nil)
              (is (some? (get-in @db* [:chats "a"])))
              (is (nil? (get-in @db* [:chats "b"])))
              (is (contains? (:deleted-chat-ids @db*) "b")
                  "dropped id is tombstoned against index merge resurrection")
              (is (= #{"a"} (set (keys (read-index workspaces))))
                  "the rewritten on-disk index no longer lists the dropped chat")))
          (finally (fs/delete-tree tmpdir)))))))

(deftest cleanup-old-chats-test
  (let [tmpdir (str (fs/create-temp-dir))]
    (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
      (try
        (let [now (System/currentTimeMillis)
              fifteen-days-ago (- now (* 15 24 60 60 1000))
              two-days-ago (- now (* 2 24 60 60 1000))
              workspaces [{:uri "file:///home/user/cleanup"}]
              db* (atom {:workspace-folders workspaces
                         :chats {"old-chat" {:id "old-chat"
                                             :created-at fifteen-days-ago
                                             :messages [{:role "user" :content [{:type :image :base64 "YWJj"}]}]}
                                 "recent-chat" {:id "recent-chat"
                                                :created-at two-days-ago
                                                :messages [{:role "user" :content "hello"}]}
                                 "old-but-active" {:id "old-but-active"
                                                   :created-at fifteen-days-ago
                                                   :updated-at two-days-ago
                                                   :messages [{:role "user" :content "hi again"}]}
                                 "stale-updated" {:id "stale-updated"
                                                  :created-at fifteen-days-ago
                                                  :updated-at fifteen-days-ago
                                                  :messages [{:role "user" :content "bye"}]}
                                 "no-timestamp" {:id "no-timestamp"
                                                 :messages [{:role "user" :content "hey"}]}}})]
          (doseq [id ["old-chat" "recent-chat" "old-but-active" "stale-updated" "no-timestamp"]]
            (db.chats/save-chat! @db* id nil))
          (testing "deletes stale chats (memory + file), keeps recently updated and chats without timestamps"
            (db.chats/cleanup-old-chats! db* nil 14)
            (is (nil? (get-in @db* [:chats "old-chat"]))
                "Chat older than 14 days should be removed")
            (is (some? (get-in @db* [:chats "recent-chat"]))
                "Chat newer than 14 days should be kept")
            (is (some? (get-in @db* [:chats "old-but-active"]))
                "Chat created long ago but updated recently should be kept")
            (is (nil? (get-in @db* [:chats "stale-updated"]))
                "Chat not updated for more than 14 days should be removed")
            (is (some? (get-in @db* [:chats "no-timestamp"]))
                "Chat without created-at should be kept")
            (is (= #{"old-chat" "stale-updated"} (:deleted-chat-ids @db*))
                "Removed chat ids are tombstoned so index merges cannot resurrect them")
            (is (not (fs/exists? (fs/parent (chat-cache-file workspaces "old-chat"))))
                "retention deletes the entire chat directory, including images")
            (is (not (fs/exists? (chat-cache-file workspaces "stale-updated")))
                "stale chat's cache file is deleted")
            (is (fs/exists? (chat-cache-file workspaces "recent-chat")))
            (is (= #{"recent-chat" "old-but-active" "no-timestamp"} (set (keys (read-index workspaces)))))))
        (finally (fs/delete-tree tmpdir))))))

(deftest cleanup-old-chats-never-prompted-test
  (let [tmpdir (str (fs/create-temp-dir))]
    (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
      (try
        (let [workspaces [{:uri "file:///home/user/never-prompted"}]]
          ;; What ECA up to 0.180.0 left for a new chat whose agent changed
          ;; before its first prompt: a nil chat, saved on shutdown.
          (db.chats/save-all-chats! {:workspace-folders workspaces
                                     :chats {"phantom" nil
                                             "legacy" {:id "legacy"
                                                       :messages [{:role "user" :content "hi"}]}
                                             "recent" {:id "recent" :title "Recent"
                                                       :created-at (System/currentTimeMillis)
                                                       :messages []}}}
                                    nil)
          (let [db* (atom (assoc db/initial-db :workspace-folders workspaces))]
            (db.migration/load-db-from-cache! db* {} nil)
            (is (= 0 (get-in @db* [:chats "phantom" :message-count])))
            ;; A live chat whose first prompt is starting.
            (swap! db* assoc-in [:chats "starting"] {:startup-context "ctx"})
            (testing "removes the chats recorded without ever being prompted"
              (db.chats/cleanup-old-chats! db* nil 30)
              (is (not (contains? (:chats @db*) "phantom")))
              (is (contains? (:deleted-chat-ids @db*) "phantom"))
              (is (not (fs/exists? (chat-cache-file workspaces "phantom"))))
              (is (not (contains? (read-index workspaces) "phantom"))))
            (testing "keeps chats without timestamps that have messages, and live chats"
              (is (some? (get-in @db* [:chats "legacy"])))
              (is (some? (get-in @db* [:chats "recent"])))
              (is (some? (get-in @db* [:chats "starting"]))))))
        (finally (fs/delete-tree tmpdir))))))

(deftest cleanup-old-chats-no-op-test
  (let [now (System/currentTimeMillis)
        two-days-ago (- now (* 2 24 60 60 1000))
        db* (atom {:chats {"recent" {:id "recent"
                                     :created-at two-days-ago
                                     :messages [{:role "user" :content "hi"}]}}
                   :workspace-folders []})
        cache-updated? (atom false)]
    (testing "does not flush the index when nothing to clean"
      (with-redefs [db.chats/update-chats-index! (fn [_ _] (reset! cache-updated? true))]
        (db.chats/cleanup-old-chats! db* nil 14))
      (is (some? (get-in @db* [:chats "recent"])))
      (is (false? @cache-updated?)
          "Should not flush the index when no chats were removed"))))

(deftest cleanup-old-chats-disabled-test
  (let [now (System/currentTimeMillis)
        fifteen-days-ago (- now (* 15 24 60 60 1000))
        db* (atom {:chats {"old-chat" {:id "old-chat"
                                       :created-at fifteen-days-ago
                                       :messages [{:role "user" :content "hi"}]}}
                   :workspace-folders []})
        cache-updated? (atom false)]
    (testing "does not clean up when retention-days is 0"
      (with-redefs [db.chats/update-chats-index! (fn [_ _] (reset! cache-updated? true))]
        (db.chats/cleanup-old-chats! db* nil 0))
      (is (some? (get-in @db* [:chats "old-chat"]))
          "Old chat should be kept when cleanup is disabled")
      (is (false? @cache-updated?)))))

(deftest resolve-trust-test
  (let [db {:chats {"root"      {:id "root" :trust true}
                    "sub"       {:id "sub" :parent-chat-id "root"}
                    "sub-own"   {:id "sub-own" :parent-chat-id "root" :trust false}
                    "mid"       {:id "mid" :parent-chat-id "root"}
                    "leaf"      {:id "leaf" :parent-chat-id "mid"}
                    "no-trust"  {:id "no-trust"}
                    "deny-root" {:id "deny-root" :trust false}
                    "deny-sub"  {:id "deny-sub" :parent-chat-id "deny-root"}
                    "loop"      {:id "loop" :parent-chat-id "loop"}}}]
    (testing "returns the chat's own trust when set"
      (is (true? (db/resolve-trust db "root"))))
    (testing "a running subagent with no own trust inherits the parent's trust toggled after spawn (#504)"
      (is (true? (db/resolve-trust db "sub"))))
    (testing "a nested subagent inherits trust from the root of the chain"
      (is (true? (db/resolve-trust db "leaf"))))
    (testing "the subagent's own trust takes precedence over the parent"
      (is (false? (db/resolve-trust db "sub-own"))))
    (testing "an explicit false is respected (inherited, not treated as unset)"
      (is (false? (db/resolve-trust db "deny-sub"))))
    (testing "returns nil when no chat in the chain has trust set"
      (is (nil? (db/resolve-trust db "no-trust"))))
    (testing "returns nil for an unknown chat-id"
      (is (nil? (db/resolve-trust db "missing"))))
    (testing "a self-referential parent chain terminates instead of looping forever"
      (is (nil? (db/resolve-trust db "loop"))))))

(deftest root-chat-id-test
  (let [db {:chats {"root"   {:id "root"}
                    "sub"    {:id "sub" :parent-chat-id "root"}
                    "mid"    {:id "mid" :parent-chat-id "root"}
                    "leaf"   {:id "leaf" :parent-chat-id "mid"}
                    "orphan" {:id "orphan" :parent-chat-id "deleted"}
                    "loop"   {:id "loop" :parent-chat-id "loop"}}}]
    (testing "a top-level chat is its own root"
      (is (= "root" (#'db/root-chat-id db "root"))))
    (testing "a subagent resolves to the chat that spawned it"
      (is (= "root" (#'db/root-chat-id db "sub"))))
    (testing "a nested chain resolves to its top-level chat"
      (is (= "root" (#'db/root-chat-id db "leaf"))))
    (testing "stops at the last existing chat when the parent is gone"
      (is (= "orphan" (#'db/root-chat-id db "orphan"))))
    (testing "an unknown chat-id resolves to itself"
      (is (= "missing" (#'db/root-chat-id db "missing"))))
    (testing "a self-referential parent chain terminates instead of looping forever"
      (is (= "loop" (#'db/root-chat-id db "loop"))))))

(deftest update-remembered-approvals-test
  (let [db {:chats {"root" {:id "root"}
                    "sub" {:id "sub" :parent-chat-id "root"}}}
        remember (fn [db chat-id tool]
                   (db/update-remembered-approvals db chat-id assoc-in [tool :remember-to-approve?] true))]
    (testing "a subagent remembers in its root chat, shared by the whole chat session"
      (let [db (remember db "sub" "eca__write_file")]
        (is (= {"eca__write_file" {:remember-to-approve? true}}
               (get-in db [:chats "root" :remembered-approvals])
               (db/remembered-approvals db "root")
               (db/remembered-approvals db "sub")))
        (is (not (contains? (get-in db [:chats "sub"]) :remembered-approvals)))))
    (testing "ending up empty drops the key"
      (is (= db (-> db
                    (remember "root" "eca__write_file")
                    (db/update-remembered-approvals "root" (constantly nil))))))
    (testing "an unknown chat never seeds a phantom chat entry"
      (is (= db (remember db "missing" "eca__write_file"))))))

(deftest atomic-upsert-cache-test
  (testing "writes via tmp file then atomically renames so a crash mid-write cannot truncate the destination"
    (let [tmpdir (str (fs/create-temp-dir))
          cache-file (File. ^String tmpdir "db.transit.json")
          tmp-file (File. (str (.getPath cache-file) ".tmp"))
          upsert! @#'db.io/upsert-cache!]
      (try
        (upsert! {:version db.io/version :chats {"c1" {:id "c1"}}} cache-file nil)
        (is (.exists cache-file) "destination should exist after a successful write")
        (is (not (.exists tmp-file)) "tmp file should be cleaned up after the rename")
        (is (= db.io/version (:version (read-transit-file cache-file)))
            "written payload should round-trip")
        (finally (fs/delete-tree tmpdir))))))

(deftest stale-tmp-does-not-corrupt-next-write-test
  (testing "a leftover .tmp file from a previous crashed save is replaced cleanly by the next save"
    (let [tmpdir (str (fs/create-temp-dir))
          cache-file (File. ^String tmpdir "db.transit.json")
          tmp-file (File. (str (.getPath cache-file) ".tmp"))
          upsert! @#'db.io/upsert-cache!]
      (try
        (io/make-parents tmp-file)
        (spit tmp-file "garbage from a previous crash")
        (upsert! {:version db.io/version :chats {"c1" {:id "c1"}}} cache-file nil)
        (is (.exists cache-file))
        (is (not (.exists tmp-file))
            "stale .tmp from a previous run should not survive the next save")
        (is (= db.io/version (:version (read-transit-file cache-file))))
        (finally (fs/delete-tree tmpdir))))))

(deftest upsert-cache!-handles-concurrent-writers-test
  (testing "many threads writing to the same cache-file do not error and leave a valid snapshot"
    (let [tmpdir (str (fs/create-temp-dir))
          cache-file (File. ^String tmpdir "db.transit.json")
          upsert! @#'db.io/upsert-cache!
          n 32
          payloads (mapv (fn [i] {:version db.io/version
                                  :chats {"c" {:id (str "c" i)}}})
                         (range n))]
      (try
        (let [start-gate (java.util.concurrent.CountDownLatch. 1)
              futs (mapv (fn [payload]
                           (future
                             (.await start-gate)
                             (upsert! payload cache-file nil)))
                         payloads)]
          (.countDown start-gate)
          (doseq [f futs] @f))
        (is (.exists cache-file)
            "destination should exist after concurrent writes")
        (let [final (read-transit-file cache-file)]
          (is (= db.io/version (:version final))
              "destination should round-trip as a valid Transit payload")
          (is (some #(= % final) payloads)
              "final destination should equal one of the written snapshots (last-writer-wins)"))
        (let [stragglers (->> (.listFiles (File. ^String tmpdir))
                              (filter (fn [^File f]
                                        (.endsWith (.getName f) ".tmp"))))]
          (is (empty? stragglers)
              "no leftover *.tmp files should remain after the writers finish"))
        (finally (fs/delete-tree tmpdir))))))

(deftest sync-auth-from-cache!-adopts-fresher-disk-tokens-test
  (testing "when on-disk :auth has a different :expires-at, in-memory state is overwritten"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [fresh-auth {:type :auth/oauth
                            :mode :max
                            :step :login/done
                            :refresh-token "fresh-refresh"
                            :api-key "fresh-access"
                            :expires-at 9999999999}
                disk-db (atom {:auth {"anthropic" fresh-auth}})
                _ (db.global-cache/update-global-cache! @disk-db nil)
                stale-mem (atom {:auth {"anthropic" {:type :auth/oauth
                                                     :mode :max
                                                     :step :login/done
                                                     :refresh-token "stale-refresh"
                                                     :api-key "stale-access"
                                                     :expires-at 1000}}})
                updated? (db.global-cache/sync-auth-from-cache! stale-mem "anthropic" nil)]
            (is updated?)
            (is (= "fresh-refresh" (get-in @stale-mem [:auth "anthropic" :refresh-token])))
            (is (= "fresh-access" (get-in @stale-mem [:auth "anthropic" :api-key])))
            (is (= 9999999999 (get-in @stale-mem [:auth "anthropic" :expires-at]))))
          (finally (fs/delete-tree tmpdir)))))))

(deftest sync-auth-from-cache!-noop-when-disk-matches-memory-test
  (testing "when on-disk :expires-at matches memory, no update happens"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [auth {:type :auth/oauth
                      :refresh-token "same"
                      :api-key "same"
                      :expires-at 7777}
                disk-db (atom {:auth {"anthropic" auth}})
                _ (db.global-cache/update-global-cache! @disk-db nil)
                mem (atom {:auth {"anthropic" auth}})
                updated? (db.global-cache/sync-auth-from-cache! mem "anthropic" nil)]
            (is (not updated?))
            (is (= auth (get-in @mem [:auth "anthropic"]))))
          (finally (fs/delete-tree tmpdir)))))))

(deftest sync-auth-from-cache!-noop-when-no-disk-cache-test
  (testing "when no global cache file exists, returns falsy and leaves memory untouched"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [mem (atom {:auth {"anthropic" {:refresh-token "x" :expires-at 1}}})
                updated? (db.global-cache/sync-auth-from-cache! mem "anthropic" nil)]
            (is (not updated?))
            (is (= "x" (get-in @mem [:auth "anthropic" :refresh-token]))))
          (finally (fs/delete-tree tmpdir)))))))

(deftest with-global-cache-lock-runs-body-and-releases-test
  (testing "the lock can be acquired sequentially without leaking handles"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [ran (atom 0)]
            (db.global-cache/with-global-cache-lock (swap! ran inc))
            (db.global-cache/with-global-cache-lock (swap! ran inc))
            (is (= 2 @ran)))
          (finally (fs/delete-tree tmpdir)))))))

(deftest with-global-cache-lock-is-reentrant-test
  (testing "nesting the lock in the same thread doesn't throw OverlappingFileLockException"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (is (= :inner (db.global-cache/with-global-cache-lock
                          (db.global-cache/with-global-cache-lock :inner))))
          (is (= :again (db.global-cache/with-global-cache-lock :again)))
          (finally (fs/delete-tree tmpdir)))))))

(deftest update-global-auth-cache!-test
  (testing "writes only the given provider, keeping entries other processes saved"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [peer-fresh {:refresh-token "peer-fresh" :expires-at 9999999999}]
            (db.global-cache/update-global-cache! {:auth {"anthropic" peer-fresh
                                                          "anthropic-work" {:refresh-token "old"}}
                                                   :mcp-auth {"server" {:access-token "mcp"}}}
                                                  nil)
            (db.global-cache/update-global-auth-cache! {:auth {"anthropic" {:refresh-token "mine-stale" :expires-at 1000}
                                                               "anthropic-work" {:refresh-token "rotated"}}}
                                                       "anthropic-work"
                                                       nil)
            (let [disk (atom {:auth {"anthropic" {} "anthropic-work" {}}})]
              (db.global-cache/sync-auth-from-cache! disk "anthropic" nil)
              (is (= peer-fresh (get-in @disk [:auth "anthropic"]))))
            (let [disk (db.io/read-transit-file (io/file tmpdir "db.transit.json"))]
              (is (= "rotated" (get-in disk [:auth "anthropic-work" :refresh-token])))
              (is (= {:access-token "mcp"} (get-in disk [:mcp-auth "server"])))))
          (finally (fs/delete-tree tmpdir))))))

  (testing "removes the provider entry when it is gone from memory"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (db.global-cache/update-global-cache! {:auth {"anthropic" {:api-key "a"} "openai" {:api-key "o"}}} nil)
          (db.global-cache/update-global-auth-cache! {:auth {}} "openai" nil)
          (is (= {"anthropic" {:api-key "a"}}
                 (:auth (db.io/read-transit-file (io/file tmpdir "db.transit.json")))))
          (finally (fs/delete-tree tmpdir))))))

  (testing "falls back to a whole write when there is no disk cache yet"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (db.global-cache/update-global-auth-cache! {:auth {"anthropic" {:api-key "a"}}} "anthropic" nil)
          (is (= {"anthropic" {:api-key "a"}}
                 (:auth (db.io/read-transit-file (io/file tmpdir "db.transit.json")))))
          (finally (fs/delete-tree tmpdir)))))))

(deftest with-global-cache-lock-serializes-concurrent-threads-test
  (testing "two threads acquiring the lock cannot interleave inside the body"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [inside (atom 0)
                max-inside (atom 0)
                iterations 50
                worker (fn []
                         (dotimes [_ iterations]
                           (db.global-cache/with-global-cache-lock
                             (let [v (swap! inside inc)]
                               (swap! max-inside max v)
                               ;; small spin so a non-locking impl would observe overlap
                               (Thread/sleep 1)
                               (swap! inside dec)))))
                f1 (future (worker))
                f2 (future (worker))]
            @f1 @f2
            (is (= 1 @max-inside)
                "no two threads should ever be inside the locked body at the same time"))
          (finally (fs/delete-tree tmpdir)))))))

(deftest stamp-chat-ids-test
  (testing "every chat value gets its map key as :id"
    (is (= {"a" {:id "a" :title "A"}
            "b" {:id "b"}}
           (db.chats/stamp-chat-ids {"a" {:title "A"}
                                     "b" {}}))))
  (testing "a stale/mismatched :id is corrected to the map key"
    (is (= {"a" {:id "a"}}
           (db.chats/stamp-chat-ids {"a" {:id "wrong"}}))))
  (testing "nil chats normalize to an empty map"
    (is (= {} (db.chats/stamp-chat-ids nil)))))

(deftest chats-index-persists-workspaces-test
  (testing "the chats index records the workspace root paths so offline readers can tell which workspace the chats belong to"
    (let [tmpdir (str (fs/create-temp-dir))]
      (with-redefs [cache/global-dir (constantly (io/file tmpdir))]
        (try
          (let [workspaces [{:uri (h/file-uri "file:///home/user/my-proj")}]
                db {:workspace-folders workspaces
                    :chats {"a" {:id "a" :title "A" :updated-at 100 :messages []}}}]
            (db.chats/save-chat! db "a" nil)
            (is (= [(h/file-path "/home/user/my-proj")]
                   (:workspaces (read-transit-file (chats-index-file workspaces))))))
          (finally (fs/delete-tree tmpdir)))))))
