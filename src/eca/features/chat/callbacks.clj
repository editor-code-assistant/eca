(ns eca.features.chat.callbacks
  "The callbacks of a turn's request to the LLM (`llm-api/sync-or-async-prompt!`):
   streamed text, reasoning, tool calls and the tools the provider runs itself,
   usage, and the next round after tools ran. Each gets the request's `turn`
   map (see `eca.features.chat.turn/prompt-messages!`)."
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [eca.db :as db]
   [eca.features.chat.compaction :as f.chat.compaction]
   [eca.features.chat.lifecycle :as f.chat.lifecycle]
   [eca.features.chat.loop-guard :as f.chat.loop-guard]
   [eca.features.chat.recovery :as f.chat.recovery]
   [eca.features.chat.steer :as f.chat.steer]
   [eca.features.chat.tool-batch :as f.chat.tool-batch]
   [eca.features.chat.tool-calls :as f.chat.tool-calls]
   [eca.features.prompt :as f.prompt]
   [eca.features.tools :as f.tools]
   [eca.llm-api :as llm-api]
   [eca.logger :as logger]
   [eca.message-sanitize :as message-sanitize]
   [eca.modules.events :as events]
   [eca.shared :as shared :refer [assoc-some]]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[CHAT]")

(defn ^:private truncated-response?
  "Returns true when the response text shows signs of being truncated mid-stream.
   Checks for unclosed code fences (odd number of ``` markers at line start)."
  [^String text]
  (when-not (string/blank? text)
    (odd? (count (re-seq #"(?m)^```" text)))))

(defn ^:private on-response-headers
  "A subscription login's response headers go to modules, e.g. for its quota."
  [{:keys [chat-ctx]} headers]
  (when (:subscription? chat-ctx)
    (events/emit! chat-ctx :llm/response-headers
                  (f.chat.lifecycle/chat-event chat-ctx {:provider (:provider chat-ctx) :headers headers}))))

(defn ^:private on-usage-updated
  [{:keys [chat-ctx all-tools]} request-usage]
  (let [{:keys [db* chat-id full-model instructions]} chat-ctx]
    (when-let [usage (shared/usage-msg->usage request-usage full-model chat-ctx)]
      ;; recorded when the turn finishes, see `turnUsage`
      (f.chat.lifecycle/add-turn-usage! chat-ctx full-model request-usage)
      (let [context-limit (get-in usage [:limit :context])
            ;; modules hear of it first, and give the auto-compaction threshold
            percentage (f.chat.lifecycle/usage-updated! chat-ctx usage context-limit)]
        (f.chat.compaction/release-post-compact-guard! chat-ctx (:session-tokens usage) context-limit percentage)
        ;; Never let the context-breakdown (a display-only
        ;; aid) throw into the streaming path, or the error
        ;; gets misclassified as a retryable provider error.
        (let [breakdown (try
                          (shared/context-breakdown
                           {:system-prompt (f.prompt/instructions->str instructions)
                            :tools (f.tools/tools-for-llm all-tools)
                            :messages (get-in @db* [:chats chat-id :messages] [])
                            :context-limit context-limit
                            :session-tokens (:session-tokens usage)})
                          (catch Throwable e
                            (logger/warn logger-tag "Failed to compute context breakdown" e)
                            nil))]
          (f.chat.lifecycle/send-content! chat-ctx :system
                                          (merge {:type :usage} usage
                                                 (when breakdown {:context-breakdown breakdown})
                                                 (when percentage
                                                   {:auto-compact-percentage percentage}))))))))

(defn ^:private on-history-sanitized
  "History keeps the foreign entries (only the request is filtered), so they
   are dropped again on every later prompt: notify only on the first prompt
   after swapping to a different api. #660"
  [{:keys [chat-ctx db]} {:keys [dropped-count dropped-apis target-api]}]
  (let [{:keys [chat-id]} chat-ctx]
    (when (not= target-api (get-in db [:chats chat-id :last-api]))
      (let [from-label (->> dropped-apis
                            (remove nil?)
                            (map name)
                            sort
                            (string/join ", "))]
        (logger/info logger-tag
                     (format "Dropped %d cross-provider history entries on switch to %s"
                             dropped-count (some-> target-api name))
                     {:chat-id chat-id
                      :dropped-count dropped-count
                      :dropped-apis dropped-apis})
        (f.chat.lifecycle/send-content!
         chat-ctx :system
         {:type :text
          :text (format "Note: dropped %d history %s from a previous provider (%s) because the current model (%s) cannot reuse its opaque ids. Reasoning context is lost across providers; tool calls were also removed if they originated elsewhere."
                        dropped-count
                        (if (= 1 dropped-count) "entry" "entries")
                        (if (seq from-label) from-label "unknown")
                        (some-> target-api name))})))))

(defn ^:private on-first-response-received
  [{:keys [chat-ctx user-messages model-capabilities add-to-history!]} & _]
  (let [{:keys [db* config chat-id provider model]} chat-ctx]
    (f.chat.lifecycle/assert-chat-not-stopped! chat-ctx)
    ;; Before the history append, which saves the chat,
    ;; so attached contexts are tracked as sent together
    ;; with the messages holding them. #683
    (when-let [sent (:pending-sent-attached-contexts chat-ctx)]
      (swap! db* assoc-in [:chats chat-id :sent-attached-contexts] sent))
    (doseq [message user-messages]
      (add-to-history!
       (assoc message :content-id (:user-content-id chat-ctx))))
    ;; Stop may have finished the prompt while saving the history.
    (f.chat.lifecycle/assert-chat-not-stopped! chat-ctx)
    (swap! db* assoc-in [:chats chat-id :last-api] (:api (llm-api/provider->api-handler provider model model-capabilities config)))
    (f.chat.lifecycle/send-content! chat-ctx :system {:type :progress
                                                      :state :running
                                                      :text "Generating"})))

(defn ^:private save-received-text!
  "Saves the answer text not in the history yet, unless it is blank.
   Called before what follows it in the response, like a thought, is saved,
   so the history keeps the order the model wrote them in."
  [{:keys [received-msgs* add-to-history!]}]
  (let [text @received-msgs*]
    ;; blank text waits for the text after it, as the model sent it
    (when-not (string/blank? text)
      (add-to-history! {:role "assistant"
                        :content [{:type :text :text text}]})
      (reset! received-msgs* ""))))

(defn ^:private finish-response!
  "The response ended: its text goes to the history and the request
   finishes, or, when the response looks cut (premature, or an unclosed code
   fence), the model is asked to go on (auto-continue). A compaction's
   request that isn't done gets its module's retry prompt first, once."
  [{:keys [chat-ctx response-text* auto-continue-count* auto-continue-limit] :as turn} msg]
  (let [{:keys [db* chat-id compaction-retry-prompt] done? :compaction-done? :as chat-ctx}
        (assoc chat-ctx :auto-continue-count @auto-continue-count*)
        ;; all the text of the response, also the parts saved before a thought
        response-text @response-text*
        stopping? (identical? :stopping (get-in @db* [:chats chat-id :status]))]
    (save-received-text! turn)
    ;; the provider tells when the model hit its output or context limit
    (when (and (:output-limit? msg) (not stopping?))
      (f.chat.lifecycle/send-content! chat-ctx :system
                                      {:type :text
                                       :text "Response cut off: the model reached its output or context limit."}))
    (cond
      (and compaction-retry-prompt
           ;; without done?, ECA can't tell the result is in
           done?
           (not stopping?)
           (not (done? chat-ctx)))
      (do
        (logger/info logger-tag "Compaction not done after the response, sending the module's retry prompt"
                     {:chat-id chat-id})
        (f.chat.lifecycle/send-content! chat-ctx :system
                                        {:type :progress :state :running
                                         :text "Compaction not done, asking the model again..."})
        (f.chat.recovery/continue-turn! chat-ctx
                                        [(f.chat.recovery/user-message compaction-retry-prompt)]
                                        :auto-compact
                                        (dissoc chat-ctx :compaction-retry-prompt)))

      (and (not stopping?)
           (not (string/blank? response-text))
           (or (:premature? msg)
               (truncated-response? response-text))
           (< (:auto-continue-count chat-ctx 0) auto-continue-limit)
           (not (or (:on-finished-side-effect chat-ctx)
                    (:on-after-finish! chat-ctx))))
      (do
        (logger/info logger-tag "Truncated or premature response detected, auto-continuing"
                     {:chat-id chat-id
                      :premature? (:premature? msg)
                      :truncated? (truncated-response? response-text)
                      :attempt (inc (:auto-continue-count chat-ctx 0))
                      :max-auto-continues auto-continue-limit})
        (f.chat.lifecycle/send-content! chat-ctx :system
                                        {:type :progress :state :running
                                         :text (format "Response interrupted, continuing (recovery %d/%d)..."
                                                       (inc (:auto-continue-count chat-ctx 0)) auto-continue-limit)})
        (f.chat.recovery/continue-turn! chat-ctx
                                        [(f.chat.recovery/user-message f.chat.recovery/interrupted-text)]
                                        :auto-continue
                                        (update chat-ctx :auto-continue-count (fnil inc 0))))

      :else
      (f.chat.lifecycle/finish-chat-prompt!
       :idle
       (assoc-some chat-ctx :response (some-> response-text string/trim not-empty))))))

(defn ^:private on-message-received
  [{:keys [chat-ctx received-msgs* response-text* add-to-history!] :as turn} {:keys [type] :as msg}]
  (let [{:keys [db* chat-id]} chat-ctx]
    (f.chat.lifecycle/assert-chat-not-stopped! chat-ctx)
    (case type
      :text (do (swap! received-msgs* str (:text msg))
                (swap! response-text* str (:text msg))
                (f.chat.lifecycle/send-content! chat-ctx :assistant {:type :text :text (:text msg)}))
      :url (f.chat.lifecycle/send-content! chat-ctx :assistant {:type :url :title (:title msg) :url (:url msg)})
      :image (let [client-content {:type :image
                                   :media-type (:media-type msg)
                                   :base64 (:base64 msg)}
                   history-content (assoc-some
                                    {:media-type (:media-type msg)
                                     :base64 (:base64 msg)}
                                    :id (:id msg))]
               (save-received-text! turn)
               ;; Provider normalize-messages converts this role back to a user-role image for replay.
               (add-to-history! {:role "image_generation_call"
                                 :content history-content})
               (f.chat.lifecycle/send-content! chat-ctx :assistant client-content))
      :limit-reached (do (f.chat.lifecycle/send-content!
                          chat-ctx
                          :system
                          {:type :text
                           :text (str "API limit reached. Tokens: "
                                      (json/generate-string (:tokens msg)))})
                         (swap! db* update-in [:chats chat-id] dissoc :auto-compacting? :continuing? :compacting?)
                         (f.chat.lifecycle/finish-chat-prompt-stopped! :idle chat-ctx))
      :refusal (do (f.chat.lifecycle/send-content!
                    chat-ctx
                    :system
                    {:type :text
                     :text (str "The model declined to generate this response (safety classifier refusal"
                                (when-let [category (:category msg)]
                                  (str ", category: " category))
                                ")."
                                (when-let [explanation (:explanation msg)]
                                  (str " " explanation))
                                " Try rephrasing or switching to a different model.")})
                   (swap! db* update-in [:chats chat-id] dissoc :auto-compacting? :continuing? :compacting?)
                   (f.chat.lifecycle/finish-chat-prompt-stopped! :idle chat-ctx))
      :finish (finish-response! turn msg))))

(defn ^:private end-broken-response!
  "Ends the request in the middle of a response that can't be used. Its text
   so far is saved and its tool calls don't run, `rejection` tells clients
   why. With `retry-text`, the turn goes on in a new request that sends it,
   with `retry-ctx` as its chat-ctx; else the turn stops with an error."
  [{:keys [chat-ctx] :as turn}
   {:keys [error-type rejection retry-text retry-ctx retry-notice stop-message]}]
  (let [{:keys [db* chat-id]} chat-ctx]
    (save-received-text! turn)
    (f.chat.recovery/reject-active-tool-calls! db* chat-ctx {:code :interrupted :text rejection})
    (if retry-text
      (do
        (f.chat.lifecycle/send-content! chat-ctx :system {:type :text :text retry-notice})
        (f.chat.recovery/continue-turn! chat-ctx
                                        [(f.chat.recovery/user-message retry-text)]
                                        error-type
                                        retry-ctx))
      (do
        (swap! db* assoc-in [:chats chat-id :prompt-error] {:message stop-message
                                                            :error-type error-type})
        (f.chat.lifecycle/send-content! chat-ctx :system {:type :text :text stop-message})
        (f.chat.lifecycle/finish-chat-prompt-stopped! :idle chat-ctx)))
    ;; The old stream must be closed, or the server keeps generating. A
    ;; `:silent?` exception aborts it like `assert-chat-not-stopped!` does:
    ;; llm-api and `request-threw!` ignore it. `continue-turn!` already set
    ;; the next request's prompt-id, so this request's end is a no-op.
    (throw (ex-info "Broken response, the request ends"
                    {:silent? true :chat-id chat-id :error-type error-type}))))

(defn ^:private compacting? [{:keys [db* chat-id]}]
  (let [chat (get-in @db* [:chats chat-id])]
    (boolean (or (:compacting? chat) (:auto-compacting? chat)))))

(def ^:private max-invalid-tool-names
  "How many responses in a row may call a tool with a name that can't be one."
  3)

(def ^:private invalid-tool-name-shown-length
  "How many characters of a name that can't be one the model gets back."
  100)

(defn ^:private invalid-tool-name-nudge [tool-name]
  (let [text (str tool-name)
        shown (subs text 0 (min (count text) (long invalid-tool-name-shown-length)))]
    (str "Your previous response was cut off and none of its tool calls ran, because it called a tool with an invalid name: "
         shown (when (< (count shown) (count text)) "...")
         "\nIf the call is still needed, make it again: the name must be exactly the name of an available tool, without arguments or other text.")))

(defn ^:private invalid-tool-name!
  "The model wrote `tool-name`, e.g. a sentence, as the name of a tool call.
   The request ends here: a model that does it can go on until its output
   limit, and providers refuse a history with such a name, so the call never
   reaches it. The model is asked to call again; after
   `max-invalid-tool-names` such responses in a row, or two in a compaction,
   the turn stops."
  [{:keys [chat-ctx invalid-tool-name-count*] :as turn} tool-name]
  (let [{:keys [db* chat-id]} chat-ctx
        compaction? (compacting? chat-ctx)
        invalid-count (swap! invalid-tool-name-count* inc)
        retry-text (if compaction?
                     (:compaction-retry-prompt chat-ctx)
                     (when (< invalid-count max-invalid-tool-names)
                       (invalid-tool-name-nudge tool-name)))]
    (logger/with-chat-context chat-id (db/parent-chat-id @db* chat-id)
      (logger/warn logger-tag "Tool call with an invalid name" {:chat-id chat-id
                                                                :name tool-name
                                                                :count invalid-count
                                                                :compaction? compaction?
                                                                :action (if retry-text :retry :stop)})
      (end-broken-response! turn {:error-type :invalid-tool-name
                                  :rejection "Tool call interrupted because the model wrote another one with an invalid tool name"
                                  :retry-text retry-text
                                  :retry-ctx (-> chat-ctx
                                                 (assoc :invalid-tool-name-count invalid-count)
                                                 (dissoc :compaction-retry-prompt))
                                  :retry-notice "Model wrote a tool call with an invalid name. Discarded it and asked it to try again."
                                  :stop-message "Model keeps writing tool calls with an invalid name. Stopped."}))))

(defn ^:private on-prepare-tool-call
  [{:keys [chat-ctx all-tools] :as turn} {:keys [id full-name arguments-text]}]
  (let [{:keys [db* config chat-id agent]} chat-ctx]
    (f.chat.lifecycle/assert-chat-not-stopped! chat-ctx)
    (let [tool (f.tools/resolve-tool full-name all-tools)
          resolved-full-name (or (:full-name tool) full-name)]
      (when (and (nil? tool)
                 (message-sanitize/invalid-tool-name? full-name)
                 ;; `all-tools` are those of the start of the turn
                 (nil? (f.tools/resolve-tool full-name (f.tools/all-tools chat-id agent @db* config))))
        (invalid-tool-name! turn full-name))
      (when-not tool
        (logger/warn logger-tag "Tool not found for prepare"
                     {:full-name full-name
                      :available-tools (mapv :full-name all-tools)}))
      (f.chat.tool-calls/transition-tool-call! db* chat-ctx id :tool-prepare
                                               {:name (or (:name tool) full-name)
                                                :server (:name (:server tool))
                                                :full-name resolved-full-name
                                                :origin (or (:origin tool) :unknown)
                                                :arguments-text arguments-text
                                                :summary (f.tools/tool-call-summary all-tools resolved-full-name nil config @db*)}))))

(defn ^:private next-round-notes!
  "Runs `:chat/next-round`: the notes modules give go into the history, each
   a user message, before the model gets the tool results (e.g. eca/shell's
   finished background jobs)."
  [chat-ctx add-to-history!]
  (doseq [note (:notes (events/emit! chat-ctx :chat/next-round (f.chat.lifecycle/chat-event chat-ctx {})))
          :when (and (string? note) (not (string/blank? note)))]
    (add-to-history! {:role "user"
                      :content [{:type :text :text note}]
                      :content-id (str (random-uuid))})))

(defn ^:private next-tool-round
  "After the tools of a response ran (`:continue-fn` of the tool batch): the
   next request of the LLM's tool loop, `{:tools :new-messages}` with the
   steered message and the modules' notes (`:chat/next-round`), or nil when the turn ends
   or goes on otherwise (a `/compact` steered meanwhile, a compaction a
   module asked for)."
  [{:keys [chat-ctx auto-continue-count* invalid-tool-name-count* add-to-history!]} tc-all-tools tc-user-messages]
  (reset! auto-continue-count* 0)
  (reset! invalid-tool-name-count* 0)
  (let [{:keys [db* chat-id full-model] :as chat-ctx} (assoc chat-ctx :auto-continue-count 0)
        continue-round (fn []
                         (f.chat.steer/consume-steer-message! chat-id db* chat-ctx add-to-history!)
                         (next-round-notes! chat-ctx add-to-history!)
                         {:tools tc-all-tools
                          :new-messages (f.chat.recovery/messages-to-send @db* chat-id full-model)})]
    (cond
      ;; A compaction's request is done (the summary was written with
      ;; compact_chat): skip postRequest hooks (postCompact provides
      ;; compact_summary; postRequest would just see the trailing
      ;; "Compacted successfully!" tool result).
      (when-let [done? (:compaction-done? chat-ctx)]
        (done? chat-ctx))
      (do (f.chat.lifecycle/finish-chat-prompt! :idle
                                                (assoc chat-ctx :skip-post-request-hooks? true))
          nil)

      :else
      ;; A /compact steered while the turn was running is applied here
      ;; with its instructions, then the task resumes. Checked before the
      ;; threshold so the chat is not compacted twice. #600
      (if-let [{:keys [custom-instructions content-id]} (f.chat.steer/consume-steered-compact! chat-id db* chat-ctx)]
        (if (:compaction-done? chat-ctx)
          ;; steered before this compaction started: nested, it would abandon it
          (do (f.chat.lifecycle/send-content! chat-ctx :system
                                              {:type :text
                                               :text "`/compact` can't run while the chat is working; run it after the current turn finishes."})
              (continue-round))
          (f.chat.compaction/trigger-compact! (assoc chat-ctx :user-content-id content-id)
                                              tc-all-tools
                                              tc-user-messages
                                              {:trigger "manual"
                                               :custom-instructions custom-instructions
                                               :on-blocked continue-round}))
        (do
          ;; Other steered native commands safe to run mid-turn execute here
          ;; and the task resumes, so the LLM never sees them as text. #610
          (f.chat.steer/consume-steered-native-command! chat-id db* chat-ctx)
          (if-let [{:keys [result]} (f.chat.compaction/run-requested-compaction!
                                     chat-ctx tc-all-tools tc-user-messages
                                     continue-round)]
            result
            (continue-round)))))))

(def ^:private thinking-loop-nudge
  "Your previous response got stuck in a loop while thinking and was discarded. Avoid repeating yourself and continue.")

(defn ^:private thinking-loop!
  "The model's reasoning `id` ends in one block repeated back to back
   (`f.chat.loop-guard`): the looped reasoning is dropped, never reaching
   the history, and the request ends. The model is asked to continue in a
   new request once per turn, or once per compaction; then the turn stops."
  [{:keys [chat-ctx reasonings*] :as turn} id period]
  (let [{:keys [db* chat-id]} chat-ctx
        compaction? (compacting? chat-ctx)
        ;; a compaction's request is its module's: it gets the module's retry
        ;; prompt, as a response that leaves it not done (`finish-response!`)
        retry-text (if compaction?
                     (:compaction-retry-prompt chat-ctx)
                     (when-not (:thinking-loop-nudged? chat-ctx) thinking-loop-nudge))]
    (logger/with-chat-context chat-id (db/parent-chat-id @db* chat-id)
      (logger/info logger-tag "Thinking loop detected" {:chat-id chat-id
                                                        :period period
                                                        :compaction? compaction?
                                                        :action (if retry-text :retry :stop)})
      (let [start-time (get-in @reasonings* [id :start-time])]
        (f.chat.lifecycle/send-content! chat-ctx :assistant
                                        {:type :reasonFinished
                                         :id id
                                         :total-time-ms (if start-time (- (System/currentTimeMillis) start-time) 0)}))
      (swap! reasonings* dissoc id)
      (end-broken-response! turn {:error-type :thinking-loop
                                  :rejection "Tool call interrupted because the model got stuck in a thinking loop"
                                  :retry-text retry-text
                                  :retry-ctx (-> chat-ctx
                                                 (assoc :thinking-loop-nudged? true)
                                                 (dissoc :compaction-retry-prompt))
                                  :retry-notice "Model got stuck in a thinking loop. Discarded its thinking and asked it to continue."
                                  :stop-message "Model got stuck in a thinking loop. Stopped."}))))

(defn ^:private on-reason
  [{:keys [chat-ctx reasonings* add-to-history!] :as turn} {:keys [status id item-id text external-id delta-reasoning? redacted? data]}]
  (f.chat.lifecycle/assert-chat-not-stopped! chat-ctx)
  (case status
    :started  (do (save-received-text! turn)
                  (swap! reasonings* assoc-in [id :start-time] (System/currentTimeMillis))
                  (when redacted?
                    (swap! reasonings* assoc-in [id :redacted?] true)
                    (swap! reasonings* assoc-in [id :data] data))
                  (f.chat.lifecycle/send-content! chat-ctx :assistant {:type :reasonStarted :id id}))
    :thinking (let [reasoning (get-in (swap! reasonings* update-in [id :text] str text) [id :text])]
                (f.chat.lifecycle/send-content! chat-ctx :assistant {:type :reasonText :id id :text text})
                (when-let [{:keys [period]} (f.chat.loop-guard/repeating-tail reasoning)]
                  (thinking-loop! turn id period)))
    :finished (when-let [start-time (get-in @reasonings* [id :start-time])]
                (let [total-time-ms (- (System/currentTimeMillis) start-time)
                      reasoning (get @reasonings* id)]
                  (add-to-history! {:role "reason"
                                    :content (cond-> {:id id
                                                      :external-id external-id
                                                      :delta-reasoning? delta-reasoning?
                                                      :total-time-ms total-time-ms
                                                      :text (:text reasoning)}
                                               item-id
                                               (assoc :item-id item-id)
                                               (:redacted? reasoning)
                                               (assoc :redacted? true
                                                      :data (:data reasoning)))})
                  (f.chat.lifecycle/send-content! chat-ctx :assistant {:type :reasonFinished :total-time-ms total-time-ms :id id})))
    nil))

(defn ^:private server-tool-started!
  "The provider is already running the tool, without local approval or a worker."
  [{:keys [chat-ctx]} id tool]
  (f.chat.tool-calls/transition-tool-call!
   (:db* chat-ctx) chat-ctx id :server-start
   (assoc tool :server :llm
               :origin :server
               :arguments-text ""
               :manual-approval false
               :decision-reason {:code :server-tool :text "Tool run by the provider"}
               :start-time (System/currentTimeMillis))))

(defn ^:private server-tool-state [{:keys [db* chat-id]} id]
  (f.chat.tool-calls/get-tool-call-state @db* chat-id id))

(defn ^:private server-tool-finished!
  "A tool the LLM provider runs itself finished, see `server-tool-started!`."
  [{:keys [chat-ctx]} id {:keys [outputs summary record-history!]}]
  (let [{:keys [db*]} chat-ctx
        {:keys [start-time] tool-name :name} (server-tool-state chat-ctx id)
        result {:origin :server
                :name tool-name
                :full-name (str "llm__" tool-name)
                :server :llm
                :arguments {}
                :error false
                :outputs outputs
                :total-time-ms (if start-time (- (System/currentTimeMillis) start-time) 0)
                :progress-text "Generating"
                :summary summary
                :record-history! record-history!}]
    (when (f.chat.tool-calls/transition-tool-call! db* chat-ctx id :execution-end result)
      (f.chat.tool-calls/transition-tool-call! db* chat-ctx id :cleanup-finished {:name tool-name}))))

(defn ^:private on-server-web-search
  [{:keys [chat-ctx pending-server-tool-uses* add-to-history!] :as turn}
   {:keys [status id name input output raw-content]}]
  (f.chat.lifecycle/assert-chat-not-stopped! chat-ctx)
  (let [summary (format "Web searching%s"
                        (if-let [query (:query input)]
                          (format " '%s'" query)
                          ""))
        arguments (or input {})]
    (case status
      :started (server-tool-started! turn id {:name (or name "web_search")
                                              :arguments arguments
                                              :summary summary
                                              :progress-text "Searching the web"})
      :input-ready (swap! pending-server-tool-uses* assoc id
                          {:role "server_tool_use"
                           :content {:id id
                                     :name (:name (server-tool-state chat-ctx id))
                                     :input arguments}})
      :finished (let [outputs (when (seq output)
                                (mapv (fn [{:keys [title url]}]
                                        {:type :text
                                         :text (format "%s: %s" title url)})
                                      output))]
                  (server-tool-finished!
                   turn id {:outputs outputs
                            :summary summary
                            :record-history!
                            (fn []
                              (save-received-text! turn)
                              (when-let [pending-tool-use (get @pending-server-tool-uses* id)]
                                (add-to-history! pending-tool-use)
                                (swap! pending-server-tool-uses* dissoc id))
                              (add-to-history! {:role "server_tool_result"
                                                :content {:tool-use-id id :raw-content raw-content}}))}))
      nil)))

(defn ^:private on-server-image-generation
  [{:keys [chat-ctx] :as turn} {:keys [status id name]}]
  (f.chat.lifecycle/assert-chat-not-stopped! chat-ctx)
  (let [summary "Generating image"]
    (case status
      :started (server-tool-started! turn id {:name (or name "image_generation")
                                              :arguments {}
                                              :summary summary
                                              :progress-text "Generating image"})
      :finished (server-tool-finished! turn id {:outputs [{:type :text :text "Generated image (png)"}]
                                                :summary summary})
      nil)))

(defn callbacks
  "The callbacks of the request of `turn`."
  [{:keys [chat-ctx user-messages received-msgs* response-text* add-to-history!] :as turn}]
  {:on-retry (partial f.chat.recovery/on-retry turn)
   :on-history-sanitized (partial on-history-sanitized turn)
   :on-first-response-received (partial on-first-response-received turn)
   :on-usage-updated (partial on-usage-updated turn)
   :on-response-headers (partial on-response-headers turn)
   :on-message-received (partial on-message-received turn)
   :on-prepare-tool-call (partial on-prepare-tool-call turn)
   :on-tools-called (let [run-tools! (f.chat.tool-batch/on-tools-called!
                                      (assoc chat-ctx :continue-fn (partial next-tool-round turn))
                                      received-msgs* add-to-history! user-messages)]
                      (fn [tool-calls]
                        ;; a new response starts: its cut-off check and
                        ;; `:response` see only its own text
                        (reset! response-text* "")
                        (run-tools! tool-calls)))
   :on-reason (partial on-reason turn)
   :on-server-web-search (partial on-server-web-search turn)
   :on-server-image-generation (partial on-server-image-generation turn)
   :on-error (partial f.chat.recovery/on-error turn)})
