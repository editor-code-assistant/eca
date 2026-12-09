(ns eca.modules.compact-as-summary
  "The `:eca/compact-as-summary` module: when the context fills up, the chat
   model summarizes the chat. It asks for a compaction past its threshold,
   and when a request was too long for the model. It does the compactions
   it's asked for, `/compact`'s too, as a request of the chat where the model
   writes the summary with `compact_chat`; the summary becomes the chat's
   checkpoint."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [eca.api :as eca]
   [eca.db :as db]
   [eca.features.chat.lifecycle :as f.chat.lifecycle]
   [eca.features.prompt :as f.prompt]
   [eca.features.tools.util :as tools.util]
   [eca.logger :as logger]
   [eca.messenger :as messenger]
   [eca.shared :as shared]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[CHAT]")

(defn ^:private compact-chat
  "Stores the summary of the running compaction. A blank summary gets one
   retry, a second one fails the compaction."
  [arguments {:keys [db* chat-id]}]
  (let [chat (get-in @db* [:chats chat-id])
        summary (shared/not-blank (get arguments "summary"))]
    (cond
      ;; only while this module's summary request runs; its start mark alone
      ;; outlives a request an API error or a stop ended
      (not (and (:summary-request-start chat)
                (or (:compacting? chat) (:auto-compacting? chat))))
      (tools.util/single-text-content
       "Chat compaction is not active for this request. This tool is available only while chat compaction is in progress. To compact manually, the user must use the `/compact` command; compaction may also start automatically when context usage reaches the configured threshold."
       :error)

      summary
      (do
        (swap! db* update-in [:chats chat-id] assoc :last-summary summary :compact-done? true)
        (tools.util/single-text-content "Compacted successfully!"))

      (not (:blank-summary-retried? chat))
      (do
        (swap! db* assoc-in [:chats chat-id :blank-summary-retried?] true)
        (tools.util/single-text-content
         "The summary is empty. Call `eca__compact_chat` again with the complete summary as `summary`."
         :error))

      :else
      (do
        (swap! db* assoc-in [:chats chat-id :compact-done?] true)
        (tools.util/single-text-content "The summary is empty again, so the compaction failed." :error)))))

(def definitions
  {"compact_chat"
   {:description "During chat compaction, submit a summary that will become the active conversation context"
    :parameters {:type "object"
                 :properties {"summary" {:type "string"
                                         :description "The complete summary, with all its sections"}}
                 :required ["summary"]}
    :handler #'compact-chat
    ;; the model's, during a compaction: not for the clients' tool list
    :listed? false
    :summary-fn (constantly "Compacting...")}})

;; When

(defn ^:private auto-compact-percentage
  "Threshold percentage at which the conversation is auto-compacted.
   Per-agent value wins over the global one; nil when disabled."
  [config agent-name]
  (or (get-in config [:agent agent-name :autoCompactPercentage])
      (get-in config [:autoCompactPercentage])))

(defn ^:private auto-compact-tokens-left
  "Remaining-tokens threshold (`autoCompactTokensLeft`) at which the
   conversation is auto-compacted. Per-agent value wins over the global one;
   nil when unset or not applicable to a model with `context-limit` tokens
   (it must be smaller than the limit, otherwise every turn would compact)."
  [config agent-name context-limit]
  (let [tokens-left (or (get-in config [:agent agent-name :autoCompactTokensLeft])
                        (get-in config [:autoCompactTokensLeft]))]
    (when (and (number? tokens-left)
               (pos? tokens-left)
               (number? context-limit)
               (< tokens-left context-limit))
      tokens-left)))

(defn ^:private auto-compact-threshold
  "Effective auto-compaction threshold as a percentage of `context-limit`, as
   sent to clients: derived from `autoCompactTokensLeft` when applicable,
   otherwise `autoCompactPercentage`. nil when auto-compact is disabled."
  [config agent-name context-limit]
  (if-let [tokens-left (auto-compact-tokens-left config agent-name context-limit)]
    (double (* 100 (/ (- context-limit tokens-left) context-limit)))
    (auto-compact-percentage config agent-name)))

(defn ^:private past-threshold?
  "Whether a context holding `session-tokens` of `context-limit` is past the
   auto-compaction threshold."
  [config agent-name session-tokens context-limit]
  (when (and session-tokens
             (number? context-limit)
             (pos? context-limit))
    (if-let [tokens-left (auto-compact-tokens-left config agent-name context-limit)]
      (<= (- context-limit session-tokens) tokens-left)
      (when-let [compact-threshold (auto-compact-percentage config agent-name)]
        (>= (* (/ session-tokens context-limit) 100) compact-threshold)))))

(defn ^:private chat-past-threshold?
  "Whether the chat's context, as its last response reported it, is past the
   auto-compaction threshold."
  [chat-id agent-name full-model config db]
  (let [{:keys [session-tokens limit]} (shared/usage-sumary chat-id full-model db)]
    (past-threshold? config agent-name session-tokens (:context limit))))

(defn ^:private compact-past-threshold
  "`:chat/usage-updated`: past the threshold, asks for a compaction, which
   runs before the turn's next request; gives clients the threshold."
  [{:keys [config] :as ctx} {:keys [agent session-tokens context-limit]}]
  (when (past-threshold? config agent session-tokens context-limit)
    (eca/request-compaction! ctx {:trigger :auto}))
  (when-let [percentage (auto-compact-threshold config agent context-limit)]
    {:auto-compact-percentage percentage}))

(declare drop-failed-summary-request!)

(defn ^:private compact-before-request
  "`:chat/before-request`: a chat already past the threshold at the user's
   request (resumed after a restart, a lowered threshold) compacts first;
   one no longer past it drops the compaction asked for before. What a
   compaction that broke off (an API error, a stop) left goes: its summary
   and its request."
  [{:keys [db* config chat-id agent full-model] :as ctx} _event]
  (when (get-in @db* [:chats chat-id :compact-done?])
    (swap! db* update-in [:chats chat-id] dissoc :compact-done?))
  (drop-failed-summary-request! ctx)
  (if (chat-past-threshold? chat-id agent full-model config @db*)
    (eca/request-compaction! ctx {:trigger :auto})
    (eca/cancel-compaction! ctx))
  nil)

(defn ^:private compact-on-overflow
  "`:llm/request-failed`: a request too long for the model compacts the
   chat, then the turn goes on."
  [_ctx {:keys [error]}]
  (when (= :context-overflow (:type error))
    {:compact {:trigger :overflow}}))

;; How

(defn ^:private compact-prompt-template* [file-path]
  (if (fs/relative? file-path)
    (slurp (io/resource file-path))
    (slurp (io/file file-path))))

(def ^:private compact-prompt-template (memoize compact-prompt-template*))

(defn ^:private compact-prompt [additional-input all-tools agent-name config db]
  (shared/safe-selmer-render
   (or (:compactPrompt config) ;; legacy
       (f.prompt/get-config-prompt :compact agent-name config)
       (compact-prompt-template (:compactPromptFile config)) ;; legacy
       )
   (merge
    (f.prompt/->base-selmer-ctx all-tools db)
    {:additionalUserInput (if additional-input
                            (format "You MUST respect this user input in the summarization: %s." additional-input)
                            "")})
   "compact-prompt"))

(defn ^:private write-summary!
  "Appends a compact_marker tombstone and the summary to the history, zeros
   the chat's token usage, and tells the user."
  [{:keys [chat-id full-model db* messenger] :as chat-ctx} auto-compact?]
  ;; Append compact marker tombstone + summary to preserve full history
  (swap! db* (fn [db]
               (let [summary (get-in db [:chats chat-id :last-summary])
                     messages (get-in db [:chats chat-id :messages] [])
                     now (System/currentTimeMillis)]
                 (assoc-in db [:chats chat-id :messages]
                           (conj messages
                                 {:role "compact_marker"
                                  :content {:auto? (boolean auto-compact?)}
                                  :created-at now}
                                 {:role "user"
                                  :content [{:type :text
                                             :text (str "The conversation was compacted/summarized, consider this summary:\n"
                                                        summary)}]
                                  :created-at now})))))

  ;; Zero chat usage and clear transient per-chat rule validations.
  ;; Drop :last-editor-state and :sent-attached-contexts so the cursor and the
  ;; attached contexts are re-sent next turn, since the pre-marker history
  ;; holding them is no longer in context. #683
  (swap! db* update-in [:chats chat-id] dissoc :usage :validated-path-rules :last-editor-state :sent-attached-contexts)
  (messenger/chat-content-received
   messenger
   {:chat-id chat-id
    :role :system
    :content {:type :text
              :text (if auto-compact?
                      "Auto-compacted chat"
                      "Compacted chat")}})
  (when-let [usage (shared/usage-sumary chat-id full-model @db* (select-keys chat-ctx [:subscription?]))]
    (messenger/chat-content-received
     messenger
     {:chat-id chat-id
      :role :system
      :content (merge {:type :usage}
                      usage)})))

(defn ^:private summary-written?
  "Whether the model wrote the summary with `compact_chat`."
  [{:keys [db* chat-id]}]
  (get-in @db* [:chats chat-id :compact-done?]))

(def ^:private retry-prompt
  "What ECA sends once when the model's reply didn't submit the summary."
  "Your reply was not an `eca__compact_chat` call, so it was discarded. Call `eca__compact_chat` now with the whole summary as its `summary` argument.")

(defn ^:private message-text
  "The text a history message starts with."
  [{:keys [content]}]
  (if (string? content) content (some-> content first :text)))

(defn ^:private summary-request-messages?
  "True if `messages` are only the summary request's own: its `prompt`, then
   the model's text, reasoning and `compact_chat` calls, and the retry prompt."
  [prompt messages]
  (let [[first-message & replies] messages]
    ;; by its text: a turn's prompt recorded after an early error shares its
    ;; content id
    (and (string? prompt)
         (= "user" (:role first-message))
         (= prompt (message-text first-message))
         (every? (fn [{:keys [role content] :as message}]
                   (case role
                     ("assistant" "reason") true
                     ("tool_call" "tool_call_output") (= "eca__compact_chat" (:full-name content))
                     "user" (= retry-prompt (message-text message))
                     false))
                 replies))))

(defn ^:private drop-failed-summary-request!
  "Cuts the history back to where a summary request that failed or broke off
   started, so the next compaction can't copy its reply. Keeps it when
   anything else came in meanwhile, e.g. another tool's call or a user
   message."
  [{:keys [db* chat-id]}]
  (logger/with-chat-context chat-id (db/parent-chat-id @db* chat-id)
    (let [[old-db new-db] (swap-vals! db* update-in [:chats chat-id]
                                      (fn [{:keys [messages summary-request-start summary-request-prompt] :as chat}]
                                        (cond-> (dissoc chat :summary-request-start :summary-request-prompt)
                                          (and summary-request-start
                                               (summary-request-messages? summary-request-prompt
                                                                          (drop summary-request-start messages)))
                                          (assoc :messages (into [] (take summary-request-start) messages)))))
          dropped (- (count (get-in old-db [:chats chat-id :messages]))
                     (count (get-in new-db [:chats chat-id :messages])))]
      (when (pos? dropped)
        (logger/info logger-tag "Dropped the failed summary request from the chat history"
                     {:chat-id chat-id :messages dropped})))))

(defn ^:private apply-summary!
  "Writes the summary as the chat's checkpoint and returns it. Without one,
   reports the failure, drops the request and returns nil."
  [{:keys [db* chat-id] :as chat-ctx} trigger]
  (let [{:keys [compact-done? last-summary]} (get-in @db* [:chats chat-id])]
    (if (and compact-done? (string? last-summary))
      (do
        (swap! db* update-in [:chats chat-id] dissoc :compact-done? :blank-summary-retried?
               :summary-request-start :summary-request-prompt)
        (write-summary! chat-ctx (= "auto" trigger))
        last-summary)
      (do
        (swap! db* update-in [:chats chat-id] dissoc :compact-done? :last-summary :blank-summary-retried?)
        (drop-failed-summary-request! chat-ctx)
        (f.chat.lifecycle/send-content! chat-ctx :system
                                        {:type :text
                                         :text "\n\nCompaction failed: the model did not submit a summary with `compact_chat`. The conversation was not compacted."})
        nil))))

(defn ^:private summarize
  "`:chat/compact`: the summary is a request of the chat, where the chat
   model writes it with `compact_chat`."
  [{:keys [db* chat-id config agent] :as ctx} _event]
  ;; a request that broke off (an API error, a stop) never got to apply!
  (drop-failed-summary-request! ctx)
  (swap! db* update-in [:chats chat-id]
         #(-> %
              (dissoc :last-summary :compact-done? :blank-summary-retried?)
              ;; for drop-failed-summary-request!
              (assoc :summary-request-start (count (:messages %)))))
  {:request {:prompt (fn [instructions all-tools]
                       (let [prompt (compact-prompt instructions all-tools agent config @db*)]
                         ;; for drop-failed-summary-request!
                         (swap! db* assoc-in [:chats chat-id :summary-request-prompt] prompt)
                         prompt))
             :done? summary-written?
             ;; weak models often write the summary as a reply
             :retry-prompt retry-prompt
             :apply! apply-summary!}})

(def module
  {:id :eca/compact-as-summary
   :description "When the context fills up, the chat model summarizes the chat."
   :config-spec {:autoCompactPercentage {:type :number :default 75}
                 :autoCompactTokensLeft {:type :number}
                 :prompts {:compact {:type :string :default "${classpath:prompts/compact.md}"}}}
   :config-defaults {:toolCall {:approval {:allow {"eca__compact_chat" {}}}}}
   :tools (fn [_ctx] (tools.util/->module-tools definitions))
   :event-handlers {:chat/usage-updated {:handler #'compact-past-threshold}
                    :chat/before-request {:handler #'compact-before-request}
                    :llm/request-failed {:handler #'compact-on-overflow}
                    :chat/compact {:handler #'summarize}}})
