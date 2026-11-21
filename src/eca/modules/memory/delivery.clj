(ns eca.modules.memory.delivery
  "Delivers a full index for a new context window or new index limits.
   For note changes, delivers the shorter of the change list and full index.
   State lives in the previous block's `:data` on the message."
  (:require
   [babashka.fs :as fs]
   [eca.db :as db]
   [eca.logger :as logger]
   [eca.modules.memory.render :as m.memory.render]
   [eca.modules.memory.store :as m.memory.store]
   [eca.modules.memory.usage :as m.memory.usage]
   [eca.shared :as shared]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[MEMORY]")

(defn ^:private current-state
  "Map of path -> `{:hash :name :label}` for all valid notes, including unlisted ones."
  [entries]
  (into {}
        (map (fn [{:keys [path name label] :as entry}]
               [path {:hash (m.memory.store/note-hash entry) :name name :label label}]))
        entries))

(defn ^:private block-state [message module-id]
  (let [content (:content message)]
    (when (sequential? content)
      (some (fn [block]
              (when (= module-id (:module block))
                (:data block)))
            (reverse content)))))

(defn ^:private last-state
  "Returns `[state messages-after]` for the last block of `module-id` in the
   `window` vector, or nil."
  [window module-id]
  (loop [idx (dec (count window))]
    (when-not (neg? idx)
      (if-let [state (block-state (nth window idx) module-id)]
        [state (subvec window (inc idx))]
        (recur (dec idx))))))

(def ^:private write-tool-path-keys
  {"write_file" ["path"]
   "edit_file" ["path"]
   "move_file" ["source" "destination"]})

(defn ^:private path-arg
  "The path a tool call got as argument `k`, or nil when it is not text, as
   in a call the model sent with broken arguments."
  [arguments k]
  (let [v (get arguments k)]
    (when (string? v)
      v)))

(defn ^:private targeted-note-paths
  "Known note paths (in `previous` or `current`) targeted by non-rejected
   file-write tools in `messages`, so external edits and `A -> B -> A` reversals
   still refresh on the next turn."
  [messages db previous current]
  (into #{}
        (comp (filter (fn [{:keys [role content]}]
                        (and (= "tool_call_output" role)
                             (= "eca" (:server content))
                             (not (:rejection-reason content)))))
              (mapcat (fn [{:keys [content]}]
                        (keep #(some->> (path-arg (:arguments content) %)
                                        (m.memory.store/locate-memory-path db)
                                        :path)
                              (get write-tool-path-keys (:name content)))))
              (filter #(or (contains? previous %)
                           (contains? current %))))
        messages))

(defn ^:private changed-paths [previous current targeted]
  (into targeted
        (filter #(not= (:hash (get previous %))
                       (:hash (get current %))))
        (concat (keys previous) (keys current))))

(defn ^:private change-items
  "Change items for `changed` paths: current entries in scan order, then notes
   from `previous` that left the index (notes created and deleted between scans
   are not reported)."
  [entries changed previous skipped]
  (let [current-paths (into #{} (map :path) entries)
        skipped-paths (into #{} (map :path) skipped)]
    (concat
     (keep (fn [{:keys [path label] :as entry}]
             (when (contains? changed path)
               {:label label :entry entry}))
           entries)
     (map (fn [path]
            (let [{:keys [label name]} (get previous path)]
              {:label label
               :name name
               :invalid? (contains? skipped-paths path)
               :unindexed? (fs/exists? path)}))
          (remove current-paths changed)))))

(defn ^:private choose-block
  "Picks the shorter of the change list and full index (full index wins ties)."
  [entries changed previous full-index skipped]
  (let [changes (m.memory.render/changes-context (change-items entries changed previous skipped))
        full-tokens (:tokens full-index)]
    (if (and full-tokens (>= (shared/estimate-tokens changes) full-tokens))
      (:content full-index)
      changes)))

(defn turn-block
  "Returns `{:text :data}` for the next user request in `window`, or nil when
   unchanged, disabled (`:max-tokens` of `limits` <= 0), or on error
   (fail-open). `limits` is the index's `{:max-entries :max-tokens}`."
  [{:keys [chat-id db limits window module-id]}]
  (logger/with-chat-context chat-id (db/parent-chat-id db chat-id)
    (try
      (m.memory.store/pre-create-dirs! db)
      (when (pos? (:max-tokens limits))
        (let [{:keys [entries skipped]} (m.memory.usage/ranked-scan db)
              current (current-state entries)
              [{previous :notes old-limits :limits} after-previous] (last-state window module-id)
              refresh? (not= limits old-limits)
              changed (when previous
                        (changed-paths previous current (targeted-note-paths after-previous db previous current)))]
          (when (or (seq changed) (and refresh? (seq entries)))
            (let [index (m.memory.render/index-context (assoc limits :entries entries))]
              ;; `or`, not `if refresh?`: a refresh without an index (no note
              ;; left, or none fits) must still report the changes
              (when-let [text (or (when refresh? (:content index))
                                  (when (seq changed) (choose-block entries changed previous index skipped)))]
                {:text text :data {:notes current :limits limits}})))))
      (catch Throwable e
        (logger/warn logger-tag "Memory block failed; continuing without memory" e)
        nil))))
