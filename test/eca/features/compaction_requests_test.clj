(ns eca.features.compaction-requests-test
  "Compactions modules ask for: eca.api/request-compaction! and the
   answers to :llm/request-failed."
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.api :as eca]
   [eca.config :as config]
   [eca.db.chats :as db.chats]
   [eca.features.chat :as f.chat]
   [eca.features.chat.compaction :as f.chat.compaction]
   [eca.features.tools :as f.tools]
   [eca.llm-api :as llm-api]
   [eca.modules :as modules]
   [eca.modules.approval :as m.approval]
   [eca.test-helper :as h]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]))

(h/reset-components-before-test)

(def ^:private events* (atom []))

(defn- with-module!
  "Adds an external module with these event handlers, each recording
   `[event-id event]` in `events*`."
  [handlers]
  (reset! events* [])
  (modules/add-external! "/tmp/acme-compact.clj"
                         {:id :acme/compact
                          :event-handlers (into {}
                                                (map (fn [[event-id f]]
                                                       [event-id (fn [ctx event]
                                                                   (swap! events* conj [event-id event])
                                                                   (f ctx event))]))
                                                handlers)}))

(def ^:private chat-id "chat-1")

(def ^:private history
  [{:role "user" :content [{:type :text :text "fix the bug"}]}
   {:role "assistant" :content [{:type :text :text "done"}]}])

(defn- setup-chat! []
  (swap! (h/db*) assoc-in [:chats chat-id] {:id chat-id :messages history}))

(defn- module-ctx []
  {:module-id :acme/compact :chat-id chat-id :db* (h/db*)})

(defn- summarize [ctx _]
  (eca/checkpoint! ctx {:messages [{:role "user" :content "Summary."}] :label "Compacted chat (acme)"})
  {:status :done :resume? true})

(def ^:private resume-text "Continue with the task. The previous user request was:")

(defn- texts [user-messages]
  (mapv #(some-> % :content first :text) user-messages))

(defn- prompt!
  "Prompts the chat with a mocked LLM: `api-mock` gets each request's options.
   Tools return `call-tool`'s result."
  [message api-mock & [{:keys [call-tool]}]]
  (with-redefs [llm-api/sync-or-async-prompt! api-mock
                llm-api/sync-prompt! (constantly nil)
                f.tools/call-tool! (or call-tool (constantly {:error false :contents [{:type :text :text "ok"}]}))
                f.tools/all-tools (constantly [{:name "tool_a" :full-name "eca__tool_a" :origin :native :server {:name "eca"}}])
                m.approval/approval (constantly :allow)
                config/await-plugins-resolved! (constantly true)]
    (h/config! {:env "test"})
    (swap! (h/db*) update :models #(merge {"openai/gpt-5.2" {:tools true}} %))
    (f.chat/prompt {:chat-id chat-id :message message} (h/db*) (h/messenger) (h/config) (h/metrics))))

(defn- answer!
  "An `api-mock` reply: the model answers \"ok\"."
  [{:keys [on-first-response-received on-message-received]}]
  (on-first-response-received {:type :text :text "ok"})
  (on-message-received {:type :text :text "ok"})
  (on-message-received {:type :finish}))

(defn- system-texts []
  (->> (:chat-content-received (h/messages))
       (filter #(= :system (:role %)))
       (keep #(get-in % [:content :text]))))

(deftest request-compaction-test
  (setup-chat!)
  (testing "a module's request is kept on the chat"
    (is (true? (eca/request-compaction! (module-ctx) {:instructions "Keep the plan."})))
    (is (= {:module :acme/compact :trigger :auto :instructions "Keep the plan."}
           (get-in (h/db) [:chats chat-id :compaction-request]))))
  (testing "but not while the chat compacts"
    (swap! (h/db*) update-in [:chats chat-id] #(-> % (dissoc :compaction-request) (assoc :auto-compacting? true)))
    (is (false? (eca/request-compaction! (module-ctx))))
    (is (nil? (get-in (h/db) [:chats chat-id :compaction-request])))))

(deftest take-compaction-request-test
  (let [request {:module :acme/compact :trigger :auto}
        take! (fn [ctx]
                (swap! (h/db*) assoc-in [:chats chat-id :compaction-request] request)
                [(#'f.chat.compaction/take-compaction-request! (merge {:db* (h/db*) :chat-id chat-id :prompt-id "p1" :config {}} ctx))
                 (get-in (h/db) [:chats chat-id :compaction-request])])]
    (setup-chat!)
    (testing "it's taken off the chat"
      (is (= [request nil] (take! {}))))
    (testing "the turn has no limit by default"
      (is (= [request nil] (take! {:auto-compactions 3 :config (#'config/initial-config)}))))
    (testing "a configured limit applies to module requests"
      (is (= [request nil] (take! {:auto-compactions 3 :config {:autoCompactMaxPerTurn 5}})))
      (is (= [nil nil] (take! {:auto-compactions 5 :config {:autoCompactMaxPerTurn 5}}))))
    (testing "and dropped when the turn can't compact again"
      (is (= [nil nil] (take! {:auto-compacted? true})) "a compaction was blocked")
      (is (= [nil nil] (take! {:post-compact-guard* (atom true)})) "right after a compaction"))
    (testing "and after a requested compaction was blocked in this prompt"
      (swap! (h/db*) assoc-in [:chats chat-id :compaction-blocked-prompt-id] "p1")
      (is (= [nil nil] (take! {})))
      (is (= [request nil] (take! {:prompt-id "p2"}))))))

(deftest requested-compaction-before-a-request-test
  (testing "a pending request compacts the chat before the next request, then the task resumes"
    (setup-chat!)
    (with-module! {:chat/compact summarize})
    (eca/request-compaction! (module-ctx))
    (let [requests* (atom [])]
      (prompt! "add a test" (fn [{:keys [user-messages] :as opts}]
                              (swap! requests* conj (texts user-messages))
                              (answer! opts)))
      (is (= [[resume-text "add a test"]] @requests*)))
    (is (match? [[:chat/compact {:trigger :auto}]] @events*))
    (is (match? {:role "compact_marker" :content {:module :acme/compact}}
                (nth (get-in (h/db) [:chats chat-id :messages]) 2)))
    (is (nil? (get-in (h/db) [:chats chat-id :compaction-request])))))

(deftest requested-compaction-in-the-tool-loop-test
  (testing "a request made while tools run compacts the chat before the next request"
    (setup-chat!)
    (with-module! {:chat/compact summarize})
    (let [requests* (atom [])
          loop-results* (atom [])]
      (prompt! "fix it"
               (fn [{:keys [user-messages on-prepare-tool-call on-tools-called] :as opts}]
                 (swap! requests* conj (texts user-messages))
                 (if (= 1 (count @requests*))
                   (do (on-prepare-tool-call {:id "call-1" :full-name "eca__tool_a" :arguments-text "{}"})
                       (swap! loop-results* conj (on-tools-called [{:id "call-1" :full-name "eca__tool_a" :arguments {}}])))
                   (answer! opts)))
               {:call-tool (fn [& _]
                             (eca/request-compaction! (module-ctx))
                             {:error false :contents [{:type :text :text "ok"}]})})
      (is (= [nil] @loop-results*) "the first request's tool loop ends")
      (is (= [["fix it"] [resume-text "fix it"]] @requests*)))
    (is (match? [[:chat/compact {:trigger :auto}]] @events*))))

(deftest request-failed-test
  (testing "a module asks to send the failed request again, once per turn"
    (setup-chat!)
    (h/reset-messenger!)
    (with-module! {:llm/request-failed (constantly {:retry true})})
    (let [calls* (atom 0)]
      (prompt! "hi" (fn [{:keys [on-error]}]
                      (swap! calls* inc)
                      (on-error {:status 400 :message "Bad request"})))
      (is (= 2 @calls*))
      (is (= 1 (count @events*)) "not asked again for the retry")
      (is (match? [[:llm/request-failed {:error {:message "Bad request" :status 400} :request {:model "openai/gpt-5.2"}}]]
                  @events*))
      (is (some #{"\nRetrying the request, as a module asked...\n"} (system-texts)))))
  (testing "or to compact the chat, then the task resumes"
    (setup-chat!)
    (with-module! {:llm/request-failed (constantly {:compact {:instructions "Keep it short."}})
                   :chat/compact summarize})
    (let [requests* (atom [])]
      (prompt! "hi" (fn [{:keys [user-messages on-error] :as opts}]
                      (swap! requests* conj (texts user-messages))
                      (if (= 1 (count @requests*))
                        (on-error {:error/type :context-overflow :message "token limit exceeded"})
                        (answer! opts))))
      (is (= [["hi"] [resume-text "hi"]] @requests*)))
    (is (match? [[:llm/request-failed {:error {:type :context-overflow}}]
                 [:chat/compact {:trigger :overflow :instructions "Keep it short."}]]
                @events*))
    (is (match? {:role "compact_marker" :content {:module :acme/compact}}
                (some #(when (= "compact_marker" (:role %)) %) (get-in (h/db) [:chats chat-id :messages])))))
  (testing "on a context overflow, as on the built-in path, old tool outputs are pruned first"
    (setup-chat!)
    (with-module! {:llm/request-failed (constantly {:compact {}})
                   :chat/compact summarize})
    (let [pruned* (atom 0)
          calls* (atom 0)]
      (with-redefs-fn {#'f.chat.compaction/prune-tool-results! (fn [& _] (swap! pruned* inc) 0)}
        #(prompt! "hi" (fn [{:keys [on-error] :as opts}]
                         (if (= 1 (swap! calls* inc))
                           (on-error {:error/type :context-overflow :message "token limit exceeded"})
                           (answer! opts)))))
      (is (= 1 @pruned*))
      (is (= 2 @calls*))))
  (testing "and a chat with no history isn't compacted (#491): the error shows"
    (swap! (h/db*) assoc-in [:chats chat-id] {:id chat-id :messages []})
    (h/reset-messenger!)
    (with-module! {:llm/request-failed (constantly {:compact {}})
                   :chat/compact summarize})
    (let [calls* (atom 0)]
      (prompt! "hi" (fn [{:keys [on-error]}]
                      (swap! calls* inc)
                      (on-error {:error/type :context-overflow :message "token limit exceeded"})))
      (is (= 1 @calls*))
      (is (match? [[:llm/request-failed {:error {:type :context-overflow}}]] @events*) "nothing compacted")
      (is (some #(re-find #"Context window exceeded" %) (system-texts))))))

(defn- past-threshold-model!
  "The chat's model has a 1000-token context: 750 tokens reach the summary
   module's threshold, 75%."
  []
  (h/config! {:autoCompactPercentage 75})
  (swap! (h/db*) assoc-in [:models "openai/gpt-5.2"] {:tools true :limit {:context 1000}}))

(deftest compaction-at-a-user-request-test
  (testing "a chat already past the threshold, e.g. resumed after a restart, compacts before the request"
    (setup-chat!)
    (past-threshold-model!)
    (with-module! {:chat/compact summarize})
    (swap! (h/db*) assoc-in [:chats chat-id :usage] {:last-input-tokens 900 :last-output-tokens 0})
    (let [requests* (atom [])]
      (prompt! "add a test" (fn [{:keys [user-messages] :as opts}]
                              (swap! requests* conj (texts user-messages))
                              (answer! opts)))
      (is (= [[resume-text "add a test"]] @requests*))
      (is (match? [[:chat/compact {:trigger :auto}]] @events*))))
  (testing "one no longer past it doesn't, even when a compaction was asked for before"
    (setup-chat!)
    (past-threshold-model!)
    (with-module! {:chat/compact summarize})
    (swap! (h/db*) update-in [:chats chat-id] assoc
           :usage {:last-input-tokens 100 :last-output-tokens 0}
           :compaction-request {:module :eca/compact-as-summary :trigger :auto})
    (let [requests* (atom [])]
      (prompt! "add a test" (fn [{:keys [user-messages] :as opts}]
                              (swap! requests* conj (texts user-messages))
                              (answer! opts)))
      (is (= [["add a test"]] @requests*))
      (is (empty? @events*)))))

(deftest blocked-compaction-in-the-tool-loop-test
  (testing "past the threshold in a turn, a blocked compaction lets the turn go on with the tool results"
    (setup-chat!)
    (h/reset-messenger!)
    (past-threshold-model!)
    (with-module! {:chat/before-compact (constantly {:block "not now"})})
    (let [requests* (atom [])
          loop-results* (atom [])]
      (prompt! "fix it"
               (fn [{:keys [user-messages on-usage-updated on-prepare-tool-call on-tools-called] :as opts}]
                 (swap! requests* conj (texts user-messages))
                 (on-usage-updated {:input-tokens 900 :output-tokens 0})
                 (on-prepare-tool-call {:id "call-1" :full-name "eca__tool_a" :arguments-text "{}"})
                 (swap! loop-results* conj (on-tools-called [{:id "call-1" :full-name "eca__tool_a" :arguments {}}]))
                 (answer! opts)))
      (is (match? [{:new-messages (m/embeds [{:role "tool_call_output" :content {:id "call-1"}}])}] @loop-results*))
      (is (= [["fix it"]] @requests*) "the user's message isn't sent again")
      (is (some #{"Compaction blocked by module 'acme/compact': not now"} (system-texts))))))

(deftest blocked-compaction-stays-blocked-in-the-turn-test
  (testing "after a blocked compaction, the turn's next requests don't compact again, as before modules"
    (setup-chat!)
    (h/reset-messenger!)
    (past-threshold-model!)
    (with-module! {:chat/before-compact (constantly {:block "not now"})
                   :llm/request-failed (constantly {:retry true})})
    (let [requests* (atom 0)]
      (prompt! "fix it"
               (fn [{:keys [on-usage-updated on-prepare-tool-call on-tools-called on-error] :as opts}]
                 (let [n (swap! requests* inc)
                       call-id (str "call-" n)]
                   (on-usage-updated {:input-tokens 900 :output-tokens 0})
                   (on-prepare-tool-call {:id call-id :full-name "eca__tool_a" :arguments-text "{}"})
                   (on-tools-called [{:id call-id :full-name "eca__tool_a" :arguments {}}])
                   (if (= 1 n)
                     ;; the tool loop's next request fails: the module sends it again, a new request
                     (on-error {:status 400 :message "Bad request"})
                     (answer! opts)))))
      (is (= 2 @requests*))
      (is (= 1 (count (filter #(= :chat/before-compact (first %)) @events*))))
      (is (= ["Compaction blocked by module 'acme/compact': not now"]
             (filter #(string/starts-with? % "Compaction blocked") (system-texts)))))))

(deftest compaction-requests-are-not-saved-test
  (testing "a pending request is for the running session only"
    (is (= {:id chat-id :messages []}
           (#'db.chats/normalize-chat-for-write chat-id {:messages []
                                                         :compaction-request {:module :acme/compact :trigger :auto}
                                                         :compaction-blocked-prompt-id (random-uuid)})))))
