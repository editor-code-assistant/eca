(ns eca.modules.skills
  "The `:eca/skills` module: skills, `SKILL.md` folders from the config, the
   workspaces, ~/.config/eca/skills, ~/.agents/skills and plugins, and the
   skills active modules ship in `:skills`. The system prompt lists their
   names and descriptions; the model loads one with the `skill` tool, and the
   user with its command."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [eca.config :as config]
   [eca.features.commands :as f.commands]
   [eca.features.prompt :as f.prompt]
   [eca.features.tools.util :as tools.util]
   [eca.interpolation :as interpolation]
   [eca.logger :as logger]
   [eca.modules :as modules]
   [eca.modules.events :as events]
   [eca.shared :as shared :refer [multi-str]]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[skills]")

(defn ^:private skill-file->skill [skill-file]
  (try
    (let [content (interpolation/replace-dynamic-strings (slurp (str skill-file)) (fs/parent skill-file) nil)
          {:keys [name description body]} (shared/parse-md (or content ""))]
      (when (and name description)
        {:name name
         :description description
         :body body
         :arguments (shared/extract-args-from-content body)
         :dir (str (fs/canonicalize (fs/parent skill-file)))}))
    (catch Exception e
      (logger/warn logger-tag (format "Error parsing skill file '%s': %s" (str skill-file) (.getMessage e)))
      nil)))

(defn ^:private global-skills-dir []
  (let [xdg-config-home (or (config/get-env "XDG_CONFIG_HOME")
                            (io/file (config/user-home) ".config"))]
    (io/file xdg-config-home "eca" "skills")))

(defn ^:private agents-global-skills-dir
  "User-level skills dir from the cross-tool agentskills.io convention,
   also read by other agents like Codex, Cursor, Copilot and pi."
  []
  (io/file (config/user-home) ".agents" "skills"))

(defn ^:private skill-file? [file]
  (and (not (fs/directory? file))
       (= "SKILL.md" (fs/file-name file))))

(defn ^:private skill-files [path]
  (cond
    (not (fs/exists? path)) []
    (fs/directory? path) (filter skill-file? (fs/glob path "**" {:follow-links true}))
    :else [path]))

(defn ^:private plugin-skill [plugin file]
  (when-let [skill (skill-file->skill file)]
    (cond-> skill
      plugin (assoc :plugin plugin
                    :name (shared/prefixed-name plugin (:name skill))))))

(defn ^:private global-skills []
  (->> [(global-skills-dir)
        (agents-global-skills-dir)]
       (mapcat skill-files)
       (keep skill-file->skill)))

(defn ^:private local-skills [roots]
  (->> roots
       (mapcat (fn [{:keys [uri]}]
                 (let [root (shared/uri->filename uri)]
                   (mapcat skill-files
                           [(fs/file root ".eca" "skills")
                            (fs/file root ".agents" "skills")]))))
       (keep skill-file->skill)))

(defn ^:private plugin-skills [plugin-skill-dirs]
  (->> plugin-skill-dirs
       (mapcat (fn [entry]
                 (let [{:keys [dir plugin]} (if (string? entry)
                                              {:dir entry}
                                              entry)]
                   (when dir
                     (keep #(plugin-skill plugin %)
                           (skill-files (fs/file dir)))))))))

(defn ^:private config-skills [config roots]
  (->> (get config :skills)
       (mapcat
        (fn [{:keys [path]}]
          (let [path (str (fs/expand-home path))]
            (if (fs/absolute? path)
              (skill-files path)
              (mapcat (fn [{:keys [uri]}]
                        (skill-files (fs/file (shared/uri->filename uri) path)))
                      roots)))))
       (keep skill-file->skill)))

(defn ^:private distinct-by-name
  "Keeps only the first skill of each name, preserving order."
  [skills]
  (:skills
   (reduce (fn [{:keys [seen] :as acc} {:keys [name] :as skill}]
             (if (contains? seen name)
               acc
               (-> acc
                   (update :seen conj name)
                   (update :skills conj skill))))
           {:seen #{} :skills []}
           skills)))

(defn ^:private module-skills
  "The skills the active modules under `config` ship in `:skills`, each with
   its `:module`. A `:body` may be a function, called when the skill is
   loaded."
  [config]
  (for [[entry skills] (modules/contributions config :skills)
        {:keys [body] :as skill} skills]
    (cond-> (assoc skill :module (:id entry))
      (string? body) (assoc :arguments (shared/extract-args-from-content body)))))

(defn all
  "Returns all available skills, one per name. When names clash, the first
   source wins: configured paths, workspace (.eca/skills then .agents/skills),
   global (~/.config/eca/skills then ~/.agents/skills), plugins, modules."
  [config roots]
  (distinct-by-name
   (concat (config-skills config roots)
           (local-skills roots)
           (when-not (:pureConfig config)
             (global-skills))
           (plugin-skills (:pluginSkillDirs config))
           (module-skills config))))

;; --- The skill tool and the module

(defn ^:private skill-body
  "A skill's Markdown body. When a module's skill has a function as `:body`,
   it's called with the tool's `ctx` plus `:skills`, as that module; an
   external module's errors fail the tool call."
  [{:keys [body module] skill-name :name} ctx all-skills]
  (if (modules/fn-like? body)
    (let [entry (modules/active-entry (:config ctx) module)
          module-ctx (modules/module-ctx (assoc ctx :skills all-skills) entry)]
      (if (:built-in? entry)
        (body module-ctx)
        (modules/invoke module-ctx entry (str "skill " skill-name) {} body module-ctx)))
    body))

(defn ^:private skill
  [arguments {:keys [db config] :as ctx}]
  (let [skill-name (get arguments "name")
        all-skills (all config (:workspace-folders db))
        skill (first (filter
                      #(= skill-name (:name %))
                      all-skills))]
    (if skill
      (let [body (skill-body skill ctx all-skills)]
        {:error false
         :contents [{:type :text
                     :text (format (multi-str "**Skill**: %s"
                                              "**Base directory**: %s"
                                              ""
                                              "%s")
                                   (:name skill)
                                   (or (:dir skill) "(built-in)")
                                   body)}]})
      {:error true
       :contents [{:type :text
                   :text (format "Skill '%s' not found, available skills: %s" skill-name (mapv :name all-skills))}]})))

(def definitions
  {"skill"
   {:description (tools.util/read-tool-description "skill")
    :parallel-safe? true
    :parameters {:type "object"
                 :properties {"name" {:type "string"
                                      :description "The skill identifier from available skills to load (e.g. review-pr)"}}
                 :required ["name"]}
    :handler #'skill
    :enabled-fn (fn [{:keys [db config]}]
                  (seq (all config (:workspace-folders db))))
    :summary-fn (fn [{:keys [args]}]
                  (if-let [name (get args "name")]
                    (format "Loading skill '%s'" name)
                    "Loading skill"))}})

(defn ^:private skills-command [{:keys [db* config]} _args]
  (reduce
   (fn [s {:keys [name description]}]
     (str s "- " name ": " description "\n"))
   "Skills available:\n\n"
   (all config (:workspace-folders @db*))))

(defn ^:private skill-prompt
  "What a skill typed as a command sends to the model: its body with the
   typed `args` and the files `@path` args name; without args, or when a
   module builds the body when the skill loads, a nudge to load it."
  [{:keys [body] skill-name :name} args db]
  (cond
    ;; a module's skill may build its body when loaded, via the `eca__skill`
    ;; tool; the slash form just nudges the LLM to load it.
    (modules/fn-like? body)
    (str "Load skill: " skill-name)

    (seq args)
    (f.commands/add-file-context (f.commands/substitute-args body args) args db)

    :else
    (str "Load skill: " skill-name)))

(defn ^:private commands
  "`/skills`, then each skill as a command."
  [{:keys [config db]}]
  (into [["skills" {:description "List available skills"
                    :arguments []
                    :handler #'skills-command}]]
        (for [{skill-name :name :keys [description arguments] :as skill} (all config (:workspace-folders db))]
          [skill-name {:client-type :skill
                       :description description
                       :arguments arguments
                       :handler (fn [{:keys [db*]} {:keys [argv]}]
                                  {:prompt (skill-prompt skill argv @db*)})}])))

(defn ^:private prompt-skills
  "The skills of the chat's system prompt: all but the ones the `skill`
   tool's approval denies (`:tool/approval`)."
  [{:keys [config db agent all-tools]}]
  (->> (all config (:workspace-folders db))
       (remove (fn [skill]
                 (= :deny (:approval (events/emit! {:config config :db db :agent agent :all-tools all-tools}
                                                   :tool/approval
                                                   {:tool "eca__skill" :server "eca"
                                                    :arguments {"name" (:name skill)}})))))))

(defn skills-section
  "`:eca/skills`: the skills' names and descriptions."
  [ctx]
  (when-let [skills (seq (prompt-skills ctx))]
    ["## Skills"
     ""
     (str (format "<skills%s>" (f.prompt/attr-str {:description "Available skills; load with eca__skill when relevant."})) "\n")
     (reduce
      (fn [skills-str {:keys [name description]}]
        (str skills-str (format "<skill%s/>\n" (f.prompt/attr-str {:name name :description description}))))
      ""
      skills)
     "</skills>"
     ""]))

(defn ^:private skills-signature
  "What the chat's cache signature follows of the skills."
  [ctx]
  (mapv #(select-keys % [:name :description]) (prompt-skills ctx)))

(def module
  {:id :eca/skills
   :description "Skills: SKILL.md folders the model loads when it needs them."
   :config-spec {:skills {:type :array :default []}}
   :config-defaults {:toolCall {:approval {:allow {"eca__skill" {}}}}}
   ;; names and descriptions only; their changes alone never re-sync a chat's prompt
   :system-prompts [{:id :eca/skills :order 300 :content #'skills-section :signature #'skills-signature :resync? false}]
   :tools (fn [_ctx] (tools.util/->module-tools definitions))
   ;; /skills, and each skill as a command, listed after the modules' own commands
   :commands #'commands})
