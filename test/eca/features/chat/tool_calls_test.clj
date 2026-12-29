(ns eca.features.chat.tool-calls-test
  (:require
   [clojure.string :as string]
   [clojure.test :refer [are deftest is testing]]
   [babashka.fs :as fs]
   [eca.config :as config]
   [eca.features.chat :as f.chat]
   [eca.features.chat.lifecycle :as f.chat.lifecycle]
   [eca.features.chat.replay :as f.chat.replay]
   [eca.features.chat.tool-batch :as f.chat.tool-batch]
   [eca.features.chat.tool-calls :as f.chat.tool-calls]
   [eca.features.tools :as f.tools]
   [eca.modules.approval :as m.approval]
   [eca.modules.hooks :as m.hooks]
   [eca.test-helper :as h]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]))

(h/reset-components-before-test)

(deftest continuation-progress-test
  (let [db* (atom {:chats {"c" {:prompt-id "p"}}})
        ctx {:db* db* :chat-id "c" :prompt-id "p"}
        run! (f.chat.tool-batch/on-tools-called! ctx (atom []) nil [])
        sent* (atom [])]
    (with-redefs [f.chat.lifecycle/send-content! (fn [_ _ content] (swap! sent* conj content))
                  f.chat.tool-batch/run-tool-batch! (constantly nil)]
      (is (nil? (run! [])))
      (is (empty? @sent*))
      (with-redefs [f.chat.tool-batch/run-tool-batch! (constantly {:new-messages []})]
        (swap! db* assoc-in [:chats "c" :status] :stopping)
        (is (= {:new-messages []} (run! [])))
        (is (empty? @sent*))))))

(deftest decide-tool-call-action-test
  (testing "config-based approval - allow"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config)
          agent-name :default
          chat-id "test-chat"]
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [_ _ _ _ _] nil)]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)]
          (is (match? {:decision :allow
                       :arguments {:foo "bar"}
                       :tool-call-rejected-by-hook? false
                       :arguments-modified? false
                       :reason {:code :user-config-allow
                                :text string?}}
                      plan))))))

  (testing "config-based approval - ask"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config)
          agent-name :default
          chat-id "test-chat"]
      (with-redefs [m.approval/approval (constantly :ask)
                    m.hooks/trigger-if-matches! (fn [_ _ _ _ _] nil)]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)]
          (is (match? {:decision :ask
                       :arguments {:foo "bar"}
                       :tool-call-rejected-by-hook? false
                       :arguments-modified? false}
                      plan))))))

  (testing "config-based approval - deny"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config)
          agent-name :default
          chat-id "test-chat"]
      (with-redefs [m.approval/approval (constantly :deny)
                    m.hooks/trigger-if-matches! (fn [_ _ _ _ _] nil)]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)]
          (is (match? {:decision :deny
                       :arguments {:foo "bar"}
                       :tool-call-rejected-by-hook? false
                       :arguments-modified? false
                       :reason {:code :user-config-deny
                                :text string?}}
                      plan))))))

  (testing "hook approval override - allow to ask"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config! {:hooks {"hook1" {:type    "preToolCall"
                                              :actions [{:type "shell" :command "echo 'approval override'"}]}}})
          agent-name :default
          chat-id "test-chat"
          hook-call-count (atom 0)]
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [event _ callbacks _ _]
                                                  (when (= event :preToolCall)
                                                    (swap! hook-call-count inc)
                                                    (when-let [on-after (:on-after-action callbacks)]
                                                      (on-after {:parsed {"approval" "ask"}
                                                                 :exit 0}))))]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)]
          (is (= 1 @hook-call-count))
          (is (match? {:decision :ask
                       :arguments {:foo "bar"}
                       :tool-call-rejected-by-hook? false
                       :arguments-modified? false}
                      plan))))))

  (testing "hook approval precedence (deny > ask > allow; hook-allow never overrides config ask/deny)"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          config (h/config! {:hooks {"hook1" {:type    "preToolCall"
                                              :actions [{:type "shell" :command "echo"}]}}})
          run-plan (fn [config-approval hook-approvals]
                     (with-redefs [m.approval/approval (constantly config-approval)
                                   m.hooks/trigger-if-matches! (fn [event _ callbacks _ _]
                                                                 (when (= event :preToolCall)
                                                                   (when-let [on-after (:on-after-action callbacks)]
                                                                     (doseq [approval hook-approvals]
                                                                       (on-after {:parsed {"approval" approval}
                                                                                  :exit 0
                                                                                  :raw-error nil})))))]
                       (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools (h/db) config :default "test-chat")))]
      ;; deny wins over ask and allow
      (is (match? {:decision :deny
                   :tool-call-rejected-by-hook? true
                   :reason {:code :hook-rejected :text "Tool call rejected by hook"}}
                  (run-plan :allow ["allow" "deny" "ask"])))
      ;; ask wins over allow
      (is (match? {:decision :ask
                   :tool-call-rejected-by-hook? false}
                  (run-plan :allow ["allow" "ask"])))
      ;; a hook "allow" never loosens a stricter config decision (ask/deny)
      (is (match? {:decision :ask
                   :tool-call-rejected-by-hook? false}
                  (run-plan :ask ["allow"])))
      (is (match? {:decision :deny
                   :tool-call-rejected-by-hook? false
                   :reason {:code :user-config-deny}}
                  (run-plan :deny ["allow"])))))

  (testing "hook rejection via exit code 2"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config! {:hooks {"hook1" {:type    "preToolCall"
                                              :actions [{:type "shell" :command "exit 2"}]}}})
          agent-name :default
          chat-id "test-chat"]
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [event _ callbacks _ _]
                                                  (when (= event :preToolCall)
                                                    (when-let [on-after (:on-after-action callbacks)]
                                                      (on-after {:parsed {"additionalContext" "Hook rejected"}
                                                                 :exit 2
                                                                 :raw-error "Command failed"}))))]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)]
          (is (match? {:decision :deny
                       :arguments {:foo "bar"}
                       :tool-call-rejected-by-hook? true
                       :arguments-modified? false
                       :reason {:code :hook-rejected
                                :text "Command failed"}
                       :stop-turn? false}
                      plan))
          (is (not (contains? plan :stop-reason)))))))

  (testing "hook approval deny does not include stop-reason"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config! {:hooks {"hook1" {:type    "preToolCall"
                                              :actions [{:type "shell" :command "echo"}]}}})
          agent-name :default
          chat-id "test-chat"]
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [event _ callbacks _ _]
                                                  (when (= event :preToolCall)
                                                    (when-let [on-after (:on-after-action callbacks)]
                                                      (on-after {:parsed {"approval" "deny"
                                                                          "stopReason" "user-only"}
                                                                 :exit 0
                                                                 :raw-error nil}))))]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)]
          (is (match? {:decision :deny
                       :tool-call-rejected-by-hook? true
                       :stop-turn? false
                       :reason {:code :hook-rejected
                                :text "Tool call rejected by hook"}}
                      plan))
          (is (not (contains? plan :stop-reason)))))))

  (testing "trust mode converts ask to allow"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config)
          agent-name :default
          chat-id "test-chat"]
      (with-redefs [m.approval/approval (fn [& args]
                                          (let [opts (last args)]
                                            (if (:trust opts) :trust/allow :ask)))
                    m.hooks/trigger-if-matches! (fn [_ _ _ _ _] nil)]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id
                                                 {:trust true})]
          (is (match? {:decision :allow
                       :arguments {:foo "bar"}
                       :tool-call-rejected-by-hook? false
                       :arguments-modified? false
                       :reason {:code :trust-allow
                                :text string?}}
                      plan))))))

  (testing "trust mode does not override deny"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config)
          agent-name :default
          chat-id "test-chat"]
      (with-redefs [m.approval/approval (constantly :deny)
                    m.hooks/trigger-if-matches! (fn [_ _ _ _ _] nil)]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id
                                                 {:trust true})]
          (is (match? {:decision :deny
                       :reason {:code :user-config-deny
                                :text string?}}
                      plan))))))

  (testing "trust mode sends allow approval to hooks"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config! {:hooks {"hook1" {:type    "preToolCall"
                                              :actions [{:type "shell" :command "echo ok"}]}}})
          agent-name :default
          chat-id "test-chat"
          hook-data* (atom nil)]
      (with-redefs [m.approval/approval (fn [& args]
                                          (let [opts (last args)]
                                            (if (:trust opts) :trust/allow :ask)))
                    m.hooks/trigger-if-matches! (fn [event data _ _ _]
                                                  (when (= event :preToolCall)
                                                    (reset! hook-data* data)))]
        (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id
                                      {:trust true})
        (is (= :allow (:approval @hook-data*))))))

  (testing "trust mode does not override hook rejection"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config! {:hooks {"hook1" {:type    "preToolCall"
                                              :actions [{:type "shell" :command "exit 2"}]}}})
          agent-name :default
          chat-id "test-chat"]
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [event _ callbacks _ _]
                                                  (when (= event :preToolCall)
                                                    (when-let [on-after (:on-after-action callbacks)]
                                                      (on-after {:parsed {"additionalContext" "Hook rejected"}
                                                                 :exit 2
                                                                 :raw-error "Command failed"}))))]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id
                                                 {:trust true})]
          (is (match? {:decision :deny
                       :tool-call-rejected-by-hook? true
                       :reason {:code :hook-rejected
                                :text "Command failed"}}
                      plan))
          (is (not (contains? plan :stop-reason)))))))

  (testing "hook modifies arguments"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {"foo" "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config! {:hooks {"hook1" {:type    "preToolCall"
                                              :actions [{:type "shell" :command "echo 'modify args'"}]}}})
          agent-name :default
          chat-id "test-chat"]
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [event _ callbacks _ _]
                                                  (when (= event :preToolCall)
                                                    (when-let [on-after (:on-after-action callbacks)]
                                                      (on-after {:parsed {"updatedInput" {"baz" "qux"}}
                                                                 :exit 0}))))]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)]
          (is (match? {:decision :allow
                       :arguments {"foo" "bar" "baz" "qux"}
                       :tool-call-rejected-by-hook? false
                       :arguments-modified? true}
                      plan))))))

  (testing "preToolCall notifies UI with tool-call-id for correlation"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {"foo" "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config! {:hooks {"hook1" {:type    "preToolCall"
                                              :actions [{:type "shell" :command "echo ok"}]}}})
          agent-name :default
          chat-id "test-chat"
          notified* (atom nil)]
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [event _ callbacks _ _]
                                                  (when (= event :preToolCall)
                                                    (when-let [on-after (:on-after-action callbacks)]
                                                      (on-after {:parsed {} :exit 0}))))
                    m.hooks/notify-after-hook-action! (fn [_chat-ctx result] (reset! notified* result))]
        (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)
        ;; tool-call-id correlates the hook with its tool widget; clients can
        ;; use it to associate the hook block with the tool call.
        (is (match? {:tool-call-id "call-1"}
                    @notified*)))))

  (testing "ask_user with allowed config sends :ask to preToolCall hook"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__ask_user"
                     :arguments {"question" "Why?"}}
          all-tools [{:name "ask_user"
                      :full-name "eca__ask_user"
                      :origin :native
                      :server {:name "eca"}
                      :asks-user? true}]
          db (h/db)
          config (h/config)
          agent-name :default
          chat-id "test-chat"
          hook-data* (atom nil)]
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [event data _ _ _]
                                                  (when (= event :preToolCall)
                                                    (reset! hook-data* data)))]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)]
          (is (= :ask (:approval @hook-data*))
              "preToolCall hook receives :ask so notification hooks fire while waiting on user")
          (is (match? {:decision :allow
                       :tool-call-rejected-by-hook? false}
                      plan)
              "tool actually executes (:allow) so the question still reaches the user")))))

  (testing "ask_user with denied config keeps :deny in preToolCall hook"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__ask_user"
                     :arguments {"question" "Why?"}}
          all-tools [{:name "ask_user"
                      :full-name "eca__ask_user"
                      :origin :native
                      :server {:name "eca"}
                      :asks-user? true}]
          db (h/db)
          config (h/config)
          agent-name :default
          chat-id "test-chat"
          hook-data* (atom nil)]
      (with-redefs [m.approval/approval (constantly :deny)
                    m.hooks/trigger-if-matches! (fn [event data _ _ _]
                                                  (when (= event :preToolCall)
                                                    (reset! hook-data* data)))]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)]
          (is (= :deny (:approval @hook-data*))
              "explicit :deny is preserved, not overridden to :ask")
          (is (= :deny (:decision plan)))))))

  (testing "non ask_user tool keeps :allow in preToolCall hook (regression)"
    (h/reset-components!)
    (let [tool-call {:id "call-1"
                     :full-name "eca__test_tool"
                     :arguments {:foo "bar"}}
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :native
                      :server {:name "eca"}}]
          db (h/db)
          config (h/config)
          agent-name :default
          chat-id "test-chat"
          hook-data* (atom nil)]
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [event data _ _ _]
                                                  (when (= event :preToolCall)
                                                    (reset! hook-data* data)))]
        (#'f.chat.tool-batch/decide-tool-call-action tool-call all-tools db config agent-name chat-id)
        (is (= :allow (:approval @hook-data*))
            "ask_user override does not leak to other tools")))))

(deftest on-tools-called!-returns-provider-auth-test
  (testing "returns refreshed provider auth in result after token is renewed during tool execution"
    ;; Regression test for: auth captured in LLM provider closure at prompt start.
    ;; When a token expires mid-stream, maybe-renew-auth-token updates db*,
    ;; and on-tools-called! must return the refreshed auth so provider-specific
    ;; continuation metadata (not just the api key) can be reused.
    (h/reset-components!)
    (let [chat-id   "test-chat"
          provider  "github-copilot"
          renewed-provider-auth {:api-key "fresh-token-xyz"
                                 :expires-at 9999999999}
          db*       (h/db*)
          _         (swap! db* #(-> %
                                    (assoc-in [:auth provider :api-key] "stale-token-abc")
                                    (assoc-in [:chats chat-id :status] :running)
                                    (assoc-in [:chats chat-id :messages] [])
                                    (assoc-in [:chats chat-id :tool-calls "call-1" :status] :preparing)))
          ;; Pre-set tool call to :preparing state, as it would be after on-prepare-tool-call
          ;; fires during the streaming phase before on-tools-called! is invoked.
          chat-ctx  {:db*       db*
                     :config    (h/config)
                     :chat-id   chat-id
                     :provider  provider
                     :agent     :default
                     :messenger (h/messenger)
                     :metrics   (h/metrics)}
          received-msgs* (atom "")
          add-to-history! (fn [msg]
                            (swap! db* update-in [:chats chat-id :messages] (fnil conj []) msg))
          tool-calls [{:id           "call-1"
                       :full-name    "eca__test_tool"
                       :arguments    {}
                       :arguments-text "{}"}]
          all-tools  [{:name      "test_tool"
                       :full-name "eca__test_tool"
                       :origin    :eca
                       :server    {:name "eca"}}]
          expected-provider-auth (merge {:api-key "stale-token-abc"} renewed-provider-auth)]
      (with-redefs [f.tools/all-tools                       (constantly all-tools)
                    m.approval/approval                     (constantly :allow)
                    m.hooks/trigger-if-matches!             (fn [_ _ _ _ _] nil)
                    f.tools/call-tool!                      (fn [& _] {:contents [{:text "result" :type :text}]})
                    f.tools/tool-call-details-before-invocation (constantly nil)
                    f.tools/tool-call-details-after-invocation  (constantly nil)
                    f.tools/tool-call-summary               (constantly "Test tool")
                    f.chat.lifecycle/maybe-renew-auth-token
                    (fn [ctx]
                      (swap! (:db* ctx) update-in [:auth provider] merge renewed-provider-auth))]
        (let [result ((f.chat.tool-batch/on-tools-called! chat-ctx received-msgs* add-to-history! []) tool-calls)]
          (is (= (:api-key expected-provider-auth) (:fresh-api-key result))
              "fresh-api-key must be returned so the provider can use it in the recursive streaming call")
          (is (= expected-provider-auth
                 (:provider-auth result))
              "provider-auth must be returned so providers can reuse refreshed auth metadata"))))))

(deftest on-tools-called!-rejection-returns-fresh-auth-test
  (testing "rejected subagent path also propagates refreshed auth"
    ;; Previously rejection branches skipped maybe-renew-auth-token and
    ;; returned without :fresh-api-key, breaking long-running subagents.
    (h/reset-components!)
    (let [chat-id   "test-chat"
          provider  "github-copilot"
          renewed-provider-auth {:api-key "fresh-token-after-rejection"
                                 :expires-at 9999999999}
          db*       (h/db*)
          _         (swap! db* #(-> %
                                    (assoc-in [:auth provider :api-key] "stale-token")
                                    (assoc-in [:chats chat-id :subagent] {:max-steps nil})
                                    (assoc-in [:chats chat-id :status] :running)
                                    (assoc-in [:chats chat-id :messages] [])
                                    (assoc-in [:chats chat-id :tool-calls "call-1" :status] :preparing)))
          chat-ctx  {:db*       db*
                     :config    (h/config)
                     :chat-id   chat-id
                     :provider  provider
                     :agent     :default
                     :messenger (h/messenger)
                     :metrics   (h/metrics)}
          received-msgs* (atom "")
          add-to-history! (fn [msg]
                            (swap! db* update-in [:chats chat-id :messages] (fnil conj []) msg))
          tool-calls [{:id           "call-1"
                       :full-name    "eca__test_tool"
                       :arguments    {}
                       :arguments-text "{}"}]
          all-tools  [{:name      "test_tool"
                       :full-name "eca__test_tool"
                       :origin    :eca
                       :server    {:name "eca"}}]]
      (with-redefs [f.tools/all-tools                           (constantly all-tools)
                    m.approval/approval                         (constantly :deny)
                    m.hooks/trigger-if-matches!                 (fn [_ _ _ _ _] nil)
                    f.tools/call-tool!                          (fn [& _] {:contents [{:text "ignored" :type :text}]})
                    f.tools/tool-call-details-before-invocation (constantly nil)
                    f.tools/tool-call-details-after-invocation  (constantly nil)
                    f.tools/tool-call-summary                   (constantly "Test tool")
                    f.chat.lifecycle/maybe-renew-auth-token
                    (fn [ctx]
                      (swap! (:db* ctx) update-in [:auth provider] merge renewed-provider-auth))]
        (let [result ((f.chat.tool-batch/on-tools-called! chat-ctx received-msgs* add-to-history! []) tool-calls)]
          (is (some? result)
              "subagent rejection path must continue the loop (non-nil) instead of aborting")
          (is (= (:api-key renewed-provider-auth) (:fresh-api-key result))
              "rejection path must also return fresh api-key so the next subagent request uses the renewed token")
          (is (= (:api-key renewed-provider-auth) (:api-key (:provider-auth result)))
              "rejection path must also return refreshed provider-auth"))))))

(deftest on-tools-called!-returns-key-from-current-config-test
  (testing "a continuation sends the provider key the config resolves now, not the one resolved at prompt start"
    (h/reset-components!)
    (reset! config/initialization-config* {:pureConfig true
                                           :providers {"my-gateway" {:key "key-resolved-now"}}})
    (config/clear-cache!)
    (let [chat-id   "test-chat"
          provider  "my-gateway"
          db*       (h/db*)
          _         (swap! db* #(-> %
                                    (assoc-in [:chats chat-id :status] :running)
                                    (assoc-in [:chats chat-id :messages] [])
                                    (assoc-in [:chats chat-id :tool-calls "call-1" :status] :preparing)))
          chat-ctx  {:db*       db*
                     :config    (assoc-in (#'config/initial-config)
                                          [:providers provider :key] "key-resolved-at-prompt-start")
                     :chat-id   chat-id
                     :provider  provider
                     :agent     :default
                     :messenger (h/messenger)
                     :metrics   (h/metrics)}
          add-to-history! (fn [msg]
                            (swap! db* update-in [:chats chat-id :messages] (fnil conj []) msg))
          tool-calls [{:id           "call-1"
                       :full-name    "eca__test_tool"
                       :arguments    {}
                       :arguments-text "{}"}]
          all-tools  [{:name      "test_tool"
                       :full-name "eca__test_tool"
                       :origin    :eca
                       :server    {:name "eca"}}]]
      (with-redefs [f.tools/all-tools                           (constantly all-tools)
                    m.approval/approval                         (constantly :allow)
                    m.hooks/trigger-if-matches!                 (fn [_ _ _ _ _] nil)
                    f.tools/call-tool!                          (fn [& _] {:contents [{:text "result" :type :text}]})
                    f.tools/tool-call-details-before-invocation (constantly nil)
                    f.tools/tool-call-details-after-invocation  (constantly nil)
                    f.tools/tool-call-summary                   (constantly "Test tool")
                    f.chat.lifecycle/maybe-renew-auth-token            (constantly nil)]
        (let [result ((f.chat.tool-batch/on-tools-called! chat-ctx (atom "") add-to-history! []) tool-calls)]
          (is (= "key-resolved-now" (:fresh-api-key result))))))))

(deftest on-tools-called!-summary-requested-refuses-tools-test
  (testing "a subagent asked for its final summary finishes without running tools or counting a step"
    (h/reset-components!)
    (let [chat-id "subagent-test"
          db* (h/db*)
          _ (swap! db* #(-> %
                            (assoc-in [:chats chat-id :subagent] {:max-steps 5})
                            (assoc-in [:chats chat-id :current-step] 2)
                            (assoc-in [:chats chat-id :summary-requested?] true)
                            (assoc-in [:chats chat-id :status] :running)
                            (assoc-in [:chats chat-id :messages] [])
                            (assoc-in [:chats chat-id :tool-calls "call-1" :status] :preparing)))
          chat-ctx {:db* db*
                    :config (h/config)
                    :chat-id chat-id
                    :agent :default
                    :messenger (h/messenger)
                    :metrics (h/metrics)}
          received-msgs* (atom "Final report: nothing else to check.")
          add-to-history! (fn [msg]
                            (swap! db* update-in [:chats chat-id :messages] (fnil conj []) msg))
          tool-calls [{:id "call-1"
                       :full-name "eca__test_tool"
                       :arguments {}
                       :arguments-text "{}"}]
          all-tools [{:name "test_tool"
                      :full-name "eca__test_tool"
                      :origin :eca
                      :server {:name "eca"}}]
          tool-called?* (atom false)]
      (with-redefs [f.tools/all-tools (constantly all-tools)
                    m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [_ _ _ _ _] nil)
                    f.tools/call-tool! (fn [& _]
                                         (reset! tool-called?* true)
                                         {:contents [{:text "result" :type :text}]})]
        (is (nil? ((f.chat.tool-batch/on-tools-called! chat-ctx received-msgs* add-to-history! []) tool-calls)))
        (is (false? @tool-called?*))
        (is (= 2 (get-in @db* [:chats chat-id :current-step])))
        (is (nil? (get-in @db* [:chats chat-id :max-steps-reached?])))
        (is (= :idle (get-in @db* [:chats chat-id :status])))
        (is (match? [{:role "assistant"
                      :content [{:type :text :text "Final report: nothing else to check."}]}]
                    (get-in @db* [:chats chat-id :messages])))))))

(deftest on-tools-called!-pretoolcall-continue-false-halts-batch-test
  (testing "a preToolCall continue:false on the first tool stops the batch: the second tool is never processed"
    (h/reset-components!)
    (let [chat-id   "test-chat"
          db*       (h/db*)
          _         (swap! db* #(-> %
                                    (assoc-in [:chats chat-id :status] :running)
                                    (assoc-in [:chats chat-id :messages] [])
                                    (assoc-in [:chats chat-id :tool-calls "call-1" :status] :preparing)
                                    (assoc-in [:chats chat-id :tool-calls "call-2" :status] :preparing)))
          chat-ctx  {:db*       db*
                     :config    (h/config)
                     :chat-id   chat-id
                     :provider  "openai"
                     :agent     :default
                     :messenger (h/messenger)
                     :metrics   (h/metrics)}
          received-msgs* (atom "")
          add-to-history! (fn [msg]
                            (swap! db* update-in [:chats chat-id :messages] (fnil conj []) msg))
          tool-calls [{:id "call-1" :full-name "eca__tool_a" :arguments {} :arguments-text "{}"}
                      {:id "call-2" :full-name "eca__tool_b" :arguments {} :arguments-text "{}"}]
          all-tools  [{:name "tool_a" :full-name "eca__tool_a" :origin :eca :server {:name "eca"}}
                      {:name "tool_b" :full-name "eca__tool_b" :origin :eca :server {:name "eca"}}]
          ;; tool names that reached the preToolCall hook (i.e. were processed)
          hooked-tools* (atom [])
          ;; tools that were actually executed
          called-tools* (atom [])
          ;; system messages surfaced to the user
          sent* (atom [])]
      (with-redefs [f.tools/all-tools                           (constantly all-tools)
                    m.approval/approval                         (constantly :allow)
                    m.hooks/trigger-if-matches!
                    (fn [hook-type data {:keys [on-after-action]} _ _]
                      (when (= :preToolCall hook-type)
                        (swap! hooked-tools* conj (:tool-name data))
                        ;; The first tool's hook returns a successful continue:false.
                        (when (= "tool_a" (:tool-name data))
                          (on-after-action {:exit 0
                                            :name "stopper"
                                            :parsed {"continue" false "stopReason" "halt"}}))))
                    f.tools/call-tool!                          (fn [full-name & _]
                                                                  (swap! called-tools* conj full-name)
                                                                  {:contents [{:text "ok" :type :text}]})
                    f.tools/tool-call-details-before-invocation (constantly nil)
                    f.tools/tool-call-details-after-invocation  (constantly nil)
                    f.tools/tool-call-summary                   (constantly "Tool")
                    f.chat.lifecycle/maybe-renew-auth-token            (fn [_] nil)
                    f.chat.lifecycle/send-content!                     (fn [_ role content]
                                                                         (swap! sent* conj {:role role :content content}))]
        (let [result ((f.chat.tool-batch/on-tools-called! chat-ctx received-msgs* add-to-history! []) tool-calls)]
          ;; continue:false stops the turn — the loop returns nil (no continuation).
          (is (nil? result))
          ;; Only the first tool was ever processed by preToolCall hooks.
          (is (= ["tool_a"] @hooked-tools*)
              "the second tool must not be processed after a current-turn stop")
          ;; The second tool was never executed.
          (is (not-any? #{"eca__tool_b"} @called-tools*)
              "the second tool must not run after a current-turn stop")
          ;; A turn-stop message carrying the hook's reason is surfaced to the user.
          ;; The exact wording is covered by lifecycle-test/ended-message-test.
          (is (some #(some-> (get-in % [:content :text]) (string/includes? "halt")) @sent*)
              "a turn-stopped message must be shown"))))))

(deftest on-tools-called!-allowed-tool-runs-while-earlier-tool-awaits-approval-test
  (testing "an auto-allowed tool runs without waiting for an earlier tool's manual approval"
    (h/reset-components!)
    (let [chat-id   "test-chat"
          db*       (h/db*)
          _         (swap! db* #(-> %
                                    (assoc-in [:chats chat-id :status] :running)
                                    (assoc-in [:chats chat-id :messages] [])
                                    (assoc-in [:chats chat-id :tool-calls "call-1" :status] :preparing)
                                    (assoc-in [:chats chat-id :tool-calls "call-2" :status] :preparing)))
          chat-ctx  {:db*       db*
                     :config    (h/config)
                     :chat-id   chat-id
                     :provider  "openai"
                     :agent     :default
                     :messenger (h/messenger)
                     :metrics   (h/metrics)}
          add-to-history! (fn [msg]
                            (swap! db* update-in [:chats chat-id :messages] (fnil conj []) msg))
          tool-calls [{:id "call-1" :full-name "eca__tool_a" :arguments {} :arguments-text "{}"}
                      {:id "call-2" :full-name "eca__tool_b" :arguments {} :arguments-text "{}"}]
          all-tools  [{:name "tool_a" :full-name "eca__tool_a" :origin :eca :server {:name "eca"} :parallel-safe? true}
                      {:name "tool_b" :full-name "eca__tool_b" :origin :eca :server {:name "eca"} :parallel-safe? true}]
          tool-b-ran (promise)
          called-tools* (atom [])
          approver (future
                     (let [ran-before-approval? (not= ::timeout (deref tool-b-ran 5000 ::timeout))]
                       (loop [attempts 0]
                         (when (and (< attempts 500)
                                    (not= :waiting-approval (:status (f.chat.tool-calls/get-tool-call-state @db* chat-id "call-1"))))
                           (Thread/sleep 10)
                           (recur (inc attempts))))
                       (f.chat.tool-calls/transition-tool-call! db* chat-ctx "call-1" :user-approve
                                                                {:reason {:code :user-choice-allow
                                                                          :text "Tool call allowed by user choice"}})
                       ran-before-approval?))]
      (with-redefs [f.tools/all-tools                           (constantly all-tools)
                    m.approval/approval                         (fn [_ tool & _]
                                                                  (if (= "tool_a" (:name tool)) :ask :allow))
                    m.hooks/trigger-if-matches!                 (fn [_ _ _ _ _] nil)
                    f.tools/call-tool!                          (fn [full-name & _]
                                                                  (swap! called-tools* conj full-name)
                                                                  (when (= "eca__tool_b" full-name)
                                                                    (deliver tool-b-ran true))
                                                                  {:contents [{:text "ok" :type :text}]})
                    f.tools/tool-call-details-before-invocation (constantly nil)
                    f.tools/tool-call-details-after-invocation  (constantly nil)
                    f.tools/tool-call-summary                   (constantly "Tool")
                    f.chat.lifecycle/maybe-renew-auth-token            (fn [_] nil)]
        ((f.chat.tool-batch/on-tools-called! chat-ctx (atom "") add-to-history! []) tool-calls)
        (is (true? (deref approver 10000 ::timeout))
            "the allowed tool must run before the pending approval is answered")
        (is (= #{"eca__tool_a" "eca__tool_b"} (set @called-tools*)))))))

(defn ^:private with-batch [ids parallel asks call! check!]
  (h/reset-components!)
  (let [db* (h/db*)
        ctx {:db* db* :chat-id "chat" :agent :default :provider "openai"
             :messenger (h/messenger) :metrics (h/metrics) :config (h/config)}
        tools (mapv #(cond-> {:name % :full-name (str "eca__" %) :origin :native :server {:name "eca"}}
                       (parallel %) (assoc :parallel-safe? true)) ids)
        calls (mapv #(assoc (select-keys % [:full-name]) :id (:name %) :arguments {"arg" (:name %)}) tools)
        history! #(swap! db* update-in [:chats "chat" :messages] conj %)
        waiting (promise)
        status #(get-in @db* [:chats "chat" :tool-calls % :status])]
    (swap! db* assoc-in [:chats "chat"] {:status :running :messages []
                                         :tool-calls (zipmap ids (repeat {:status :preparing}))})
    (add-watch db* ::waiting
               (fn [_ _ _ db]
                 (doseq [id asks :when (= :waiting-approval (get-in db [:chats "chat" :tool-calls id :status]))]
                   (deliver waiting id))))
    (with-redefs [f.tools/all-tools (constantly tools)
                  m.approval/approval (fn [_ tool _ _ _ _ {:keys [trust]}]
                                        (cond (not (asks (:name tool))) :allow
                                              trust :trust/allow
                                              :else :ask))
                  f.tools/call-tool! (fn [_ _ _ id & _] (call! id))
                  f.chat.lifecycle/maybe-renew-auth-token (constantly nil)]
      (let [batch (future
                    (try
                      ((f.chat.tool-batch/on-tools-called! ctx (atom "") history! []) calls)
                      :done
                      (catch clojure.lang.ExceptionInfo e
                        (if (= "Chat prompt stopped" (ex-message e)) :stopped (throw e)))))]
        (try
          (check! {:waiting waiting :status status :batch batch
                   :answer! #(f.chat.tool-calls/transition-tool-call! db* ctx %1 %2 {:reason {:code :user}})})
          (finally
            (remove-watch db* ::waiting)
            (future-cancel batch)))))))

(deftest tool-groups-test
  (doseq [[ids parallel first-group] [[["a" "b"] #{} ["a"]]
                                     [["p1" "p2" "a" "p3"] #{"p1" "p2" "p3"} ["p1" "p2"]]]]
    (let [started (zipmap ids (repeatedly promise))
          release (promise)
          events (atom [])]
      (with-batch ids parallel #{}
        (fn [id]
          (swap! events conj [:start id])
          (deliver (started id) true)
          (when (some #{id} first-group) (deref release 10000 nil))
          (swap! events conj [:end id])
          {:contents []})
        (fn [{:keys [batch status]}]
          (doseq [id first-group] (is (true? (deref (started id) 3000 false)) id))
          (is (every? #(= :preparing (status %)) (drop (count first-group) ids)))
          (deliver release true)
          (is (= :done (deref batch 3000 :timeout)))
          (is (= (mapv (fn [id] [:start id]) (sort first-group))
                 (sort (take (count first-group) @events))))
          (is (= (mapv (fn [id] [:end id]) (sort first-group))
                 (sort (take (count first-group) (drop (count first-group) @events)))))
          (is (= (mapcat (fn [id] [[:start id] [:end id]]) (drop (count first-group) ids))
                 (drop (* 2 (count first-group)) @events)))
          (is (every? #(= :completed (status %)) ids)))))))

(defn ^:private sent-contents [id]
  (filterv #(= id (:id %)) (map :content (:chat-content-received (h/messages)))))

(deftest waiting-calls-label-test
  (with-redefs [f.tools/tool-call-summary (fn [_ _ arguments _ _ & [waiting?]]
                                            (str "Label of " (get arguments "arg") (when waiting? " waiting")))]
    (testing "only calls behind another group are shown as waiting, and each call still runs once"
      (let [release (promise)
            started (promise)]
        (with-batch ["first" "alone" "ask"] #{"first"} #{"ask"}
          (fn [id]
            (when (= "first" id)
              (deliver started true)
              (deref release 10000 nil))
            {:contents []})
          (fn [{:keys [waiting answer! batch]}]
            (is (true? (deref started 3000 false)))
            (doseq [id ["alone" "ask"]]
              (is (match? [{:type :toolCallPrepare
                            :name id
                            :arguments-text ""
                            :summary (str "Label of " id " waiting")}]
                          (sent-contents id))))
            (deliver release true)
            (is (= "ask" (deref waiting 3000 :timeout)))
            (answer! "ask" :user-approve)
            (is (= :done (deref batch 3000 :timeout)))
            ;; counted, as an instant tool can end before it's sent as running
            (is (= {:toolCallRun 1 :toolCallRunning 1 :toolCalled 1}
                   (frequencies (map :type (sent-contents "first")))))
            (doseq [id ["alone" "ask"]]
              (is (= {[:toolCallPrepare (str "Label of " id " waiting")] 1
                      [:toolCallRun (str "Label of " id)] 1
                      [:toolCallRunning (str "Label of " id)] 1
                      [:toolCalled (str "Label of " id)] 1}
                     (frequencies (map (juxt :type :summary) (sent-contents id))))))))))

    (testing "a call stopped while it waits is rejected with its own label"
      (let [started (promise)]
        (with-batch ["first" "alone"] #{"first"} #{}
          (fn [_]
            (deliver started true)
            (try (deref (promise) 10000 nil) (catch InterruptedException _))
            {:contents []})
          (fn [{:keys [batch]}]
            (is (true? (deref started 3000 false)))
            (f.chat/prompt-stop {:chat-id "chat"} (h/db*) (h/messenger) (h/config) (h/metrics))
            (is (= :stopped (deref batch 3000 :timeout)))
            (is (match? [{:type :toolCallPrepare}
                         {:type :toolCallRejected :summary "Label of alone waiting" :arguments {"arg" "alone"}}]
                        (sent-contents "alone")))))))))

(deftest before-call-at-its-turn-test
  (testing "a call's preToolCall hooks run after the earlier groups finished"
    (let [events (atom [])]
      (with-redefs [m.hooks/trigger-if-matches!
                    (fn [hook-type data & _]
                      (when (= :preToolCall hook-type)
                        (swap! events conj [:hook (:tool-name data)])))]
        (with-batch ["p1" "p2" "a" "b"] #{"p1" "p2"} #{}
          (fn [id]
            (swap! events conj [:end id])
            {:contents []})
          (fn [{:keys [batch]}]
            (is (= :done (deref batch 3000 :timeout)))
            (is (= [[:hook "p1"] [:hook "p2"]] (take 2 @events)))
            (is (= [[:hook "a"] [:end "a"] [:hook "b"] [:end "b"]] (drop 4 @events)))))))))

(deftest alone-approval-test
  (doseq [answer [:user-approve :user-reject]]
    (let [ran (atom [])]
      (with-batch ["before" "ask" "after"] #{"before" "after"} #{"ask"}
        (fn [id]
          (swap! ran conj id)
          {:contents []})
        (fn [{:keys [waiting status answer! batch]}]
          (is (= "ask" (deref waiting 3000 :timeout)))
          (is (= ["before"] @ran))
          (is (= :completed (status "before")))
          (is (= :preparing (status "after")))
          (answer! "ask" answer)
          (is (= :done (deref batch 3000 :timeout)))
          (is (= (if (= :user-approve answer) ["before" "ask" "after"] ["before" "after"]) @ran)))))))

(deftest trust-during-batch-test
  (testing "trust turned on while a call waits for approval covers the later groups"
    (let [ran (atom [])]
      (with-batch ["a" "b"] #{} #{"a" "b"}
        (fn [id]
          (swap! ran conj id)
          {:contents []})
        (fn [{:keys [waiting answer! batch]}]
          (is (= "a" (deref waiting 3000 :timeout)))
          (swap! (h/db*) assoc-in [:chats "chat" :trust] true)
          (answer! "a" :user-approve)
          (is (= :done (deref batch 3000 :timeout)))
          (is (= ["a" "b"] @ran)))))))

(deftest edit-preview-follows-previous-write-test
  (let [path (str (fs/create-temp-file {:suffix ".txt"}))
        db* (h/db*)
        ctx (assoc (h/components) :chat-id "chat" :agent :default :provider "openai")
        history! #(swap! db* update-in [:chats "chat" :messages] conj %)
        calls [{:id "write" :full-name "eca__write_file" :arguments {"path" path "content" "alpha=on\nbeta=on\n"}}
               {:id "edit" :full-name "eca__edit_file" :arguments {"path" path "original_content" "on"
                                                                  "new_content" "off" "all_occurrences" true}}]
        waiting (promise)]
    (try
      (spit path "alpha=off\nbeta=on\n")
      (swap! db* assoc-in [:chats "chat"] {:status :running :messages []
                                           :tool-calls {"write" {:status :preparing} "edit" {:status :preparing}}})
      (add-watch (:messages* (h/messenger)) ::preview
                 (fn [_ _ _ messages]
                   (let [{:keys [id type details]} (:content (peek (:chat-content-received messages)))]
                     (when (and (= "edit" id) (= :toolCallRun type))
                       (deliver waiting details)))))
      (with-redefs [m.approval/approval (fn [_ tool & _] (if (= "edit_file" (:name tool)) :ask :allow))
                    f.chat.lifecycle/maybe-renew-auth-token (constantly nil)]
        (let [batch (future ((f.chat.tool-batch/on-tools-called! ctx (atom "") history! []) calls))]
          (try
            (let [preview (deref waiting 5000 :timeout)]
              (is (match? {:linesAdded 2 :linesRemoved 2 :diff string?} preview))
              (f.chat.tool-calls/transition-tool-call! db* ctx "edit" :user-approve)
              (is (not= :timeout (deref batch 5000 :timeout)))
              (is (= "alpha=off\nbeta=off\n" (slurp path)))
              (is (= [(:diff preview) (:diff preview)]
                     (for [{:keys [content]} (get-in @db* [:chats "chat" :messages])
                           :when (= "edit" (:id content))]
                       (get-in content [:details :diff])))))
            (finally (future-cancel batch)))))
      (finally
        (remove-watch (:messages* (h/messenger)) ::preview)
        (fs/delete-if-exists path)))))

(deftest failed-alone-test
  (let [ran (atom [])]
    (with-batch ["a" "b"] #{} #{}
      (fn [id]
        (swap! ran conj id)
        {:error (= "a" id) :contents []})
      (fn [{:keys [batch]}]
        (is (= :done (deref batch 3000 :timeout)))
        (is (= ["a" "b"] @ran))))))

(deftest stop-batch-test
  (doseq [[parallel asks] [[#{} #{"a" "b"}] [#{"a" "b"} #{"a" "b"}] [#{} #{}]]]
    (let [started (promise)
          ran (atom [])]
      (with-batch ["a" "b"] parallel asks
        (fn [id]
          (swap! ran conj id)
          (deliver started id)
          (try (deref (promise) 10000 nil) (catch InterruptedException _))
          {:contents []})
        (fn [{:keys [waiting status batch]}]
          (is (= "a" (deref (if (seq asks) waiting started) 3000 :timeout)))
          (is (= :preparing (status "b")))
          (f.chat/prompt-stop {:chat-id "chat"} (h/db*) (h/messenger) (h/config) (h/metrics))
          (is (= :stopped (deref batch 3000 :timeout)))
          (is (= (if (seq asks) [] ["a"]) @ran))
          (is (not-any? #(= "b" (get-in % [:content :id])) (get-in (h/db) [:chats "chat" :messages])))
          (is (= [:toolCallRejected] (for [{:keys [content]} (:chat-content-received (h/messages))
                                           :when (= "b" (:id content))]
                                       (:type content)))))))))

(deftest stop-waits-for-worker-test
  (let [started (promise)
        in-hook (promise)
        release (promise)]
    (with-redefs [m.hooks/post-tool-call (fn [& _] (deliver in-hook true) (deref release 10000 nil) nil)]
      (with-batch ["a"] #{} #{}
        (fn [_]
          (deliver started true)
          (try (deref (promise) 10000 nil) (catch InterruptedException _))
          {:contents []})
        (fn [{:keys [batch]}]
          (is (true? (deref started 3000 false)))
          (f.chat/prompt-stop {:chat-id "chat"} (h/db*) (h/messenger) (h/config) (h/metrics))
          (is (true? (deref in-hook 3000 false)))
          (is (= :waiting (deref batch 300 :waiting)))
          (deliver release true)
          (is (= :stopped (deref batch 3000 :timeout))))))))

(deftest stop-during-start-test
  ;; Stop arrives during approval setup, notification or worker registration.
  (doseq [[stop-at state] [[:init-approval-promise {:status :rejected}]
                           [:send-toolCallRun {:status :rejected}]
                           [:add-future {:status :completed :error true
                                         :outputs [{:type :text :text "Tool call was stopped."}]}]]]
    (let [execute @#'f.chat.tool-calls/execute-action!
          ran (atom [])]
      (with-redefs [m.hooks/post-tool-call (fn [& _] (swap! ran conj :post-tool-call) nil)
                    f.chat.tool-calls/execute-action!
                    (fn [action & args]
                      (when (= stop-at action)
                        (f.chat/prompt-stop {:chat-id "chat"} (h/db*) (h/messenger) (h/config) (h/metrics)))
                      (apply execute action args))]
        (with-batch ["a" "b"] #{} #{}
          (fn [id] (swap! ran conj id) {:contents []})
          (fn [{:keys [batch]}]
            (is (= :stopped (deref batch 3000 :timeout)))
            (is (empty? @ran) "neither the handler nor its postToolCall hook ran")
            (is (= :toolCallRejected (last (for [{:keys [content]} (:chat-content-received (h/messages))
                                                  :when (= "a" (:id content))]
                                              (:type content)))))
            (when (= :rejected (:status state))
              (is (= :user-prompt-stop (get-in (h/db) [:chats "chat" :messages 1 :content :rejection-reason]))))
            (is (match? state (f.chat.tool-calls/get-tool-call-state (h/db) "chat" "a")))))))))

(deftest report-tool-call-progress!-test
  (let [chat-id "test-chat"
        progress {:progress 3 :total 10 :message "Indexing"}
        setup! (fn [status]
                 (h/reset-components!)
                 (swap! (h/db*) assoc-in [:chats chat-id :tool-calls "call-1"]
                        {:status status :name "index" :server "srv" :origin :mcp
                         :arguments {"path" "."} :summary "Indexing repo"})
                 {:db* (h/db*) :chat-id chat-id :messenger (h/messenger)})]
    (testing "an executing call stores progress and re-sends toolCallRunning with it"
      (let [chat-ctx (setup! :executing)]
        (f.chat.tool-calls/report-tool-call-progress! (:db* chat-ctx) chat-ctx "call-1" progress)
        (is (= progress (:progress (f.chat.tool-calls/get-tool-call-state @(:db* chat-ctx) chat-id "call-1"))))
        (is (match? [{:type :toolCallRunning :id "call-1" :name "index" :server "srv" :origin :mcp
                      :arguments {"path" "."} :summary "Indexing repo" :progress progress}]
                    (->> (h/messages) :chat-content-received (mapv :content))))))

    (testing "progress is ignored once the call is no longer executing"
      (doseq [status [:stopping :cleanup :completed]]
        (let [chat-ctx (setup! status)]
          (f.chat.tool-calls/report-tool-call-progress! (:db* chat-ctx) chat-ctx "call-1" progress)
          (is (nil? (:progress (f.chat.tool-calls/get-tool-call-state @(:db* chat-ctx) chat-id "call-1"))))
          (is (= status (:status (f.chat.tool-calls/get-tool-call-state @(:db* chat-ctx) chat-id "call-1"))))
          (is (empty? (:chat-content-received (h/messages)))))))))

(deftest send-toolCalled-image-content-emission-test
  (testing "image outputs are split into separate ChatImageContent events"
    (h/reset-components!)
    (let [chat-ctx {:chat-id "chat-1" :messenger (h/messenger)}
          event-data {:name "create-image"
                      :origin :mcp
                      :server "openai-image"
                      :arguments {:prompt "knight"}
                      :total-time-ms 1234
                      :outputs [{:type :text :text "ok"}
                                {:type :image :media-type "image/png" :base64 "AAAA"}
                                {:type :image :media-type "image/jpeg" :base64 "BBBB"}]}]
      (#'f.chat.tool-calls/execute-action! :send-toolCalled (h/db*) chat-ctx "call-42" event-data)
      (let [events (->> (h/messages) :chat-content-received (mapv :content))]
        (is (= 3 (count events))
            "expects 1 toolCalled + 2 image events")
        (is (match? {:type :toolCalled
                     :id "call-42"
                     :outputs [{:type :text :text "ok"}]}
                    (first events))
            "toolCalled :outputs is text-only per protocol")
        (is (match? {:type :image :media-type "image/png" :base64 "AAAA"}
                    (second events)))
        (is (match? {:type :image :media-type "image/jpeg" :base64 "BBBB"}
                    (nth events 2))))))

  (testing "no images preserves prior single-event behavior"
    (h/reset-components!)
    (let [chat-ctx {:chat-id "chat-1" :messenger (h/messenger)}
          event-data {:name "shell_command"
                      :origin :native
                      :server "eca"
                      :arguments {}
                      :total-time-ms 7
                      :outputs [{:type :text :text "done"}]}]
      (#'f.chat.tool-calls/execute-action! :send-toolCalled (h/db*) chat-ctx "call-43" event-data)
      (let [events (->> (h/messages) :chat-content-received (mapv :content))]
        (is (= 1 (count events)))
        (is (match? {:type :toolCalled
                     :outputs [{:type :text :text "done"}]}
                    (first events)))))))

(deftest post-tool-call-stop-info-test
  (let [prompt-id "prompt-2"]
    ;; [tool-calls => expected stop info]
    (are [tool-calls expected] (= expected (#'f.chat.tool-batch/post-tool-call-stop-info tool-calls prompt-id))
      ;; empty tool-calls map reports no stop
      {} {:stop-turn? false :stop-reason nil :ended-by nil}
      ;; no hook requested a stop
      {"t1" {:status :completed}} {:stop-turn? false :stop-reason nil :ended-by nil}
      ;; stale stop from an older prompt is ignored
      {"t1" {:post-tool-call-stop? true
             :post-tool-call-stop-prompt-id "prompt-1"
             :post-tool-call-stop-reason "old halt"
             :post-tool-call-stop-ended-by {:module :eca/hooks :by "hook 'old-redact'"}}}
      {:stop-turn? false :stop-reason nil :ended-by nil}
      ;; stop without prompt id is ignored; postToolCall stops are current-turn only
      {"t1" {:post-tool-call-stop? true}} {:stop-turn? false :stop-reason nil :ended-by nil}
      ;; current prompt stop requested without a reason
      {"t1" {:post-tool-call-stop? true
             :post-tool-call-stop-prompt-id prompt-id}} {:stop-turn? true :stop-reason nil :ended-by nil}
      ;; current prompt stop requested with a reason
      {"t1" {:post-tool-call-stop? true
             :post-tool-call-stop-prompt-id prompt-id
             :post-tool-call-stop-reason "halt"
             :post-tool-call-stop-ended-by {:module :eca/hooks :by "hook 'redact'"}}}
      {:stop-turn? true :stop-reason "halt" :ended-by {:module :eca/hooks :by "hook 'redact'"}})

    (testing "reason is found even when it lives on a different current-prompt tool-call than the first stop flag"
      (is (match? {:stop-turn? true :stop-reason "halt"}
                  (#'f.chat.tool-batch/post-tool-call-stop-info
                   (array-map "t1" {:post-tool-call-stop? true
                                    :post-tool-call-stop-prompt-id prompt-id}
                              "t2" {:post-tool-call-stop? true
                                    :post-tool-call-stop-prompt-id prompt-id
                                    :post-tool-call-stop-reason "halt"})
                   prompt-id))))

    (testing "old prompt stop does not leak when a later tool call has no stop"
      (is (= {:stop-turn? false :stop-reason nil :ended-by nil}
             (#'f.chat.tool-batch/post-tool-call-stop-info
              (array-map "old" {:post-tool-call-stop? true
                                :post-tool-call-stop-prompt-id "prompt-1"
                                :post-tool-call-stop-reason "old halt"}
                         "current" {:status :completed})
              prompt-id))))))

(deftest emit-tool-called-tags-stop-with-prompt-id-test
  (testing "a postToolCall continue:false stop state is scoped to the current prompt"
    (h/reset-components!)
    (let [db* (h/db*)]
      (swap! db* assoc-in [:chats "chat-1" :tool-calls "tool-1"] {:status :completed})
      (with-redefs-fn {#'m.hooks/post-tool-call (constantly {:stop "halt" :by "hook 'guard'"})}
        (fn []
          (#'f.chat.tool-calls/execute-action! :emit-tool-called
                                               db*
                                               {:chat-id "chat-1"
                                                :prompt-id "prompt-2"
                                                :db* db*
                                                :config (h/config)
                                                :messenger (h/messenger)}
                                               "tool-1"
                                               {:full-name "eca__shell_command" :server "eca" :arguments {}
                                                :outputs [{:type :text :text "ok"}]})))
      (is (match? {:post-tool-call-stop? true
                   :post-tool-call-stop-prompt-id "prompt-2"
                   :post-tool-call-stop-reason "halt"
                   :post-tool-call-stop-ended-by {:module :eca/hooks :by "hook 'guard'"}}
                  (get-in @db* [:chats "chat-1" :tool-calls "tool-1"]))))))

(deftest rejected-tool-call-output-contents-test
  (testing "states the call did not run and made no changes (#507)"
    (let [text (-> (#'f.chat.tool-batch/rejected-tool-call-output-contents "Tool call rejected by user choice")
                   first
                   :text)]
      (is (string/includes? text "did NOT run"))
      (is (string/includes? text "made NO changes"))
      (is (string/includes? text "Reason: Tool call rejected by user choice"))))
  (testing "omits the reason line when there is no reason text"
    (let [text (-> (#'f.chat.tool-batch/rejected-tool-call-output-contents "  ") first :text)]
      (is (string/includes? text "did NOT run"))
      (is (not (string/includes? text "Reason:"))))))

(def ^:private invalid-arguments-error
  "Unexpected end-of-input: was expecting closing quote for a string value. The arguments ended with: {\"path\":\"/tmp/a")

(defn ^:private invalid-call
  "A tool call as providers pass it when its arguments were not valid JSON."
  [id]
  {:id id :full-name "eca__test_tool" :arguments {} :arguments-error invalid-arguments-error})

(defn ^:private valid-call [id]
  {:id id :full-name "eca__test_tool" :arguments {"path" "/tmp/a"}})

(defn ^:private run-tool-rounds!
  "Passes each of `rounds` (the tool calls of one LLM response) to the same
   on-tools-called! fn, as the tool loop of one prompt does. `approval` is the
   approval of the calls with valid arguments; `chat` and `ctx` are added to
   the chat's state and to the chat-ctx.
   Returns {:results :called-arguments :approval-count :hook-types}."
  [{:keys [rounds approval chat ctx call!] :or {approval :allow}}]
  (h/reset-components!)
  (let [chat-id "test-chat"
        db* (h/db*)
        _ (swap! db* (fn [db]
                       (reduce (fn [db {:keys [id]}]
                                 (assoc-in db [:chats chat-id :tool-calls id :status] :preparing))
                               (assoc-in db [:chats chat-id] (merge {:status :running :messages []} chat))
                               (apply concat rounds))))
        chat-ctx (merge {:db* db*
                         :config (h/config)
                         :chat-id chat-id
                         :provider "openai"
                         :agent :default
                         :messenger (h/messenger)
                         :metrics (h/metrics)}
                        ctx)
        add-to-history! (fn [msg]
                          (swap! db* update-in [:chats chat-id :messages] (fnil conj []) msg))
        called-arguments* (atom [])
        approval-count* (atom 0)
        hook-types* (atom [])]
    (with-redefs [f.tools/all-tools (constantly [{:name "test_tool"
                                                  :full-name "eca__test_tool"
                                                  :origin :eca
                                                  :server {:name "eca"}}])
                  m.approval/approval (fn [& _]
                                        (swap! approval-count* inc)
                                        approval)
                  m.hooks/trigger-if-matches! (fn [hook-type & _]
                                                (swap! hook-types* conj hook-type)
                                                nil)
                  f.tools/call-tool! (fn [_ arguments & _]
                                       (swap! called-arguments* conj arguments)
                                       (if call! (call!) {:contents [{:text "ok" :type :text}]}))
                  f.tools/tool-call-details-before-invocation (fn [_ arguments & _]
                                                                (when (empty? arguments)
                                                                  (throw (ex-info "details need valid arguments" {}))))
                  f.tools/tool-call-details-after-invocation (constantly nil)
                  f.tools/tool-call-summary (constantly "Test tool")
                  f.chat.lifecycle/maybe-renew-auth-token (fn [_] nil)]
      (let [on-tools-called (f.chat.tool-batch/on-tools-called! chat-ctx (atom "") add-to-history! [])]
        {:results (mapv on-tools-called rounds)
         :called-arguments @called-arguments*
         :approval-count @approval-count*
         :hook-types @hook-types*}))))

(deftest tool-worker-failure-after-result-test
  (with-redefs [f.chat.lifecycle/send-content! (fn [_ _ {:keys [type]}]
                                                (when (= :toolCalled type)
                                                  (throw (ex-info "Notification failed" {}))))]
    (let [{:keys [results]} (run-tool-rounds! {:rounds [[(valid-call "call-1")]]})]
      (is (match? [{:new-messages [{:role "tool_call"}
                                   {:role "tool_call_output" :content {:output {:contents [{:text "ok"}]}}}]}]
                  results)))))

(deftest tool-worker-failure-before-result-stops-turn-test
  (let [{:keys [results called-arguments]}
        (run-tool-rounds! {:rounds [[(valid-call "call-1") (valid-call "call-2")]]
                           :call! #(throw (OutOfMemoryError.))})]
    (is (= [nil] results) "Don't request another response without a tool result")
    (is (= 1 (count called-arguments)) "Don't run the next tool")
    (is (match? {:status :idle
                 :prompt-error {:message #"OutOfMemoryError"}
                 :tool-calls {"call-1" {:status :completed :error true}
                              "call-2" {:status :completed}}}
                (get-in (h/db) [:chats "test-chat"])))))

(deftest on-tools-called!-invalid-arguments-test
  (testing "a call with invalid JSON arguments is rejected with the error as its result, and the turn goes on"
    (let [{:keys [results called-arguments approval-count hook-types]}
          (run-tool-rounds! {:rounds [[(invalid-call "call-1")]]})
          chat (get-in (h/db) [:chats "test-chat"])]
      (is (match? [{:tools some? :new-messages some?}] results)
          "the LLM gets the error and can send the call again")
      (is (empty? called-arguments) "the tool must not run without valid arguments")
      (is (zero? approval-count) "there is nothing valid to approve")
      (is (not-any? #{:preToolCall :postToolCall} hook-types))
      (is (match? [{:role "tool_call" :content {:id "call-1" :arguments {}}}
                   {:role "tool_call_output"
                    :content {:id "call-1"
                              :output {:error true
                                       :contents [{:type :text
                                                   :text #(and (string/includes? % "did NOT run")
                                                               (string/includes? % "not valid JSON")
                                                               (string/includes? % invalid-arguments-error))}]}}}]
                  (:messages chat)))
      (is (= :rejected (get-in chat [:tool-calls "call-1" :status])))
      (is (match? (m/embeds [{:role :assistant
                              :content {:type :toolCallRejected :id "call-1" :reason :invalidArguments}}])
                  (:chat-content-received (h/messages)))
          "clients must not keep showing the call as being prepared")
      (is (nil? (:prompt-error chat)))))

  (testing "the calls with valid arguments in the same response still run"
    (let [{:keys [results called-arguments]}
          (run-tool-rounds! {:rounds [[(valid-call "call-1") (invalid-call "call-2")]]})]
      (is (match? [{:new-messages some?}] results))
      (is (= [{"path" "/tmp/a"}] called-arguments))
      (is (= :completed (get-in (h/db) [:chats "test-chat" :tool-calls "call-1" :status])))
      (is (= :rejected (get-in (h/db) [:chats "test-chat" :tool-calls "call-2" :status])))
      (is (= [:toolCallRun :toolCallRejected] (map :type (sent-contents "call-2")))
          "a call that won't run is not shown as waiting")))

  (testing "a rejection of another call in the same response still asks the user what to do"
    (let [{:keys [results]}
          (run-tool-rounds! {:approval :deny
                             :rounds [[(valid-call "call-1") (invalid-call "call-2")]]})]
      (is (= [nil] results) "the turn ends for the user's input, as without the invalid call")
      (is (match? (m/embeds [{:role :system
                              :content {:type :text :text "Tell ECA what to do differently for the rejected tool(s)"}}])
                  (:chat-content-received (h/messages))))
      (is (nil? (get-in (h/db) [:chats "test-chat" :prompt-error])))))

  (testing "the turn fails when the LLM sends invalid arguments 3 responses in a row, after the valid calls ran"
    (let [{:keys [results called-arguments]}
          (run-tool-rounds! {:rounds [[(invalid-call "call-1")]
                                      [(invalid-call "call-2")]
                                      [(valid-call "call-3") (invalid-call "call-4")]]})
          chat (get-in (h/db) [:chats "test-chat"])]
      (is (match? [some? some? nil] results))
      (is (= [{"path" "/tmp/a"}] called-arguments))
      (is (match? {:message #"invalid JSON arguments 3 times in a row"
                   :error-type :invalid-tool-arguments}
                  (:prompt-error chat))
          "a subagent must report this as a failure, not as its result")
      (is (= :idle (:status chat)))
      (is (match? (m/embeds [{:role :system
                              :content {:type :text :text #"invalid JSON arguments 3 times in a row"}}])
                  (:chat-content-received (h/messages))))))

  (testing "a response without invalid arguments starts the count again"
    (let [{:keys [results]}
          (run-tool-rounds! {:rounds [[(invalid-call "call-1")]
                                      [(invalid-call "call-2")]
                                      [(valid-call "call-3")]
                                      [(invalid-call "call-4")]
                                      [(invalid-call "call-5")]]})]
      (is (every? some? results))
      (is (nil? (get-in (h/db) [:chats "test-chat" :prompt-error])))))

  (testing "failing while compacting ends the compaction too, so the chat is not stuck in it"
    (let [{:keys [results]}
          (run-tool-rounds! {:chat {:auto-compacting? true}
                             :ctx {:on-finished-side-effect #(throw (ex-info "the compaction must not be applied" {}))}
                             :rounds [[(invalid-call "call-1")]
                                      [(invalid-call "call-2")]
                                      [(invalid-call "call-3")]]})
          chat (get-in (h/db) [:chats "test-chat"])]
      (is (match? [some? some? nil] results))
      (is (nil? (:auto-compacting? chat)))
      (is (some? (:prompt-error chat)))
      (is (= :idle (:status chat))))))

(deftest rejected-reason-reaches-clients-test
  (testing "a tool call denied by the config is rejected with that reason, not as rejected by the user"
    (run-tool-rounds! {:approval :deny :rounds [[(valid-call "call-1")]]})
    (is (match? (m/embeds [{:role :assistant
                            :content {:type :toolCallRejected :id "call-1" :reason :userConfigDeny}}])
                (:chat-content-received (h/messages)))))

  (testing "an unresolved tool keeps the name and origin sent during preparation"
    (run-tool-rounds! {:approval :deny
                       :chat {:tool-calls {"call-1" {:name "gone" :origin :unknown}}}
                       :rounds [[(assoc (valid-call "call-1") :full-name "gone")]]})
    (is (match? [{:type :toolCallRun :name "gone" :origin :unknown}
                 {:type :toolCallRejected :name "gone" :origin :unknown}]
                (filter #(= "call-1" (:id %)) (map :content (:chat-content-received (h/messages)))))))

  (testing "a reopened chat shows it rejected too, with what clients showed of it live"
    (run-tool-rounds! {:approval :deny :rounds [[(valid-call "call-1")]]})
    (let [shown {:id "call-1" :name "test_tool" :server "eca" :origin :eca :summary "Test tool"}
          messages (get-in (h/db) [:chats "test-chat" :messages])]
      (is (match? (m/prefix [{:role "tool_call" :content shown}
                             {:role "tool_call_output" :content (assoc shown :rejection-reason :user-config-deny)}])
                  messages))
      (is (match? (m/prefix [(assoc shown :type :toolCallPrepare)
                             (assoc shown :type :toolCallRun)
                             (assoc shown :type :toolCallRejected :reason :userConfigDeny)])
                  (mapv :content (f.chat.replay/messages->contents messages {:chat-id "test-chat" :db (h/db)})))))))

(deftest invalid-arguments-tool-call-output-contents-test
  (let [text (-> (#'f.chat.tool-batch/invalid-arguments-tool-call-output-contents invalid-arguments-error) first :text)]
    (is (string/includes? text "did NOT run"))
    (is (string/includes? text "made NO changes"))
    (is (string/includes? text invalid-arguments-error))
    (is (string/includes? text "send it again with valid JSON arguments"))
    (is (not (re-find #"(?i)split|shorter|smaller" text))
        "no advice to split the call: for compact_chat only the last call would count")))

(def ^:private write-file-tool
  {:name "write_file" :full-name "fs__write_file" :origin :mcp :server {:name "fs"}})

(deftest decide-tool-call-action-remembered-approval-covers-test
  (let [tool-call {:id "call-1" :full-name "fs__write_file" :arguments {"path" "/tmp/a"}}
        chat-id "test-chat"]
    (testing "a call asking by the config rules is covered once its tool is remembered"
      (h/reset-components!)
      (with-redefs [m.hooks/trigger-if-matches! (fn [_ _ _ _ _] nil)]
        (let [{:keys [decision remembered-approval-covers?]}
              (#'f.chat.tool-batch/decide-tool-call-action tool-call [write-file-tool] (h/db) (h/config) :default chat-id)]
          (is (= :ask decision))
          (is (false? (remembered-approval-covers? (h/db))))
          (swap! (h/db*) assoc-in [:chats chat-id :remembered-approvals "fs__write_file" :remember-to-approve?] true)
          (is (true? (remembered-approval-covers? (h/db)))))))

    (testing "a call the rules allow and a hook asked for is not covered"
      (h/reset-components!)
      (with-redefs [m.approval/approval (constantly :allow)
                    m.hooks/trigger-if-matches! (fn [_ _ {:keys [on-after-action]} _ _]
                                                  (on-after-action {:exit 0 :parsed {"approval" "ask"}}))]
        (let [plan (#'f.chat.tool-batch/decide-tool-call-action tool-call [write-file-tool] (h/db) (h/config) :default chat-id)]
          (is (= :ask (:decision plan)))
          (is (nil? (:remembered-approval-covers? plan))))))))

(deftest on-tools-called!-approve-and-remember-covers-later-calls-of-the-batch-test
  (doseq [[answer expected] [[:remember ["a" "b"]] [:once ["a"]] [:reject []]]]
    (h/reset-components!)
    (let [db* (h/db*)
          ctx (assoc (h/components) :chat-id "chat" :provider "openai" :agent :default)
          prepared (assoc write-file-tool :status :preparing :server "fs")
          history! #(swap! db* update-in [:chats "chat" :messages] conj %)
          calls (mapv (fn [id] {:id id :full-name "fs__write_file" :arguments {"path" id}}) ["a" "b"])
          ran (atom [])
          requested (promise)
          send! f.chat.lifecycle/send-content!
          reply! (fn [handler id & [save]]
                   (handler {:chat-id "chat" :tool-call-id id :save save} db* (h/messenger) (h/config) (h/metrics)))]
      (swap! db* assoc-in [:chats "chat"] {:status :running :messages [] :tool-calls {"a" prepared "b" prepared}})
      (with-redefs [f.tools/all-tools (constantly [write-file-tool])
                    f.tools/call-tool! (fn [_ args & _] (swap! ran conj (get args "path")) {:contents []})
                    f.chat.lifecycle/maybe-renew-auth-token (constantly nil)
                    f.chat.lifecycle/send-content!
                    (fn [chat-ctx role {:keys [type manual-approval id] :as content}]
                      (send! chat-ctx role content)
                      (when (and (= :toolCallRun type) manual-approval)
                        ;; An automated client can reply before the notification returns.
                        (cond
                          (= "b" id) (reply! f.chat/tool-call-reject id)
                          (= :remember answer) (deliver requested true)
                          :else (do (reply! (if (= :once answer) f.chat/tool-call-approve f.chat/tool-call-reject) id)
                                    (reply! f.chat/tool-call-approve id "session")))))]
        (let [batch (future ((f.chat.tool-batch/on-tools-called! ctx (atom "") history! []) calls))]
          (try
            (when (= :remember answer)
              ;; A separate thread answers while the batch is free to continue. #707
              (is (true? (deref requested 3000 false)))
              (reply! f.chat/tool-call-approve "a" "session"))
            (is (not= ::timeout (deref batch 3000 ::timeout)))
            (finally (future-cancel batch))))
        (is (= expected @ran))
        (is (= [["a" true] ["b" (not= :remember answer)]]
               (for [{:keys [content]} (:chat-content-received (h/messages))
                     :when (= :toolCallRun (:type content))]
                 [(:id content) (:manual-approval content)])))
        (is (= (if (= :remember answer) :user-config-allow :user-choice-deny)
               (get-in @db* [:chats "chat" :tool-calls "b" :decision-reason :code])))))))

(deftest stop-during-approve-and-remember-test
  (doseq [stop-at [:chat :tool]]
    (let [db* (h/db*)
          approved?* (promise)
          call {:status :waiting-approval :approved?* approved?* :origin :native
                :full-name "eca__shell_command" :arguments {"command" "git status"}}]
      (swap! db* assoc-in [:chats "chat"] {:status :running :tool-calls {"a" call}})
      (with-redefs [f.tools/tool-approval-keys
                    (fn [& _]
                      ;; Stop marks the chat first, then visits each tool.
                      (case stop-at
                        :chat (swap! db* assoc-in [:chats "chat" :status] :stopping)
                        :tool (f.chat/prompt-stop {:chat-id "chat"} db* (h/messenger) (h/config) (h/metrics)))
                      {:keys #{"git status"} :complete? true})]
        (f.chat/tool-call-approve {:chat-id "chat" :tool-call-id "a" :save "session"}
                                  db* (h/messenger) (h/config) (h/metrics)))
      (is (= (if (= :chat stop-at) ::pending false) (deref approved?* 0 ::pending)))
      (is (nil? (get-in @db* [:chats "chat" :remembered-approvals]))))))

(deftest tool-call-approve-and-remember-approves-waiting-calls-test
  (testing "approving & remembering approves the session's waiting calls it covers"
    (h/reset-components!)
    (let [config (h/config)
          delete-tool {:name "delete_file" :full-name "fs__delete_file" :origin :mcp :server {:name "fs"}}
          waiting (fn [chat-id tool & [{:keys [covered?] :or {covered? true}}]]
                    (cond-> {:status :waiting-approval
                             :name (:name tool) :full-name (:full-name tool) :server "fs" :origin :mcp
                             :arguments {"path" "/tmp/a"}
                             :approved?* (promise)}
                      covered? (assoc :remembered-approval-covers?
                                      (fn [db]
                                        (#'m.approval/remembered-approval-covers?
                                         [write-file-tool delete-tool] tool {"path" "/tmp/a"} db config :default chat-id)))))]
      (swap! (h/db*) assoc :chats
             {"parent" {:id "parent" :tool-calls {"t1" (waiting "parent" write-file-tool)}}
              "sub" {:id "sub" :parent-chat-id "parent"
                     :tool-calls {"t2" (waiting "sub" write-file-tool)
                                  "t3" (waiting "sub" write-file-tool {:covered? false})
                                  "t4" (waiting "sub" delete-tool)}}
              "other" {:id "other" :tool-calls {"t5" (waiting "other" write-file-tool)}}})
      (let [execute! @#'f.chat.tool-calls/execute-action!]
        (with-redefs [f.chat.tool-calls/execute-action!
                      (fn [action db* ctx id data]
                        (when (and (= "t1" id) (= :deliver-approval-true action))
                          (is (true? (get-in @db* [:chats "parent" :remembered-approvals "fs__write_file" :remember-to-approve?]))
                              "the permission must be visible before the batch wakes up"))
                        (execute! action db* ctx id data))]
          (f.chat/tool-call-approve {:chat-id "parent" :tool-call-id "t1" :save "session"}
                                    (h/db*) (h/messenger) config (h/metrics))))
      (let [state (fn [chat-id id] (f.chat.tool-calls/get-tool-call-state (h/db) chat-id id))
            approved? (fn [chat-id id] (deref (:approved?* (state chat-id id)) 0 ::pending))]
        (is (= :execution-approved (:status (state "parent" "t1"))))
        (is (= :execution-approved (:status (state "sub" "t2"))) "a subagent's call of the remembered tool")
        (is (true? (approved? "sub" "t2")))
        (is (= :waiting-approval (:status (state "sub" "t3"))) "a call a hook asked for keeps asking")
        (is (= :waiting-approval (:status (state "sub" "t4"))) "another tool keeps asking")
        (is (= :waiting-approval (:status (state "other" "t5"))) "another chat session keeps asking")
        (is (= ::pending (approved? "other" "t5")))))))

(deftest transition-tool-call!-concurrent-events-test
  (testing "of two concurrent approvals only one transitions the call"
    (h/reset-components!)
    (let [chat-id "test-chat"
          approved?* (promise)
          chat-ctx {:db* (h/db*) :chat-id chat-id :messenger (h/messenger) :config (h/config) :metrics (h/metrics)}]
      (dotimes [_ 50]
        (swap! (h/db*) assoc-in [:chats chat-id :tool-calls "call-1"]
               {:status :waiting-approval :approved?* approved?*})
        (let [start (promise)
              approve #(future
                         @start
                         (try (f.chat.tool-calls/transition-tool-call! (h/db*) chat-ctx "call-1" :user-approve
                                                        {:reason {:code :user-choice-allow :text "ok"}})
                              :transitioned
                              (catch clojure.lang.ExceptionInfo _ :invalid)))
              results [(approve) (approve)]]
          (deliver start true)
          (is (= #{:transitioned :invalid} (set (map deref results)))))))))
