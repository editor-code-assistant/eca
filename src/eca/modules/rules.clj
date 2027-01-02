(ns eca.modules.rules
  "The `:eca/rules` module: rules from the config and from global and project
   files, given to the model in the system prompt, and path-scoped rules, which
   the model gets with its first tool call for a matching file."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as string]
   [babashka.fs :as fs]
   [eca.api :as eca]
   [eca.config :as config]
   [eca.features.chat.lifecycle :as f.chat.lifecycle]
   [eca.features.prompt :as f.prompt]
   [eca.features.tools :as f.tools]
   [eca.interpolation :as interpolation]
   [eca.logger :as logger]
   [eca.shared :as shared :refer [assoc-some]])
  (:import
   [java.io IOException]
   [java.nio.file FileSystems InvalidPathException Path PathMatcher]))

(set! *warn-on-reflection* true)

(defn ^:private normalize-string-or-seq
  [field]
  (cond
    (and (string? field) (not (string/blank? field))) [(string/trim field)]
    (sequential? field) (->> field
                             (map string/trim)
                             (remove string/blank?)
                             vec
                             not-empty)))

(defn ^:private workspace-root-for-path
  [roots path]
  (let [path (shared/normalize-path path)]
    (->> roots
         (keep (fn [{:keys [uri]}]
                 (let [root (shared/normalize-path (shared/uri->filename uri))]
                   (when (shared/path-inside-root? path root)
                     root))))
         (sort-by #(count (str %)) >)
         first)))

(defn ^:private rule-file->rule
  ([type path content]
   (rule-file->rule type path content {}))
  ([type path content {:keys [workspace-root]}]
   (let [path (shared/normalize-path path)
         workspace-root (some-> workspace-root shared/normalize-path)
         base-rule (cond-> {:id path
                            :name (fs/file-name path)
                            :path path
                            :type type
                            :scope (if workspace-root :project :global)}
                     workspace-root (assoc :workspace-root workspace-root))]
     (try
       (let [{:keys [body agent model paths]} (shared/parse-md content)
             agents (normalize-string-or-seq agent)
             models (normalize-string-or-seq model)
             parsed-paths (normalize-string-or-seq paths)]
         (assoc-some (assoc base-rule :content body)
                     :agents agents
                     :models models
                     :paths parsed-paths))
       (catch Exception e
         (logger/warn "Failed to parse rule file, skipping" (str path) (ex-message e))
         nil)))))

(defn ^:private agent-matches?
  [rule agent-name]
  (let [agents (:agents rule)]
    (or (nil? agents)
        (nil? agent-name)
        (some #(= agent-name %) agents))))

(defn ^:private model-matches?
  "Check if a rule's model patterns match the current full-model string.
   Patterns are regex strings matched against the full model identifier
   (e.g. \"anthropic/claude-sonnet-4-20250514\" or \"github-copilot/.*\" for provider matching).
   Returns true if rule has no :models (matches all models)."
  [rule full-model]
  (if-let [patterns (:models rule)]
    (boolean
     (when full-model
       (some (fn [^String pattern]
               (try
                 (re-find (re-pattern pattern) full-model)
                 (catch Exception e
                   (logger/warn "Invalid model regex pattern" (pr-str pattern) (ex-message e))
                   false)))
             patterns)))
    true))

(defn ^:private relative-path-within-root
  [root path]
  (when (shared/path-inside-root? path root)
    (str (fs/relativize (fs/path root) (fs/path path)))))

(defn ^:private glob-pattern-matches-path?
  [pattern relative-path]
  (try
    (let [^java.nio.file.FileSystem fs (FileSystems/getDefault)
          ^PathMatcher matcher (.getPathMatcher fs (str "glob:" pattern))
          ^Path relative-path (fs/path relative-path)]
      (.matches matcher relative-path))
    (catch Exception e
      (logger/warn "Invalid rule path glob pattern, skipping match" (pr-str pattern) (ex-message e))
      false)))

(defn ^:private applies-to-path?
  "Whether a path-scoped rule applies to the file at `path`, normalized: one of
   its globs matches the path relative to the rule's workspace root, or for a
   global rule to the root the file is in."
  [{:keys [scope workspace-root paths]} roots path]
  (let [root (if (= :global scope) (workspace-root-for-path roots path) workspace-root)
        relative-path (when root (relative-path-within-root root path))]
    (boolean (when relative-path
               (some #(glob-pattern-matches-path? % relative-path) paths)))))

(defn ^:private rule-files [path]
  (cond
    (not (fs/exists? path)) []
    (fs/directory? path) (remove fs/directory? (fs/glob path "**" {:follow-links true}))
    :else [path]))

(defn ^:private rule-file [type file opts]
  (try
    (let [content (interpolation/replace-dynamic-strings (slurp (str file)) (str (fs/parent file)) nil)]
      (rule-file->rule type
                       (fs/canonicalize file)
                       content
                       {:workspace-root (:workspace-root opts)}))
    ;; e.g. a link to a file that's gone: the other rules still apply
    (catch IOException e
      (logger/warn "Failed to read rule file, skipping" (str file) (ex-message e))
      nil)))

(defn ^:private global-file-rules []
  (let [xdg-config-home (or (config/get-env "XDG_CONFIG_HOME")
                            (io/file (config/user-home) ".config"))
        rules-dir (io/file xdg-config-home "eca" "rules")]
    (keep #(rule-file :user-global-file % {})
          (rule-files rules-dir))))

(defn ^:private local-file-rules [roots]
  (->> roots
       (mapcat (fn [{:keys [uri]}]
                 (let [workspace-root (shared/normalize-path (shared/uri->filename uri))]
                   (keep #(rule-file :user-local-file % {:workspace-root workspace-root})
                         (rule-files (fs/file workspace-root ".eca" "rules"))))))))

(defn ^:private config-rule-paths
  [roots path]
  (if (fs/absolute? path)
    [{:path path
      :workspace-root (workspace-root-for-path roots path)}]
    (map (fn [{:keys [uri]}]
           (let [workspace-root (shared/normalize-path (shared/uri->filename uri))]
             {:path (fs/file workspace-root path)
              :workspace-root workspace-root}))
         roots)))

(defn ^:private config-rules [config roots]
  (->> (get config :rules)
       (mapcat (fn [{:keys [path]}]
                 (config-rule-paths roots (str (fs/expand-home path)))))
       (mapcat (fn [{:keys [path workspace-root]}]
                 (keep #(rule-file :user-config % {:workspace-root workspace-root})
                       (rule-files path))))))

(defn ^:private loaded-rules
  [config roots]
  (concat (config-rules config roots)
          (global-file-rules)
          (local-file-rules roots)))

(defn ^:private filter-rules
  [rules agent-name full-model]
  (filter #(and (agent-matches? % agent-name)
                (model-matches? % full-model))
          rules))

(defn all-rules
  "Loads all rules from disk once, filters by agent/model, and partitions
   into {:static [...] :path-scoped [...]}. Use this when you need both
   partitions to avoid loading rule files from disk twice."
  [config roots agent-name full-model]
  (let [filtered (filter-rules (loaded-rules config roots) agent-name full-model)]
    {:static (vec (remove :paths filtered))
     :path-scoped (vec (filter :paths filtered))}))

(defn path-scoped-rules
  "Returns rules with :paths, which the model gets with its first tool call
   for a matching file."
  [config roots agent-name full-model]
  (filter-rules (filter :paths (loaded-rules config roots)) agent-name full-model))

;; --- Path-scoped rules, with the first tool call for a matching file

(defn ^:private rule-context
  "The `:additional-context` with `rule`, rendered for the chat; nil when that's blank."
  [{:keys [config db* chat-id agent]} {:keys [id name paths content]}]
  (let [db @db*
        all-tools (f.tools/all-tools chat-id agent db config)
        rendered (shared/safe-selmer-render content
                                            (f.prompt/->base-selmer-ctx all-tools chat-id db)
                                            (str "path-scoped-rule:" name)
                                            nil)]
    (when-not (string/blank? rendered)
      {:text (str "Rule " name ", for files matching " (string/join ", " paths) ":\n" rendered)
       :data {:rule-id id :name name}})))

(defn ^:private named-files
  "The files a call names, whatever its tool: in the arguments for a path or
   file, e.g. `path` or an MCP tool's `file_path`, and in a `command`, the
   words that look like a file."
  [roots {:strs [command working_directory] :as arguments}]
  (let [^Path dir (fs/path (or (shared/not-blank working_directory)
                               (some-> roots first :uri shared/uri->filename)
                               ""))]
    (->> (mapcat (fn [[k v]] (when (re-find #"(?i)path|file" k) (if (coll? v) v [v]))) arguments)
         (concat (some->> (shared/not-blank command) (re-seq #"(?<![\w./\\@+-])[\w./\\@+-]*[\w-]\.\w+")))
         ;; a path, not the text of a file
         (filter #(and (string? %) (re-matches #".{1,4096}" %)))
         (keep #(try
                  (shared/normalize-path (str (.resolve dir ^String %)))
                  ;; e.g. a glob or a URL on Windows
                  (catch InvalidPathException _ nil))))))

(defn ^:private claim-rules!
  "Returns the ones of `rules` that no parallel call claimed first. Claims are
   in the chat's state, as the history doesn't have the calls' outputs yet."
  [ctx tool-call-id rules]
  (when (seq rules)
    (let [claim #(merge (zipmap (map :id rules) (repeat tool-call-id)) %)
          claims (:new-rules (eca/swap-chat-state! ctx update :new-rules claim))]
      (filter #(= tool-call-id (get claims (:id %))) rules))))

(defn ^:private add-rules
  "`:tool/called` handler: adds the rules of the files a call names to its
   output, unless the model has them already, and tells the user."
  [{:keys [config db* chat-id agent] :as ctx} {:keys [arguments tool-call-id]}]
  (let [{roots :workspace-folders :as db} @db*
        files (named-files roots arguments)
        known (into #{} (keep (comp :rule-id :data)) (eca/added-contexts ctx {:since-checkpoint? true}))]
    (when-let [contexts (->> (path-scoped-rules config roots agent (get-in db [:chats chat-id :model]))
                             (remove (comp known :id))
                             (filter (fn [rule] (some #(applies-to-path? rule roots %) files)))
                             (claim-rules! ctx tool-call-id)
                             (keep #(rule-context ctx %))
                             seq)]
      (f.chat.lifecycle/send-content! ctx :system
                                      {:type :text
                                       :text (str "Rule loaded: " (string/join ", " (map (comp :name :data) contexts)))})
      {:additional-context contexts})))

(defn ^:private forget-new-rules!
  "`:llm/before-request` handler: the history has the last calls' rules now."
  [ctx _event]
  (when (:new-rules (eca/chat-state ctx))
    (eca/swap-chat-state! ctx dissoc :new-rules))
  nil)

;; --- The /rules command, the system prompt and the module

(defn ^:private rules-msg [config roots agent full-model]
  (let [{static :static path-scoped :path-scoped} (all-rules config roots agent full-model)
        format-content-preview (fn [content]
                                 (let [content (or content "")
                                       preview (subs content 0 (min 120 (count content)))]
                                   (str preview (when (> (count content) 120) "..."))))
        format-rule (fn [{rule-name :name :keys [scope path agents models paths content]} include-content?]
                      (str "### " rule-name " (" (some-> scope name) ")\n"
                           "Source: " path "\n"
                           "Agent filter: " (if agents (string/join ", " agents) "all") "\n"
                           "Model filter: " (if models (string/join ", " models) "all") "\n"
                           (when paths
                             (str "Path filter: " (string/join ", " paths) "\n"))
                           (when include-content?
                             (str "Content preview: " (format-content-preview content) "\n"))
                           "\n"))]
    (if (or (seq static) (seq path-scoped))
      (str
       (when (seq static)
         (str "Static rules (full content is included directly in the system prompt):\n\n"
              (reduce (fn [s rule] (str s (format-rule rule true))) "" static)))
       (when (seq path-scoped)
         (str "Path-scoped rules (the model gets each with its first tool call for a matching file):\n\n"
              (reduce (fn [s rule] (str s (format-rule rule false))) "" path-scoped))))
      "No rules available for the current agent and model.")))

(defn ^:private rule-section
  [tag description rendered-rules]
  (when (seq rendered-rules)
    [(format "<%s%s>" tag (f.prompt/attr-str {:description description}))
     (string/join "\n" rendered-rules)
     (format "</%s>" tag)
     ""]))

(defn ^:private prompt-rules
  "The rules of the chat's system prompt: `{:static :path-scoped}`."
  [{:keys [config db agent full-model]}]
  (all-rules config (:workspace-folders db) agent full-model))

(defn rules-section
  "`:eca/rules`: the static rules, and where the path-scoped ones come."
  [{:keys [selmer-ctx] :as ctx}]
  (let [{static-rules :static path-scoped-rules :path-scoped} (prompt-rules ctx)
        rendered-static-rules (keep (fn [{:keys [name content scope]}]
                                      (when-let [rendered (shared/safe-selmer-render content selmer-ctx (str "rule:" name) nil)]
                                        (when-not (string/blank? rendered)
                                          {:scope (if (= :global scope) :global :project)
                                           :content (format "<rule%s>%s</rule>" (f.prompt/attr-str {:name name}) rendered)})))
                                    static-rules)
        global-rules (->> rendered-static-rules
                          (filter #(= :global (:scope %)))
                          (map :content))
        project-rules (->> rendered-static-rules
                           (remove #(= :global (:scope %)))
                           (map :content))]
    (when (or (seq rendered-static-rules) (seq path-scoped-rules))
      ["## Rules"
       ""
       (format "<rules%s>" (f.prompt/attr-str {:description (str "Rules defined by user. Follow them as closely as possible."
                                                                 (when (seq path-scoped-rules)
                                                                   " Rules for certain files come in the output of your first tool call for such a file."))}))
       (rule-section "global-rules"
                     "Global user rules; project rules are more specific."
                     global-rules)
       (rule-section "project-rules"
                     "Workspace rules; prefer over global rules when they conflict."
                     project-rules)
       "</rules>"
       ""])))

(defn ^:private rules-signature
  "What the chat's cache signature follows of the rules: not the path-scoped
   ones, which apply without a new prompt."
  [ctx]
  {:static-rules (mapv #(select-keys % [:id :name :scope :content]) (:static (prompt-rules ctx)))})

(def module
  {:id :eca/rules
   :description "Rules: global, project and path-scoped."
   :config-spec {:rules {:type :array :default []}}
   :system-prompts [{:id :eca/rules :order 200 :content #'rules-section :signature #'rules-signature}]
   ;; not on an earlier event: a postToolCall hook that replaces the output drops contexts added before it
   :event-handlers {:tool/called #'add-rules
                    :llm/before-request #'forget-new-rules!}
   :commands {"rules" {:description "List available rules and their filtering metadata (agent, model, paths)."
                       :arguments []
                       :handler (fn [{:keys [db* config agent full-model]} _args]
                                  (rules-msg config (:workspace-folders @db*) agent full-model))}}})
