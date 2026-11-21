(ns eca.modules.memory.store
  "Memory storage layout, path resolution, frontmatter validation, and scanning
   across per-project and global Markdown note directories."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [eca.cache :as cache]
   [eca.config :as config]
   [eca.digest :as digest]
   [eca.logger :as logger]
   [eca.shared :as shared])
  (:import
   [java.io File]
   [java.nio.file Path]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[MEMORY]")

(defn abs-path
  "Canonical absolute path string shared as the join key across scan, locate, and usage."
  ^String [path]
  (shared/normalize-path path))

(defn memory-root-dir
  "Root directory for personal memory: `<XDG_DATA_HOME or ~/.local/share>/eca/memory`."
  ^File []
  (let [xdg-data-home (or (not-empty (config/get-env "XDG_DATA_HOME"))
                          (io/file (config/user-home) ".local" "share"))]
    (io/file xdg-data-home "eca" "memory")))

(defn global-dir
  "Global memory directory: `<memory-root>/global`."
  ^File []
  (io/file (memory-root-dir) "global"))

(def ^:private max-slug-readable-chars 64)

(defn ^:private short-path-hash ^String [^String s]
  (subs (digest/sha-256-hex s) 0 8))

(defn ^:private project-identity [path]
  (-> path abs-path cache/canonicalize-workspace-path abs-path))

(defn ^:private identity-slug
  "Stable `<tail>-<8-char-hash>` slug for a `project-identity` path."
  [canonical]
  (let [dashed (string/replace canonical #"[^A-Za-z0-9]+" "-")
        tail (subs dashed (max 0 (- (count dashed) max-slug-readable-chars)))
        readable (string/replace tail #"^-+|-+$" "")]
    (if (seq readable)
      (format "%s-%s" readable (short-path-hash canonical))
      (short-path-hash canonical))))

(defn project-slug
  "Stable `<tail>-<8-char-hash>` slug for a workspace path (worktrees share one slug)."
  [path]
  (identity-slug (project-identity path)))

(defn ^:private slug-dir
  "Memory directory of the project with `slug`: `<memory-root>/projects/<slug>`."
  ^File [slug]
  (io/file (memory-root-dir) "projects" slug))

(defn ^:private workspace-paths [db]
  (into []
        (keep #(some-> (:uri %) shared/uri->filename))
        (:workspace-folders db)))

(def ^:private global-label "global")

(defn ^:private root-basename [canonical-root]
  (or (not-empty (fs/file-name canonical-root))
      canonical-root))

(defn ^:private unique-labels
  "Disambiguates duplicate root basenames (or one named `global`) with their short hash."
  [project-dirs]
  (let [counts (frequencies (map :label project-dirs))]
    (mapv (fn [{:keys [label] :as entry}]
            (cond-> (dissoc entry ::canonical)
              (or (> (counts label) 1) (= global-label label))
              (assoc :label (str label " (" (short-path-hash (::canonical entry)) ")"))))
          project-dirs)))

(defn memory-dirs
  "Ordered vector of `{:dir :trash :tier :label}` for this chat: deduplicated
   project dirs (worktrees share one), then the global dir. `:trash` is the
   dir's own trash under `<memory-root>/trash`."
  [db]
  (let [trash (io/file (memory-root-dir) "trash")]
    (conj (unique-labels
           (into []
                 (comp (map (fn [root]
                              (let [canonical (project-identity root)
                                    slug (identity-slug canonical)]
                                {:dir (abs-path (slug-dir slug))
                                 :trash (abs-path (io/file trash "projects" slug))
                                 :tier :project
                                 :label (root-basename canonical)
                                 ::canonical canonical})))
                       (distinct))
                 (workspace-paths db)))
          {:dir (abs-path (global-dir))
           :trash (abs-path (io/file trash "global"))
           :tier :global
           :label global-label})))

(defn markdown-file?
  "True when `path` has a `.md` extension (case-insensitive)."
  [path]
  (= "md" (some-> (fs/extension path) string/lower-case)))

(defn hidden-note-path?
  "True when `local-path` or any ancestor below `dir` is hidden."
  [dir local-path]
  (let [root (fs/path dir)]
    (loop [p (fs/path local-path)]
      (when (and p (not= p root))
        (or (try (fs/hidden? p) (catch java.nio.file.NoSuchFileException _ false))
            (recur (fs/parent p)))))))

(defn ^:private resolve-parent-and-leaf
  "Resolves symlinks through the parent directory (matching POSIX `symlink/..`)
   without following a symlink on the leaf itself."
  [^Path p]
  (let [raw-leaf (fs/file-name p)]
    (cond
      (nil? raw-leaf) nil
      (or (= "." raw-leaf) (= ".." raw-leaf))
      (let [resolved (fs/path (abs-path p))]
        (when-let [parent (fs/parent resolved)]
          [(str parent) (fs/file-name resolved)]))
      :else
      (when-let [parent (fs/parent p)]
        [(abs-path parent) raw-leaf]))))

(defn locate-memory-path
  "Returns `{:dir :path :link?}` when `path` resolves inside one of the chat's
   memory dirs (resolving parent symlinks, not leaf symlinks), or nil."
  [db path]
  (when path
    (when-let [[real-parent leaf] (resolve-parent-and-leaf (fs/absolutize path))]
      (when-let [dir (some #(when (shared/path-inside-root? real-parent %) %)
                           (map :dir (memory-dirs db)))]
        (let [local (fs/path real-parent leaf)]
          {:dir dir
           :path (str local)
           :link? (fs/sym-link? local)})))))

(defn indexable-memory-path
  "Returns the canonical path key for a visible, non-link `.md` note in a
   memory dir, or nil. Short-circuits on non-`.md` paths."
  [db path]
  (when (and path (markdown-file? path))
    (when-let [{:keys [dir path link?]} (locate-memory-path db path)]
      (when (and (not link?)
                 (not (hidden-note-path? dir path)))
        path))))

(defn ^:private create-dirs!
  "Idempotently creates `dirs`, logging per-dir failures without throwing."
  [dirs]
  (doseq [dir dirs]
    (try
      (fs/create-dirs dir)
      (catch Throwable e
        (logger/warn logger-tag "Could not create memory dir" dir e)))))

(defn pre-create-dirs!
  "Idempotently creates all memory dirs for `db` and their trash dirs, so a
   note can be moved into its trash: `move_file` does not create folders.
   Never throws."
  [db]
  (try
    (create-dirs! (mapcat (juxt :dir :trash) (memory-dirs db)))
    (catch Throwable e
      (logger/warn logger-tag "Could not pre-create memory dirs" e))))

(defn trash-path?
  "True when `path` lies inside any trash dir of `db`."
  [db path]
  (let [path (abs-path path)]
    (some #(shared/path-inside-root? path %) (map :trash (memory-dirs db)))))

(def ^:private max-tags 4)

(defn ^:private normalize-tags
  "Normalizes a YAML list or comma-separated string to at most `max-tags`
   distinct lowercase tags."
  [tags]
  (->> (cond
         (string? tags) (string/split tags #",")
         (sequential? tags) (filter string? tags)
         :else [])
       (map (comp string/lower-case string/trim))
       (remove string/blank?)
       distinct
       (take max-tags)
       vec))

(defn ^:private parsed-content-error
  "One line: it is also the scan's skip reason, which `/memories` shows in a list."
  [{:keys [name description]}]
  (let [missing (for [[k v] [["name" name] ["description" description]]
                      :when (string/blank? (some-> v str string/trim))]
                  (str "`" k "`"))]
    (when (seq missing)
      (format (str "Invalid memory file content: YAML frontmatter is missing required %s %s"
                   " (memory files need non-blank name and description); fix and retry.")
              (if (next missing) "keys" "key")
              (string/join " and " missing)))))

(defn ^:private parse-error-message [e]
  (format "Invalid memory file content: YAML frontmatter does not parse (%s); fix and retry."
          (ex-message e)))

(defn ^:private non-text-field-message [field]
  (format (str "Invalid memory file content: `%s` has a value that YAML does not read as text (a date, a number,"
               " or a word such as `yes`), so the index would show different text. Put the value in single"
               " quotes, for example `%s: '2026-11-12'`, and retry.")
          field field))

(defn ^:private non-text-tags? [tags]
  (cond
    (or (nil? tags) (string? tags)) false
    (sequential? tags) (some #(not (or (nil? %) (string? %))) tags)
    :else true))

(def ^:private non-text-tags-message
  (str "Invalid memory file content: `tags` has a value that YAML does not read as text (a number such as"
       " `679`, or a word such as `yes`), so the tag would be lost. Put the whole tags value in single quotes,"
       " for example `tags: 'auth, 679'`, and retry."))

(defn ^:private base-entry [path {:keys [name description type tags body]}]
  (let [type (some-> type str string/trim)]
    {:path path
     :name (some-> name str string/trim)
     :description (some-> description str string/trim)
     :type (if (string/blank? type) "note" type)
     :tags (normalize-tags tags)
     :body body}))

(defn ^:private parse-memory-file
  "Parses one memory file into `{:ok <entry>}` or `{:skip <reason>}` (logged)."
  [file]
  (let [result
        (try
          ;; Read outside the inner try so I/O errors are not reported as YAML errors.
          (let [content (slurp (str file))
                parsed (try
                         (shared/parse-md content)
                         (catch Exception e
                           {::parse-error (parse-error-message e)}))]
            (if-let [error (or (::parse-error parsed)
                               (parsed-content-error parsed))]
              {:skip error}
              {:ok (base-entry (abs-path file) parsed)}))
          (catch Throwable e
            {:skip (str "cannot read file: "
                        (first (string/split-lines (str (ex-message e)))))}))]
    (when-let [reason (:skip result)]
      (logger/warn logger-tag "Skipping memory file" reason file))
    result))

(defn note-hash
  "Content hash of a note's name, type, description, and body (excluding tags and mtime)."
  [{:keys [name type description body]}]
  (digest/sha-256-hex (pr-str [name type description body])))

(defn note-content-error
  "Validates note frontmatter (YAML syntax, non-blank `name`/`description`, and
   string-typed scalars/tags). Returns an error string or nil."
  [content]
  (try
    (let [parsed (shared/parse-md content)
          errors (concat [(parsed-content-error parsed)]
                         (for [field [:name :description]
                               :let [value (get parsed field)]
                               :when (and (some? value) (not (string? value)))]
                           (non-text-field-message (name field)))
                         [(when (non-text-tags? (:tags parsed)) non-text-tags-message)])]
      (some->> (seq (remove nil? errors)) (string/join "\n")))
    (catch Exception e
      (parse-error-message e))))

(def ^:private link-reason
  (str "not indexed: this is a link. ECA reads only regular files inside the memory directories;"
       " to keep memory somewhere else, link the whole memory directory instead."))

(defn ^:private scan-dir
  "Scans `.md` files under one memory dir (skipping symlinks and non-regular
   files), returning `{:entries :skipped}` sorted newest-first, or nil."
  [{:keys [dir tier label]}]
  (when (fs/directory? dir)
    (let [files (filter #(and (markdown-file? %)
                              (or (fs/sym-link? %)
                                  (not (fs/directory? %))))
                        (fs/glob dir "**"))
          skip (fn [acc path reason]
                 (update acc :skipped conj {:path path :tier tier :label label :reason reason}))
          {:keys [entries skipped]}
          (reduce (fn [acc f]
                    (cond
                      (fs/sym-link? f)
                      (skip acc (str f) link-reason)

                      (not (fs/regular-file? f))
                      (skip acc (str f) "not indexed: not a regular file.")

                      :else
                      (let [{entry :ok reason :skip} (parse-memory-file f)
                            mtime-ms (.lastModified ^File (fs/file f))]
                        (if entry
                          (update acc :entries conj (assoc entry
                                                           :dir dir :tier tier :label label
                                                           :mtime-ms mtime-ms
                                                           ;; Seeded from mtime; refined from body-hash in `usage/enrich`.
                                                           :updated-at-ms mtime-ms))
                          (skip acc (abs-path f) reason)))))
                  {:entries [] :skipped []}
                  files)]
      {:entries (sort-by :updated-at-ms > entries)
       :skipped skipped})))

(defn scan-memories
  "Scans all memory dirs for `db`, returning `{:entries :skipped}` in dir order."
  [db]
  (reduce (partial merge-with into)
          {:entries [] :skipped []}
          (keep scan-dir (memory-dirs db))))
