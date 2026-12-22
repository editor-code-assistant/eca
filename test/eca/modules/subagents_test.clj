(ns eca.modules.subagents-test
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.config :as config]
   [eca.features.chat :as f.chat]
   [eca.features.chat.ops :as f.chat.ops]
   [eca.features.chat.replay :as f.chat.replay]
   [eca.features.chat.tool-calls :as f.chat.tool-calls]
   [eca.features.commands :as f.commands]
   [eca.features.tools :as f.tools]
   [eca.features.tools.util :as tools.util]
   [eca.llm-api :as llm-api]
   [eca.modules.approval :as m.approval]
   [eca.modules.hooks :as m.hooks]
   [eca.modules.subagents :as m.subagents]
   [eca.test-helper :as h]
   [matcher-combinators.test :refer [match?]]))

(h/reset-components-before-test)

(def ^:private test-config
  {:agent {"explorer" {:mode "subagent"
                       :description "Explores codebases"
                       :maxSteps 5
                       :systemPrompt "You are an explorer."}
           "general" {:mode "subagent"
                      :description "General purpose agent"}
           "variant-worker" {:mode "subagent"
                             :description "Worker with a configured variant"
                             :variant "high"}
           "code" {:mode "primary"
                   :description "Code agent"}
           "swiss-knife" {:mode ["primary" "subagent"]
                          :description "Works as primary or subagent"}
           "duel-worker" {:mode "subagent"
                          :description "Private duel worker"
                          :spawnableBy "duel"}
           "duel-reviewer" {:mode "subagent"
                            :description "Private duel reviewer"
                            :spawnableBy ["duel" "another-orchestrator"]}}
   :variantsByModel {".*sonnet[-._]4[-._]6|opus[-._]4[-._][56]"
                     {:variants {"low" {:thinking {:type "adaptive"}}
                                 "medium" {:thinking {:type "adaptive"}}
                                 "high" {:thinking {:type "adaptive"}}
                                 "max" {:thinking {:type "adaptive"}}}}
                     ".*gpt[-._]5"
                     {:variants {"none" {:reasoning {:effort "none"}}
                                 "low" {:reasoning {:effort "low"}}
                                 "medium" {:reasoning {:effort "medium"}}
                                 "high" {:reasoning {:effort "high"}}}}}})

(def ^:private test-db
  {:models {"anthropic/claude-sonnet-4-6" {}
            "anthropic/claude-opus-4-6" {}
            "openai/gpt-4.1" {}}})

(defn ^:private spawn-handler []
  (get-in (m.subagents/definitions test-config test-db) ["spawn_agent" :handler]))

(defn ^:private spawn-summary [args]
  ((get-in (m.subagents/definitions test-config test-db) ["spawn_agent" :summary-fn]) {:args args}))

(defn ^:private spawn-description [parent-agent-name]
  (get-in (m.subagents/definitions test-config test-db parent-agent-name)
          ["spawn_agent" :description]))

(defn ^:private stub-requiring-resolve
  [db* subagent-chat-id chat-prompt-called*]
  (fn [sym]
    (case sym
      eca.features.chat/prompt
      (fn [params _db* _messenger _config _metrics]
        (deliver chat-prompt-called* params)
        (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
        (swap! db* assoc-in [:chats subagent-chat-id :messages]
               [{:role "assistant"
                 :content [{:type :text :text "Done."}]}]))
      (clojure.lang.RT/var (namespace sym) (name sym)))))

(deftest spawn-agent-parent-visibility-test
  (testing "unrestricted subagents are visible to every primary agent and without a parent"
    (doseq [parent-agent-name [nil "code" "duel"]]
      (let [description (spawn-description parent-agent-name)]
        (is (string/includes? description "explorer: Explores codebases"))
        (is (string/includes? description "general: General purpose agent")))))

  (testing "restricted subagents are visible only to allowed parents"
    (is (string/includes? (spawn-description "duel") "duel-worker: Private duel worker"))
    (is (string/includes? (spawn-description "duel") "duel-reviewer: Private duel reviewer"))
    (is (string/includes? (spawn-description "another-orchestrator") "duel-reviewer: Private duel reviewer"))
    (is (not (string/includes? (spawn-description "another-orchestrator") "duel-worker")))
    (is (not (string/includes? (spawn-description "code") "duel-worker")))
    (is (not (string/includes? (spawn-description nil) "duel-worker"))))

  (testing "native tool generation propagates the current primary agent"
    (let [duel-description (->> (#'f.tools/native-tools "chat-1" "duel" test-db test-config)
                                (filter #(= "spawn_agent" (:name %)))
                                first
                                :description)
          code-description (->> (#'f.tools/native-tools "chat-1" "code" test-db test-config)
                                (filter #(= "spawn_agent" (:name %)))
                                first
                                :description)]
      (is (string/includes? duel-description "duel-worker"))
      (is (not (string/includes? code-description "duel-worker"))))))

(deftest spawn-agent-activity-summary-test
  (testing "normal activity label is unchanged"
    (is (= "explorer: searching files"
           (spawn-summary {"agent" "explorer" "activity" "searching files"}))))

  (testing "whitespace and newlines are collapsed"
    (is (= "explorer: searching files"
           (spawn-summary {"agent" "explorer" "activity" "  searching\n\t files  "}))))

  (testing "long activity label is truncated"
    (let [long-label (apply str (repeat 80 "a"))]
      (is (= (str "explorer: " (apply str (repeat 40 "a")) "...")
             (spawn-summary {"agent" "explorer" "activity" long-label})))))

  (testing "blank activity omits summary suffix"
    (is (= "explorer"
           (spawn-summary {"agent" "explorer" "activity" "  \n  "})))
    (is (= "explorer"
           (spawn-summary {"agent" "explorer"})))))

(deftest spawn-agent-normalize-arguments-test
  (is (= {"agent" "explorer" "task" "find" "activity" "searching files"}
         (m.subagents/normalize-arguments {"agent" "explorer"
                                           "task" "find"
                                           "activity" " searching\nfiles "})))
  (is (= {"agent" "explorer" "task" "find"}
         (m.subagents/normalize-arguments {"agent" "explorer"
                                           "task" "find"
                                           "activity" ""})))
  (is (= {"agent" "explorer" "task" "find"}
         (m.subagents/normalize-arguments {"agent" "explorer"
                                           "task" "find"
                                           "activity" ["not" "string"]})))
  (is (= {"agent" "explorer" "task" "find" "activity" "searching files"}
         (m.subagents/normalize-arguments
          (m.subagents/normalize-arguments {"agent" "explorer"
                                            "task" "find"
                                            "activity" " searching\nfiles "})))))

(deftest spawn-agent-not-found-test
  (testing "throws when agent is not found"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1"}}})
          result (try
                   ((spawn-handler)
                    {"agent" "nonexistent" "task" "do stuff" "activity" "working"}
                    {:db* db*
                     :config test-config
                     :messenger (h/messenger)
                     :metrics (h/metrics)
                     :chat-id "chat-1"
                     :tool-call-id "tc-1"
                     :call-state-fn (constantly {:status :executing})})
                   (catch Exception e
                     {:error true :ex-data (ex-data e) :message (ex-message e)}))]
      (is (match? {:error true
                   :message #"not found"}
                  result))
      (is (match? {:agent-name "nonexistent"}
                  (:ex-data result))))))

(deftest spawn-agent-parent-authorization-test
  (testing "an allowed parent can spawn a restricted subagent"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-private"
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Private work complete."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "duel-worker" "task" "implement"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :agent "duel"
                       :chat-id "chat-1"
                       :tool-call-id "tc-private"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false
                       :contents [{:text #"Private work complete"}]}
                      result))
          (is (= "duel-worker" (:agent @chat-prompt-called*)))))))

  (testing "an unauthorized parent cannot spawn a restricted subagent or discover it in the error"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          result (try
                   ((spawn-handler)
                    {"agent" "duel-worker" "task" "implement"}
                    {:db* db*
                     :config test-config
                     :messenger (h/messenger)
                     :metrics (h/metrics)
                     :agent "code"
                     :chat-id "chat-1"
                     :tool-call-id "tc-denied"
                     :call-state-fn (constantly {:status :executing})})
                   (catch Exception e
                     {:message (ex-message e)
                      :data (ex-data e)}))]
      (is (string/includes? (:message result) "not found or not available"))
      (is (not (string/includes? (:message result) "duel-worker")))
      (is (not (string/includes? (:message result) "Private duel worker")))
      (is (not (some #{"duel-worker"} (:available (:data result)))))
      (is (nil? (get-in @db* [:chats "subagent-tc-denied"])))))

  (testing "a missing parent cannot spawn a restricted subagent"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          result (try
                   ((spawn-handler)
                    {"agent" "duel-worker" "task" "implement"}
                    {:db* db*
                     :config test-config
                     :messenger (h/messenger)
                     :metrics (h/metrics)
                     :chat-id "chat-1"
                     :tool-call-id "tc-no-parent"
                     :call-state-fn (constantly {:status :executing})})
                   (catch Exception e
                     {:message (ex-message e)
                      :data (ex-data e)}))]
      (is (string/includes? (:message result) "not found or not available"))
      (is (not (some #{"duel-worker"} (:available (:data result)))))
      (is (nil? (get-in @db* [:chats "subagent-tc-no-parent"]))))))

(deftest spawn-agent-nesting-prevention-test
  (testing "throws when subagent tries to spawn another subagent"
    (let [db* (atom {:chats {"sub-chat" {:id "sub-chat"
                                         :subagent {:name "explorer"}}}})
          result (try
                   ((spawn-handler)
                    {"agent" "general" "task" "do stuff" "activity" "working"}
                    {:db* db*
                     :config test-config
                     :messenger (h/messenger)
                     :metrics (h/metrics)
                     :chat-id "sub-chat"
                     :tool-call-id "tc-1"
                     :call-state-fn (constantly {:status :executing})})
                   (catch Exception e
                     {:error true :message (ex-message e)}))]
      (is (match? {:error true
                   :message #"nesting not allowed"}
                  result)))))

(deftest spawn-agent-completion-test
  (testing "returns summary when subagent completes successfully"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-1"
          chat-prompt-called* (promise)]
      (with-redefs [;; Mock chat/prompt to simulate subagent running and completing
                    requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          ;; Simulate the subagent completing with a response
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Found 3 files matching the pattern."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "find files" "activity" "exploring"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false
                       :contents [{:type :text
                                   :text #"Found 3 files"}]}
                      result))
          (testing "passes correct params to chat/prompt"
            (is (match? {:chat-id subagent-chat-id
                         :agent "explorer"
                         :model "test/model"}
                        @chat-prompt-called*)))
          (testing "preserves subagent chat for resume replay"
            (is (some? (get-in @db* [:chats subagent-chat-id])))))))))

(deftest spawn-agent-provider-error-test
  (testing "returns a failed tool result with provider error and partial output"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-error"]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [_params _db* _messenger _config _metrics]
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :prompt-error]
                                 {:message "Our servers are currently overloaded. Please try again later."
                                  :error-type :overloaded
                                  :request-id "req_overloaded"})
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Partial findings"}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "find files" "activity" "exploring"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-error"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error true
                       :contents [{:type :text
                                   :text #"(?s)Failed.*servers are currently overloaded.*Error type: overloaded.*Request ID: req_overloaded.*Partial result.*Partial findings"}]}
                      result))))))

  (testing "rate-limited error includes reset time and retry guidance"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-rate-limited"]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [_params _db* _messenger _config _metrics]
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :prompt-error]
                                 {:message "Anthropic rate_limit_error: This request would exceed your rate limit"
                                  :error-type :rate-limited
                                  :status 429
                                  :code "rate_limit_error"
                                  :rate-limit-resets-at 1756204800000}))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "find files"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-rate-limited"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error true
                       :contents [{:type :text
                                   :text #"(?s)Failed.*rate limit.*Error type: rate-limited.*Status: 429.*Code: rate_limit_error.*Rate limit resets at: 2025-08-26T10:40:00Z.*transient provider error\. Continue this agent with the returned `chat_id`"}]}
                      result))))))

  (testing "non-retryable error advises against retrying the same way"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-auth"]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [_params _db* _messenger _config _metrics]
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :prompt-error]
                                 {:message "Invalid API key"
                                  :error-type :auth
                                  :status 401}))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "find files"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-auth"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error true
                       :contents [{:type :text
                                   :text #"(?s)Failed.*Invalid API key.*Error type: auth.*Status: 401.*unlikely to help"}]}
                      result))))))

  (testing "an error status without structured details still returns failure"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-error-status"]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [_params _db* _messenger _config _metrics]
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :error))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "general" "task" "investigate"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-error-status"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error true
                       :contents [{:text #"sub-agent prompt failed"}]}
                      result)))))))

(deftest spawn-agent-trust-propagation-test
  ;; Trust toggled on the parent while its subagent runs applies to the
  ;; subagent's next tool call, whatever the parent's trust was at spawn (#504).
  ;; Drives the subagent's real chat/prompt up to its tool call approval.
  (doseq [[spawn-trust toggled-trust] [[nil true] [false true] [true false]]]
    (testing (format "parent trust %s at spawn, toggled to %s while the subagent runs"
                     (pr-str spawn-trust) toggled-trust)
      (h/reset-components!)
      (h/config! {:env "test" :agent {"explorer" {:mode "subagent" :description "Explorer"}}})
      (swap! (h/db*) assoc-in [:chats "parent"]
             (cond-> {:id "parent" :model "openai/gpt-5.2"}
               (some? spawn-trust) (assoc :trust spawn-trust)))
      (let [approval-opts* (promise)]
        (with-redefs [m.subagents/poll-interval-ms 10
                      llm-api/sync-prompt! (constantly nil)
                      config/await-plugins-resolved! (constantly true)
                      f.tools/all-tools (constantly [{:name "lookup" :full-name "eca__lookup"
                                                      :server {:name "eca"} :origin :native}])
                      m.approval/approval (fn
                                         ;; Filtering out denied skills, not a tool call.
                                         ([_ _ _ _ _ _] :allow)
                                         ([_ _ _ _ _ _ opts]
                                          (deliver approval-opts* opts)
                                          :allow))
                      f.tools/call-tool! (constantly {:contents [{:type :text :text "looked up"}]})
                      llm-api/sync-or-async-prompt!
                      (fn [{:keys [on-first-response-received on-message-received
                                   on-prepare-tool-call on-tools-called]}]
                        (on-first-response-received {:type :text :text "start"})
                        (f.chat.ops/update-chat {:chat-id "parent" :trust toggled-trust}
                                            (h/db*) (h/messenger) (h/metrics))
                        (on-prepare-tool-call {:id "lookup" :full-name "eca__lookup" :arguments-text "{}"})
                        (on-tools-called [{:id "lookup" :full-name "eca__lookup" :arguments {}}])
                        (on-message-received {:type :text :text "done"})
                        (on-message-received {:type :finish}))]
          (let [result ((spawn-handler)
                        {"agent" "explorer" "task" "find"}
                        {:db* (h/db*) :config (h/config) :messenger (h/messenger) :metrics (h/metrics)
                         :chat-id "parent" :tool-call-id "trust"
                         ;; The parent's trust at spawn, as `f.tools/call-tool!` passes it.
                         :trust spawn-trust
                         :call-state-fn (constantly {:status :executing})})]
            (is (false? (:error result)))
            (is (match? {:chat-id "subagent-trust" :trust toggled-trust}
                        (deref approval-opts* 1000 ::not-called)))))))))

(deftest spawn-agent-usage-counts-for-parent-turn-test
  ;; Drives the subagent's real chat/prompt, whose request reports usage.
  (h/reset-components!)
  (h/config! {:env "test" :agent {"explorer" {:mode "subagent" :description "Explorer"}}})
  (swap! (h/db*) assoc-in [:chats "parent"] {:id "parent" :model "openai/gpt-5.2"
                                             :turn-usage {:input-tokens 1000 :output-tokens 100 :cost 0}})
  (with-redefs [m.subagents/poll-interval-ms 10
                llm-api/sync-prompt! (constantly nil)
                config/await-plugins-resolved! (constantly true)
                f.tools/all-tools (constantly [])
                llm-api/sync-or-async-prompt!
                (fn [{:keys [on-first-response-received on-message-received on-usage-updated]}]
                  (on-first-response-received {:type :text :text "found"})
                  (on-message-received {:type :text :text "found"})
                  (on-usage-updated {:input-tokens 300 :output-tokens 40})
                  (on-message-received {:type :finish}))]
    (let [result ((spawn-handler)
                  {"agent" "explorer" "task" "find"}
                  {:db* (h/db*) :config (h/config) :messenger (h/messenger) :metrics (h/metrics)
                   :chat-id "parent" :tool-call-id "usage"
                   :call-state-fn (constantly {:status :executing})})]
      (is (false? (:error result)))
      (is (match? {:input-tokens 1300 :output-tokens 140}
                  (get-in @(h/db*) [:chats "parent" :turn-usage]))
          "the parent's running turn counts its subagent's requests")
      (is (match? [{:chat-id "subagent-usage"
                    :parent-chat-id "parent"
                    :content {:type :turnUsage :model "openai/gpt-5.2" :input-tokens 300 :output-tokens 40}}]
                  (filterv #(= :turnUsage (get-in % [:content :type]))
                           (:chat-content-received (h/messages))))
          "the subagent's own turn tells its usage"))))

(defn ^:private assistant-msg [text]
  {:role "assistant" :content [{:type :text :text text}]})

(def ^:private timeout-test-config
  (assoc-in test-config [:agent "slow"] {:mode "subagent"
                                         :description "Slow agent"
                                         :timeoutSeconds 1}))

(deftest spawn-agent-max-steps-reached-test
  (testing "asks for a final summary and returns it as halted result when subagent reaches max steps"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-1"
          prompts* (atom [])]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (swap! prompts* conj params)
                          (if (= 1 (count @prompts*))
                            (swap! db* update-in [:chats subagent-chat-id] assoc
                                   :status :idle
                                   :max-steps-reached? true
                                   :messages [(assistant-msg "Partial results so far.")])
                            (swap! db* update-in [:chats subagent-chat-id]
                                   #(-> %
                                        (assoc :status :idle)
                                        (update :messages conj (assistant-msg "Final report: found 3 files."))))))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "find files" "activity" "exploring"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error true
                       :contents [{:type :text
                                   :text #"(?s)Halted.*maximum number of steps \(5\).*Final report: found 3 files\."}]}
                      result))
          (testing "summary turn reuses the subagent prompt params and forbids tools"
            (is (= 2 (count @prompts*)))
            (is (match? {:chat-id subagent-chat-id
                         :agent "explorer"
                         :message #"(?s)maximum number of steps \(5\).*Without calling any tools"}
                        (second @prompts*)))
            (is (true? (get-in @db* [:chats subagent-chat-id :summary-requested?])))))))))

(deftest spawn-agent-timeout-test
  (testing "stops the subagent at its timeout and returns its final summary"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-1"
          prompts* (atom [])
          stops* (atom 0)]
      (with-redefs [m.subagents/poll-interval-ms 10
                    requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (swap! prompts* conj params)
                          (if (= 1 (count @prompts*))
                            (swap! db* update-in [:chats subagent-chat-id] assoc
                                   :status :running
                                   :messages [(assistant-msg "Let me check the next file.")])
                            (swap! db* update-in [:chats subagent-chat-id]
                                   #(-> %
                                        (assoc :status :idle)
                                        (update :messages conj (assistant-msg "Found the bug in foo.clj."))))))
                        eca.features.chat/prompt-stop
                        (fn [_params _db* _messenger _config _metrics _opts]
                          (swap! stops* inc)
                          ;; The stopped turn unwinds and settles as idle.
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "slow" "task" "review" "activity" "reviewing"}
                      {:db* db*
                       :config timeout-test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error true
                       :contents [{:type :text
                                   :text #"(?s)Timed out.*timeout \(1s\).*Found the bug in foo\.clj\."}]}
                      result))
          (is (= 1 @stops*))
          (is (match? {:chat-id subagent-chat-id
                       :agent "slow"
                       :message #"(?s)time limit of 1 seconds.*Without calling any tools"}
                      (second @prompts*)))
          (is (true? (get-in @db* [:chats subagent-chat-id :summary-requested?]))))))))

(deftest spawn-agent-timeout-summary-not-finished-test
  (testing "stops a summary turn that runs too long and falls back to the last output"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-1"
          prompts* (atom [])
          stops* (atom 0)]
      (with-redefs [m.subagents/poll-interval-ms 10
                    m.subagents/summary-turn-timeout-ms 50
                    requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (swap! prompts* conj params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :running)
                          (when (= 1 (count @prompts*))
                            (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                   [(assistant-msg "Let me check the next file.")])))
                        eca.features.chat/prompt-stop
                        (fn [_params _db* _messenger _config _metrics _opts]
                          (swap! stops* inc)
                          ;; The stopped turn unwinds and settles as idle.
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "slow" "task" "review" "activity" "reviewing"}
                      {:db* db*
                       :config timeout-test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error true
                       :contents [{:type :text
                                   :text #"(?s)Timed out.*Let me check the next file\."}]}
                      result))
          (is (= 2 (count @prompts*)))
          (is (= 2 @stops*)))))))

(defn ^:private spawn-context [db* & {:as overrides}]
  (merge {:db* db* :config test-config :messenger (h/messenger) :metrics (h/metrics)
          :chat-id "parent" :tool-call-id "tc-1"
          :call-state-fn (constantly {:status :executing})}
         overrides))

(defn ^:private result-text [result]
  (tools.util/contents->text (:contents result)))

(deftest spawn-agent-timeout-summary-waits-for-settle-test
  (let [db* (atom {:chats {"parent" {:model "test/model"}}})
        id "subagent-tc-1"
        context (spawn-context db* :config timeout-test-config)
        running! (fn [& _] (swap! db* update-in [:chats id] assoc :status :running :messages [(assistant-msg "Working.")]))]
    (testing "the summary turn starts only after the stopped turn has unwound"
      (let [status-at-summary* (promise)]
        (with-redefs [m.subagents/poll-interval-ms 10
                      f.chat/prompt (fn [{:keys [message]} & _]
                                      (if (string/includes? message "Without calling any tools")
                                        (do (deliver status-at-summary* (get-in @db* [:chats id :status]))
                                            (swap! db* update-in [:chats id]
                                                   #(-> % (assoc :status :idle)
                                                        (update :messages conj (assistant-msg "Final report.")))))
                                        (running!)))
                      f.chat/prompt-stop (fn [& _]
                                           (swap! db* assoc-in [:chats id :status] :stopping)
                                           (future (Thread/sleep 100)
                                                   (swap! db* assoc-in [:chats id :status] :idle)))]
          (let [result ((spawn-handler) {"agent" "slow" "task" "review"} context)]
            (is (= :idle (deref status-at-summary* 0 ::not-called)))
            (is (re-find #"(?s)Timed out.*Final report\." (result-text result)))))))

    (testing "the summary turn is skipped when the stopped turn does not unwind in time"
      (reset! db* {:chats {"parent" {:model "test/model"}}})
      (let [prompts* (atom 0)]
        (with-redefs [m.subagents/poll-interval-ms 10
                      m.subagents/summary-turn-timeout-ms 50
                      f.chat/prompt (fn [& args] (swap! prompts* inc) (apply running! args))
                      f.chat/prompt-stop (fn [& _] (swap! db* assoc-in [:chats id :status] :stopping))]
          (let [result ((spawn-handler) {"agent" "slow" "task" "review"} context)]
            (is (= 1 @prompts*))
            (is (re-find #"(?s)Timed out.*Working\." (result-text result)))))))))

(deftest spawn-agent-finished-before-timeout-test
  (testing "a turn that finished but is still unwinding at the deadline completes instead of timing out"
    (let [db* (atom {:chats {"parent" {:model "test/model"}}})
          id "subagent-tc-1"
          stops* (atom 0)]
      (with-redefs [m.subagents/poll-interval-ms 10
                    f.chat/prompt (fn [& _]
                                    (swap! db* #(-> %
                                                    (update-in [:chats id] assoc :status :idle :messages [(assistant-msg "Done.")])
                                                    (assoc-in [:managed-chats id :workers] 1)))
                                    (future (Thread/sleep 1300)
                                            (swap! db* assoc-in [:managed-chats id :workers] 0)))
                    f.chat/prompt-stop (fn [& _] (swap! stops* inc))]
        (let [result ((spawn-handler) {"agent" "slow" "task" "review"} (spawn-context db* :config timeout-test-config))]
          (is (zero? @stops*))
          (is (match? {:error false :contents [{:text #"(?s)Result\n\nDone\.$"}]} result)))))))

(deftest spawn-agent-continued-run-texts-are-run-local-test
  (testing "halted, timed out and stopped texts never show an earlier run's answer"
    (let [db* (atom {:chats {"parent" {:model "test/model"}}})
          id "subagent-tc-1"
          mode* (atom :answer)
          run-agent (fn [args tool-call-id parent-status]
                      (result-text ((spawn-handler) args
                                                    (spawn-context db*
                                                                   :config (assoc-in timeout-test-config [:agent "slow" :maxSteps] 3)
                                                                   :tool-call-id tool-call-id
                                                                   :call-state-fn (constantly {:status parent-status})))))]
      (with-redefs [m.subagents/poll-interval-ms 10
                    m.subagents/summary-turn-timeout-ms 50
                    f.chat/prompt (fn [& _]
                                    (case @mode*
                                      :answer (swap! db* update-in [:chats id] assoc
                                                     :status :idle :messages [(assistant-msg "Old answer.")])
                                      :halt (swap! db* update-in [:chats id] assoc :status :idle :max-steps-reached? true)
                                      :hang (swap! db* assoc-in [:chats id :status] :running)))
                    f.chat/prompt-stop (fn [& _] (swap! db* assoc-in [:chats id :status] :idle))]
        (is (string/includes? (run-agent {"agent" "slow" "task" "first"} "tc-1" :executing) "Old answer."))
        (doseq [[mode tool-call-id parent-status expected] [[:halt "tc-2" :executing #"(?s)Halted.*Agent completed without producing output\."]
                                                            [:hang "tc-3" :executing #"(?s)Timed out.*Agent produced no output before timing out\."]
                                                            [:hang "tc-4" :stopping #"was stopped"]]]
          (reset! mode* mode)
          (let [text (run-agent {"agent" "slow" "task" "next" "chat_id" id} tool-call-id parent-status)]
            (is (re-find expected text))
            (is (not (string/includes? text "Old answer.")))))))))

(deftest spawn-agent-parent-stop-test
  (testing "stops subagent when parent chat is stopped"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-1"
          call-state* (atom {:status :executing})]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [_params _db* _messenger _config _metrics]
                          ;; Simulate subagent still running — parent will stop it
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :running)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [(assistant-msg "Checked 2 of 5 files.")])
                          ;; Signal parent stop so the poll loop picks it up
                          (reset! call-state* {:status :stopping}))
                        eca.features.chat/prompt-stop
                        (fn [_params _db* _messenger _config _metrics _opts]
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "explore" "activity" "exploring"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn #(deref call-state*)})]
          (is (match? {:error true
                       :contents [{:type :text :text #"was stopped"}]}
                      result))
          (testing "includes what the subagent produced so far"
            (is (match? {:contents [{:text #"(?s)## Partial result\n\nChecked 2 of 5 files\."}]}
                        result)))
          (testing "preserves subagent chat for resume replay"
            (is (some? (get-in @db* [:chats subagent-chat-id])))))))))

(deftest spawn-agent-setup-cancellation-test
  (doseq [failure [(InterruptedException.) (ex-info "setup cancelled" {})]]
    (let [db* (atom {:chats {"parent" {:model "test/model"}}})
          stopped* (atom false)]
      (with-redefs [f.chat/prompt (fn [& _]
                                   (swap! db* assoc-in [:chats "subagent-setup" :status] :running)
                                   (throw failure))
                    f.chat/prompt-stop (fn [& _] (reset! stopped* true))]
        (is (true? (:error ((spawn-handler) {"agent" "explorer" "task" "work"}
                           {:db* db* :config test-config :chat-id "parent" :tool-call-id "setup"
                            :call-state-fn (constantly {:status (if (instance? InterruptedException failure)
                                                                 :executing :stopping)})}))))
        (is @stopped* "Cancellation during synchronous setup must stop the dispatched child")))))

(deftest spawn-agent-cleanup-on-exception-test
  (testing "preserves subagent state when chat/prompt throws"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}})
          subagent-chat-id "subagent-tc-1"]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [_params _db* _messenger _config _metrics]
                          (throw (ex-info "LLM provider error" {})))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (is (match? {:error true :contents [{:text #"(?s)^Subagent chat_id: subagent-tc-1\n\n.*Failed.*LLM provider error"}]}
                     ((spawn-handler)
                      {"agent" "explorer" "task" "explore" "activity" "exploring"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})))
        (testing "subagent chat is preserved for resume replay"
          (is (some? (get-in @db* [:chats subagent-chat-id]))))))))

(deftest spawn-agent-user-specified-model-test
  (testing "uses user-specified model over agent default and parent model"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/parent-model"}}
                     :models {"anthropic/claude-sonnet-4-6" {}
                              "openai/gpt-4.1" {}}})
          subagent-chat-id "subagent-tc-1"
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Done."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "explore" "activity" "exploring"
                       "model" "anthropic/claude-sonnet-4-6"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false} result))
          (is (= "anthropic/claude-sonnet-4-6" (:model @chat-prompt-called*))))))))

(deftest spawn-agent-invalid-model-test
  (testing "throws when user specifies a model not in available models"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/model"}}
                     :models {"anthropic/claude-sonnet-4-6" {}}})
          result (try
                   ((spawn-handler)
                    {"agent" "explorer" "task" "explore" "activity" "exploring"
                     "model" "nonexistent/model"}
                    {:db* db*
                     :config test-config
                     :messenger (h/messenger)
                     :metrics (h/metrics)
                     :chat-id "chat-1"
                     :tool-call-id "tc-1"
                     :call-state-fn (constantly {:status :executing})})
                   (catch Exception e
                     {:error true :ex-data (ex-data e) :message (ex-message e)}))]
      (is (match? {:error true
                   :message #"not available"}
                  result))
      (is (match? {:model "nonexistent/model"}
                  (:ex-data result))))))

(deftest spawn-agent-user-specified-variant-test
  (testing "passes user-specified variant to chat/prompt"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "anthropic/claude-sonnet-4-6"}}
                     :models {"anthropic/claude-sonnet-4-6" {}}})
          subagent-chat-id "subagent-tc-1"
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Done."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "explore" "activity" "exploring"
                       "variant" "high"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false} result))
          (is (= "high" (:variant @chat-prompt-called*)))))))

  (testing "does not include variant in chat/prompt params when not specified"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "anthropic/claude-sonnet-4-6"}}
                     :models {"anthropic/claude-sonnet-4-6" {}}})
          subagent-chat-id "subagent-tc-1"
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Done."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        ((spawn-handler)
         {"agent" "explorer" "task" "explore" "activity" "exploring"}
         {:db* db*
          :config test-config
          :messenger (h/messenger)
          :metrics (h/metrics)
          :chat-id "chat-1"
          :tool-call-id "tc-1"
          :call-state-fn (constantly {:status :executing})})
        (is (nil? (:variant @chat-prompt-called*)))))))

(deftest spawn-agent-configured-variant-test
  (testing "falls back to the agent's configured variant when the argument is absent"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "anthropic/claude-sonnet-4-6"}}
                     :models {"anthropic/claude-sonnet-4-6" {}}})
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve (stub-requiring-resolve db* "subagent-tc-1" chat-prompt-called*)]
        (let [result ((spawn-handler)
                      {"agent" "variant-worker" "task" "work" "activity" "working"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false} result))
          (is (= "high" (:variant @chat-prompt-called*)))))))

  (testing "user-specified variant wins over the agent's configured variant"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "anthropic/claude-sonnet-4-6"}}
                     :models {"anthropic/claude-sonnet-4-6" {}}})
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve (stub-requiring-resolve db* "subagent-tc-1" chat-prompt-called*)]
        (let [result ((spawn-handler)
                      {"agent" "variant-worker" "task" "work" "activity" "working"
                       "variant" "medium"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false} result))
          (is (= "medium" (:variant @chat-prompt-called*)))))))

  (testing "details-before-invocation includes the agent's configured variant"
    (let [db {:chats {"chat-1" {:id "chat-1" :agent "code"
                                :model "anthropic/claude-sonnet-4-6"}}
              :models {"anthropic/claude-sonnet-4-6" {}}}]
      (is (match? {:type :subagent
                   :model "anthropic/claude-sonnet-4-6"
                   :variant "high"
                   :agent-name "variant-worker"}
                  (#'m.subagents/spawn-agent-details-before
                   {:db db :config test-config :chat-id "chat-1" :tool-call-id "tc-1"}
                   {"agent" "variant-worker" "task" "work"}))))))

(deftest spawn-agent-invalid-variant-test
  (testing "throws when user specifies a variant not valid for the resolved model"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "anthropic/claude-sonnet-4-6"}}
                     :models {"anthropic/claude-sonnet-4-6" {}}})
          result (try
                   ((spawn-handler)
                    {"agent" "explorer" "task" "explore" "activity" "exploring"
                     "variant" "xhigh"}
                    {:db* db*
                     :config test-config
                     :messenger (h/messenger)
                     :metrics (h/metrics)
                     :chat-id "chat-1"
                     :tool-call-id "tc-1"
                     :call-state-fn (constantly {:status :executing})})
                   (catch Exception e
                     {:error true :ex-data (ex-data e) :message (ex-message e)}))]
      (is (match? {:error true
                   :message #"not available for model"}
                  result))
      (is (match? {:variant "xhigh"
                   :model "anthropic/claude-sonnet-4-6"
                   :available ["high" "low" "max" "medium"]}
                  (:ex-data result))))))

(deftest spawn-agent-combined-model-and-variant-test
  (testing "passes both user-specified model and variant to chat/prompt"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "openai/gpt-4.1"}}
                     :models {"anthropic/claude-sonnet-4-6" {}
                              "openai/gpt-4.1" {}}})
          subagent-chat-id "subagent-tc-1"
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Done."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "explore" "activity" "exploring"
                       "model" "anthropic/claude-sonnet-4-6" "variant" "high"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false} result))
          (is (= "anthropic/claude-sonnet-4-6" (:model @chat-prompt-called*)))
          (is (= "high" (:variant @chat-prompt-called*)))))))

  (testing "validates variant against user-specified model, not parent model"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "openai/gpt-4.1"}}
                     :models {"anthropic/claude-sonnet-4-6" {}
                              "openai/gpt-4.1" {}}})
          result (try
                   ((spawn-handler)
                    {"agent" "explorer" "task" "explore" "activity" "exploring"
                     "model" "anthropic/claude-sonnet-4-6" "variant" "xhigh"}
                    {:db* db*
                     :config test-config
                     :messenger (h/messenger)
                     :metrics (h/metrics)
                     :chat-id "chat-1"
                     :tool-call-id "tc-1"
                     :call-state-fn (constantly {:status :executing})})
                   (catch Exception e
                     {:error true :ex-data (ex-data e) :message (ex-message e)}))]
      (is (match? {:error true
                   :message #"not available for model"}
                  result))
      (is (match? {:model "anthropic/claude-sonnet-4-6"}
                  (:ex-data result))))))

(deftest spawn-agent-variant-for-model-without-variants-test
  (testing "variant passes through when model has no configured variants"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "openai/gpt-4.1"}}
                     :models {"openai/gpt-4.1" {}}})
          subagent-chat-id "subagent-tc-1"
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Done."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "explore" "activity" "exploring"
                       "variant" "high"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false} result))
          (is (= "high" (:variant @chat-prompt-called*))))))))

(deftest spawn-agent-model-accepted-when-models-db-empty-test
  (testing "user-specified model is accepted when models db is empty"
    (let [db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/parent"}}
                     :models {}})
          subagent-chat-id "subagent-tc-1"
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Done."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((spawn-handler)
                      {"agent" "explorer" "task" "explore" "activity" "exploring"
                       "model" "some/new-model"}
                      {:db* db*
                       :config test-config
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false} result))
          (is (= "some/new-model" (:model @chat-prompt-called*))))))))

(deftest spawn-agent-agent-default-model-priority-test
  (testing "user-specified model takes precedence over agent defaultModel"
    (let [config-with-default (assoc-in test-config [:agent "explorer" :defaultModel] "anthropic/claude-opus-4-6")
          db* (atom {:chats {"chat-1" {:id "chat-1" :model "test/parent"}}
                     :models {"anthropic/claude-sonnet-4-6" {}
                              "anthropic/claude-opus-4-6" {}}})
          subagent-chat-id "subagent-tc-1"
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Done."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((get-in (m.subagents/definitions config-with-default test-db) ["spawn_agent" :handler])
                      {"agent" "explorer" "task" "explore" "activity" "exploring"
                       "model" "anthropic/claude-sonnet-4-6"}
                      {:db* db*
                       :config config-with-default
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false} result))
          (is (= "anthropic/claude-sonnet-4-6" (:model @chat-prompt-called*))
              "user-specified model should win over agent defaultModel"))))))

(deftest spawn-agent-defaultmodel-alias-test
  (testing "agent defaultModel bare alias resolves against the parent chat's provider"
    (let [config-with-alias (assoc-in test-config [:agent "explorer" :defaultModel] "explorer-small")
          db* (atom {:chats {"chat-1" {:id "chat-1" :model "company-litellm/big"}}
                     :models {"company-litellm/big" {}
                              "company-litellm/explorer-small" {}
                              "github-copilot/explorer-small" {}}})
          subagent-chat-id "subagent-tc-1"
          chat-prompt-called* (promise)]
      (with-redefs [requiring-resolve
                    (fn [sym]
                      (case sym
                        eca.features.chat/prompt
                        (fn [params _db* _messenger _config _metrics]
                          (deliver chat-prompt-called* params)
                          (swap! db* assoc-in [:chats subagent-chat-id :status] :idle)
                          (swap! db* assoc-in [:chats subagent-chat-id :messages]
                                 [{:role "assistant"
                                   :content [{:type :text :text "Done."}]}]))
                        (clojure.lang.RT/var (namespace sym) (name sym))))]
        (let [result ((get-in (m.subagents/definitions config-with-alias test-db) ["spawn_agent" :handler])
                      {"agent" "explorer" "task" "explore" "activity" "exploring"}
                      {:db* db*
                       :config config-with-alias
                       :messenger (h/messenger)
                       :metrics (h/metrics)
                       :chat-id "chat-1"
                       :tool-call-id "tc-1"
                       :call-state-fn (constantly {:status :executing})})]
          (is (match? {:error false} result))
          (is (= "company-litellm/explorer-small" (:model @chat-prompt-called*))
              "bare alias should resolve to the parent provider's model"))))))

(deftest extract-final-assistant-text-test
  (testing "extracts text from last assistant message"
    (is (= "Hello world"
           (#'m.subagents/extract-final-assistant-text
            [{:role "user" :content [{:type :text :text "Hi"}]}
             {:role "assistant" :content [{:type :text :text "Hello world"}]}]))))

  (testing "uses last assistant message when multiple exist"
    (is (= "Final answer"
           (#'m.subagents/extract-final-assistant-text
            [{:role "assistant" :content [{:type :text :text "First response"}]}
             {:role "user" :content [{:type :text :text "More?"}]}
             {:role "assistant" :content [{:type :text :text "Final answer"}]}]))))

  (testing "joins the text of the last response, split around its thoughts and searches"
    (is (= "Let me check.\nFound it.\nDone."
           (#'m.subagents/extract-final-assistant-text
            [{:role "user" :content [{:type :text :text "Find it"}]}
             {:role "assistant" :content [{:type :text :text "Reading."}]}
             {:role "tool_call" :content {:id "call-1"}}
             {:role "tool_call_output" :content {:id "call-1"}}
             {:role "assistant" :content [{:type :text :text "Let me check."}]}
             {:role "reason" :content {:id "r1" :text "Hmm."}}
             {:role "assistant" :content [{:type :text :text "Found it."}]}
             {:role "server_tool_use" :content {:id "ws"}}
             {:role "server_tool_result" :content {:tool-use-id "ws"}}
             {:role "assistant" :content [{:type :text :text "Done."}]}]))))

  (testing "uses the last assistant message when the last response has no text"
    (is (= "Reading."
           (#'m.subagents/extract-final-assistant-text
            [{:role "assistant" :content [{:type :text :text "Reading."}]}
             {:role "tool_call" :content {:id "call-1"}}
             {:role "tool_call_output" :content {:id "call-1"}}]))))

  (testing "joins multiple text blocks with newline"
    (is (= "Part 1\nPart 2"
           (#'m.subagents/extract-final-assistant-text
            [{:role "assistant" :content [{:type :text :text "Part 1"}
                                          {:type :text :text "Part 2"}]}]))))

  (testing "ignores non-text content types"
    (is (= "Text only"
           (#'m.subagents/extract-final-assistant-text
            [{:role "assistant" :content [{:type :tool-use :text "ignored"}
                                          {:type :text :text "Text only"}]}]))))

  (testing "returns nil when no assistant messages"
    (is (nil? (#'m.subagents/extract-final-assistant-text
               [{:role "user" :content [{:type :text :text "Hi"}]}])))))

(deftest definitions-test
  (testing "spawn_agent tool definition has correct structure"
    (let [defs (m.subagents/definitions test-config test-db)
          tool (get defs "spawn_agent")]
      (is (some? tool))
      (is (string? (:description tool)))
      (is (match? {:type "object"
                   :properties {"agent" {:type "string"}
                                "task" {:type "string"}
                                "activity" {:type "string"}
                                "chat_id" {:type "string"}
                                "model" {:type "string"}
                                "variant" {:type "string"}}
                   :required ["agent" "task"]}
                  (:parameters tool)))
      (is (= ["agent" "task" "activity" "chat_id" "model" "variant"]
             (vec (keys (get-in tool [:parameters :properties])))))))

  (testing "model and variant enums are absent when no models in db"
    (let [defs (m.subagents/definitions test-config {})
          props (get-in defs ["spawn_agent" :parameters :properties])]
      (is (= "string" (:type (get props "model"))))
      (is (nil? (:enum (get props "model"))))
      (is (= "string" (:type (get props "variant"))))
      (is (nil? (:enum (get props "variant"))))))

  (testing "gracefully handles nil db"
    (let [defs (m.subagents/definitions test-config nil)
          props (get-in defs ["spawn_agent" :parameters :properties])]
      (is (some? (get props "model")))
      (is (nil? (:enum (get props "model"))))
      (is (nil? (:enum (get props "variant"))))))

  (testing "description includes available subagents"
    (let [desc (:description (get (m.subagents/definitions test-config test-db) "spawn_agent"))]
      (is (re-find #"- explorer:" desc))
      (is (re-find #"- general:" desc))
      (is (re-find #"- swiss-knife:" desc)
          "agents whose :mode list includes subagent should appear in subagent list")
      (is (not (re-find #"- code:" desc))
          "primary-only agents should not appear in subagent list")))

  (testing "description-suffix holds only the available subagents catalog"
    (let [{:keys [description description-suffix]} (get (m.subagents/definitions test-config test-db) "spawn_agent")]
      (is (string/starts-with? description-suffix "\n\nAvailable agents:\n"))
      (is (string/includes? description-suffix "- explorer: Explores codebases"))
      (is (string/ends-with? description description-suffix))))

  (testing "no agents catalog without available subagents"
    (let [{:keys [description description-suffix]} (get (m.subagents/definitions {:agent {"code" {:mode "primary"}}} test-db)
                                                         "spawn_agent")]
      (is (nil? description-suffix))
      (is (not (string/includes? description "Available agents:")))))

  (testing "summary-fn formats agent name with activity"
    (let [summary-fn (:summary-fn (get (m.subagents/definitions test-config test-db) "spawn_agent"))]
      (is (= "explorer: searching files"
             (summary-fn {:args {"agent" "explorer" "activity" "searching files"}})))
      (is (= "Spawning agent"
             (summary-fn {:args {}}))))))

(deftest resume-admission-and-run-isolation-test
  (let [db* (atom {:chats {"parent" {:model "openai/gpt-4.1"}}})
        context {:db* db* :config test-config :messenger (h/messenger) :metrics (h/metrics)
                 :chat-id "parent" :tool-call-id "isolation" :trust true
                 :call-state-fn (constantly {:status :executing})}
        handler (spawn-handler)
        args {"agent" "explorer" "task" "next" "chat_id" "subagent-isolation"}]
    (with-redefs [f.chat/prompt (fn [{:keys [chat-id]} & _]
                                 (swap! db* update-in [:chats chat-id]
                                        #(assoc % :status :idle :current-step 5 :max-steps-reached? true
                                                :messages [{:role "assistant" :content [{:type :text :text "old answer"}]}])))]
      (handler {"agent" "explorer" "task" "first" "variant" "high"} context))
    (let [baseline @db*]
      (with-redefs [f.chat/prompt (fn [& _] (is false "Rejected resume must not prompt"))]
        (doseq [selector ["" "  " 42 [] "missing" "parent"]]
          (is (thrown? clojure.lang.ExceptionInfo
                       (handler (assoc args "chat_id" selector) context)))
          (is (= baseline @db*))))
      (doseq [[label change changed-args changed-context linked?]
              [["foreign parent" identity args (assoc context :chat-id "foreign") false]
               ["different agent" identity (assoc args "agent" "general") context false]
               ["authorization" identity args (assoc-in context [:config :agent "explorer" :spawnableBy] "other") false]
               ["tool future" #(assoc-in % [:chats "subagent-isolation" :tool-calls "old" :future] (delay nil)) args context true]
               ["tool resources" #(assoc-in % [:chats "subagent-isolation" :tool-calls "old" :resources] {:process :remaining}) args context true]
               ["outstanding worker" #(assoc-in % [:managed-chats "subagent-isolation" :workers] 1) args context true]
               ["running" #(assoc-in % [:chats "subagent-isolation" :status] :running) args context true]
               ["stopping" #(assoc-in % [:chats "subagent-isolation" :status] :stopping) args context true]]]
        (testing label
          (reset! db* (change baseline))
          (let [before @db*]
            (with-redefs [f.chat/prompt (fn [& _] (is false "Rejected resume must not prompt"))]
              ;; An agent the parent may not spawn is rejected before the chat_id is looked at.
              (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                    #"Agent not found|(?s)'subagent-isolation' cannot be continued.*Omit chat_id to spawn a new subagent"
                                    (handler changed-args changed-context)))
              (is (= before @db*))))
          (testing "tool-call details link only a child of this parent, never disclosing another's settings"
            (let [details (#'m.subagents/spawn-agent-details-before
                           {:db @db* :config (:config changed-context)
                            :chat-id (:chat-id changed-context) :tool-call-id "x"}
                           changed-args)]
              (if linked?
                (is (= "subagent-isolation" (:subagent-chat-id details)))
                (is (match? {:subagent-chat-id nil :model nil} details)))))))
      (reset! db* baseline)
      (testing "settled interruption resets its outcome and ignores a rejected tool call"
        (swap! db* assoc-in [:managed-chats "subagent-isolation" :interrupted?] true)
        (swap! db* assoc-in [:chats "subagent-isolation" :tool-calls "rejected"]
               {:status :rejected})
        (with-redefs [f.chat/prompt (fn [params & _]
                                     (is (= "high" (:variant params)))
                                     (swap! db* assoc-in [:chats "subagent-isolation" :status] :idle))]
          (let [result (handler args (assoc context :tool-call-id "empty"))]
            (is (false? (:error result)))
            (is (string/ends-with? (get-in result [:contents 0 :text])
                                   "Agent completed without producing output."))
            (is (not (string/includes? (tools.util/contents->text (:contents result)) "old answer"))))))
      (testing "immediate prompt errors finish without polling and allow settled reuse"
        (with-redefs [f.chat/prompt (constantly {:status :error})]
          (let [run (future (handler args (assoc context :tool-call-id "error")))]
            (try
              (is (match? {:error true :contents [{:text #"(?s)^Subagent chat_id: subagent-isolation\n\n.*Failed.*setup failed"}]}
                          (deref run 5000 ::timeout)))
              (is (true? (:error (handler args context))))
              (finally (when-not (realized? run) (future-cancel run)))))))
      (testing "a run that was only interrupted says so instead of a generic failure"
        (reset! db* baseline)
        (with-redefs [f.chat/prompt (fn [& _]
                                     (swap! db* #(-> %
                                                     (assoc-in [:chats "subagent-isolation" :status] :idle)
                                                     (assoc-in [:managed-chats "subagent-isolation" :interrupted?] true))))]
          (is (match? {:error true :contents [{:text #"Failed\n\nThe sub-agent was stopped before it finished\."}]}
                      (handler args (assoc context :tool-call-id "interrupted")))))))))

(deftest spawn-agent-replay-per-call-test
  (let [id "subagent-first"
        answer #(assoc (assistant-msg %) :content-id %)
        db {:chats {id {:messages [(answer "run 1") (answer "run 2")]}}}
        output (fn [call-id arguments details]
                 {:role "tool_call_output"
                  :content {:id call-id :name "spawn_agent" :arguments arguments :error false
                            :details (merge {:type :subagent :agent-name "explorer" :subagent-chat-id id} details)
                            :output {:contents [{:type :text :text "Tool result"}]}}})
        child-texts (fn [message]
                      (->> (f.chat.replay/messages->contents [message] {:chat-id "parent" :db db})
                           (filter #(= id (:chat-id %)))
                           (keep #(get-in % [:content :text]))
                           (map string/trim)))]
    (testing "each call replays only the part of the child chat it ran"
      (is (= ["run 1"] (child-texts (output "first" {"agent" "explorer"} {:subagent-message-range [0 1]}))))
      (is (= ["run 2"] (child-texts (output "second" {"agent" "explorer" "chat_id" id} {:subagent-message-range [1 2]})))))
    (testing "a call that did not run replays nothing"
      (is (empty? (child-texts (output "busy" {"agent" "explorer" "chat_id" id} {:subagent-message-range [0 0]})))))
    (testing "a history from before continuation replays the whole child chat"
      (is (= ["run 1" "run 2"] (child-texts (output "old" {"agent" "explorer"} {})))))
    (testing "a range past a rolled-back child chat is cut to what exists"
      (is (= ["run 2"] (child-texts (output "rolled" {"agent" "explorer"} {:subagent-message-range [1 5]})))))))

(deftest spawn-agent-records-message-range-test
  (let [db* (atom {:chats {"parent" {:model "openai/gpt-4.1"}}})
        context {:db* db* :config test-config :messenger (h/messenger) :metrics (h/metrics)
                 :chat-id "parent" :tool-call-id "first"
                 :call-state-fn (constantly {:status :executing})}
        details (fn [tool-call-id arguments]
                  (#'m.subagents/spawn-agent-details-after
                   {:db @db* :chat-id "parent" :tool-call-id tool-call-id}
                   arguments
                   (#'m.subagents/spawn-agent-details-before
                    {:db @db* :config test-config :chat-id "parent" :tool-call-id tool-call-id}
                    arguments)
                   nil))]
    (with-redefs [f.chat/prompt (fn [{:keys [chat-id message]} & _]
                                 (swap! db* update-in [:chats chat-id]
                                        ;; Like prompt-messages!, it stores the variant even when nil.
                                        #(-> % (assoc :status :idle :variant nil)
                                             (update :messages (fnil conj []) (assistant-msg message)))))]
      ((spawn-handler) {"agent" "explorer" "task" "first"} context)
      (let [first-details (details "first" {"agent" "explorer"})]
        (is (= [0 1] (:subagent-message-range first-details)))
        (is (not (contains? first-details :variant)) "No variant, no null on the wire"))
      (let [args {"agent" "explorer" "task" "next" "chat_id" "subagent-first"}]
        ((spawn-handler) args (assoc context :tool-call-id "next"))
        (is (= [1 2] (:subagent-message-range (details "next" args)))))
      (testing "a call that did not run gets an empty range"
        (is (= [0 0] (:subagent-message-range (details "never" {"agent" "explorer"}))))))))

(deftest managed-subagent-direct-prompt-test
  (testing "a live subagent chat cannot be prompted directly, only by its parent through spawn_agent"
    (swap! (h/db*) assoc-in [:chats "subagent-live"] {:id "subagent-live" :subagent {:name "explorer"} :status :idle})
    (swap! (h/db*) assoc-in [:managed-chats "subagent-live"] {:workers 0})
    (let [before @(h/db*)]
      (is (match? {:chat-id "subagent-live" :status :error}
                  (f.chat/prompt {:chat-id "subagent-live" :message "hi"}
                                 (h/db*) (h/messenger) (h/config) (h/metrics))))
      (is (= before @(h/db*))))))

(deftest spawn-agent-continue-model-override-test
  (let [db* (atom {:chats {"parent" {:model "anthropic/claude-sonnet-4-6"}}})
        prompts* (atom [])
        context {:db* db* :config test-config :messenger (h/messenger) :metrics (h/metrics)
                 :chat-id "parent" :tool-call-id "first"
                 :call-state-fn (constantly {:status :executing})}
        continue! (fn [tool-call-id overrides]
                    ((spawn-handler) (merge {"agent" "explorer" "task" "next" "chat_id" "subagent-first"} overrides)
                                     (assoc context :tool-call-id tool-call-id)))]
    (with-redefs [f.chat/prompt (fn [{:keys [chat-id model variant] :as params} & _]
                                 (swap! prompts* conj params)
                                 ;; Like prompt-messages!, the chat keeps the model it last used.
                                 (swap! db* update-in [:chats chat-id] assoc :status :idle :model model :variant variant))]
      ((spawn-handler) {"agent" "explorer" "task" "first" "variant" "high"} context)
      (testing "without overrides it keeps its model and variant"
        (continue! "keep" {})
        (is (match? {:model "anthropic/claude-sonnet-4-6" :variant "high"} (last @prompts*))))
      (testing "a variant override alone keeps the model"
        (continue! "variant" {"variant" "low"})
        (is (match? {:model "anthropic/claude-sonnet-4-6" :variant "low"} (last @prompts*))))
      (testing "a new model drops the old variant"
        (continue! "model" {"model" "openai/gpt-4.1"})
        (is (= "openai/gpt-4.1" (:model (last @prompts*))))
        (is (nil? (:variant (last @prompts*))))
        (testing "and is kept by later continues"
          (continue! "after" {})
          (is (= "openai/gpt-4.1" (:model (last @prompts*))))))
      (testing "the variant is validated against the final model"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Variant 'nope' is not available"
                              (continue! "bad" {"model" "anthropic/claude-opus-4-6" "variant" "nope"})))))))

(deftest spawn-agent-stop-waits-for-late-messages-test
  (testing "a parent stop waits for the cancelled tool's result, so the call's replay range includes it"
    (let [db* (atom {:chats {"parent" {:model "openai/gpt-4.1"}}})
          id "subagent-stop"
          call-state* (atom {:status :executing})]
      (with-redefs [f.chat/prompt (fn [& _]
                                    (swap! db* update-in [:chats id] assoc :status :running :messages [(assistant-msg "Working.")])
                                    (reset! call-state* {:status :stopping}))
                    f.chat/prompt-stop (fn [& _]
                                         (swap! db* assoc-in [:chats id :status] :stopping)
                                         (future (Thread/sleep 100)
                                                 (swap! db* update-in [:chats id] #(-> %
                                                                                       (update :messages conj {:role "tool_call_output"})
                                                                                       (assoc :status :idle)))))]
        (let [started (System/currentTimeMillis)
              result ((spawn-handler) {"agent" "explorer" "task" "t"}
                      (spawn-context db* :tool-call-id "stop" :call-state-fn #(deref call-state*)))]
          (is (< (- (System/currentTimeMillis) started) 800) "Returns soon after the subagent settles")
          (is (string/includes? (result-text result) "was stopped"))
          (is (= [0 2] (get-in @db* [:chats "parent" :tool-calls "stop" :subagent-message-range]))))))))

(deftest spawn-agent-empty-chat-id-spawns-fresh-test
  (h/config! {:agent {"explorer" {:mode "subagent" :description "Explorer"}}})
  (doseq [chat-id ["" nil]]
    (testing (str "chat_id " (pr-str chat-id) " is treated as absent")
      (let [prompted* (promise)]
        (with-redefs [f.chat/prompt (fn [{:keys [chat-id]} & _]
                                      (deliver prompted* chat-id)
                                      (swap! (h/db*) assoc-in [:chats chat-id :status] :idle))]
          (let [tool-call-id (str "empty-" (count (pr-str chat-id)))
                result (f.tools/call-tool! "eca__spawn_agent" {"agent" "explorer" "task" "work" "chat_id" chat-id "model" nil}
                                           "parent" tool-call-id "code" (h/db*) (h/config) (h/messenger) (h/metrics)
                                           (constantly {:status :executing}) (fn [& _]) {})]
            (is (false? (:error result)))
            (is (= (str "subagent-" tool-call-id) (deref prompted* 0 ::not-prompted)))))))))

(deftest spawn-agent-resume-uses-current-agent-config-test
  (let [db* (atom {:chats {"parent" {:model "openai/gpt-4.1"}}})
        prompts* (atom [])
        context {:db* db* :config test-config :messenger (h/messenger) :metrics (h/metrics)
                 :chat-id "parent" :tool-call-id "limits"
                 :call-state-fn (constantly {:status :executing})}]
    (with-redefs [f.chat/prompt (fn [{:keys [chat-id] :as params} & _]
                                 (swap! prompts* conj params)
                                 (swap! db* update-in [:chats chat-id] assoc :status :idle :current-step 4))]
      ((spawn-handler) {"agent" "explorer" "task" "first"} context)
      (let [config (assoc-in test-config [:agent "explorer" :maxSteps] 2)]
        ((spawn-handler) {"agent" "explorer" "task" "next" "chat_id" "subagent-limits"}
                         (assoc context :config config :tool-call-id "next"))
        (is (string/includes? (:message (first @prompts*)) "maximum of 5 steps"))
        (is (string/includes? (:message (second @prompts*)) "maximum of 2 steps"))
        (is (= 2 (get-in @db* [:chats "subagent-limits" :max-steps])))
        (is (= 2 (get-in @db* [:chats "subagent-limits" :subagent :max-steps]))
            "The step check reads the limit from the refreshed agent config")))))

(deftest managed-subagent-followup-workers-test
  (h/config! {:env "dev" :hooks {"status" {:type "chatStatusChanged"}}
              :agent {"explorer" {:mode "subagent" :description "Explorer"}}})
  (swap! (h/db*) assoc-in [:chats "parent"] {:model "openai/gpt-5.2"})
  (let [idle (promise) release-idle (promise) polled (promise)
        second-finished (promise) release-worker (promise)
        requests* (atom 0) idle-count* (atom 0)
        context {:db* (h/db*) :config (h/config) :messenger (h/messenger) :metrics (h/metrics)
                 :chat-id "parent" :tool-call-id "workers"
                 :call-state-fn (fn []
                                  (when (= :idle (get-in @(h/db*) [:chats "subagent-workers" :status]))
                                    (deliver polled true))
                                  {:status :executing})}
        handler (spawn-handler)]
    (with-redefs [llm-api/sync-prompt! (constantly nil)
                  config/await-plugins-resolved! (constantly true)
                  f.tools/all-tools (constantly [])
                  m.hooks/trigger-if-matches!
                  (fn [type data callbacks & _]
                    (when (and (= :subagentPostRequest type) (not (:follow-up-active data)))
                      ((:on-after-action callbacks) {:name "follow" :exit 0 :parsed {"followUp" "continue"}}))
                    (when (and (= :chatStatusChanged type) (= :idle (:status data))
                               (= 1 (swap! idle-count* inc)))
                      (deliver idle true)
                      (is (= true (deref release-idle 10000 ::timeout)))))
                  llm-api/sync-or-async-prompt!
                  (fn [{:keys [on-first-response-received on-message-received]}]
                    (let [n (swap! requests* inc)]
                      (on-first-response-received {:type :text :text "answer"})
                      (on-message-received {:type :text :text (str "answer " n)})
                      (on-message-received {:type :finish})
                      (when (= 2 n)
                        (deliver second-finished true)
                        (is (= true (deref release-worker 10000 ::timeout))))))]
      (let [run (future (handler {"agent" "explorer" "task" "work"} context))]
        (try
          (is (= true (deref idle 10000 ::timeout)))
          (is (= true (deref polled 10000 ::timeout)))
          (is (not (realized? run)))
          (doseq [args [{"agent" "explorer" "task" "duplicate"}
                       {"agent" "explorer" "task" "resume" "chat_id" "subagent-workers"}]]
            (is (thrown? clojure.lang.ExceptionInfo (handler args context))))
          (let [before @(h/db*)]
            (is (match? {:status :error}
                        (f.chat/prompt {:chat-id "subagent-workers" :message "bypass"}
                                       (h/db*) (h/messenger) (h/config) (h/metrics))))
            (is (= before @(h/db*))))
          (deliver release-idle true)
          (is (= true (deref second-finished 10000 ::timeout)))
          (is (not (realized? run)))
          (deliver release-worker true)
          (let [result (deref run 10000 ::timeout)]
            (is (map? result))
            (is (string/includes? (tools.util/contents->text (:contents result)) "answer 2")))
          (finally
            (deliver release-idle true)
            (deliver release-worker true)
            (when (= ::timeout (deref run 10000 ::timeout)) (future-cancel run))))))))

(deftest spawn-agent-real-max-steps-resume-test
  (h/config! {:env "test"
              :agent {"explorer" {:mode "subagent" :description "Explorer" :maxSteps 1}}})
  (swap! (h/db*) assoc-in [:chats "parent"] {:model "openai/gpt-5.2"})
  (let [requests* (atom [])
        id "subagent-budget"
        context {:db* (h/db*) :config (h/config) :messenger (h/messenger) :metrics (h/metrics)
                 :chat-id "parent" :tool-call-id "budget"
                 :call-state-fn (constantly {:status :executing})}]
    (with-redefs [llm-api/sync-prompt! (constantly nil)
                  config/await-plugins-resolved! (constantly true)
                  f.tools/all-tools (constantly [])
                  llm-api/sync-or-async-prompt!
                  (fn [{:keys [on-first-response-received on-message-received on-tools-called] :as request}]
                    (swap! requests* conj request)
                    (on-first-response-received {:type :text :text "Findings"})
                    (on-message-received {:type :text :text "Findings"})
                    (case (count @requests*)
                      1 (on-tools-called [{:id "lookup" :full-name "eca__lookup" :arguments {}}])
                      ;; The no-tools summary turn after the max steps halt.
                      2 (do
                          (is (true? (get-in @(h/db*) [:chats id :summary-requested?])))
                          (on-message-received {:type :finish}))
                      (do
                        (is (= 0 (get-in @(h/db*) [:chats id :current-step])))
                        (is (nil? (get-in @(h/db*) [:chats id :max-steps-reached?])))
                        (is (nil? (get-in @(h/db*) [:chats id :summary-requested?]))
                            "A continued child may call tools again")
                        (is (string/includes? (pr-str (:user-messages request)) "Tool calls are allowed again."))
                        (on-message-received {:type :finish}))))]
      (let [halted ((spawn-handler) {"agent" "explorer" "task" "find"} context)
            history (get-in @(h/db*) [:chats id :messages])]
        (is (true? (:error halted)))
        (is (re-find #"^Subagent chat_id: subagent-budget\n\n## Agent 'explorer' Halted"
                     (tools.util/contents->text (:contents halted))))
        (is (true? (get-in @(h/db*) [:chats id :max-steps-reached?])))
        (is (= 1 (get-in @(h/db*) [:chats id :current-step])))
        (let [resumed ((spawn-handler) {"agent" "explorer" "task" "finish" "chat_id" id}
                       (assoc context :tool-call-id "continued"))]
          (is (false? (:error resumed)))
          (is (re-find #"^Subagent chat_id: subagent-budget\n\n## Agent 'explorer' Result"
                       (tools.util/contents->text (:contents resumed))))
          (is (= 3 (count @requests*)))
          (is (seq history))
          (is (= history (take (count history) (get-in @(h/db*) [:chats id :messages]))))
          (is (some #(= "assistant" (:role %)) (:past-messages (last @requests*)))))))))

(deftest spawn-agent-provider-failure-resume-test
  (h/config! {:env "test" :providers {"openai" {:retry {:maxAutoContinues 0}}}
              :agent {"explorer" {:mode "subagent" :description "Explorer"}}})
  (swap! (h/db*) assoc-in [:chats "parent"] {:model "openai/gpt-5.2"})
  (let [requests* (atom [])
        context {:db* (h/db*) :config (h/config) :messenger (h/messenger) :metrics (h/metrics)
                 :chat-id "parent" :tool-call-id "network" :call-state-fn (constantly {:status :executing})}
        handler (spawn-handler)]
    (with-redefs [llm-api/sync-prompt! (constantly nil)
                  config/await-plugins-resolved! (constantly true)
                  f.tools/all-tools (constantly [{:name "lookup" :full-name "eca__lookup"
                                                  :server {:name "eca"} :origin :native}])
                  m.approval/approval (constantly :allow)
                  f.tools/call-tool! (constantly {:contents [{:type :text :text "earlier tool result"}]})
                  llm-api/sync-or-async-prompt!
                  (fn [{:keys [on-first-response-received on-message-received on-prepare-tool-call
                               on-tools-called on-error] :as request}]
                    (swap! requests* conj request)
                    (on-first-response-received {:type :text :text "started"})
                    (case (count @requests*)
                      1 (do (on-prepare-tool-call {:id "lookup" :full-name "eca__lookup" :arguments-text "{}"})
                            (on-tools-called [{:id "lookup" :full-name "eca__lookup" :arguments {}}])
                            (on-message-received {:type :text :text "partial finding"})
                            (on-error {:message "Connection lost" :exception (java.net.ConnectException. "Connection refused")}))
                      (do (is (nil? (get-in @(h/db*) [:chats "subagent-network" :prompt-error])))
                          (on-message-received {:type :text :text "recovered answer"})
                          (on-message-received {:type :finish}))))]
      (let [failed (handler {"agent" "explorer" "task" "find"} context)
            history (get-in @(h/db*) [:chats "subagent-network" :messages])]
        (is (true? (:error failed)))
        (is (string/includes? (tools.util/contents->text (:contents failed)) "returned `chat_id`"))
        (let [result (handler {"agent" "explorer" "task" "continue" "chat_id" "subagent-network"} context)
              past (:past-messages (last @requests*))]
          (is (false? (:error result)))
          (is (string/includes? (tools.util/contents->text (:contents result)) "recovered answer"))
          (is (= 2 (count @requests*)))
          (is (some #(= "earlier tool result" (get-in % [:content :output :contents 0 :text])) past))
          (is (some #(= "partial finding" (get-in % [:content 0 :text])) past))
          (is (= history (take (count history) (get-in @(h/db*) [:chats "subagent-network" :messages])))))))))

(deftest spawn-agent-stopped-tool-resume-test
  (doseq [phase [:dispatch :uninterruptible]]
    (testing (name phase)
      (h/reset-components!)
      (h/config! {:env "dev" :agent {"explorer" {:mode "subagent" :description "Explorer"}}})
      (swap! (h/db*) assoc-in [:chats "parent"] {:model "openai/gpt-5.2"})
      (let [entered (promise) release (promise) stopped (promise) joining (promise) tool-ended (promise)
            requests* (atom []) call-state* (atom {:status :executing}) callback* (atom nil)
            id "subagent-cancel"
            context {:db* (h/db*) :config (h/config) :messenger (h/messenger) :metrics (h/metrics)
                     :chat-id "parent" :tool-call-id "cancel" :call-state-fn #(deref call-state*)}
            handler (spawn-handler)
            transition f.chat.tool-calls/transition-tool-call!
            active f.chat.tool-calls/get-active-tool-calls
            ;; Ignore cancellation only until the test explicitly releases old work.
            wait! (fn [] (loop []
                           (let [result (try (deref release 30000 ::timeout)
                                             (catch InterruptedException _ ::interrupted))]
                             (if (= ::interrupted result)
                               (recur)
                               (is (= true result))))))
            settled? (fn [] (loop [n 1000]
                             (cond (zero? (get-in @(h/db*) [:managed-chats id :workers] 0)) true
                                   (zero? n) false
                                   :else (do (Thread/sleep 10) (recur (dec n))))))
            stop! (fn []
                    (reset! call-state* {:status :stopping})
                    (f.chat/prompt-stop {:chat-id id} (h/db*) (h/messenger) (h/config) (h/metrics) {:silent? true})
                    (deliver stopped true))]
        (with-redefs [m.subagents/stop-settle-timeout-ms 100
                      llm-api/sync-prompt! (constantly nil)
                      config/await-plugins-resolved! (constantly true)
                      f.tools/all-tools (constantly [{:name "lookup" :full-name "eca__lookup"
                                                      :server {:name "eca"} :origin :native}])
                      m.approval/approval (constantly :allow)
                      f.chat.tool-calls/get-active-tool-calls (fn [db chat-id]
                                                               (when (realized? stopped) (deliver joining true))
                                                               (active db chat-id))
                      f.chat.tool-calls/transition-tool-call!
                      (fn [db* ctx tool-id event & data]
                        (try
                          (let [result (apply transition db* ctx tool-id event data)]
                            (when (and (= phase :dispatch) (= event :execution-start))
                              (is (= true (deref entered 10000 ::timeout)))
                              (stop!))
                            result)
                          (finally
                            (when (#{:execution-end :stop-attempted} event) (deliver tool-ended true)))))
                      f.tools/call-tool!
                      (fn [& args]
                        (reset! callback* (nth args 9))
                        (deliver entered true)
                        (wait!)
                        {:contents [{:type :text :text "old tool result"}]})
                      llm-api/sync-or-async-prompt!
                      (fn [{:keys [on-first-response-received on-message-received on-prepare-tool-call on-tools-called]
                            :as request}]
                        (swap! requests* conj request)
                        (on-first-response-received {:type :text :text "start"})
                        (if (= 1 (count @requests*))
                          (do (on-prepare-tool-call {:id "lookup" :full-name "eca__lookup" :arguments-text "{}"})
                              (on-tools-called [{:id "lookup" :full-name "eca__lookup" :arguments {}}]))
                          (do (on-message-received {:type :text :text "corrected answer"})
                              (on-message-received {:type :finish}))))]
          (let [run (future (handler {"agent" "explorer" "task" "work"} context))]
            (try
              (is (= true (deref entered 10000 ::timeout)))
              (when-not (= phase :dispatch) (stop!))
              (is (= true (deref stopped 10000 ::timeout)))
              (is (= :stopping (:status (@callback*))) "Tool observes live state")
              (when (= phase :dispatch) (is (= true (deref joining 1000 ::timeout))))
              (is (map? (deref run 10000 ::timeout)))
              (is (thrown? clojure.lang.ExceptionInfo
                           (handler {"agent" "explorer" "task" "too soon" "chat_id" id} context)))
              (deliver release true)
              (is (map? (deref run 10000 ::timeout)))
              (is (settled?))
              (reset! call-state* {:status :executing})
              (let [history (get-in @(h/db*) [:chats id :messages])
                    resumed (handler {"agent" "explorer" "task" "correct course" "chat_id" id} context)
                    past (:past-messages (last @requests*))]
                (is (false? (:error resumed)))
                (is (string/includes? (tools.util/contents->text (:contents resumed)) "corrected answer"))
                (is (= 2 (count @requests*)) "No provider continuation after stop")
                (is (every? (set (map :role past)) ["tool_call" "tool_call_output"]))
                (is (some #(= "old tool result" (get-in % [:content :output :contents 0 :text])) past))
                (is (= history (take (count history) (get-in @(h/db*) [:chats id :messages])))))
              (finally
                (deliver release true)
                (is (= true (deref tool-ended 10000 ::timeout)))
                (is (not= ::timeout (deref run 10000 ::timeout)))
                (is (settled?))))))))))

(deftest spawn-agent-real-chat-prompt-test
  ;; Regression: chat/prompt must accept the server-managed "subagent-..." ID.
  ;; Exercise the real chat layer for both fresh and resumed delegation.
  (testing "spawn handler drives real chat/prompt to success"
    (h/reset-components!)
    (h/config! {:env "test"
                :agent {"explorer" {:mode "subagent"
                                    :description "Explores codebases"
                                    :systemPrompt "You are an explorer."}}})
    (swap! (h/db*) update :models
           (fn [models] (merge {"openai/gpt-5.2" {:tools true}} (or models {}))))
    (swap! (h/db*) assoc-in [:chats "parent-1"]
           {:id "parent-1" :model "openai/gpt-5.2"})
    (let [requests* (atom [])
          api-mock (fn [{:keys [on-first-response-received on-message-received] :as request}]
                     (swap! requests* conj request)
                     (on-first-response-received {:type :text :text "Found it"})
                     (on-message-received {:type :text :text "Found it"})
                     (on-message-received {:type :finish}))]
      (with-redefs [llm-api/sync-or-async-prompt! api-mock
                    llm-api/sync-prompt! (constantly nil)
                    f.tools/all-tools (constantly [])
                    m.approval/approval (constantly :allow)
                    config/await-plugins-resolved! (constantly true)]
        (let [handler (get-in (m.subagents/definitions (h/config) (h/db)) ["spawn_agent" :handler])
              ;; Bound the wait so a stalled prompt fails the test; allow headroom
              ;; for slower CI runners.
              result-fut (future
                           (handler
                            {"agent" "explorer" "task" "find files" "activity" "exploring"}
                            {:db* (h/db*)
                             :config (h/config)
                             :messenger (h/messenger)
                             :metrics (h/metrics)
                             :chat-id "parent-1"
                             :tool-call-id "tc-1"
                             :call-state-fn (constantly {:status :executing})}))
              result (deref result-fut 30000 ::timeout)
              timeout-details (when (identical? ::timeout result)
                                (pr-str {:parent-chat (get-in @(h/db*) [:chats "parent-1"])
                                         :subagent-chat (get-in @(h/db*) [:chats "subagent-tc-1"])
                                         :messages (h/messages)}))]
          (when (identical? ::timeout result)
            (future-cancel result-fut))
          (testing "spawn handler completes within the timeout"
            (is (not (identical? ::timeout result))
                (str "spawn handler did not complete in 30s. " timeout-details)))
          (when (map? result)
            (testing "spawn handler returns success"
              (is (match? {:error false
                           :contents [{:type :text
                                       :text #"^Subagent chat_id: subagent-tc-1\n\n## Agent 'explorer' Result"}]}
                          result)))
            (testing "resume retains the real transcript and original selections"
              (let [child (get-in @(h/db*) [:chats "subagent-tc-1"])
                    history (:messages child)
                    cache (:prompt-cache child)]
                (is (every? (set (map :role history)) ["user" "assistant"]))
                (swap! (h/db*) assoc-in [:chats "parent-1" :model] "other/model")
                (let [resumed (handler {"agent" "explorer" "task" "Explain that finding" "chat_id" "subagent-tc-1"}
                                       {:db* (h/db*) :config (h/config) :messenger (h/messenger) :metrics (h/metrics)
                                        :chat-id "parent-1" :tool-call-id "tc-2"
                                        :call-state-fn (constantly {:status :executing})})]
                  (is (false? (:error resumed)))
                  (is (= history (take (count history) (get-in @(h/db*) [:chats "subagent-tc-1" :messages]))))
                  (is (every? (set (map :role (:past-messages (last @requests*))))
                              ["user" "assistant"]))
                  (is (= "Explain that finding"
                         (get-in (last @requests*) [:user-messages 0 :content 0 :text])))
                  (is (= "gpt-5.2" (:model (last @requests*))))
                  (is (= cache (get-in @(h/db*) [:chats "subagent-tc-1" :prompt-cache]))))))
            (testing "subagent chat reaches :idle through real chat/prompt"
              (is (= :idle (get-in @(h/db*) [:chats "subagent-tc-1" :status]))))
            (testing "subagent chat carries the parent-chat-id"
              (is (= "parent-1" (get-in @(h/db*) [:chats "subagent-tc-1" :parent-chat-id]))))
            (testing "real chat/prompt streamed assistant content under the subagent chat-id with parent-chat-id"
              (is (some (fn [m] (and (= "subagent-tc-1" (:chat-id m))
                                     (= "parent-1" (:parent-chat-id m))
                                     (= :assistant (:role m))
                                     (= {:type :text :text "Found it"} (:content m))))
                        (:chat-content-received (h/messages)))))))))))

(deftest subagents-msg-parent-visibility-test
  (let [config {:agent {"explorer" {:mode "subagent"
                                     :description "Unrestricted explorer"}
                        "duel-worker" {:mode "subagent"
                                       :description "Private duel worker"
                                       :spawnableBy "duel"}
                        "dual-role" {:mode ["primary" "subagent"]
                                     :description "Private dual-role agent"
                                     :spawnableBy ["duel"]}
                        "primary-only" {:mode "primary"
                                        :description "Primary only"}}}]
    (testing "/subagents includes unrestricted and authorized restricted agents"
      (let [message (#'m.subagents/subagents-msg config "duel")]
        (is (string/includes? message "explorer"))
        (is (string/includes? message "duel-worker"))
        (is (string/includes? message "dual-role"))
        (is (not (string/includes? message "primary-only")))))

    (testing "/subagents hides restricted agents from other or missing parents"
      (doseq [parent-agent-name ["code" nil]]
        (let [message (#'m.subagents/subagents-msg config parent-agent-name)]
          (is (string/includes? message "explorer"))
          (is (not (string/includes? message "duel-worker")))
          (is (not (string/includes? message "dual-role"))))))

    (testing "/subagents dispatch passes the current primary agent"
      (let [db* (atom {:workspace-folders []})
            result (f.commands/handle-command! "subagents" []
                                               {:chat-id "chat-1"
                                                :db* db*
                                                :config (assoc config :pureConfig true)
                                                :messenger (h/messenger)
                                                :agent "duel"})
            message (get-in result [:chats "chat-1" :messages 0 :content 0 :text])]
        (is (string/includes? message "duel-worker"))
        (is (string/includes? message "dual-role"))))))
