(ns eca.db.images
  "Per-chat image files. Only the on-disk history uses references."
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [babashka.fs :as fs]
   [eca.db.io :as db.io]
   [eca.digest :as digest]
   [eca.logger :as logger]
   [eca.message-sanitize :as message-sanitize])
  (:import
   [java.util Base64]))

(set! *warn-on-reflection* true)

;; Opaque keys so EDN imports can't supply cached digests or file references.
(def ^:private image-key (Object.))
(def ^:private unavailable-key (Object.))

(defn ^:private update-images [message f]
  (if (= "image_generation_call" (:role message))
    (update message :content f)
    (message-sanitize/update-blocks message
                                   (fn [blocks]
                                     (mapv #(if (#{:image "image"} (:type %)) (f %) %) blocks)))))

(defn ^:private image-info [{:keys [base64] :as block} chat-id]
  (let [[payload :as cached] (get (meta block) image-key)]
    ;; assoc preserves metadata, even when replacing the payload. The digest
    ;; names the canonical base64 string, not the decoded file.
    (if (identical? payload base64)
      cached
      [base64 (digest/sha-256-hex base64) chat-id])))

(defn ^:private prepare-block [chat-id block]
  (if (string? (:base64 block))
    (vary-meta block assoc image-key (image-info block chat-id))
    block))

(defn prepare-message
  "Remember each image's digest in memory when the message enters history."
  [chat-id message]
  (update-images message #(prepare-block chat-id %)))

(def ^:private image-name #"[0-9a-f]{64}")

(defn ^:private images-dir [dir chat-id]
  (let [chat-dir (io/file dir (db.io/chat-stem chat-id))
        images (io/file chat-dir "images")]
    (when (or (fs/sym-link? chat-dir) (fs/sym-link? images))
      (throw (ex-info "Unexpected link in chat cache" {:chat-id chat-id})))
    images))

(defn ^:private store-image! [dir chat-id images [^String payload hash source-id]]
  (let [dest (io/file images hash)]
    (or (when (not= chat-id source-id)
          ;; A fork owns its own name. The source may already be gone.
          (try
            (io/make-parents dest)
            (fs/create-link dest (io/file (images-dir dir source-id) hash))
            (catch Exception _ nil)))
        ;; Leave malformed or non-canonical input inline rather than changing it.
        (when-let [data (try (.decode (Base64/getDecoder) payload)
                             (catch IllegalArgumentException _ nil))]
          (when (= payload (.encodeToString (Base64/getEncoder) data))
            (db.io/atomic-write! dest #(fs/write-bytes % data)))))))

(defn externalize!
  "Write missing images and return [chat-with-references unused-files]."
  [dir {:keys [id messages] :as chat}]
  (let [images (images-dir dir id)
        existing (when (fs/exists? images)
                   (into #{} (comp (map fs/file-name) (filter #(re-matches image-name %))) (fs/list-dir images)))
        used (volatile! #{})
        store (fn [block]
                (let [info (when (string? (:base64 block)) (image-info block id))
                      hash (or (second info) (::sha256 block))]
                  ;; An unopened chat being renamed already has references.
                  (if (and hash (or (not info) (contains? @used hash) (contains? existing hash)
                                    (store-image! dir id images info)))
                    (do (vswap! used conj hash)
                        (-> block (dissoc :base64) (assoc ::sha256 hash)))
                    block)))
        save-message (fn [message]
                       (let [[content original] (get (meta message) unavailable-key)]
                         (update-images (if (and original (identical? content (:content message)))
                                          (merge message original)
                                          message)
                                        store)))
        chat (cond-> chat messages (update :messages #(mapv save-message %)))]
    [chat (map #(io/file images %) (set/difference existing @used))]))

(defn ^:private read-image [images hash]
  (when-not (and (string? hash) (re-matches image-name hash))
    (throw (ex-info "Invalid image reference" {})))
  (let [file (io/file images hash)
        payload (.encodeToString (Base64/getEncoder) (fs/read-all-bytes file))]
    (when-not (= hash (digest/sha-256-hex payload))
      (throw (ex-info "Corrupt chat image" {:file file})))
    payload))

(defn restore
  "Restore base64 in memory. An unavailable image must not make the chat unreadable."
  [dir chat-id chat]
  (logger/with-chat-context chat-id (:parent-chat-id chat)
    (let [images (images-dir dir chat-id)
          load-image (memoize (fn [hash]
                                (try
                                  (read-image images hash)
                                  (catch Exception e
                                    (logger/warn "[DB] Could not restore chat image" (ex-message e))
                                    nil))))
          placeholder {:type :text :text "[Image unavailable]"}
          restore-message
          (fn [message]
            (let [missing? (volatile! false)
                  restore-block (fn [{:keys [::sha256] :as block}]
                                  (if-not sha256
                                    (prepare-block chat-id block)
                                    (if-let [payload (load-image sha256)]
                                      (-> block (dissoc ::sha256) (assoc :base64 payload)
                                          (vary-meta assoc image-key [payload sha256 chat-id]))
                                      (do (vreset! missing? true) placeholder))))
                  restored (update-images message restore-block)]
              (if-not @missing?
                restored
                ;; Keep the disk references for a later retry, not the placeholder.
                (let [visible (if (= "image_generation_call" (:role message))
                                (assoc message :role "assistant" :content [placeholder])
                                restored)]
                  (vary-meta visible assoc unavailable-key [(:content visible) (select-keys message [:role :content])])))))]
      (cond-> chat (:messages chat) (update :messages #(mapv restore-message %))))))
