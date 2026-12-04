(ns eca.modules.remote.messenger
  "BroadcastMessenger wraps an inner IMessenger (typically ServerMessenger)
   and broadcasts events to all connected SSE clients.

   The `incrementalUpdates` capability is declared by the editor only, so SSE
   clients get the full-replay equivalent of incremental notifications
   (truncation, positioned flags and paged server-created chats).

   It also pushes to the devices subscribed to Web Push (see
   `eca.modules.remote.push-store`) when a chat needs the user: it finished,
   a tool call waits on approval, or the agent asks a question."
  (:require
   [clojure.string :as string]
   [eca.db :as db]
   [eca.features.chat.replay :as f.chat.replay]
   [eca.logger :as logger]
   [eca.messenger :as messenger]
   [eca.modules.remote.push-store :as m.remote.push-store]
   [eca.modules.remote.sse :as m.remote.sse]
   [eca.shared :as shared]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[REMOTE-PUSH]")

(defn ^:private ->camel [data]
  (shared/map->camel-cased-map data))

(defn ^:private broadcast-messages!
  "Broadcasts `messages` of `chat-id` as SSE content events."
  [sse-connections* db chat-id messages]
  ;; Skip building the payloads when nobody listens: replays cost O(chat).
  (when (seq @sse-connections*)
    (doseq [payload (f.chat.replay/messages->contents messages {:chat-id chat-id :db db})]
      (m.remote.sse/broadcast! sse-connections* "chat:content-received" (->camel payload)))))

(defn ^:private broadcast-replay!
  "Broadcasts a clear of `chat-id` followed by its whole history, as clients
   without incremental updates expect after a history change."
  [sse-connections* db chat-id]
  (m.remote.sse/broadcast! sse-connections* "chat:cleared" (->camel {:chat-id chat-id :messages true}))
  (broadcast-messages! sse-connections* db chat-id (get-in db [:chats chat-id :messages])))

(defn ^:private positioned-flag? [{:keys [content parent-chat-id]}]
  (and (nil? parent-chat-id)
       (= "flag" (name (or (:type content) "")))
       (some? (:afterContentId content))))

(defn ^:private cancel-handle! [handle]
  (when (future? handle)
    ;; PendingRequest cancellation sends $/cancelRequest; a transport failure
    ;; must not prevent cleanup of the other handle or completion of the caller.
    (try (future-cancel handle) (catch Exception _ nil))))

(defn ^:private question-result [result cancel!]
  ;; Keep the registry promise raw: late handle attachment must wait for
  ;; publication without rethrowing a winning editor error.
  (let [unwrap (fn [response]
                 (if (instance? Exception response)
                   (throw response)
                   response))
        timeout-sentinel (Object.)
        cancelled-response {:answer nil :cancelled true}]
    (reify
      clojure.lang.IDeref
      (deref [_] (unwrap @result))
      clojure.lang.IBlockingDeref
      (deref [_ timeout-ms timeout-value]
        (let [response (deref result timeout-ms timeout-sentinel)]
          (if (identical? timeout-sentinel response)
            timeout-value
            (unwrap response))))
      clojure.lang.IPending
      (isRealized [_] (realized? result))
      ;; Same contract as the jsonrpc4clj PendingRequest it wraps.
      java.util.concurrent.Future
      (cancel [_ _interrupt?] (boolean (cancel! cancelled-response)))
      ;; Only cancel delivers this exact instance.
      (isCancelled [_] (identical? cancelled-response (deref result 0 nil)))
      (isDone [_] (realized? result))
      (get [this] (deref this))
      (get [this timeout unit]
        (let [response (deref this (.toMillis unit timeout) timeout-sentinel)]
          (if (identical? timeout-sentinel response)
            (throw (java.util.concurrent.TimeoutException.))
            response))))))

(defn ^:private resolve-question! [pending-questions* request-id response cancel-handles?]
  (let [[old _] (swap-vals! pending-questions* dissoc request-id)]
    (when-let [{:keys [promise inner-result watcher]} (get old request-id)]
      (deliver promise response)
      (when cancel-handles?
        (cancel-handle! inner-result)
        (cancel-handle! watcher))
      true)))

(defn ^:private attach-handle! [pending-questions* request-id result key handle]
  (let [[old _] (swap-vals! pending-questions*
                           (fn [pending]
                             (if (identical? result (get-in pending [request-id :promise]))
                               (assoc-in pending [request-id key] handle)
                               pending)))]
    (when-not (identical? result (get-in old [request-id :promise]))
      ;; A winner may have claimed the entry but not yet published its result.
      ;; Don't interrupt that watcher until delivery is complete.
      @result
      (cancel-handle! handle))))

(def ^:private busy-statuses
  "Statuses a chat is busy in: going idle from one is finishing, as the
   desktop app counts it (going idle otherwise, e.g. after a login, isn't)."
  #{:running :generating :stopping})

(defn ^:private owner-chat-id
  "The top-level chat of `chat-id`: a subagent asks on behalf of the chat
   that started it, so its approvals and questions are that chat's. When
   `db` can't tell (the chat isn't in it, or the root it resolves names a
   parent it lacks), the event's `parent-chat-id` is, else that missing
   parent."
  [db chat-id parent-chat-id]
  (let [root (db/root-chat-id db chat-id)
        missing-parent (get-in db [:chats root :parent-chat-id])]
    (if (and (contains? (:chats db) root) (nil? missing-parent))
      root
      (or parent-chat-id missing-parent root))))

(defn ^:private notify-push!
  "Pushes `kind` about `chat-id` to the subscribed devices, with what their
   notification shows. Only while the remote server runs (`:remote-host`):
   with the eca/remote module off, no ECA session pushes. Never about an
   inline chat: it's answered in the editor, where the user asked, as the
   desktop app doesn't notify them either."
  [db chat-id kind detail]
  (when (and (:remote-host db)
             (not= :inline (get-in db [:chats chat-id :kind])))
    (m.remote.push-store/notify-chat-event!
     (shared/assoc-some {:chat-id chat-id :kind kind}
                        :title (some-> (get-in db [:chats chat-id :title]) string/trim not-empty)
                        :workspace (:name (first (:workspace-folders db)))
                        :detail detail
                        :host (:remote-host db)))))

(defn ^:private guard-push!
  "Calls push hook `f` with `args`, logging what it throws instead: a push
   failure must never break the chat event it hooks."
  [f & args]
  (try
    (apply f args)
    (catch Exception e
      (logger/warn logger-tag "Push failed -" (str e)))))

(defn ^:private push-on-content!
  "A tool call starting to wait on the user's approval pushes `:approval`,
   once per chat: only when nothing else in that chat (its subagents
   included) already waits, as the desktop app notifies."
  [push-state* db {:keys [chat-id parent-chat-id content]}]
  (let [{:keys [type id manual-approval]} content]
    (cond
      (and id (= :toolCallRun type) manual-approval)
      (let [owner (owner-chat-id db chat-id parent-chat-id)
            [old _] (swap-vals! push-state* update-in [:waiting owner] (fnil conj #{}) id)]
        (when (empty? (get-in old [:waiting owner]))
          (notify-push! db owner :approval (or (not-empty (:summary content)) (:name content)))))

      (and id (#{:toolCallRunning :toolCallRejected :toolCalled} type))
      (swap! push-state* update-in [:waiting (owner-chat-id db chat-id parent-chat-id)] disj id))))

(defn ^:private push-on-status!
  "A top-level chat going idle from busy pushes `:finished`. Only a busy
   status is worth remembering, so an idle chat (subagents included) is
   forgotten and the state stays as small as the chats running."
  [push-state* db {:keys [chat-id status]}]
  (let [idle? (= :idle status)
        [old _] (swap-vals! push-state* (fn [state]
                                          (if idle?
                                            (-> state
                                                (update :statuses dissoc chat-id)
                                                (update :waiting dissoc chat-id))
                                            (assoc-in state [:statuses chat-id] status))))
        chat (get-in db [:chats chat-id])]
    (when (and idle?
               (busy-statuses (get-in old [:statuses chat-id]))
               (not (:subagent chat))
               (not (:parent-chat-id chat)))
      (notify-push! db chat-id :finished nil))))

(defn ^:private push-on-deleted!
  "Forgets what's tracked of a deleted chat."
  [push-state* {:keys [chat-id]}]
  (swap! push-state* #(-> %
                          (update :statuses dissoc chat-id)
                          (update :waiting dissoc chat-id))))

(def ^:private sse-events
  "The SSE event of each `notify!` method remote clients get; the others go
   to the editor only (e.g. `rewrite/contentReceived`)."
  {"jobs/updated" "jobs:updated"})

(defrecord BroadcastMessenger [inner sse-connections* pending-questions* db* push-state*]
  messenger/IMessenger

  (chat-content-received [_this data]
    (messenger/chat-content-received inner data)
    (if (and db* (positioned-flag? data))
      (broadcast-replay! sse-connections* @db* (:chat-id data))
      (m.remote.sse/broadcast! sse-connections* "chat:content-received" (->camel data)))
    (guard-push! push-on-content! push-state* (some-> db* deref) data))

  (chat-cleared [_this params]
    (messenger/chat-cleared inner params)
    (m.remote.sse/broadcast! sse-connections* "chat:cleared" (->camel params)))

  (chat-truncated [_this params]
    (messenger/chat-truncated inner params)
    (if db*
      (broadcast-replay! sse-connections* @db* (:chat-id params))
      (m.remote.sse/broadcast! sse-connections* "chat:truncated" (->camel params))))

  (chat-status-changed [_this params]
    (messenger/chat-status-changed inner params)
    (m.remote.sse/broadcast! sse-connections* "chat:status-changed" (->camel params))
    (guard-push! push-on-status! push-state* (some-> db* deref) params))

  (chat-deleted [_this params]
    (messenger/chat-deleted inner params)
    (m.remote.sse/broadcast! sse-connections* "chat:deleted" (->camel params))
    (guard-push! push-on-deleted! push-state* params))

  (chat-opened [_this params]
    (messenger/chat-opened inner params)
    (if-let [{:keys [total returned]} (:history params)]
      ;; Only the newest page follows; send the older messages first so SSE
      ;; clients get the whole history in order.
      (let [{:keys [chat-id]} params]
        (m.remote.sse/broadcast! sse-connections* "chat:opened" (->camel (dissoc params :history)))
        (when db*
          (let [db @db*
                messages (vec (get-in db [:chats chat-id :messages]))]
            (broadcast-messages! sse-connections* db chat-id
                                 (subvec messages 0 (max 0 (min (count messages)
                                                                (- total returned))))))))
      (m.remote.sse/broadcast! sse-connections* "chat:opened" (->camel params))))

  (tool-server-updated [_this params]
    (messenger/tool-server-updated inner params)
    (m.remote.sse/broadcast! sse-connections* "tool:server-updated" (->camel params)))

  (tool-server-removed [_this params]
    (messenger/tool-server-removed inner params)
    (m.remote.sse/broadcast! sse-connections* "tool:server-removed" (->camel params)))

  (provider-updated [_this params]
    (messenger/provider-updated inner params)
    (m.remote.sse/broadcast! sse-connections* "providers:updated" (->camel params)))

  (notify! [_this method params]
    (messenger/notify! inner method params)
    (when-let [event (get sse-events method)]
      (m.remote.sse/broadcast! sse-connections* event (->camel params))))

  (config-updated [_this params]
    (messenger/config-updated inner params)
    (m.remote.sse/broadcast! sse-connections* "config:updated" (->camel params)))

  (showMessage [_this msg]
    (messenger/showMessage inner msg)
    (m.remote.sse/broadcast! sse-connections* "session:message" (->camel msg)))

  (progress [_this params]
    (messenger/progress inner params)
    (m.remote.sse/broadcast! sse-connections* "session:progress" (->camel params)))

  (editor-diagnostics [_this uri]
    (messenger/editor-diagnostics inner uri))
  (editor-definition [_this uri position]
    (messenger/editor-definition inner uri position))
  (editor-references [_this uri position include-declaration]
    (messenger/editor-references inner uri position include-declaration))
  (ask-question [_this params]
    ;; Push regardless of SSE presence: a question is the moment a
    ;; disconnected phone most needs the buzz.
    ;; Askers send their params as the protocol names them (`:chatId`).
    (let [db (some-> db* deref)]
      (guard-push! #(notify-push! db (owner-chat-id db (:chatId params) nil) :question (:question params))))
    (let [request-id (or (:request-id params) (str (random-uuid)))
          result (promise)
          wire-params (-> params (dissoc :request-id) (assoc :requestId request-id))]
      ;; HTTP answers don't depend on SSE subscriptions. Register before asking
      ;; the editor, which may answer immediately.
      (swap! pending-questions* assoc request-id {:promise result})
      (try
        (let [inner-result (messenger/ask-question inner params)]
          (attach-handle! pending-questions* request-id result :inner-result inner-result)
          (let [watcher (future
                          (let [response (try
                                           (deref inner-result)
                                           (catch Exception e e))]
                            ;; Never cancel the currently executing watcher.
                            (resolve-question! pending-questions* request-id response false)))]
            (attach-handle! pending-questions* request-id result :watcher watcher)))
        (catch Exception e
          (resolve-question! pending-questions* request-id e true)))
      ;; Skip questions already claimed during dispatch or handle attachment.
      ;; This check does not serialize broadcasting with concurrent resolution.
      (when (identical? result (get-in @pending-questions* [request-id :promise]))
        (m.remote.sse/broadcast! sse-connections* "chat:ask-question" (->camel wire-params)))
      (question-result result #(resolve-question! pending-questions* request-id % true)))))

(defn make-broadcast-messenger
  "Creates a BroadcastMessenger with a fresh pending-questions registry.
   Prefer this over `->BroadcastMessenger` so callers don't have to know
   about the internal registry atom. `db*` is read to give SSE clients full
   replays in place of incremental notifications."
  ([inner sse-connections*]
   (make-broadcast-messenger inner sse-connections* nil))
  ([inner sse-connections* db*]
   (->BroadcastMessenger inner sse-connections* (atom {}) db* (atom {}))))

(defn answer-question!
  "Resolves a pending question by request-id: delivers
   `{:answer answer :cancelled (boolean cancelled)}` to the registered promise,
   cancels the editor's pending request (sending `$/cancelRequest`) and its
   watcher, and removes the entry. Returns true when a pending question was
   found and delivered, nil otherwise.

   Uses `swap-vals!` so claiming the entry is a single atomic op: under
   concurrent calls for the same request-id only the swap winner delivers."
  [{:keys [pending-questions*]} request-id answer cancelled]
  (resolve-question! pending-questions* request-id
                     {:answer answer :cancelled (boolean cancelled)} true))
