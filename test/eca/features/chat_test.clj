(ns eca.features.chat-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.api :as eca]
   [eca.config :as config]
   [eca.db :as db]
   [eca.db.chats :as db.chats]
   [eca.db.io :as db.io]
   [eca.features.chat :as f.chat]
   [eca.features.chat.compaction :as f.chat.compaction]
   [eca.features.chat.history :as f.chat.history]
   [eca.features.chat.lifecycle :as f.chat.lifecycle]
   [eca.features.chat.ops :as f.chat.ops]
   [eca.features.chat.recovery :as f.chat.recovery]
   [eca.features.chat.replay :as f.chat.replay]
   [eca.features.chat.steer :as f.chat.steer]
   [eca.features.chat.tool-calls :as f.chat.tool-calls]
   [eca.features.chat.turn :as f.chat.turn]
   [eca.features.context :as f.context]
   [eca.features.prompt :as f.prompt]
   [eca.features.tools :as f.tools]
   [eca.llm-api :as llm-api]
   [eca.llm-util :as llm-util]
   [eca.logger :as logger]
   [eca.modules :as modules]
   [eca.modules.approval :as m.approval]
   [eca.modules.chat-title :as m.chat-title]
   [eca.modules.compact-as-summary :as m.compact-as-summary]
   [eca.modules.hooks :as m.hooks]
   [eca.modules.mcp :as m.mcp]
   [eca.modules.rules :as m.rules]
   [eca.modules.skills :as m.skills]
   [eca.modules.tools.shell.jobs :as m.shell.jobs]
   [eca.test-helper :as h]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]))

(deftest list-chats-test
  (testing "uses map key as :id even when value lacks an :id field
            (regression: legacy DB rows pre-date the per-chat :id field
            and would otherwise come back as :id nil, breaking chat/open)"
    (let [db {:chats {"c1" {:title "With id" :messages [{} {}] :updated-at 2}
                      "c2" {:id "stale-id" :title "Mismatched" :messages [{}] :updated-at 1}
                      "c3" {:title "Subagent" :subagent true :messages [{}] :updated-at 3}}}
          {:keys [chats]} (f.chat.ops/list-chats db {})]
      (is (= 2 (count chats)))
      (is (every? :id chats))
      (is (= ["c1" "c2"] (mapv :id chats)))))

  (testing "respects :limit"
    (let [db {:chats {"c1" {:title "a" :messages [] :updated-at 3}
                      "c2" {:title "b" :messages [] :updated-at 2}
                      "c3" {:title "c" :messages [] :updated-at 1}}}
          {:keys [chats]} (f.chat.ops/list-chats db {:limit 2})]
      (is (= 2 (count chats)))
      (is (= ["c1" "c2"] (mapv :id chats)))))

  (testing "tags inline chats with :kind"
    (let [db {:chats {"c1" {:title "regular" :messages [] :updated-at 2}
                      "c2" {:title "inline: q" :kind :inline :messages [] :updated-at 1}}}
          {:keys [chats]} (f.chat.ops/list-chats db {})]
      (is (= [nil :inline] (mapv :kind chats)))
      (is (not (contains? (first chats) :kind)))))

  (testing "tells the agent, user message count and flags of each chat, for resume pickers"
    (let [db {:chats {"hydrated" {:title "Live" :agent "plan" :updated-at 2
                                  :messages [{:role "user" :content "hi"}
                                             {:role "assistant" :content "hello"}
                                             {:role "flag" :content {:text "before refactor"}}
                                             {:role "user" :content "go"}]}
                      "index-only" {:title "On disk" :agent "code" :updated-at 1
                                    :index-only? true :message-count 9
                                    :user-message-count 3 :flags ["wip"]}}}
          {:keys [chats]} (f.chat.ops/list-chats db {})]
      (is (match? [{:id "hydrated" :agent "plan" :message-count 4
                    :user-message-count 2 :flags ["before refactor"]}
                   {:id "index-only" :agent "code" :message-count 9
                    :user-message-count 3 :flags ["wip"]}]
                  chats))))

  (testing "leaves out the agent and flags when the chat has none"
    (let [db {:chats {"c1" {:title "plain" :updated-at 1
                            :messages [{:role "user" :content "hi"}]}}}
          [chat] (:chats (f.chat.ops/list-chats db {}))]
      (is (= 1 (:user-message-count chat)))
      (is (not (contains? chat :agent)))
      (is (not (contains? chat :flags))))))

(deftest prompt-steer-test
  (let [test-config (assoc (#'config/initial-config) :env "test")]
    (testing "steered message on a running chat is queued"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "chat-1"] {:id "chat-1" :status :running})
      (f.chat/prompt-steer {:chat-id "chat-1" :message "also do X"}
                           (h/db*) (h/messenger) test-config (h/metrics))
      (is (= "also do X" (get-in @(h/db*) [:chats "chat-1" :steer-message]))))

    (testing "steered /btw is diverted to an immediate prompt instead of queued"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "chat-1"] {:id "chat-1"
                                                 :status :running
                                                 :agent "code"
                                                 :variant "high"})
      (let [prompted* (atom nil)]
        (with-redefs [f.chat/prompt (fn [params & _] (reset! prompted* params))]
          (f.chat/prompt-steer {:chat-id "chat-1" :message "/btw what is foo?"}
                               (h/db*) (h/messenger) test-config (h/metrics)))
        (is (= {:chat-id "chat-1"
                :message "/btw what is foo?"
                :agent "code"
                :variant "high"}
               @prompted*))
        (is (nil? (get-in @(h/db*) [:chats "chat-1" :steer-message])))))

    (testing "steered native command that can't run mid-turn is refused with a notice instead of queued"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "chat-1"] {:id "chat-1" :status :running})
      (f.chat/prompt-steer {:chat-id "chat-1" :message "/model openai/gpt-5.2"}
                           (h/db*) (h/messenger) test-config (h/metrics))
      (is (nil? (get-in @(h/db*) [:chats "chat-1" :steer-message])))
      (is (match? [{:role :system :content {:type :text :text #(string/includes? % "`/model` can't run while the chat is working")}}]
                  (:chat-content-received (h/messages)))))

    (testing "a steered /compact is refused while the chat compacts"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "chat-1"] {:id "chat-1" :status :running :auto-compacting? true})
      (f.chat/prompt-steer {:chat-id "chat-1" :message "/compact keep the plan"}
                           (h/db*) (h/messenger) test-config (h/metrics))
      (is (nil? (get-in @(h/db*) [:chats "chat-1" :steer-message])))
      (is (match? [{:role :system :content {:type :text :text #(string/includes? % "`/compact` can't run")}}]
                  (:chat-content-received (h/messages)))))

    (testing "steered native command that is safe mid-turn is queued for the turn boundary"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "chat-1"] {:id "chat-1" :status :running})
      (f.chat/prompt-steer {:chat-id "chat-1" :message "/costs"}
                           (h/db*) (h/messenger) test-config (h/metrics))
      (is (= "/costs" (get-in @(h/db*) [:chats "chat-1" :steer-message])))
      (is (empty? (:chat-content-received (h/messages)))))

    (testing "steered text starting with a path is still queued as plain text"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "chat-1"] {:id "chat-1" :status :running})
      (f.chat/prompt-steer {:chat-id "chat-1" :message "/path/to/file has a bug"}
                           (h/db*) (h/messenger) test-config (h/metrics))
      (is (= "/path/to/file has a bug" (get-in @(h/db*) [:chats "chat-1" :steer-message]))))

    (testing "steered message on an idle chat is dropped"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "chat-1"] {:id "chat-1" :status :idle})
      (f.chat/prompt-steer {:chat-id "chat-1" :message "hello"}
                           (h/db*) (h/messenger) test-config (h/metrics))
      (is (nil? (get-in @(h/db*) [:chats "chat-1" :steer-message]))))))

(deftest query-context-test
  (testing "preserves order and removes already added contexts"
    (with-redefs [f.context/all-contexts (fn [& _]
                                           [{:type "file" :path "/a"}
                                            {:type "directory" :path "/b"}
                                            {:type "file" :path "/a"}
                                            {:type "file" :path "/c"}])]
      (is (= {:chat-id "c1"
              :contexts [{:type "file" :path "/a"}
                         {:type "file" :path "/c"}]}
             (f.chat/query-context {:chat-id "c1"
                                    :query ""
                                    :contexts [{:type "directory" :path "/b"}]}
                                   (atom {})
                                   {}))))))

(deftest query-files-test
  (testing "preserves order and dedupes"
    (with-redefs [f.context/all-contexts (fn [& _]
                                           [{:type "file" :path "/b"}
                                            {:type "file" :path "/a"}
                                            {:type "file" :path "/b"}])]
      (is (= {:chat-id "c1"
              :files [{:type "file" :path "/b"}
                      {:type "file" :path "/a"}]}
             (f.chat/query-files {:chat-id "c1" :query "x"} (atom {}) {}))))))

(h/reset-components-before-test)

(defn ^:private prompt! [params mocks]
  (let [{:keys [chat-id] :as resp}
        (with-redefs [llm-api/sync-or-async-prompt! (:api-mock mocks)
                      llm-api/sync-prompt! (constantly nil)
                      f.tools/call-tool! (:call-tool-mock mocks)
                      f.tools/all-tools (:all-tools-mock mocks)
                      m.approval/approval (constantly :allow)
                      config/await-plugins-resolved! (constantly true)]
          (h/config! {:env "test"})
          (swap! (h/db*) update :models
                 (fn [models]
                   (merge {"openai/gpt-5.2" {:tools true}}
                          (or models {}))))
          (f.chat/prompt params (h/db*) (h/messenger) (h/config) (h/metrics)))]
    (is (match? {:chat-id string? :status :prompting} resp))
    {:chat-id chat-id}))

(defn ^:private deep-sleep
  "Sleep for the given duration in milliseconds, ignoring interrupts.
   Continues sleeping until the full duration has elapsed."
  [millis]
  (let [deadline (+ (System/currentTimeMillis) millis)]
    (loop [remaining (- deadline (System/currentTimeMillis))]
      (when (pos? remaining)
        (try
          (Thread/sleep (long remaining))
          (catch InterruptedException _))
        (recur (- deadline (System/currentTimeMillis)))))))

(deftest prompt-lazy-config-test
  (testing "user prompt is echoed and progress sent before config is resolved"
    (h/reset-components!)
    (let [messages-at-resolve* (atom nil)
          {:keys [chat-id]}
          (with-redefs [llm-api/sync-or-async-prompt! (fn [{:keys [on-first-response-received on-message-received]}]
                                                        (on-first-response-received {:type :text :text "Hey"})
                                                        (on-message-received {:type :text :text "Hey"})
                                                        (on-message-received {:type :finish}))
                        llm-api/sync-prompt! (constantly nil)
                        f.tools/all-tools (constantly [])
                        m.approval/approval (constantly :allow)
                        config/await-plugins-resolved! (constantly true)]
            (h/config! {:env "test"})
            (swap! (h/db*) update :models
                   (fn [models] (merge {"openai/gpt-5.2" {:tools true}} (or models {}))))
            (f.chat/prompt {:message "Hey!"}
                           (h/db*)
                           (h/messenger)
                           (fn []
                             (reset! messages-at-resolve* (:chat-content-received (h/messages)))
                             (h/config))
                           (h/metrics)))]
      (is (match? [{:chat-id chat-id :role :user :content {:type :text :text "Hey!"}}
                   {:chat-id chat-id :role :system :content {:type :progress :state :running :text "Loading config"}}]
                  @messages-at-resolve*))
      (is (match? {:chat-content-received
                   [{:role :user :content {:type :text :text "Hey!"}}
                    {:role :system :content {:type :progress :state :running :text "Loading config"}}
                    {:role :system :content {:type :progress :state :running :text "Waiting model"}}
                    {:role :system :content {:type :progress :state :running :text "Generating"}}
                    {:role :assistant :content {:type :text :text "Hey"}}
                    {:role :system :content {:type :progress :state :finished}}]}
                  (h/messages)))))
  (testing "config resolution failure reports the error and finishes the progress"
    (h/reset-components!)
    (let [resp (f.chat/prompt {:message "Hey!"}
                              (h/db*)
                              (h/messenger)
                              (fn [] (throw (ex-info "boom" {})))
                              (h/metrics))]
      (is (match? {:chat-id string? :model "error" :status :error} resp))
      (is (match? {:chat-content-received
                   [{:role :user :content {:type :text :text "Hey!"}}
                    {:role :system :content {:type :progress :state :running :text "Loading config"}}
                    {:role :system :content {:type :text :text #"^Error: boom"}}
                    {:role :system :content {:type :progress :state :finished}}]}
                  (h/messages))))))

(deftest prompt-subscription-quota-test
  (let [api-mock (fn [{:keys [on-first-response-received on-message-received on-usage-updated on-response-headers]}]
                   (on-response-headers {"x-codex-primary-used-percent" "42"
                                         "x-codex-primary-window-minutes" "300"
                                         "x-codex-primary-reset-at" "1900000000"})
                   (on-first-response-received {:type :text :text "Hey"})
                   (on-message-received {:type :text :text "Hey"})
                   (on-usage-updated {:input-tokens 10 :output-tokens 5})
                   (on-message-received {:type :finish}))
        usage-contents #(->> (:chat-content-received (h/messages))
                             (map :content)
                             (filter (comp #{:usage} :type)))
        priced-models {"openai/gpt-5.2" {:tools true :input-token-cost 0.000001 :output-token-cost 0.000002}}]
    (testing "subscription logins get the quota instead of costs and notify the provider status"
      (h/reset-components!)
      (swap! (h/db*) assoc :models priced-models)
      (swap! (h/db*) assoc-in [:auth "openai"] {:type :auth/oauth :mode :pro :api-key "oauth-token"})
      (prompt! {:message "Hey!"} {:all-tools-mock (constantly []) :api-mock api-mock})
      (is (match? [{:session-tokens 15
                    :quota {:windows [{:id "primary" :label "5h" :used-percent 42.0 :resets-at 1900000000}]}
                    :last-message-cost m/absent
                    :session-cost m/absent}]
                  (usage-contents)))
      (is (match? [{:id "openai" :quota {:windows [{:id "primary" :used-percent 42.0}]}}]
                  (:provider-updated (h/messages)))))
    (testing "API key logins keep costs and ignore quota headers"
      (h/reset-components!)
      (swap! (h/db*) assoc :models priced-models)
      (swap! (h/db*) assoc-in [:auth "openai"] {:type :auth/token :api-key "sk-key"})
      (prompt! {:message "Hey!"} {:all-tools-mock (constantly []) :api-mock api-mock})
      (is (match? [{:session-tokens 15 :session-cost "0.00002" :quota m/absent}]
                  (usage-contents)))
      (is (empty? (:provider-updated (h/messages))))
      (is (nil? (get-in (h/db) [:provider-quotas "openai"]))))))

(deftest prompt-basic-test
  (testing "Simple hello"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "Hey!"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received
                         on-message-received]}]
              (on-first-response-received {:type :text :text "Hey"})
              (on-message-received {:type :text :text "Hey"})
              (on-message-received {:type :text :text " you!"})
              (on-message-received {:type :finish}))})]
      (is (match?
           {chat-id {:id chat-id
                     :messages [{:role "user" :content [{:type :text :text "Hey!"}]}
                                {:role "assistant" :content [{:type :text :text "Hey you!"}]}]}}
           (:chats (h/db))))
      (is (match?
           {:chat-content-received
            [{:chat-id chat-id
              :content {:type :text :text "Hey!"}
              :role :user}
             {:chat-id chat-id
              :content {:type :progress :state :running :text "Waiting model"}
              :role :system}
             {:chat-id chat-id
              :content {:type :progress :state :running :text "Generating"}
              :role :system}
             {:chat-id chat-id
              :content {:type :text :text "Hey"}
              :role :assistant}
             {:chat-id chat-id
              :content {:type :text :text " you!"}
              :role :assistant}
             {:chat-id chat-id
              :content {:state :finished :type :progress}
              :role :system}]}
           (h/messages)))))
  (testing "LLM error"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "Hey!"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-error]}]
              (on-error {:message "Error from mocked API"}))})]
      (is (match?
           {chat-id {:id chat-id :messages [{:role "user" :content [{:type :text :text "Hey!"}]}]}}
           (:chats (h/db)))
          "the unanswered message is kept so the next prompt and /resume still have it (eca-intellij#27)")
      (is (match?
           {:chat-content-received
            [{:chat-id chat-id
              :content {:type :text :text "Hey!"}
              :role :user}
             {:chat-id chat-id
              :content {:type :progress :state :running :text "Waiting model"}
              :role :system}
             {:chat-id chat-id
              :content {:type :text :text "Error from mocked API"}
              :role :system}
             {:chat-id chat-id
              :content {:state :finished :type :progress}
              :role :system}]}
           (h/messages))))))

(deftest terminal-prompt-error-test
  (testing "records a terminal provider error after chat recovery is exhausted"
    (h/reset-components!)
    (let [attempts* (atom 0)
          {:keys [chat-id]}
          (prompt!
           {:message "Investigate the failure"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-error]}]
              (swap! attempts* inc)
              (on-error {:status 503
                         :body "{\"error\":{\"message\":\"auth_unavailable: no auth available\",\"type\":\"server_error\",\"code\":\"internal_server_error\"}}"
                         :message "OpenAI response status: 503 body: auth_unavailable"}))})]
      (is (= 4 @attempts*) "one initial request plus three chat-level recovery attempts")
      (is (match? {:message "OpenAI response status: 503 body: auth_unavailable"
                   :error-type :overloaded
                   :status 503}
                  (get-in (h/db) [:chats chat-id :prompt-error])))
      (is (match? {:chat-id chat-id
                   :role :system
                   :content {:type :progress
                             :state :finished
                             :error {:message "OpenAI response status: 503 body: auth_unavailable"
                                     :type "overloaded"}}}
                  (last (:chat-content-received (h/messages))))
          "the finished progress says the turn failed, and why"))))

(deftest provider-tools-post-tool-call-test
  (h/config! {:hooks {"record" {:type "postToolCall" :matcher "llm__.*"
                                :actions [{:type "shell" :shell "true"}]}}})
  (let [hooks* (atom [])
        api-mock (fn [{:keys [on-first-response-received on-server-web-search
                             on-server-image-generation on-message-received]}]
                   (on-first-response-received)
                   (on-server-web-search {:status :started :id "ws" :name nil})
                   (on-server-web-search {:status :input-ready :id "ws"})
                   (on-server-web-search {:status :finished :id "ws"})
                   (on-server-image-generation {:status :started :id "img"})
                   (on-server-image-generation {:status :finished :id "img"})
                   (on-server-web-search {:status :started :id "custom" :name "provider_search"})
                   (on-server-web-search {:status :input-ready :id "custom"})
                   (on-server-web-search {:status :finished :id "custom"})
                   (on-message-received {:type :text :text "Done"})
                   (on-message-received {:type :finish}))
        {:keys [chat-id]}
        (with-redefs [m.hooks/run-hook-action!
                      (fn [_ _ _ {:keys [chat-id tool-call-id] :as data} db & _]
                        (swap! hooks* conj data)
                        (when (#{"ws" "custom"} tool-call-id)
                          (is (match? [{:role "server_tool_use" :content {:id tool-call-id}}
                                       {:role "server_tool_result" :content {:tool-use-id tool-call-id}}]
                                      (take-last 2 (get-in db [:chats chat-id :messages])))))
                        {:exit 0})]
          (prompt! {:message "Search and illustrate"}
                   {:all-tools-mock (constantly []) :api-mock api-mock}))
        events (group-by :id (map :content (:chat-content-received (h/messages))))
        chat (get-in (h/db) [:chats chat-id])]
    (doseq [[id tool-name] [["ws" "web_search"] ["img" "image_generation"] ["custom" "provider_search"]]]
      (is (= [:toolCallPrepare :toolCallRun :toolCallRunning :toolCalled] (mapv :type (events id))))
      (is (= #{tool-name} (set (map :name (events id))))))
    (is (match? [{:tool-call-id "ws" :tool-name "web_search" :server "llm"}
                 {:tool-call-id "img" :tool-name "image_generation" :server "llm"}
                 {:tool-call-id "custom" :tool-name "provider_search" :server "llm"}]
                @hooks*))
    (is (= ["web_search" "provider_search"]
           (for [{:keys [role content]} (:messages chat) :when (= "server_tool_use" role)]
             (:name content))))
    (is (= :idle (:status chat)))))

(deftest stop-during-first-response-test
  (let [api-mock (fn [{:keys [on-first-response-received]}]
                   (with-redefs [db.chats/save-chat!
                                 (fn [_ chat-id _]
                                   (f.chat/prompt-stop {:chat-id chat-id} (h/db*) (h/messenger) (h/config) (h/metrics)))]
                     (on-first-response-received)))]
    (prompt! {:message "Start"} {:all-tools-mock (constantly []) :api-mock api-mock})
    (is (match? [{:type :text :text "Prompt stopped"}
                 {:type :progress :state :finished}]
                (take-last 2 (map :content (:chat-content-received (h/messages))))))))

(deftest stop-during-provider-start-test
  (doseq [callback [:on-server-web-search :on-server-image-generation]
          at [:before-registration :first-notification]]
    (testing (str callback " " at)
      (h/reset-components!)
      (let [stop! #(f.chat/prompt-stop (select-keys % [:chat-id]) (h/db*) (h/messenger) (h/config) (h/metrics))
            api-mock (fn [{:keys [on-first-response-received] :as callbacks}]
                       (on-first-response-received)
                       (let [notify! f.chat.lifecycle/send-content!
                             check! f.chat.lifecycle/assert-chat-not-stopped!
                             provider! (callback callbacks)]
                         (with-redefs [f.chat.lifecycle/assert-chat-not-stopped!
                                       (fn [ctx]
                                         (check! ctx)
                                         (when (= :before-registration at) (stop! ctx)))
                                       f.chat.lifecycle/send-content!
                                       (fn [ctx role content]
                                         (notify! ctx role content)
                                         (when (and (= :first-notification at) (= :toolCallPrepare (:type content)))
                                           (stop! ctx)))]
                           (provider! {:status :started :id "tool"}))
                         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Chat prompt stopped"
                                               (provider! {:status :finished :id "tool"})))))
            {:keys [chat-id]} (prompt! {:message "Start"} {:all-tools-mock (constantly []) :api-mock api-mock})
            contents (map :content (:chat-content-received (h/messages)))
            events (filter #(= "tool" (:id %)) contents)]
        (is (empty? (f.chat.tool-calls/get-active-tool-calls (h/db) chat-id)))
        (is (nil? (get-in (h/db) [:chats chat-id :prompt-error])))
        (is (= :finished (:state (last contents))))
        (if (= :before-registration at)
          (is (empty? events))
          (is (match? [{:type :toolCallPrepare}
                       {:type :toolCallRejected :reason :userPromptStop :origin :server :server :llm}]
                      events)))))))

(deftest stop-provider-tools-test
  (let [hooks (atom [])
        api-mock (fn [{:keys [on-first-response-received on-server-web-search on-server-image-generation]}]
                   (on-first-response-received)
                   (on-server-web-search {:status :started :id "ws"})
                   (on-server-web-search {:status :input-ready :id "ws" :input {:query "ECA"}})
                   (on-server-image-generation {:status :started :id "img"})
                   ;; The search callback passed its Stop check, but hasn't accepted the result yet.
                   (let [transition! f.chat.tool-calls/transition-tool-call!]
                     (with-redefs [f.chat.tool-calls/transition-tool-call!
                                   (fn [db* ctx id event & args]
                                     (when (= :execution-end event)
                                       (f.chat/prompt-stop (select-keys ctx [:chat-id]) db* (h/messenger) (h/config) (h/metrics)))
                                     (apply transition! db* ctx id event args))]
                       (on-server-web-search {:status :finished :id "ws"})))
                   (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Chat prompt stopped"
                                         (on-server-image-generation {:status :finished :id "img"}))))
        {:keys [chat-id]} (with-redefs [m.hooks/post-tool-call (fn [& args] (swap! hooks conj args) nil)]
                             (prompt! {:message "Search and illustrate"}
                                      {:all-tools-mock (constantly []) :api-mock api-mock}))
        events (group-by :id (map :content (:chat-content-received (h/messages))))]
    (is (nil? (get-in (h/db) [:chats chat-id :prompt-error])))
    (is (empty? (f.chat.tool-calls/get-active-tool-calls (h/db) chat-id)))
    (doseq [id ["ws" "img"]]
      (is (= [:toolCallPrepare :toolCallRun :toolCallRunning :toolCallRejected] (mapv :type (events id))))
      (is (= :userPromptStop (:reason (last (events id))))))
    (is (empty? @hooks))
    (let [messages (get-in (h/db) [:chats chat-id :messages])]
      (is (not-any? #(= "server_tool_result" (:role %)) messages))
      (is (not-any? #(= "ws" (get-in % [:content :id]))
                    (f.chat.replay/messages->contents messages {:chat-id chat-id :db (h/db)}))
          "a reopened chat doesn't show the search as running"))))

(defn ^:private prompt-searching-with-local-tool!
  "Prompts with a response that calls a web search and a local tool: the
   provider runs the search in the next request. `next-response!` gets the
   callbacks and that request."
  [{:keys [call-tool-mock next-response!]
    :or {call-tool-mock (constantly {:error false :contents [{:type :text :text "/foo"}]})}}]
  (h/reset-components!)
  (let [tool-name "eca__list_allowed_directories"
        {:keys [chat-id]}
        (prompt! {:message "Search and list"}
                 {:all-tools-mock (constantly [{:name "list_allowed_directories" :full-name tool-name :server {:name "eca"}}])
                  :call-tool-mock call-tool-mock
                  :api-mock (fn [{:keys [on-first-response-received on-message-received on-server-web-search
                                         on-prepare-tool-call on-tools-called] :as callbacks}]
                              (on-first-response-received {:type :text})
                              (on-message-received {:type :text :text "Let me search."})
                              (on-server-web-search {:status :started :id "ws"})
                              (on-server-web-search {:status :input-ready :id "ws" :input {:query "eca"}})
                              (on-message-received {:type :text :text "And list."})
                              (on-prepare-tool-call {:id "call-1" :full-name tool-name :arguments-text ""})
                              (next-response! callbacks (on-tools-called [{:id "call-1" :full-name tool-name :arguments {}}])))})
        search-events (fn [contents] (filterv #(= "ws" (:id %)) (map :content contents)))
        messages (get-in (h/db) [:chats chat-id :messages])]
    {:messages messages
     :search-events (search-events (:chat-content-received (h/messages)))
     :replayed-search-events (search-events (f.chat.replay/messages->contents messages {:chat-id chat-id :db (h/db)}))}))

(deftest web-search-with-local-tool-test
  (testing "the request after the local tool has the search, in the response's order, and brings its result"
    (let [request* (atom nil)
          response [{:role "user"}
                    {:role "assistant" :content [{:type :text :text "Let me search."}]}
                    {:role "server_tool_use" :content {:id "ws" :name "web_search" :input {:query "eca"}}}
                    {:role "assistant" :content [{:type :text :text "And list."}]}
                    {:role "tool_call" :content {:id "call-1"}}
                    {:role "tool_call_output" :content {:id "call-1"}}]
          {:keys [messages search-events replayed-search-events]}
          (prompt-searching-with-local-tool!
           {:next-response! (fn [{:keys [on-server-web-search on-message-received]} request]
                              (reset! request* request)
                              (on-server-web-search {:status :finished :id "ws" :output [{:title "ECA" :url "https://eca.dev"}]})
                              (on-message-received {:type :text :text "Done."})
                              (on-message-received {:type :finish}))})]
      (is (match? response (:new-messages @request*)))
      (is (match? (conj response
                        {:role "server_tool_result" :content {:tool-use-id "ws"}}
                        {:role "assistant" :content [{:type :text :text "Done."}]})
                  messages))
      (doseq [events [search-events replayed-search-events]]
        (is (= [:toolCallPrepare :toolCallRun :toolCallRunning :toolCalled] (mapv :type events))))))

  (testing "a message steered meanwhile cancels the search right away"
    (let [events-at-next-request* (atom nil)
          {:keys [messages]}
          (prompt-searching-with-local-tool!
           {:call-tool-mock (fn [_ _ chat-id & _]
                              (swap! (h/db*) assoc-in [:chats chat-id :steer-message] "Skip the search")
                              {:error false :contents [{:type :text :text "/foo"}]})
            :next-response! (fn [{:keys [on-message-received]} _]
                              (reset! events-at-next-request* (map :content (:chat-content-received (h/messages))))
                              (on-message-received {:type :text :text "Ok."})
                              (on-message-received {:type :finish}))})]
      (is (match? {:type :toolCallRejected :reason :interrupted}
                  (last (filter #(= "ws" (:id %)) @events-at-next-request*))))
      (is (match? [{:role "user" :content [{:text "Skip the search"}]} {:role "assistant"}]
                  (take-last 2 messages)))))

  (testing "a search the turn ended without is rejected"
    (let [{:keys [search-events]}
          (prompt-searching-with-local-tool!
           {:next-response! (fn [{:keys [on-message-received]} _]
                              (on-message-received {:type :finish}))})]
      (is (match? {:type :toolCallRejected :reason :interrupted} (peek search-events))))))

(deftest paused-web-search-test
  (testing "a response the provider paused goes on with the search it waits to run, without local tools"
    (let [request* (atom nil)
          {:keys [chat-id]}
          (prompt! {:message "Search"}
                   {:all-tools-mock (constantly [])
                    :api-mock (fn [{:keys [on-first-response-received on-server-web-search on-tools-called on-message-received]}]
                                (on-first-response-received {:type :text})
                                (on-server-web-search {:status :started :id "ws"})
                                (on-server-web-search {:status :input-ready :id "ws" :input {:query "eca"}})
                                (reset! request* (on-tools-called []))
                                (on-server-web-search {:status :finished :id "ws"})
                                (on-message-received {:type :text :text "Done."})
                                (on-message-received {:type :finish}))})]
      (is (match? [{:role "user"} {:role "server_tool_use"}] (:new-messages @request*)))
      (is (match? [{:role "user"} {:role "server_tool_use"} {:role "server_tool_result"} {:role "assistant"}]
                  (get-in (h/db) [:chats chat-id :messages]))))))

(deftest reject-unfinished-server-tools!-test
  (h/reset-components!)
  (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :status :running :prompt-id "current"
                                         :tool-calls {"ws" {:status :executing :origin :server}
                                                      "shell" {:status :executing :origin :native}}})
  (let [statuses-after (fn [prompt-id]
                         (f.chat.recovery/reject-unfinished-server-tools!
                          (h/db*) {:chat-id "c1" :prompt-id prompt-id :db* (h/db*) :messenger (h/messenger) :config (h/config)})
                         (update-vals (get-in (h/db) [:chats "c1" :tool-calls]) :status))]
    (testing "a superseded request leaves the tools of the one that runs now"
      (is (= {"ws" :executing "shell" :executing} (statuses-after "superseded"))))
    (testing "local tools aren't the provider's to finish"
      (is (= {"ws" :completed "shell" :executing} (statuses-after "current"))))))

(deftest finished-progress-without-error-test
  (testing "a turn that succeeds finishes without an error"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "Hello"}
           {:all-tools-mock (constantly [])
            :api-mock (fn [{:keys [on-first-response-received on-message-received]}]
                        (on-first-response-received {:type :text :text "Hi"})
                        (on-message-received {:type :text :text "Hi"})
                        (on-message-received {:type :finish}))})
          finished (last (filter #(= :progress (get-in % [:content :type]))
                                 (:chat-content-received (h/messages))))]
      (is (= chat-id (:chat-id finished)))
      (is (= {:type :progress :state :finished} (:content finished))))))

(deftest turn-usage-content-test
  (let [priced-models {"openai/gpt-5.2" {:tools true
                                         :input-token-cost 0.000003
                                         :output-token-cost 0.000015
                                         :input-cache-read-token-cost 0.0000003}}
        turn-ends #(->> (:chat-content-received (h/messages))
                        (map :content)
                        (filterv (fn [{:keys [type state]}] (or (= :turnUsage type) (= :finished state)))))
        tool-mocks {:all-tools-mock (constantly [{:name "list_allowed_directories"
                                                  :full-name "eca__list_allowed_directories"
                                                  :server {:name "eca"}}])
                    :call-tool-mock (constantly {:error false :contents [{:type :text :text "/foo/bar"}]})
                    ;; two requests: one calling a tool, then one answering
                    :api-mock (fn [{:keys [on-first-response-received on-message-received on-usage-updated
                                           on-prepare-tool-call on-tools-called]}]
                                (on-first-response-received {:type :text :text "Ok,"})
                                (on-message-received {:type :text :text "Ok,"})
                                (on-prepare-tool-call {:id "call-1" :full-name "eca__list_allowed_directories" :arguments-text ""})
                                (on-usage-updated {:input-tokens 1000 :input-cache-read-tokens 9000 :output-tokens 300})
                                (on-tools-called [{:id "call-1" :full-name "eca__list_allowed_directories" :arguments {}}])
                                (on-message-received {:type :text :text "/foo/bar"})
                                (on-usage-updated {:input-tokens 1500 :input-cache-read-tokens 9000 :output-tokens 112})
                                (on-message-received {:type :finish}))}]
    (testing "ends the turn with its model, its time, the tokens of all its requests and their cost"
      (h/reset-components!)
      (swap! (h/db*) assoc :models priced-models)
      (swap! (h/db*) assoc-in [:auth "openai"] {:type :auth/token :api-key "sk-key"})
      (let [{:keys [chat-id]} (prompt! {:message "List the files"} tool-mocks)
            record {:model "openai/gpt-5.2" :total-time-ms nat-int?
                    :input-tokens 20500 :output-tokens 412 :cost "0.02"}]
        (is (match? [(assoc record :type :turnUsage)
                     {:type :progress :state :finished :usage m/absent}]
                    (turn-ends)))
        (is (nil? (get-in (h/db) [:chats chat-id :turn-usage])))

        (testing "kept with the turn's last message, saved with the chat"
          (is (match? {:role "assistant" :turn-usage record}
                      (peek (get-in (h/db) [:chats chat-id :messages]))))
          (is (match? {:role "assistant" :turn-usage record}
                      (peek (:messages (db.chats/read-chat-file (db.io/db-workspaces (h/db)) chat-id (h/metrics)))))))

        (testing "a resumed chat tells it again, right after the turn's last message"
          (h/reset-messenger!)
          ;; as after a restart: only the chats index is in memory
          (swap! (h/db*) assoc-in [:chats chat-id] {:id chat-id :index-only? true})
          (f.chat.ops/open-chat! {:chat-id chat-id} (h/db*) (h/messenger) (h/config))
          (is (match? [{:type :text :text #"/foo/bar$"}
                       (assoc record :type :turnUsage)
                       {:type :metadata}]
                      (take-last 3 (mapv :content (:chat-content-received (h/messages))))))
          (is (match? {:role :system :content (assoc record :type :turnUsage)}
                      (last (:contents (f.chat.ops/fetch-history {:chat-id chat-id} (h/db*)))))
              "history pages too"))))

    (testing "a subscription login, not billed per token, has no cost"
      (h/reset-components!)
      (swap! (h/db*) assoc :models priced-models)
      (swap! (h/db*) assoc-in [:auth "openai"] {:type :auth/oauth :mode :pro :api-key "oauth-token"})
      (prompt! {:message "List the files"} tool-mocks)
      (is (match? [{:type :turnUsage :input-tokens 20500 :output-tokens 412 :cost m/absent}
                   {:type :progress :state :finished}]
                  (turn-ends))))

    (testing "tells how fast the model generated, each response weighing as long as it took"
      (h/reset-components!)
      (prompt! {:message "List the files"}
               (assoc tool-mocks
                      :api-mock (fn [{:keys [on-first-response-received on-message-received on-usage-updated
                                             on-prepare-tool-call on-tools-called]}]
                                  (on-first-response-received {:type :text :text "Ok,"})
                                  (on-message-received {:type :text :text "Ok,"})
                                  (on-prepare-tool-call {:id "call-1" :full-name "eca__list_allowed_directories" :arguments-text ""})
                                  ;; a tool call of 30 tokens in 1s: 30 tok/s
                                  (on-usage-updated {:input-tokens 1000 :output-tokens 30
                                                     :message-output-tps 30 :message-output-time-ms 1000})
                                  (on-tools-called [{:id "call-1" :full-name "eca__list_allowed_directories" :arguments {}}])
                                  (on-message-received {:type :text :text "/foo/bar"})
                                  ;; then an answer of 900 tokens in 10s: 90 tok/s
                                  (on-usage-updated {:input-tokens 1500 :output-tokens 900
                                                     :message-output-tps 90 :message-output-time-ms 10000})
                                  (on-message-received {:type :finish}))))
      ;; 930 tokens in 11s, where the average of the speeds would tell 60
      (is (match? [{:type :turnUsage :output-tokens 930 :output-tps 85}
                   {:type :progress :state :finished}]
                  (turn-ends))))

    (testing "each turn tells its own usage"
      (h/reset-components!)
      (let [answer-mock (fn [output-tokens]
                          {:all-tools-mock (constantly [])
                           :api-mock (fn [{:keys [on-first-response-received on-message-received on-usage-updated]}]
                                       (on-first-response-received {:type :text :text "Hi"})
                                       (on-message-received {:type :text :text "Hi"})
                                       (on-usage-updated {:input-tokens 100 :output-tokens output-tokens})
                                       (on-message-received {:type :finish}))})
            {:keys [chat-id]} (prompt! {:message "Hey"} (answer-mock 10))]
        (h/reset-messenger!)
        (prompt! {:message "Again" :chat-id chat-id} (answer-mock 7))
        (is (match? [{:type :turnUsage :input-tokens 100 :output-tokens 7} {:type :progress}]
                    (turn-ends)))
        (is (= [10 7] (keep #(get-in % [:turn-usage :output-tokens])
                            (get-in (h/db) [:chats chat-id :messages])))
            "each with its own last message")))

    (testing "the requests retrying a failed one count for the same turn"
      (h/reset-components!)
      (let [attempts* (atom 0)
            exception (javax.net.ssl.SSLException. "Received fatal alert: bad_record_mac")]
        (prompt! {:message "Keep working"}
                 {:all-tools-mock (constantly [])
                  :api-mock (fn [{:keys [on-first-response-received on-message-received on-usage-updated on-error]}]
                              (on-first-response-received)
                              (if (= 1 (swap! attempts* inc))
                                (do (on-usage-updated {:input-tokens 100 :output-tokens 10})
                                    (on-error {:exception exception
                                               :message (llm-util/connection-error-message exception)}))
                                (do (on-message-received {:type :text :text "Done"})
                                    (on-usage-updated {:input-tokens 200 :output-tokens 20})
                                    (on-message-received {:type :finish}))))})
        (is (= 2 @attempts*))
        (is (match? [{:type :turnUsage :input-tokens 300 :output-tokens 30} {:type :progress}]
                    (turn-ends)))))

    (testing "a prompt superseding a running one tells its own usage only"
      (h/reset-components!)
      (let [calls* (atom 0)
            chat-id "superseded-usage"]
        (prompt! {:message "Hey" :chat-id chat-id}
                 {:all-tools-mock (constantly [])
                  :api-mock (fn [{:keys [on-first-response-received on-message-received on-usage-updated]}]
                              (on-first-response-received {:type :text :text "Hi"})
                              (if (= 1 (swap! calls* inc))
                                (do (on-usage-updated {:input-tokens 100 :output-tokens 10})
                                    ;; another client prompts the chat meanwhile
                                    (f.chat/prompt {:chat-id chat-id :message "Instead"}
                                                   (h/db*) (h/messenger) (h/config) (h/metrics)))
                                (do (on-message-received {:type :text :text "Ok"})
                                    (on-usage-updated {:input-tokens 200 :output-tokens 20})
                                    (on-message-received {:type :finish}))))})
        (is (= 2 @calls*))
        (is (match? [{:type :turnUsage :input-tokens 200 :output-tokens 20} {:type :progress}]
                    (turn-ends)))))

    (testing "usage reported after the turn finished counts for no turn, and a command turn has none"
      (h/reset-components!)
      (let [{:keys [chat-id]} (prompt! {:message "Hey"}
                                       {:all-tools-mock (constantly [])
                                        :api-mock (fn [{:keys [on-first-response-received on-message-received on-usage-updated]}]
                                                    (on-first-response-received {:type :text :text "Hi"})
                                                    (on-message-received {:type :text :text "Hi"})
                                                    (on-usage-updated {:input-tokens 100 :output-tokens 10})
                                                    (on-message-received {:type :finish})
                                                    (on-usage-updated {:input-tokens 999 :output-tokens 99}))})]
        (is (match? [{:type :turnUsage :input-tokens 100 :output-tokens 10} {:type :progress}]
                    (turn-ends)))
        (is (nil? (get-in (h/db) [:chats chat-id :turn-usage])))
        (h/reset-messenger!)
        (prompt! {:message "/prompt-show" :chat-id chat-id}
                 {:all-tools-mock (constantly []) :api-mock (constantly nil)})
        (is (match? [{:type :progress :state :finished}] (turn-ends)))))

    (testing "a turn whose requests reported no usage has no record"
      (h/reset-components!)
      (let [{:keys [chat-id]} (prompt! {:message "Hey"}
                                       {:all-tools-mock (constantly [])
                                        :api-mock (fn [{:keys [on-first-response-received on-message-received]}]
                                                    (on-first-response-received {:type :text :text "Hi"})
                                                    (on-message-received {:type :text :text "Hi"})
                                                    (on-message-received {:type :finish}))})]
        (is (match? [{:type :progress :state :finished}] (turn-ends)))
        (is (not-any? :turn-usage (get-in (h/db) [:chats chat-id :messages])))))))

(deftest turn-usage-time-test
  (testing "a turn takes from when its prompt was received, loading the config included"
    (h/reset-components!)
    (let [received-at (System/currentTimeMillis)
          started-at* (atom nil)]
      (with-redefs [llm-api/sync-or-async-prompt! (fn [{:keys [on-first-response-received on-message-received
                                                               on-usage-updated]}]
                                                    (reset! started-at* (get-in (h/db) [:chats "timed" :turn-usage :started-at]))
                                                    (on-first-response-received {:type :text :text "Hi"})
                                                    (on-message-received {:type :text :text "Hi"})
                                                    (on-usage-updated {:input-tokens 10 :output-tokens 5})
                                                    (on-message-received {:type :finish}))
                    llm-api/sync-prompt! (constantly nil)
                    f.tools/all-tools (constantly [])
                    m.approval/approval (constantly :allow)
                    config/await-plugins-resolved! (constantly true)]
        (h/config! {:env "test"})
        (swap! (h/db*) update :models (fn [models] (merge {"openai/gpt-5.2" {:tools true}} (or models {}))))
        (f.chat/prompt {:chat-id "timed" :message "Hey"}
                       (h/db*)
                       (h/messenger)
                       (fn [] (Thread/sleep 300) (h/config))
                       (h/metrics)))
      (is (< (- @started-at* received-at) 200) "before loading the config")
      (is (match? [{:type :turnUsage :total-time-ms #(>= % 300)}]
                  (filterv #(= :turnUsage (:type %)) (map :content (:chat-content-received (h/messages)))))))))

(deftest start-request-turn-usage-test
  (let [ctx (fn [& {:as extra}]
              (merge {:db* (h/db*) :chat-id "c1" :full-model "openai/gpt-5.2" :agent "code"
                      :messenger (h/messenger) :config (h/config) :metrics (h/metrics)}
                     extra))
        start! (fn [chat-ctx run-hooks?]
                 (#'f.chat.turn/start-request! chat-ctx [{:role "user" :content "hi"}] run-hooks? (random-uuid)))
        turn-usage #(get-in (h/db) [:chats "c1" :turn-usage])]
    (h/reset-components!)
    (testing "a prompt's first request starts what its turn uses, from when the prompt was received"
      (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :turn-usage {:started-at 1 :output-tokens 99}})
      (start! (ctx :prompt-received-at 1000) true)
      (is (= {:started-at 1000 :model "openai/gpt-5.2"} (turn-usage))))
    (testing "the next requests of the turn, like a retry, keep it"
      (start! (ctx :prompt-received-at 2000) false)
      (is (= {:started-at 1000 :model "openai/gpt-5.2"} (turn-usage))))
    (testing "a follow-up, a turn starting after the previous one finished, starts it when it starts"
      (swap! (h/db*) update-in [:chats "c1"] dissoc :turn-usage)
      (let [before (System/currentTimeMillis)]
        (start! (ctx :prompt-received-at 1000) false)
        (is (match? {:started-at #(>= % before) :model "openai/gpt-5.2"} (turn-usage)))))))

(deftest replay-turn-usage-test
  (let [record {:model "openai/gpt-5.2" :total-time-ms 900 :input-tokens 10 :output-tokens 5}
        contents (fn [messages]
                   (mapv :content (f.chat.replay/messages->contents messages {:chat-id "c1" :db {}})))]
    (testing "the record of a turn comes right after the contents of its last message"
      (is (match? [{:type :text :text #"Hey$"}
                   {:type :text :text #"Hi$"}
                   (assoc record :type :turnUsage)
                   {:type :text :text #"Again$"}]
                  (contents [{:role "user" :content [{:type :text :text "Hey"}] :content-id "u1"}
                             {:role "assistant" :content [{:type :text :text "Hi"}] :turn-usage record}
                             {:role "user" :content [{:type :text :text "Again"}] :content-id "u2"}]))))
    (testing "also when that message is a reasoning merged with the ones before it"
      (is (match? [{:type :reasonStarted}
                   {:type :reasonText}
                   {:type :reasonFinished :total-time-ms 3}
                   (assoc record :type :turnUsage)]
                  (contents [{:role "reason" :content {:id "r1" :text "a" :total-time-ms 1}}
                             {:role "reason" :content {:id "r2" :text "b" :total-time-ms 2} :turn-usage record}]))))
    (testing "also when that message is a stopped search, which isn't shown"
      (is (= [(assoc record :type :turnUsage)]
             (contents [{:role "server_tool_use" :content {:id "ws"} :turn-usage record}]))))))

(deftest request-ended-without-finish-drops-turn-usage-test
  (testing "a turn whose request worker ends without finishing it never tells what it used"
    (h/reset-components!)
    (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :status :running :prompt-id :p1
                                           :turn-usage {:input-tokens 100 :output-tokens 10 :cost 0}})
    (#'f.chat.turn/request-ended! {:chat-ctx {:db* (h/db*) :chat-id "c1" :prompt-id :p1
                                              :messenger (h/messenger) :metrics (h/metrics)
                                              :config (h/config)}})
    (is (= :idle (get-in (h/db) [:chats "c1" :status])))
    (is (nil? (get-in (h/db) [:chats "c1" :turn-usage])))))

(deftest provider-max-auto-continues-test
  (is (= 3 (#'f.chat.recovery/provider-max-auto-continues {} "openai")))
  (is (= 7 (#'f.chat.recovery/provider-max-auto-continues
            {:providers {"openai" {:retry {:maxAutoContinues 7}}}}
            "openai")))
  (is (= 0 (#'f.chat.recovery/provider-max-auto-continues
            {:providers {"openai" {:retry {:maxAutoContinues 0}}}}
            "openai")))
  (is (= 3 (#'f.chat.recovery/provider-max-auto-continues
            {:providers {"openai" {:retry {:maxAutoContinues -1}}}}
            "openai"))))

(deftest transient-error-recovery-test
  (testing "retries the original request when overload happens before model output"
    (h/reset-components!)
    (let [requests* (atom [])
          {:keys [chat-id]}
          (prompt!
           {:message "Investigate the failure"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [user-messages on-first-response-received on-message-received on-error]}]
              (let [attempt (count (swap! requests* conj user-messages))]
                (if (= 1 attempt)
                  (on-error {:code "server_is_overloaded"
                             :message "Our servers are currently overloaded. Please try again later."
                             :error/source :openai-responses
                             :error/api-type :overloaded})
                  (do
                    (on-first-response-received {:type :text :text "Recovered"})
                    (on-message-received {:type :text :text "Recovered"})
                    (on-message-received {:type :finish})))))})]
      (is (= 2 (count @requests*)))
      (is (= (first @requests*) (second @requests*))
          "a no-output retry must replay the original task, not a contextless continuation")
      (is (match? [{:role "user" :content [{:type :text :text "Investigate the failure"}]}
                   {:role "assistant" :content [{:type :text :text "Recovered"}]}]
                  (get-in (h/db) [:chats chat-id :messages])))
      (is (nil? (get-in (h/db) [:chats chat-id :prompt-error])))
      (is (nil? (get-in (h/db) [:chats chat-id :continuing?]))
          "the flag that kept the turn going between the two requests is gone"))))

(deftest transient-tls-record-failure-recovery-test
  (testing "auto-continues after a partial response is interrupted by bad_record_mac"
    (h/reset-components!)
    (let [requests* (atom [])
          api-mock (fn [{:keys [user-messages on-first-response-received on-message-received on-error]}]
                     (let [attempt (count (swap! requests* conj user-messages))]
                       (if (= 1 attempt)
                         (do
                           (on-first-response-received {:type :text :text "Partial"})
                           (on-message-received {:type :text :text "Partial"})
                           (on-error {:exception (javax.net.ssl.SSLException.
                                                  "(bad_record_mac) Received fatal alert: bad_record_mac")
                                      :message "Connection closed unexpectedly: (bad_record_mac) Received fatal alert: bad_record_mac"}))
                         (do
                           (on-first-response-received {:type :text :text "Recovered"})
                           (on-message-received {:type :text :text "Recovered"})
                           (on-message-received {:type :finish})))))
          chat-id (:chat-id
                   (prompt! {:message "Investigate the failure"}
                            {:all-tools-mock (constantly [])
                             :api-mock api-mock}))]
    (is (= 2 (count @requests*)))
    (is (match? [{:role "user" :content [{:type :text :text "Investigate the failure"}]}
                 {:role "assistant" :content [{:type :text :text "Partial"}]}
                 {:role "user"
                  :content [{:type :text
                             :text "Your previous response was interrupted mid-stream. Continue from where you left off, do not redo completed steps."}]}
                 {:role "assistant" :content [{:type :text :text "Recovered"}]}]
                (get-in (h/db) [:chats chat-id :messages])))
    (is (match? {:chat-content-received
                 (m/embeds [{:role :system
                             :content {:type :progress
                                       :text #(string/includes? % "Connection closed unexpectedly")}}])}
                (h/messages))))))

(deftest idle-timeout-recovery-asks-to-split-large-tool-calls-test
  (h/reset-components!)
  (let [requests* (atom [])
        api-mock (fn [{:keys [user-messages on-first-response-received on-message-received on-error]}]
                   (if (= 1 (count (swap! requests* conj user-messages)))
                     (do
                       (on-first-response-received {:type :text :text "Writing the file"})
                       (on-message-received {:type :text :text "Writing the file"})
                       (on-error (llm-util/idle-timeout-error 300 (java.io.IOException. "closed"))))
                     (on-message-received {:type :finish})))]
    (prompt! {:message "Write a big file"}
             {:all-tools-mock (constantly [])
              :api-mock api-mock})
    (is (match? [{:role "user"
                  :content [{:type :text
                             :text #(string/includes? % "split it into a few smaller calls")}]}]
                (second @requests*)))))

(deftest transient-tls-recovery-limit-test
  (doseq [[configured limit reason] [[nil 3 :limit-reached] [2 2 :limit-reached] [0 0 :disabled]]]
    (testing (str "bounded TLS recovery with maxAutoContinues=" configured)
      (h/reset-components!)
      (when (some? configured)
        (h/config! {:providers {"openai" {:retry {:maxAutoContinues configured}}}}))
      (let [attempts* (atom 0)
            logs* (atom [])
            exception (javax.net.ssl.SSLException. "(bad_record_mac) Received fatal alert: bad_record_mac")
            error-data {:exception exception :message (llm-util/connection-error-message exception)}
            {:keys [chat-id]}
            (with-redefs [logger/info (fn [& args] (swap! logs* conj args))]
              (prompt!
               {:message "Keep working"}
               {:all-tools-mock (constantly [])
                :api-mock (fn [{:keys [on-first-response-received on-message-received on-error]}]
                            (swap! attempts* inc)
                            (on-first-response-received)
                            (on-message-received {:type :text :text "Partial"})
                            (on-error error-data)
                            (on-error error-data))}))
            recovery-progress (->> (:chat-content-received (h/messages))
                                   (map :content)
                                   (filter #(and (= :progress (:type %))
                                                 (string/includes? (or (:text %) "") "recovery "))))
            skipped (filter #(= "Automatic recovery skipped" (second %)) @logs*)]
        (is (= (inc limit) @attempts*))
        (is (= :idle (get-in (h/db) [:chats chat-id :status])))
        (is (= :network (get-in (h/db) [:chats chat-id :prompt-error :error-type])))
        (is (= limit (count recovery-progress)))
        (doseq [[i progress] (map-indexed vector recovery-progress)]
          (is (string/includes? (:text progress) (format "recovery %d/%d" (inc i) limit))))
        (is (= 1 (count skipped)) "late duplicate failures must not deliver another terminal error")
        (is (match? {:reason reason :auto-continue-count limit :max-auto-continues limit}
                    (last (first skipped))))
        (is (match? {:chat-content-received
                     (m/embeds [{:role :system
                                 :content {:type :text
                                           :text #(and (string/includes? % "bad_record_mac")
                                                       (string/includes? % (if (zero? limit)
                                                                             "Automatic recovery is disabled"
                                                                             (format "Automatic recovery limit reached (%d/%d in a row)" limit limit))))}}])}
                    (h/messages)))))))

(deftest truncated-response-shares-recovery-budget-test
  (h/config! {:providers {"openai" {:retry {:maxAutoContinues 1}}}})
  (let [attempts* (atom 0)
        exception (javax.net.ssl.SSLException. "Received fatal alert: bad_record_mac")
        {:keys [chat-id]}
        (prompt!
         {:message "Keep working"}
         {:all-tools-mock (constantly [])
          :api-mock (fn [{:keys [on-first-response-received on-message-received on-error]}]
                      (let [attempt (swap! attempts* inc)]
                        (on-first-response-received)
                        (on-message-received {:type :text :text "Partial"})
                        (if (= 1 attempt)
                          (on-message-received {:type :finish :premature? true})
                          (on-error {:exception exception
                                     :message (llm-util/connection-error-message exception)}))))})]
    (is (= 2 @attempts*))
    (is (= :network (get-in (h/db) [:chats chat-id :prompt-error :error-type])))
    (is (match? {:chat-content-received
                 (m/embeds [{:role :system
                             :content {:type :progress :text #"Response interrupted.*recovery 1/1"}}
                            {:role :system
                             :content {:type :text :text #"(?s).*Automatic recovery limit reached \(1/1 in a row\).*"}}])}
                (h/messages)))))

(deftest recovery-budget-resets-after-completed-step-test
  (h/config! {:providers {"openai" {:retry {:maxAutoContinues 1}}}})
  (let [attempts* (atom 0)
        exception (javax.net.ssl.SSLException. "Received fatal alert: bad_record_mac")
        fail! (fn [on-error]
                (on-error {:exception exception
                           :message (llm-util/connection-error-message exception)}))
        {:keys [chat-id]}
        (prompt!
         {:message "Keep working"}
         {:all-tools-mock (constantly [{:name "list_allowed_directories" :full-name "eca__list_allowed_directories" :server {:name "eca"}}])
          :call-tool-mock (constantly {:error false :contents [{:type :text :text "ok"}]})
          :api-mock (fn [{:keys [on-first-response-received on-message-received on-prepare-tool-call on-tools-called on-error]}]
                      (let [attempt (swap! attempts* inc)]
                        (on-first-response-received)
                        (on-message-received {:type :text :text "Partial"})
                        (case attempt
                          1 (fail! on-error)
                          2 (do
                              (on-prepare-tool-call {:id "call-1" :full-name "eca__list_allowed_directories" :arguments-text ""})
                              (on-tools-called [{:id "call-1" :full-name "eca__list_allowed_directories" :arguments {}}])
                              (fail! on-error))
                          (on-message-received {:type :finish}))))})]
    (is (= 3 @attempts*) "a completed step refills the budget, so the second failure is recovered")
    (is (nil? (get-in (h/db) [:chats chat-id :prompt-error])))
    (is (match? {:chat-content-received
                 (m/embeds [{:role :system :content {:type :progress :text #"recovery 1/1"}}
                            {:role :system :content {:type :progress :text #"recovery 1/1"}}])}
                (h/messages)))))

(deftest stream-error-rejects-preparing-tool-calls-test
  (let [exception (javax.net.ssl.SSLException. "Received fatal alert: bad_record_mac")
        error-data {:exception exception :message (llm-util/connection-error-message exception)}
        prepare-write! (fn [on-first-response-received on-prepare-tool-call]
                         (on-first-response-received)
                         (on-prepare-tool-call {:id "call-1"
                                                :full-name "eca__write_file"
                                                :arguments-text "{\"path\":\"/foo/core.cljs\",\"content\":\"(ns"}))
        rejections (fn []
                     (->> (:chat-content-received (h/messages))
                          (filter #(= :toolCallRejected (get-in % [:content :type])))))]
    (testing "a tool call still preparing when the stream drops is rejected before the automatic retry"
      (h/reset-components!)
      (let [attempts* (atom 0)
            {:keys [chat-id]}
            (prompt!
             {:message "Write the file"}
             {:all-tools-mock (constantly [])
              :api-mock (fn [{:keys [on-first-response-received on-message-received on-prepare-tool-call on-error]}]
                          (if (= 1 (swap! attempts* inc))
                            (do (prepare-write! on-first-response-received on-prepare-tool-call)
                                (on-error error-data))
                            (do (on-first-response-received {:type :text :text "Done"})
                                (on-message-received {:type :text :text "Done"})
                                (on-message-received {:type :finish}))))})]
        (is (= 2 @attempts*))
        (is (match? [{:role :assistant :content {:id "call-1" :reason :interrupted}}] (rejections)))
        (is (not= :preparing (get-in (h/db) [:chats chat-id :tool-calls "call-1" :status])))))

    (testing "a tool call still preparing is rejected when automatic recovery gives up"
      (h/reset-components!)
      (h/config! {:providers {"openai" {:retry {:maxAutoContinues 0}}}})
      (let [{:keys [chat-id]}
            (prompt!
             {:message "Write the file"}
             {:all-tools-mock (constantly [])
              :api-mock (fn [{:keys [on-first-response-received on-prepare-tool-call on-error]}]
                          (prepare-write! on-first-response-received on-prepare-tool-call)
                          (on-error error-data))})]
        (is (match? [{:role :assistant :content {:id "call-1" :reason :interrupted}}] (rejections)))
        (is (not= :preparing (get-in (h/db) [:chats chat-id :tool-calls "call-1" :status])))))

    (testing "a tool call still preparing is rejected when the request throws"
      (h/reset-components!)
      (let [{:keys [chat-id]}
            (prompt!
             {:message "Write the file"}
             {:all-tools-mock (constantly [])
              :api-mock (fn [{:keys [on-first-response-received on-prepare-tool-call]}]
                          (prepare-write! on-first-response-received on-prepare-tool-call)
                          (throw (ex-info "boom" {})))})]
        (is (match? [{:role :assistant :content {:id "call-1" :reason :interrupted}}] (rejections)))
        (is (not= :preparing (get-in (h/db) [:chats chat-id :tool-calls "call-1" :status])))))))

(deftest unanswered-user-message-is-kept-test
  (testing "eca-intellij#27: a message the LLM never answered (network down until
            automatic recovery gave up) stays in history and reaches the model
            with the next prompt"
    (h/reset-components!)
    (h/config! {:providers {"openai" {:retry {:maxAutoContinues 0}}}})
    (let [exception (java.net.ConnectException. "Connection refused")
          error-data {:exception exception :message (llm-util/connection-error-message exception)}
          past-messages* (atom nil)
          {:keys [chat-id]} (prompt! {:message "hello"}
                                     {:all-tools-mock (constantly [])
                                      :api-mock (fn [{:keys [on-error]}] (on-error error-data))})]
      (is (match? [{:role "user" :content [{:type :text :text "hello"}]}]
                  (get-in (h/db) [:chats chat-id :messages])))
      (is (not (contains? (get-in (h/db) [:chats chat-id]) :unsent-user-messages)))
      (prompt! {:message "second" :chat-id chat-id}
               {:all-tools-mock (constantly [])
                :api-mock (fn [{:keys [past-messages on-first-response-received on-message-received]}]
                            (reset! past-messages* past-messages)
                            (on-first-response-received {:type :text :text "ok"})
                            (on-message-received {:type :text :text "ok"})
                            (on-message-received {:type :finish}))})
      (is (match? (m/embeds [{:role "user" :content [{:type :text :text "hello"}]}]) @past-messages*))
      (is (match? [{:role "user" :content [{:type :text :text "hello"}]}
                   {:role "user" :content [{:type :text :text "second"}]}
                   {:role "assistant" :content [{:type :text :text "ok"}]}]
                  (get-in (h/db) [:chats chat-id :messages])))))

  (testing "a message stopped before the LLM answered stays in history"
    (h/reset-components!)
    (let [chat-id "stopped-before-response"]
      (prompt! {:message "hello" :chat-id chat-id}
               {:all-tools-mock (constantly [])
                :api-mock (fn [_]
                            (f.chat/prompt-stop {:chat-id chat-id} (h/db*) (h/messenger) (h/config) (h/metrics) {}))})
      (is (match? [{:role "user" :content [{:type :text :text "hello"}]}]
                  (get-in (h/db) [:chats chat-id :messages]))))))

(deftest transient-tls-recovery-guards-test
  (doseq [[state reason] [[{:status :stopping} :stopping]
                          [{:auto-compacting? true} :compacting]
                          [{:continuing? true} :compacting]
                          [{:compacting? true} :compacting]]]
    (testing (str "TLS recovery stays blocked by " state)
      (h/reset-components!)
      (let [chat-id "tls-recovery-guard"
            attempts* (atom 0)
            logs* (atom [])
            exception (javax.net.ssl.SSLException. "Received fatal alert: bad_record_mac")]
        (with-redefs [logger/info (fn [& args] (swap! logs* conj args))]
          (prompt!
           {:message "Keep working" :chat-id chat-id}
           {:all-tools-mock (constantly [])
            :api-mock (fn [{:keys [on-error]}]
                        (swap! attempts* inc)
                        (swap! (h/db*) update-in [:chats chat-id] merge state)
                        (on-error {:exception exception
                                   :message (llm-util/connection-error-message exception)}))}))
        (is (= 1 @attempts*))
        (is (match? {:reason reason :auto-continue-count 0 :max-auto-continues 3}
                    (->> @logs*
                         (filter #(= "Automatic recovery skipped" (second %)))
                         first
                         last)))
        (is (nil? (get-in (h/db) [:chats chat-id :auto-compacting?])))
        (is (nil? (get-in (h/db) [:chats chat-id :continuing?])))
        (is (nil? (get-in (h/db) [:chats chat-id :compacting?])))
        (when (= :stopping reason)
          (is (nil? (get-in (h/db) [:chats chat-id :prompt-error]))))))))

(deftest prompt-multiple-text-interaction-test
  (testing "Chat history"
    (h/reset-components!)
    (let [res-1
          (prompt!
           {:message "Count with me: 1 mississippi"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received
                         on-message-received]}]
              (on-first-response-received {:type :text :text "2"})
              (on-message-received {:type :text :text "2"})
              (on-message-received {:type :text :text " mississippi"})
              (on-message-received {:type :finish}))})
          chat-id-1 (:chat-id res-1)]
      (is (match?
           {chat-id-1 {:id chat-id-1
                       :messages [{:role "user" :content [{:type :text :text "Count with me: 1 mississippi"}]}
                                  {:role "assistant" :content [{:type :text :text "2 mississippi"}]}]}}
           (:chats (h/db))))
      (is (match?
           {:chat-content-received
            [{:chat-id chat-id-1
              :content {:type :text :text "Count with me: 1 mississippi"}
              :role :user}
             {:chat-id chat-id-1
              :content {:type :progress :state :running :text "Waiting model"}
              :role :system}
             {:chat-id chat-id-1
              :content {:type :progress :state :running :text "Generating"}
              :role :system}
             {:chat-id chat-id-1
              :content {:type :text :text "2"}
              :role :assistant}
             {:chat-id chat-id-1
              :content {:type :text :text " mississippi"}
              :role :assistant}
             {:chat-id chat-id-1
              :content {:state :finished :type :progress}
              :role :system}]}
           (h/messages)))
      (h/reset-messenger!)
      (let [res-2
            (prompt!
             {:message "3 mississippi"
              :chat-id chat-id-1}
             {:all-tools-mock (constantly [])
              :api-mock
              (fn [{:keys [on-first-response-received
                           on-message-received]}]
                (on-first-response-received {:type :text :text "4"})
                (on-message-received {:type :text :text "4"})
                (on-message-received {:type :text :text " mississippi"})
                (on-message-received {:type :finish}))})
            chat-id-2 (:chat-id res-2)]
        (is (match?
             {chat-id-2 {:id chat-id-2
                         :messages [{:role "user" :content [{:type :text :text "Count with me: 1 mississippi"}]}
                                    {:role "assistant" :content [{:type :text :text "2 mississippi"}]}
                                    {:role "user" :content [{:type :text :text "3 mississippi"}]}
                                    {:role "assistant" :content [{:type :text :text "4 mississippi"}]}]}}
             (:chats (h/db))))
        (is (match?
             {:chat-content-received
              [{:chat-id chat-id-2
                :content {:type :text :text "3 mississippi"}
                :role :user}
               {:chat-id chat-id-2
                :content {:type :progress :state :running :text "Waiting model"}
                :role :system}
               {:chat-id chat-id-2
                :content {:type :progress :state :running :text "Generating"}
                :role :system}
               {:chat-id chat-id-2
                :content {:type :text :text "4"}
                :role :assistant}
               {:chat-id chat-id-2
                :content {:type :text :text " mississippi"}
                :role :assistant}
               {:chat-id chat-id-2
                :content {:state :finished :type :progress}
                :role :system}]}
             (h/messages)))))))

(deftest prompt-history-sanitized-notice-test
  (testing "cross-api history notice is shown on the first prompt after an api swap only (#660)"
    (h/reset-components!)
    (let [chat-id "api-swap-chat"
          notices (fn []
                    (->> (:chat-content-received (h/messages))
                         (keep #(get-in % [:content :text]))
                         (filterv #(string/includes? % "from a previous provider"))))
          ;; Mirrors eca.llm-api/prompt!: the sanitizer only filters the request,
          ;; so foreign entries kept in history are dropped again on every prompt.
          api-mock (fn [{:keys [provider model model-capabilities config past-messages
                                on-history-sanitized on-first-response-received on-message-received]}]
                     (let [target-api (:api (llm-api/provider->api-handler provider model model-capabilities config))
                           {:keys [dropped-count dropped-apis]} (#'llm-api/sanitize-past-messages-for-api target-api past-messages)]
                       (when (pos? dropped-count)
                         (on-history-sanitized {:dropped-count dropped-count
                                                :dropped-apis dropped-apis
                                                :target-api target-api})))
                     (on-first-response-received {:type :text :text "ok"})
                     (on-message-received {:type :text :text "ok"})
                     (on-message-received {:type :finish}))
          mocks {:all-tools-mock (constantly []) :api-mock api-mock}]
      (swap! (h/db*) update :models #(merge % {"anthropic/claude-opus-4" {:tools true}}))
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :model "anthropic/claude-opus-4"
              :last-api :anthropic
              :messages [{:role "user" :content [{:type :text :text "read foo"}]}
                         {:role "tool_call" :content {:id "toolu_1" :full-name "eca__read_file" :arguments {} :api :anthropic}}
                         {:role "tool_call_output" :content {:id "toolu_1" :output {:contents []} :api :anthropic}}
                         {:role "assistant" :content [{:type :text :text "done"}]}]})

      (prompt! {:message "first after swap" :chat-id chat-id :model "openai/gpt-5.2"} mocks)
      (is (match? [#"^Note: dropped 2 history entries from a previous provider \(anthropic\)"] (notices)))
      (is (= :openai-responses (get-in (h/db) [:chats chat-id :last-api])))

      (h/reset-messenger!)
      (prompt! {:message "second" :chat-id chat-id :model "openai/gpt-5.2"} mocks)
      (is (empty? (notices)) "same api as the last prompt: entries are still dropped but not re-announced")
      (is (match? (m/embeds [{:role "tool_call" :content {:api :anthropic}}])
                  (get-in (h/db) [:chats chat-id :messages]))
          "history itself keeps the foreign entries")

      (testing "swapping api again notifies again"
        (swap! (h/db*) update-in [:chats chat-id :messages] conj
               {:role "reason" :content {:id "rs_1" :external-id "enc" :text "thinking" :api :openai-responses}})
        (h/reset-messenger!)
        (prompt! {:message "back to claude" :chat-id chat-id :model "anthropic/claude-opus-4"} mocks)
        (is (match? [#"^Note: dropped 1 history entry from a previous provider \(openai-responses\)"] (notices)))))))

(deftest prompt-persists-chat-variant-test
  (let [api-mock (fn [{:keys [on-first-response-received on-message-received]}]
                   (on-first-response-received {:type :text :text "ok"})
                   (on-message-received {:type :text :text "ok"})
                   (on-message-received {:type :finish}))
        run-prompt! (fn [params extra-config]
                      (with-redefs [llm-api/sync-or-async-prompt! api-mock
                                    llm-api/sync-prompt! (constantly nil)
                                    f.tools/call-tool! (constantly nil)
                                    f.tools/all-tools (constantly [])
                                    m.approval/approval (constantly :allow)
                                    config/await-plugins-resolved! (constantly true)]
                        (h/config! (merge {:env "test"} extra-config))
                        (swap! (h/db*) update :models
                               (fn [models]
                                 (merge {"openai/gpt-5.2" {:tools true}}
                                        (or models {}))))
                        (f.chat/prompt params (h/db*) (h/messenger) (h/config) (h/metrics))))]
    (testing "Explicit :variant on the prompt is persisted on the chat record
              so subsequent agent/model changes can preserve it"
      (h/reset-components!)
      (let [{:keys [chat-id]} (run-prompt! {:message "Hey" :variant "max"} nil)]
        (is (= "max" (get-in (h/db) [:chats chat-id :variant])))))

    (testing "When prompt has no :variant, the agent's configured :variant is persisted"
      (h/reset-components!)
      (let [{:keys [chat-id]} (run-prompt! {:message "Hey"}
                                           {:defaultAgent "code"
                                            :agent {"code" {:variant "high"}}})]
        (is (= "high" (get-in (h/db) [:chats chat-id :variant])))))

    (testing "When neither prompt nor agent has a variant, persisted :variant is nil"
      (h/reset-components!)
      (let [{:keys [chat-id]} (run-prompt! {:message "Hey"} nil)]
        (is (nil? (get-in (h/db) [:chats chat-id :variant])))))))

(deftest prompt-persists-chat-agent-test
  (let [api-mock (fn [{:keys [on-first-response-received on-message-received]}]
                   (on-first-response-received {:type :text :text "ok"})
                   (on-message-received {:type :text :text "ok"})
                   (on-message-received {:type :finish}))
        agents-config {:defaultAgent "plan"
                       :agent {"plan" {:mode "primary"}
                               "code" {:mode "primary"}}}
        run-prompt! (fn [params]
                      (with-redefs [llm-api/sync-or-async-prompt! api-mock
                                    llm-api/sync-prompt! (constantly nil)
                                    f.tools/call-tool! (constantly nil)
                                    f.tools/all-tools (constantly [])
                                    m.approval/approval (constantly :allow)
                                    config/await-plugins-resolved! (constantly true)]
                        (h/config! (merge {:env "test"} agents-config))
                        (swap! (h/db*) update :models
                               (fn [models]
                                 (merge {"openai/gpt-5.2" {:tools true}}
                                        (or models {}))))
                        (f.chat/prompt params (h/db*) (h/messenger) (h/config) (h/metrics))))]
    (testing "Agent sent on the first prompt of a new chat is persisted so resume restores it"
      (h/reset-components!)
      (let [{:keys [chat-id]} (run-prompt! {:message "Hey" :chat-id "new-chat" :agent "code"})]
        (is (= "code" (get-in (h/db) [:chats chat-id :agent])))))

    (testing "Prompt without agent keeps the chat's persisted agent instead of the default"
      (h/reset-components!)
      (run-prompt! {:message "Hey" :chat-id "agent-chat" :agent "code"})
      (run-prompt! {:message "Again" :chat-id "agent-chat"})
      (is (= "code" (get-in (h/db) [:chats "agent-chat" :agent]))))

    (testing "Prompt without agent on a new chat persists the default agent"
      (h/reset-components!)
      (let [{:keys [chat-id]} (run-prompt! {:message "Hey" :chat-id "default-chat"})]
        (is (= "plan" (get-in (h/db) [:chats chat-id :agent])))))))

(defn ^:private prompt-with-title!
  "Like prompt! but accepts a :sync-prompt-mock for title generation testing.
   Accepts optional :config in mocks to override default config."
  [params mocks]
  (let [api-mock (fn [{:keys [on-first-response-received on-message-received]}]
                   (on-first-response-received {:type :text :text "response"})
                   (on-message-received {:type :text :text "response"})
                   (on-message-received {:type :finish}))
        {:keys [chat-id] :as resp}
        (with-redefs [llm-api/sync-or-async-prompt! api-mock
                      llm-api/sync-prompt! (:sync-prompt-mock mocks)
                      f.tools/call-tool! (constantly nil)
                      f.tools/all-tools (constantly [])
                      m.approval/approval (constantly :allow)
                      config/await-plugins-resolved! (constantly true)]
          (h/config! (merge {:env "test" :chat {:title true}}
                            (:config mocks)))
          (swap! (h/db*) update :models
                 (fn [models]
                   (merge {"openai/gpt-5.2" {:tools true}}
                          (or models {}))))
          (f.chat/prompt params (h/db*) (h/messenger) (h/config) (h/metrics)))]
    (is (match? {:chat-id string? :status :prompting} resp))
    {:chat-id chat-id}))

(deftest sanitize-title-test
  (testing "strips markdown headers"
    (is (= "My Title" (#'f.chat.ops/sanitize-title "## My Title")))
    (is (= "My Title" (#'f.chat.ops/sanitize-title "### My Title"))))
  (testing "takes first non-blank line"
    (is (= "First Line" (#'f.chat.ops/sanitize-title "\n\n  First Line\nSecond Line"))))
  (testing "skips a bare markdown header line when more content follows"
    ;; Regression: Opus in planning mode sometimes answers the title prompt with
    ;; '## Understand' as the first line. Skip bare headers when a real line follows.
    (is (= "actual body line" (#'f.chat.ops/sanitize-title "## Understand\n\nactual body line")))
    (is (= "the real title" (#'f.chat.ops/sanitize-title "# Explore\nthe real title"))))
  (testing "keeps a single-line header when nothing else follows"
    (is (= "Only Title" (#'f.chat.ops/sanitize-title "## Only Title"))))
  (testing "strips control characters"
    (is (= "clean text" (#'f.chat.ops/sanitize-title "clean\u0000 \u001ftext"))))
  (testing "collapses whitespace"
    (is (= "hello world" (#'f.chat.ops/sanitize-title "hello   world"))))
  (testing "truncates to 40 chars"
    (is (= 40 (count (#'f.chat.ops/sanitize-title (apply str (repeat 60 "a")))))))
  (testing "returns empty string for blank input"
    (is (= "" (#'f.chat.ops/sanitize-title "  \n  \n  "))))
  (testing "returns nil for nil input"
    (is (nil? (#'f.chat.ops/sanitize-title nil)))))

(deftest conversation-title-transcript-test
  (testing "renders user/assistant messages as a plain-text transcript"
    (is (= "user: hi\n\nassistant: hello"
           (#'m.chat-title/conversation->title-transcript
            [{:role "user" :content [{:type :text :text "hi"}]}
             {:role "assistant" :content [{:type :text :text "hello"}]}]))))
  (testing "ignores non-text parts"
    (is (= "user: hi"
           (#'m.chat-title/conversation->title-transcript
            [{:role "user" :content [{:type :text :text "hi"}
                                     {:type :image :url "x"}]}]))))
  (testing "skips messages with no text content"
    (is (= "user: hi"
           (#'m.chat-title/conversation->title-transcript
            [{:role "user" :content [{:type :text :text "hi"}]}
             {:role "assistant" :content []}]))))
  (testing "truncates very long messages"
    (let [long-text (apply str (repeat 3000 "x"))
          out (#'m.chat-title/conversation->title-transcript
               [{:role "user" :content [{:type :text :text long-text}]}])]
      (is (string/ends-with? out " …"))
      (is (< (count out) 2100))))
  (testing "accepts string content for robustness"
    (is (= "user: hi"
           (#'m.chat-title/conversation->title-transcript
            [{:role "user" :content "hi"}])))))

(deftest title-generation-test
  (testing "generates title on first message and re-generates at third with full context"
    (h/reset-components!)
    (let [sync-prompt-calls* (atom [])
          call-count* (atom 0)
          sync-mock (fn [params]
                      (swap! sync-prompt-calls* conj params)
                      {:output-text (str "Title " (swap! call-count* inc))})
          {:keys [chat-id]} (prompt-with-title! {:message "Help me debug"} {:sync-prompt-mock sync-mock})]
      ;; Message 1: should generate title
      (is (= 1 (count @sync-prompt-calls*))
          "Should call sync-prompt! on first message")
      (is (= "Title 1" (get-in (h/db) [:chats chat-id :title])))
      (is (= 1 (count (:user-messages (first @sync-prompt-calls*))))
          "First title uses only the current user message")

        ;; Message 2: should NOT re-generate title
      (h/reset-messenger!)
      (prompt-with-title! {:message "Also refactor" :chat-id chat-id} {:sync-prompt-mock sync-mock})
      (is (= 1 (count @sync-prompt-calls*))
          "Should NOT call sync-prompt! on second message")
      (is (= "Title 1" (get-in (h/db) [:chats chat-id :title])))

        ;; Inject noisy entries into history before the retitle fires, to
        ;; exercise the role/content cleanup applied to :past-messages.
      (swap! (h/db*) update-in [:chats chat-id :messages]
             (fnil into [])
             [{:role "reason" :content "internal thoughts"}
              {:role "tool_call" :content {:name "read_file"}}
              {:role "tool_call_output" :content "file contents"}
              {:role "flag" :content {:text "ui-only"}}])

        ;; Message 3: should re-generate title with full conversation context
      (h/reset-messenger!)
      (prompt-with-title! {:message "And add tests" :chat-id chat-id} {:sync-prompt-mock sync-mock})
      (is (= 2 (count @sync-prompt-calls*))
          "Should call sync-prompt! again on third message")
      (is (= "Title 2" (get-in (h/db) [:chats chat-id :title])))
      (let [retitle-call (second @sync-prompt-calls*)
            user-text (get-in (first (:user-messages retitle-call))
                              [:content 0 :text])]
          ;; On retitle, history is flattened into a single user message so the
          ;; title model can't mirror prior assistant styling (e.g. '## Understand').
        (is (= 1 (count (:user-messages retitle-call)))
            "Retitle should flatten conversation into a single user message")
        (is (nil? (:past-messages retitle-call))
            "Retitle should not replay role-structured past-messages")
        (is (string/includes? user-text "user:")
            "Flattened transcript should mark user turns")
        (is (string/includes? user-text "assistant:")
            "Flattened transcript should mark assistant turns")
        (is (string/includes? user-text "Help me debug")
            "Flattened transcript should include first user turn")
        (is (string/includes? user-text "And add tests")
            "Flattened transcript should include current user turn")
        (is (not (string/includes? user-text "internal thoughts"))
            "Reason/tool/flag entries should be filtered out of the transcript")
        (is (not (string/includes? user-text "tool_call"))
            "Reason/tool/flag entries should be filtered out of the transcript"))

        ;; Message 4: should NOT re-generate title
      (h/reset-messenger!)
      (prompt-with-title! {:message "One more thing" :chat-id chat-id} {:sync-prompt-mock sync-mock})
      (is (= 2 (count @sync-prompt-calls*))
          "Should NOT call sync-prompt! after third message")))

  (testing "retitle respects the last compact marker, dropping pre-compaction history"
    (h/reset-components!)
    (let [sync-prompt-calls* (atom [])
          call-count* (atom 0)
          sync-mock (fn [params]
                      (swap! sync-prompt-calls* conj params)
                      {:output-text (str "Title " (swap! call-count* inc))})
          {:keys [chat-id]} (prompt-with-title! {:message "Help me debug"} {:sync-prompt-mock sync-mock})]
      (h/reset-messenger!)
      (prompt-with-title! {:message "Also refactor" :chat-id chat-id} {:sync-prompt-mock sync-mock})

        ;; Insert a compact_marker so earlier history is treated as pre-compaction
        ;; and must not reach the title LLM.
      (swap! (h/db*) update-in [:chats chat-id :messages]
             (fnil conj []) {:role "compact_marker" :content {:auto? false}})

      (h/reset-messenger!)
      (prompt-with-title! {:message "And add tests" :chat-id chat-id} {:sync-prompt-mock sync-mock})
      (let [retitle-call (second @sync-prompt-calls*)
            user-text (get-in (first (:user-messages retitle-call))
                              [:content 0 :text])]
        (is (nil? (:past-messages retitle-call))
            "Past-messages should be nil on retitle (conversation is flattened into user-messages)")
        (is (not (string/includes? user-text "Help me debug"))
            "Pre-compact content must not leak into the title transcript")
        (is (not (string/includes? user-text "Also refactor"))
            "Pre-compact content must not leak into the title transcript")
        (is (string/includes? user-text "And add tests")
            "Current user message must be in the title transcript"))))

  (testing "manual rename suppresses automatic re-titling"
    (h/reset-components!)
    (let [sync-prompt-calls* (atom [])
          sync-mock (fn [params]
                      (swap! sync-prompt-calls* conj params)
                      {:output-text "Auto Title"})
          {:keys [chat-id]} (prompt-with-title! {:message "Help me debug"} {:sync-prompt-mock sync-mock})]
      ;; Message 1: generates initial title
      (is (= 1 (count @sync-prompt-calls*)))

        ;; Manual rename
      (f.chat.ops/update-chat {:chat-id chat-id :title "My Custom Title"} (h/db*) (h/messenger) (h/metrics))
      (is (= "My Custom Title" (get-in (h/db) [:chats chat-id :title])))
      (is (true? (get-in (h/db) [:chats chat-id :title-custom?])))

        ;; Messages 2 and 3: should NOT re-generate because of manual rename
      (h/reset-messenger!)
      (prompt-with-title! {:message "Second msg" :chat-id chat-id} {:sync-prompt-mock sync-mock})
      (h/reset-messenger!)
      (prompt-with-title! {:message "Third msg" :chat-id chat-id} {:sync-prompt-mock sync-mock})
      (is (= 1 (count @sync-prompt-calls*))
          "Should NOT re-title after manual rename")
      (is (= "My Custom Title" (get-in (h/db) [:chats chat-id :title])))))

  (testing "a title set while the title request runs is kept"
    (h/reset-components!)
    (let [chat-id* (atom nil)
          sync-mock (fn [_]
                      ;; The client renames the chat before the title arrives.
                      (f.chat.ops/update-chat {:chat-id @chat-id* :title "Set By Client"}
                                          (h/db*) (h/messenger) (h/metrics))
                      {:output-text "Auto Title"})
          _ (reset! chat-id* "rename-race-chat")
          {:keys [chat-id]} (prompt-with-title! {:message "Help me debug" :chat-id "rename-race-chat"}
                                                {:sync-prompt-mock sync-mock})]
      (is (= "Set By Client" (get-in (h/db) [:chats chat-id :title])))
      (is (not-any? #(= "Auto Title" (get-in % [:content :title]))
                    (:chat-content-received (h/messages)))
          "the generated title isn't announced either")))

  (testing "title disabled in config skips all generation"
    (h/reset-components!)
    (let [sync-prompt-calls* (atom [])
          sync-mock (fn [params]
                      (swap! sync-prompt-calls* conj params)
                      {:output-text "Should not appear"})
          disabled-mocks {:sync-prompt-mock sync-mock :config {:chat {:title false}}}
          {:keys [chat-id]} (prompt-with-title! {:message "Hello"} disabled-mocks)]
      (prompt-with-title! {:message "Second" :chat-id chat-id} disabled-mocks)
      (prompt-with-title! {:message "Third" :chat-id chat-id} disabled-mocks)
      (is (zero? (count @sync-prompt-calls*))
          "Should never call sync-prompt! when title is disabled")
      (is (nil? (get-in (h/db) [:chats chat-id :title]))))))

(deftest update-chat-trust-test
  (testing "update-chat stores trust in chat state"
    (h/reset-components!)
    (let [chat-id "trust-chat"]
      (swap! (h/db*) assoc-in [:chats chat-id] {:id chat-id})
      (f.chat.ops/update-chat {:chat-id chat-id :trust true} (h/db*) (h/messenger) (h/metrics))
      (is (true? (get-in (h/db) [:chats chat-id :trust])))))

  (testing "update-chat sets trust to false"
    (h/reset-components!)
    (let [chat-id "trust-chat"]
      (swap! (h/db*) assoc-in [:chats chat-id] {:id chat-id :trust true})
      (f.chat.ops/update-chat {:chat-id chat-id :trust false} (h/db*) (h/messenger) (h/metrics))
      (is (false? (get-in (h/db) [:chats chat-id :trust])))))

  (testing "update-chat without trust does not change existing trust"
    (h/reset-components!)
    (let [chat-id "trust-chat"]
      (swap! (h/db*) assoc-in [:chats chat-id] {:id chat-id :trust true})
      (f.chat.ops/update-chat {:chat-id chat-id :title "New Title"} (h/db*) (h/messenger) (h/metrics))
      (is (true? (get-in (h/db) [:chats chat-id :trust])))
      (is (= "New Title" (get-in (h/db) [:chats chat-id :title])))))

  (testing "update-chat with trust and title updates both"
    (h/reset-components!)
    (let [chat-id "trust-chat"]
      (swap! (h/db*) assoc-in [:chats chat-id] {:id chat-id})
      (f.chat.ops/update-chat {:chat-id chat-id :title "My Chat" :trust true} (h/db*) (h/messenger) (h/metrics))
      (is (true? (get-in (h/db) [:chats chat-id :trust])))
      (is (= "My Chat" (get-in (h/db) [:chats chat-id :title]))))))

(deftest prompt-default-trust-test
  (let [finish-mock (fn [{:keys [on-first-response-received on-message-received]}]
                      (on-first-response-received {:type :text :text "ok"})
                      (on-message-received {:type :text :text "ok"})
                      (on-message-received {:type :finish}))]
    (testing "new chat with chat.defaultTrust true seeds trust and emits per-chat select-trust"
      (h/reset-components!)
      (h/config! {:chat {:defaultTrust true}})
      (let [{:keys [chat-id]} (prompt! {:message "Hi" :chat-id "default-trust-chat"}
                                       {:all-tools-mock (constantly [])
                                        :api-mock finish-mock})]
        (is (true? (get-in (h/db) [:chats chat-id :trust])))
        (is (match? {:config-updated (m/embeds [{:chat {:select-trust true}
                                                 :chat-id "default-trust-chat"}])}
                    (h/messages)))))

    (testing "explicit client trust wins over chat.defaultTrust"
      (h/reset-components!)
      (h/config! {:chat {:defaultTrust true}})
      (let [{:keys [chat-id]} (prompt! {:message "Hi" :chat-id "explicit-trust-chat" :trust false}
                                       {:all-tools-mock (constantly [])
                                        :api-mock finish-mock})]
        (is (false? (get-in (h/db) [:chats chat-id :trust])))))

    (testing "chat.defaultTrust false (default) does not seed trust"
      (h/reset-components!)
      (let [{:keys [chat-id]} (prompt! {:message "Hi" :chat-id "no-default-trust-chat"}
                                       {:all-tools-mock (constantly [])
                                        :api-mock finish-mock})]
        (is (nil? (get-in (h/db) [:chats chat-id :trust])))))))

(deftest context-overflow-auto-compact-guard-test
  (testing "context overflow after auto-compact reports error instead of looping"
    (h/reset-components!)
    (let [chat-id "overflow-compact-chat"
          api-call-count* (atom 0)
          auto-compact-count* (atom 0)]
      ;; Seed prior conversation so there is something to compact; with empty
      ;; history the overflow is surfaced immediately, see
      ;; context-overflow-first-turn-surfaces-error-test.
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :messages [{:role "user" :content [{:type :text :text "earlier question"}]}
                         {:role "assistant" :content [{:type :text :text "earlier answer"}]}]})
      (with-redefs-fn
        {#'f.chat.compaction/trigger-requested-compact!
         (fn [chat-ctx _all-tools user-messages _request _on-blocked]
           (swap! auto-compact-count* inc)
           (#'f.chat.compaction/resume-after-compact! chat-ctx user-messages))}
        (fn []
          (let [{:keys [_chat-id]}
                (prompt!
                 {:message "Do something" :chat-id chat-id}
                 {:all-tools-mock (constantly [])
                  :api-mock
                  (fn [{:keys [on-error]}]
                    (swap! api-call-count* inc)
                    (on-error {:error/type :context-overflow
                               :message "token limit exceeded"}))})]
            (is (= 1 @auto-compact-count*)
                "auto-compact should trigger exactly once, not loop")
            (is (= 2 @api-call-count*)
                "LLM should be called exactly twice: initial prompt and resume after compact")
            (is (match?
                 {:chat-content-received
                  (m/embeds [{:role :system
                              :content {:type :text
                                        :text "Context window exceeded. Auto-compacting conversation..."}}
                             {:role :system
                              :content {:type :text
                                        :text #(string/includes? % "Context window exceeded: this request is larger")}}])}
                 (h/messages))
                "Should show auto-compact attempt and then the final clear error")))))))

(deftest context-overflow-first-turn-surfaces-error-test
  (testing "context overflow with no history to compact surfaces a clear error without auto-compacting (#491)"
    (h/reset-components!)
    (let [api-call-count* (atom 0)
          auto-compact-count* (atom 0)]
      (with-redefs-fn
        {#'f.chat.compaction/trigger-requested-compact! (fn [& _] (swap! auto-compact-count* inc))}
        (fn []
          (let [{:keys [chat-id]}
                (prompt!
                 {:message "Do something"}
                 {:all-tools-mock (constantly [])
                  :api-mock
                  (fn [{:keys [on-error]}]
                    (swap! api-call-count* inc)
                    (on-error {:error/type :context-overflow
                               :message "prompt is too long"}))})]
            (is (zero? @auto-compact-count*)
                "auto-compact must NOT trigger when there is no conversation to compact")
            (is (= 1 @api-call-count*)
                "LLM should be called exactly once; no futile compact retry")
            (is (match?
                 {:chat-content-received
                  (m/embeds [{:role :system
                              :content {:type :text
                                        :text #(string/includes? % "Context window exceeded: this request is larger")}}])}
                 (h/messages))
                "Should surface a clear context-overflow error to the user")
            (is (= :idle (get-in (h/db) [:chats chat-id :status]))
                "Chat should finish in idle state")))))))

(def ^:private xai-invalid-image-body
  "Real OpenRouter/xAI 400 body for an image below the minimum pixels."
  "{\"error\":{\"message\":\"Provider returned error\",\"code\":400,\"metadata\":{\"raw\":\"{\\\"code\\\":\\\"invalid-argument\\\",\\\"error\\\":\\\"Image has 100 total pixels (10x10), which is below the minimum of 512 pixels.\\\"}\",\"provider_name\":\"xAI\"}}}")

(deftest invalid-image-recovery-test
  (testing "provider rejecting a tool-result image strips images from history and retries once"
    (h/reset-components!)
    (let [chat-id "invalid-image-chat"
          api-call-count* (atom 0)
          second-call-args* (atom nil)]
      ;; Seed a poisoned history: an MCP tool returned a tiny image (e.g.
      ;; Backseat Driver's eval-to-image) that xAI rejects on every replay.
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :messages [{:role "user" :content [{:type :text :text "evaluate this"}]}
                         {:role "tool_call" :content {:id "tc-1" :name "eval_to_image" :arguments {}}}
                         {:role "tool_call_output" :content {:id "tc-1"
                                                             :name "eval_to_image"
                                                             :output {:error false
                                                                      :contents [{:type :text :text "rendered:"}
                                                                                 {:type :image
                                                                                  :media-type "image/png"
                                                                                  :base64 "abc123"}]}}}]})
      (let [_ (prompt!
               {:message "continue please" :chat-id chat-id}
               {:all-tools-mock (constantly [])
                :api-mock
                (fn [{:keys [on-error on-first-response-received on-message-received
                             past-messages user-messages]}]
                  (case (swap! api-call-count* inc)
                    1 (do (on-first-response-received)
                          (on-error {:status 400
                                     :body xai-invalid-image-body
                                     :message (str "LLM response status: 400 body: " xai-invalid-image-body)}))
                    2 (do (reset! second-call-args* {:past-messages past-messages
                                                     :user-messages user-messages})
                          (on-first-response-received)
                          (on-message-received {:type :text :text "Recovered!"})
                          (on-message-received {:type :finish}))))})]
        (is (= 2 @api-call-count*)
            "LLM should be called exactly twice: failing request and image-stripped retry")
        (let [{:keys [past-messages user-messages]} @second-call-args*]
          (is (not (string/includes? (pr-str past-messages) ":type :image"))
              "retry request must not replay any image content")
          (is (string/includes? (pr-str past-messages) "[image removed: rejected by the LLM provider]")
              "rejected image is replaced with a placeholder at send time")
          (is (match?
               [{:role "user"
                 :content [{:type :text
                            :text #(string/includes? % "rejected by the LLM provider")}]}]
               user-messages)
              "retry nudges the model to continue since the original user message is already in history"))
        (is (= (get-in (h/db) [:chats chat-id :model])
               (get-in (h/db) [:chats chat-id :images-rejected-by-model]))
            "chat is flagged so subsequent requests to this model omit images")
        (is (match?
             {chat-id {:messages (m/embeds [{:role "tool_call_output"
                                             :content {:output {:contents [{:type :text :text "rendered:"}
                                                                           {:type :image
                                                                            :media-type "image/png"
                                                                            :base64 "abc123"}]}}}
                                            {:role "assistant"
                                             :content [{:type :text :text "Recovered!"}]}])}}
             (:chats (h/db)))
            "history keeps the original image (only outgoing requests are stripped) plus the recovered answer")
        (is (match?
             {:chat-content-received
              (m/embeds [{:role :system
                          :content {:type :text
                                    :text "The LLM provider rejected an image in the conversation. Retrying without images (omitted while this model is selected)..."}}])}
             (h/messages)))
        (is (= :idle (get-in (h/db) [:chats chat-id :status])))))))

(deftest invalid-image-flag-strips-new-images-test
  (testing "once flagged, later prompts strip images (e.g. fresh tool results) at send time without errors"
    (h/reset-components!)
    (let [chat-id "invalid-image-flagged-chat"
          request-args* (atom nil)]
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :images-rejected-by-model "openai/gpt-5.2"
              :messages [{:role "user" :content [{:type :text :text "evaluate this"}]}
                         {:role "tool_call_output" :content {:id "tc-1"
                                                             :output {:error false
                                                                      :contents [{:type :image
                                                                                  :media-type "image/png"
                                                                                  :base64 "abc123"}]}}}]})
      (prompt!
       {:message "continue please" :chat-id chat-id :model "openai/gpt-5.2"}
       {:all-tools-mock (constantly [])
        :api-mock
        (fn [{:keys [on-first-response-received on-message-received past-messages]}]
          (reset! request-args* {:past-messages past-messages})
          (on-first-response-received)
          (on-message-received {:type :text :text "Done"})
          (on-message-received {:type :finish}))})
      (is (not (string/includes? (pr-str (:past-messages @request-args*)) ":type :image"))
          "no image content is sent while the flag matches the selected model")
      (is (match?
           {chat-id {:messages (m/embeds [{:role "tool_call_output"
                                           :content {:output {:contents [{:type :image
                                                                          :media-type "image/png"
                                                                          :base64 "abc123"}]}}}])}}
           (:chats (h/db)))
          "history itself keeps the image"))))

(deftest invalid-image-retry-does-not-loop-test
  (testing "when the image-stripped retry still fails, the error surfaces instead of looping"
    (h/reset-components!)
    (let [chat-id "invalid-image-loop-chat"
          api-call-count* (atom 0)]
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :messages [{:role "user" :content [{:type :text :text "evaluate this"}]}
                         {:role "tool_call_output" :content {:id "tc-1"
                                                             :output {:error false
                                                                      :contents [{:type :image
                                                                                  :media-type "image/png"
                                                                                  :base64 "abc123"}]}}}]})
      (let [_ (prompt!
               {:message "continue please" :chat-id chat-id}
               {:all-tools-mock (constantly [])
                :api-mock
                (fn [{:keys [on-error]}]
                  (swap! api-call-count* inc)
                  (on-error {:status 400
                             :body xai-invalid-image-body
                             :message (str "LLM response status: 400 body: " xai-invalid-image-body)}))})]
        (is (= 2 @api-call-count*)
            "LLM should be called exactly twice: initial request and single retry")
        (is (match?
             {:chat-content-received
              (m/embeds [{:role :system
                          :content {:type :text
                                    :text #(string/includes? % "below the minimum of 512 pixels")}}])}
             (h/messages))
            "the provider error surfaces after the failed retry")
        (is (= :idle (get-in (h/db) [:chats chat-id :status])))))))

(deftest strip-messages-images-test
  (let [strip-messages-images #'f.chat.recovery/strip-messages-images]
    (testing "replaces user-attached and tool-result images with placeholders"
      (is (= {:stripped 2
              :messages [{:role "user"
                          :content [{:type :text :text "look at this"}
                                    {:type :text :text "[image removed: rejected by the LLM provider]"}]}
                         {:role "tool_call"
                          :content {:id "t1"}}
                         {:role "tool_call_output"
                          :content {:id "t1"
                                    :output {:contents [{:type :text :text "result:"}
                                                        {:type :text :text "[image removed: rejected by the LLM provider]"}]}}}]}
             (strip-messages-images
              [{:role "user"
                :content [{:type :text :text "look at this"}
                          {:type :image :media-type "image/png" :base64 "abc"}]}
               {:role "tool_call"
                :content {:id "t1"}}
               {:role "tool_call_output"
                :content {:id "t1"
                          :output {:contents [{:type :text :text "result:"}
                                              {:type :image :media-type "image/png" :base64 "abc"}]}}}]))))
    (testing "no-op for messages without images"
      (is (= {:stripped 0
              :messages [{:role "user" :content "string content"}
                         {:role "assistant" :content [{:type :text :text "hi"}]}
                         {:role "tool_call_output" :content {:id "t2" :output {:error true}}}]}
             (strip-messages-images
              [{:role "user" :content "string content"}
               {:role "assistant" :content [{:type :text :text "hi"}]}
               {:role "tool_call_output" :content {:id "t2" :output {:error true}}}]))))))

(deftest limit-reached-clears-compact-flags-test
  (testing ":limit-reached handler clears stale compacting?/auto-compacting? flags so /compact can be retried"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "Do something"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-message-received]}]
              (let [chat-id (-> @(h/db*) :chats keys first)]
                ;; Simulate /compact (and a prior auto-compact attempt) being in
                ;; flight when the LLM aborts with stop_reason "max_tokens" but
                ;; the heuristic considers it a genuine output cap. Without the
                ;; fix the chat stays stuck with :compacting? true forever.
                (swap! (h/db*) update-in [:chats chat-id]
                       assoc :compacting? true :auto-compacting? true)
                (on-message-received
                 {:type :limit-reached
                  :tokens {:input_tokens 200000 :output_tokens 32000}})))})]
      (is (nil? (get-in (h/db) [:chats chat-id :compacting?]))
          "compacting? must be cleared so the user can retry /compact")
      (is (nil? (get-in (h/db) [:chats chat-id :auto-compacting?]))
          "auto-compacting? must also be cleared")
      (is (match?
           {:chat-content-received
            (m/embeds [{:role :system
                        :content {:type :text
                                  :text #(string/includes? % "API limit reached. Tokens:")}}])}
           (h/messages))
          "Should still surface the API limit reached system message"))))

(deftest auto-compact-hook-block-test
  (testing "preCompact continue:false stops the turn with the prefixed reason and does not resume"
    (h/reset-components!)
    (let [prompted* (atom nil)]
      (with-redefs [m.hooks/run-pre-compact-hooks! (constantly {:blocked? true
                                                                :reason "auto blocked"
                                                                :hook-name "blocker"
                                                                :stop-turn? true})]
        (let [ctx {:db* (h/db*)
                   :config (h/config)
                   :chat-id "chat-1"
                   :agent "code"
                   :messenger (h/messenger)
                   :metrics (h/metrics)
                   :parent-chat-id "parent-1"
                   :continue-turn-fn (fn [user-messages prompt-type chat-ctx]
                                       (reset! prompted* {:user-messages user-messages
                                                          :prompt-type prompt-type
                                                          :chat-ctx chat-ctx}))}
              user-messages [{:role "user" :content [{:type :text :text "keep going"}]}]]
          (#'f.chat.compaction/trigger-requested-compact!
           ctx [] user-messages {:module :eca/compact-as-summary :trigger :auto}
           (f.chat.compaction/retry-without-compaction ctx user-messages))))
      (is (some #(= {:chat-id "chat-1"
                     :parent-chat-id "parent-1"
                     :role :system
                     :content {:type :text :text "Turn stopped by hook 'blocker': auto blocked"}}
                    %)
                (:chat-content-received (h/messages))))
      (is (nil? @prompted*)
          "stop-turn prevents resuming the original task")))

  (testing "preCompact exit 2 blocks compaction without stop-turn and resumes the original task"
    (h/reset-components!)
    (let [prompted* (atom nil)]
      (with-redefs [m.hooks/run-pre-compact-hooks! (constantly {:blocked? true
                                                                :reason nil
                                                                :hook-name "guard"
                                                                :stop-turn? false})]
        (let [ctx {:db* (h/db*)
                   :config (h/config)
                   :chat-id "chat-1"
                   :agent "code"
                   :messenger (h/messenger)
                   :parent-chat-id "parent-1"
                   :continue-turn-fn (fn [user-messages prompt-type chat-ctx]
                                       (reset! prompted* {:user-messages user-messages
                                                          :prompt-type prompt-type
                                                          :chat-ctx chat-ctx}))}
              user-messages [{:role "user" :content [{:type :text :text "keep going"}]}]]
          (#'f.chat.compaction/trigger-requested-compact!
           ctx [] user-messages {:module :eca/compact-as-summary :trigger :auto}
           (f.chat.compaction/retry-without-compaction ctx user-messages))))
      (is (match? {:chat-content-received
                   [{:chat-id "chat-1"
                     :parent-chat-id "parent-1"
                     :role :system
                     :content {:type :text :text "Compaction blocked by hook 'guard'."}}]}
                  (h/messages)))
      (is (match? {:prompt-type :auto-compact-blocked
                   :chat-ctx {:auto-compacted? true}}
                  @prompted*)))))


(defn ^:private make-tool-output-msg [id text]
  {:role "tool_call_output"
   :content {:id id
             :name "read_file"
             :output {:error false
                      :contents [{:type :text :text text}]}}})

(defn ^:private make-tool-call-msg [id]
  {:role "tool_call"
   :content {:id id :full-name "eca__read_file" :arguments {"path" "/foo"}}})

(defn ^:private make-server-tool-result-msg [id text]
  {:role "server_tool_result"
   :content {:tool-use-id id
             :raw-content [{:type "text" :text text}]}})

(deftest prune-tool-results!-test
  (testing "clears old tool results beyond protect budget"
    (let [large-text (apply str (repeat 100000 "x"))
          small-text (apply str (repeat 20000 "y"))
          messages [{:role "user" :content [{:type :text :text "hello"}]}
                    (make-tool-call-msg "1")
                    (make-tool-output-msg "1" large-text)
                    {:role "assistant" :content [{:type :text :text "found it"}]}
                    (make-tool-call-msg "2")
                    (make-tool-output-msg "2" small-text)
                    {:role "assistant" :content [{:type :text :text "done"}]}]
          db* (atom {:chats {"c1" {:messages messages}}})
          freed (#'f.chat.compaction/prune-tool-results! db* "c1" {:protect-budget 3000})]
      (is (pos? freed))
      (let [pruned (get-in @db* [:chats "c1" :messages])]
        (is (= "[content cleared to reduce context size]"
               (get-in (nth pruned 2) [:content :output :contents 0 :text])))
        (is (= small-text
               (get-in (nth pruned 5) [:content :output :contents 0 :text])))
        (is (= "hello" (get-in (nth pruned 0) [:content 0 :text])))
        (is (= "found it" (get-in (nth pruned 3) [:content 0 :text]))))))

  (testing "returns 0 and does not modify db when nothing to prune"
    (let [messages [{:role "user" :content [{:type :text :text "hello"}]}
                    (make-tool-call-msg "1")
                    (make-tool-output-msg "1" "short")
                    {:role "assistant" :content [{:type :text :text "ok"}]}]
          db* (atom {:chats {"c1" {:messages messages}}})
          freed (#'f.chat.compaction/prune-tool-results! db* "c1" {:protect-budget 40000})]
      (is (zero? freed))
      (is (= messages (get-in @db* [:chats "c1" :messages])))))

  (testing "clears server_tool_result messages beyond budget"
    (let [large-text (apply str (repeat 100000 "z"))
          messages [{:role "user" :content [{:type :text :text "hello"}]}
                    (make-server-tool-result-msg "s1" large-text)
                    {:role "assistant" :content [{:type :text :text "searched"}]}]
          db* (atom {:chats {"c1" {:messages messages}}})
          freed (#'f.chat.compaction/prune-tool-results! db* "c1" {:protect-budget 0})]
      (is (pos? freed))
      (is (= "[content cleared to reduce context size]"
             (get-in (nth (get-in @db* [:chats "c1" :messages]) 1) [:content :raw-content 0 :text])))))

  (testing "handles empty message history"
    (let [db* (atom {:chats {"c1" {:messages []}}})]
      (is (zero? (#'f.chat.compaction/prune-tool-results! db* "c1" {})))))

  (testing "stops at compact_marker boundary, does not prune pre-compaction messages"
    (let [large-text (apply str (repeat 100000 "x"))
          messages [(make-tool-call-msg "old")
                    (make-tool-output-msg "old" large-text)
                    {:role "compact_marker" :content {:auto? false}}
                    {:role "user" :content [{:type :text :text "summary"}]}
                    (make-tool-call-msg "new")
                    (make-tool-output-msg "new" large-text)]
          db* (atom {:chats {"c1" {:messages messages}}})
          freed (#'f.chat.compaction/prune-tool-results! db* "c1" {:protect-budget 0})]
      (is (pos? freed))
      (let [pruned (get-in @db* [:chats "c1" :messages])]
        ;; Pre-compaction tool output should be untouched
        (is (= large-text
               (get-in (nth pruned 1) [:content :output :contents 0 :text])))
        ;; Post-compaction tool output should be cleared
        (is (= "[content cleared to reduce context size]"
               (get-in (nth pruned 5) [:content :output :contents 0 :text])))))))

(deftest contexts-in-prompt-test
  (testing "When prompt contains @file we add a user message"
    (h/reset-components!)
    (with-redefs [fs/readable? (constantly true)
                  llm-api/refine-file-context (constantly "Mocked file content")]
      (let [{:keys [chat-id]}
            (prompt!
             {:message "Check @/path/to/file please"}
             {:all-tools-mock (constantly [])
              :api-mock
              (fn [{:keys [on-first-response-received
                           on-message-received]}]
                (on-first-response-received {:type :text :text "On it..."})
                (on-message-received {:type :text :text "On it..."})
                (on-message-received {:type :finish}))})]
        (is (match?
             {chat-id {:id chat-id
                       :messages [{:role "user"
                                   :content [{:type :text :text "Check @/path/to/file please"}
                                             {:type :text :text (m/pred #(string/includes? % "<file path"))}]}
                                  {:role "assistant" :content [{:type :text :text "On it..."}]}]}}
             (:chats (h/db)))))))
  (testing "When prompt contains @missing-file we do not add context noise"
    (h/reset-components!)
    (let [missing-file "definitely-does-not-exist-eca-test-ctx.md"
          msg (str "Check @" missing-file " please")
          {:keys [chat-id]}
          (prompt!
           {:message msg}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received
                         on-message-received]}]
              (on-first-response-received {:type :text :text "On it..."})
              (on-message-received {:type :text :text "On it..."})
              (on-message-received {:type :finish}))})]
      (is (match?
           {chat-id {:id chat-id
                     :messages [{:role "user" :content [{:type :text :text msg}]}
                                {:role "assistant" :content [{:type :text :text "On it..."}]}]}}
           (:chats (h/db))))
      (is (match?
           {:chat-content-received
            [{:chat-id chat-id
              :content {:type :text :text msg}
              :role :user}
             {:chat-id chat-id
              :content {:type :progress :state :running :text "Waiting model"}
              :role :system}
             {:chat-id chat-id
              :content {:type :progress :state :running :text "Generating"}
              :role :system}
             {:chat-id chat-id
              :content {:type :text :text "On it..."}
              :role :assistant}
             {:chat-id chat-id
              :content {:state :finished :type :progress}
              :role :system}]}
           (h/messages))))))

(deftest cursor-delivered-in-user-message-test
  (testing "cursor is appended to the user message and only re-sent when it changes (#464)"
    (h/reset-components!)
    (let [user-msgs* (atom [])
          api-mock (fn [{:keys [user-messages on-first-response-received on-message-received]}]
                     (swap! user-msgs* conj user-messages)
                     (on-first-response-received {:type :text :text "ok"})
                     (on-message-received {:type :text :text "ok"})
                     (on-message-received {:type :finish}))
          mocks {:all-tools-mock (constantly []) :api-mock api-mock}
          cursor-at (fn [line] {:type "cursor" :path "foo.clj"
                                :position {:start {:line line :character 0}
                                           :end {:line line :character 3}}})
          turn-text (fn [call-idx]
                      (->> (get @user-msgs* call-idx) first :content (keep :text) (string/join "\n")))
          {:keys [chat-id]} (prompt! {:message "one" :contexts [(cursor-at 10)]} mocks)]
      (testing "first turn includes the cursor block"
        (is (string/includes? (turn-text 0) "<cursor"))
        (is (string/includes? (turn-text 0) "10:0")))
      (h/reset-messenger!)
      (prompt! {:message "two" :chat-id chat-id :contexts [(cursor-at 10)]} mocks)
      (testing "unchanged cursor is not re-sent"
        (is (not (string/includes? (turn-text 1) "<cursor"))))
      (h/reset-messenger!)
      (prompt! {:message "three" :chat-id chat-id :contexts [(cursor-at 25)]} mocks)
      (testing "changed cursor is re-sent"
        (is (string/includes? (turn-text 2) "<cursor"))
        (is (string/includes? (turn-text 2) "25:0"))))))

(deftest prompt-show-does-not-consume-cursor-test
  (testing "/prompt-show displays editor state without updating last-editor-state"
    (h/reset-components!)
    (let [user-msgs* (atom [])
          cursor {:type "cursor" :path "foo.clj"
                  :position {:start {:line 10 :character 0}
                             :end {:line 10 :character 3}}}
          api-mock (fn [{:keys [user-messages on-first-response-received on-message-received]}]
                     (swap! user-msgs* conj user-messages)
                     (on-first-response-received {:type :text :text "ok"})
                     (on-message-received {:type :text :text "ok"})
                     (on-message-received {:type :finish}))
          mocks {:all-tools-mock (constantly []) :api-mock api-mock}
          {:keys [chat-id]} (prompt! {:message "/prompt-show" :contexts [cursor]} mocks)]
      (is (nil? (get-in (h/db) [:chats chat-id :last-editor-state])))
      (is (some #(and (= "system" (:role %))
                      (string/includes? (get-in % [:content :text] "") "<editor-state"))
                (:chat-content-received (h/messages))))
      (h/reset-messenger!)
      (prompt! {:message "real prompt" :chat-id chat-id :contexts [cursor]} mocks)
      (let [turn-text (->> @user-msgs* first first :content (keep :text) (string/join "\n"))]
        (is (string/includes? turn-text "<editor-state"))
        (is (string/includes? turn-text "<cursor"))))))

(deftest mcp-prompt-does-not-consume-cursor-test
  (testing "MCP prompts do not mark editor state as sent because they use MCP-provided messages"
    (h/reset-components!)
    (let [user-msgs* (atom [])
          cursor {:type "cursor" :path "foo.clj"
                  :position {:start {:line 10 :character 0}
                             :end {:line 10 :character 3}}}
          api-mock (fn [{:keys [user-messages on-first-response-received on-message-received]}]
                     (swap! user-msgs* conj user-messages)
                     (on-first-response-received {:type :text :text "ok"})
                     (on-message-received {:type :text :text "ok"})
                     (on-message-received {:type :finish}))
          mocks {:all-tools-mock (constantly []) :api-mock api-mock}]
      (with-redefs [m.mcp/all-prompts (constantly [{:name "my-prompt"
                                                    :server "test-server"
                                                    :arguments []}])
                    m.mcp/get-prompt! (fn [_name _arguments _db]
                                           {:messages [{:role "user"
                                                       :content [{:type :text
                                                                  :text "MCP prompt body"}]}]})]
        (let [{:keys [chat-id]} (prompt! {:message "/test-server:my-prompt" :contexts [cursor]} mocks)]
          (is (nil? (get-in (h/db) [:chats chat-id :last-editor-state])))
          (is (not (string/includes? (->> @user-msgs* first first :content (keep :text) (string/join "\n"))
                                     "<cursor")))
          (h/reset-messenger!)
          (prompt! {:message "real prompt" :chat-id chat-id :contexts [cursor]} mocks)
          (let [turn-text (->> @user-msgs* second first :content (keep :text) (string/join "\n"))]
            (is (string/includes? turn-text "<editor-state"))
            (is (string/includes? turn-text "<cursor"))))))))

(defn ^:private capturing-llm-mocks
  "Mocks answering every LLM request and capturing its user messages and instructions."
  [user-msgs* instructions*]
  {:all-tools-mock (constantly [])
   :api-mock (fn [{:keys [user-messages instructions on-first-response-received on-message-received]}]
               (swap! user-msgs* conj user-messages)
               (swap! instructions* conj instructions)
               (on-first-response-received {:type :text :text "ok"})
               (on-message-received {:type :text :text "ok"})
               (on-message-received {:type :finish}))})

(defn ^:private request-text
  "Text of the user message sent in the `idx`th captured LLM request."
  [user-msgs* idx]
  (->> (get @user-msgs* idx) first :content (keep :text) (string/join "\n")))

(defn ^:private with-temp-file
  "Calls `f` with the path of a temp file holding `content`."
  [content f]
  (let [dir (fs/create-temp-dir)
        path (str (fs/path dir "a.txt"))]
    (try
      (spit path content)
      (f path)
      (finally
        (fs/delete-tree dir)))))

(deftest attached-contexts-delivered-in-user-message-test
  (testing "context-area files go in the user message: in full once, a notice when changed, nothing once removed (#683)"
    (h/reset-components!)
    (with-temp-file
      "A-v1"
      (fn [path]
        (let [user-msgs* (atom [])
              instructions* (atom [])
              mocks (capturing-llm-mocks user-msgs* instructions*)
              attached [{:type "file" :path path}]
              {:keys [chat-id]} (prompt! {:message "one" :contexts attached} mocks)]
          (testing "a new file is sent in full, out of the system prompt"
            (is (string/includes? (request-text user-msgs* 0) "<contexts description=\"Context attached by the user"))
            (is (string/includes? (request-text user-msgs* 0) "A-v1"))
            (is (not (string/includes? (f.prompt/instructions->str (first @instructions*)) "A-v1"))))
          (h/reset-messenger!)
          (prompt! {:message "two" :chat-id chat-id :contexts attached} mocks)
          (testing "an unchanged file is not sent again"
            (is (= "two" (request-text user-msgs* 1))))
          (spit path "A-v2")
          (h/reset-messenger!)
          (prompt! {:message "three" :chat-id chat-id :contexts attached} mocks)
          (testing "a changed file is announced in one line, the model re-reads it"
            (is (string/includes? (request-text user-msgs* 2) "<changed-contexts"))
            (is (string/includes? (request-text user-msgs* 2) (str "<file path=\"" path "\"/>")))
            (is (not (string/includes? (request-text user-msgs* 2) "A-v2"))))
          (h/reset-messenger!)
          (prompt! {:message "four" :chat-id chat-id :contexts []} mocks)
          (testing "a removed file is not sent"
            (is (= "four" (request-text user-msgs* 3)))
            (is (= {} (get-in (h/db) [:chats chat-id :sent-attached-contexts]))))
          (h/reset-messenger!)
          (prompt! {:message "five" :chat-id chat-id :contexts attached} mocks)
          (testing "attaching it again sends it in full"
            (is (string/includes? (request-text user-msgs* 4) "A-v2")))
          (is (= 1 (count (distinct @instructions*)))
              "the system prompt stays the same across all turns"))))))

(deftest module-context-with-next-request-test
  (testing "eca.api/add-context! adds context to the chat's next user request, once"
    (h/reset-components!)
    (let [user-msgs* (atom [])
          instructions* (atom [])
          mocks (capturing-llm-mocks user-msgs* instructions*)
          {:keys [chat-id]} (prompt! {:message "one"} mocks)]
      (eca/add-context! {:module-id :acme/notes :chat-id chat-id :db* (h/db*)} "Remember the notes.")
      (h/reset-messenger!)
      (prompt! {:message "two" :chat-id chat-id} mocks)
      (is (= "two\n<additionalContext>\nRemember the notes.\n</additionalContext>" (request-text user-msgs* 1)))
      (is (nil? (get-in (h/db) [:chats chat-id :module-contexts])))
      (h/reset-messenger!)
      (prompt! {:message "three" :chat-id chat-id} mocks)
      (is (= "three" (request-text user-msgs* 2))))))

(def ^:private notes-context
  {:type :text :text "<additionalContext>\nNotes.\n</additionalContext>" :module :acme/notes})

(def ^:private hook-context
  {:type :text :text "<additionalContext>\nA hook's.\n</additionalContext>"})

(deftest module-context-data-test
  (testing "eca.api/add-context!'s data stays with the context in the history, where the module reads it back"
    (h/reset-components!)
    (let [user-msgs* (atom [])
          mocks (capturing-llm-mocks user-msgs* (atom []))
          {:keys [chat-id]} (prompt! {:message "one"} mocks)
          module-ctx {:module-id :acme/notes :chat-id chat-id :db* (h/db*)}]
      (eca/add-context! module-ctx "Remember the notes." {:data {:v 1}})
      (h/reset-messenger!)
      (prompt! {:message "two" :chat-id chat-id} mocks)
      (is (match? {:role "user" :content [{:text "two"}
                                          {:text "<additionalContext>\nRemember the notes.\n</additionalContext>"
                                           :module :acme/notes :data {:v 1}}]}
                  (last (filter #(= "user" (:role %)) (get-in (h/db) [:chats chat-id :messages])))))
      (is (= [{:text "Remember the notes." :data {:v 1}}] (eca/added-contexts module-ctx))))))

(deftest title-without-module-contexts-test
  (testing "the first title request doesn't get the contexts modules added"
    (h/reset-components!)
    (modules/add-external! "/tmp/acme-notes.clj"
                           {:id :acme/notes
                            :event-handlers {:chat/before-request (constantly {:additional-context "Notes index."})}})
    (let [title-calls* (atom [])]
      (prompt-with-title! {:message "Help me debug"}
                          {:sync-prompt-mock (fn [params] (swap! title-calls* conj params) {:output-text "Title"})})
      (let [title-text (->> (first @title-calls*) :user-messages first :content (keep :text) (string/join "\n"))]
        (is (string/includes? title-text "Help me debug"))
        (is (not (string/includes? title-text "Notes index."))))))
  (testing "nor the transcript of a chat titled again"
    (is (= "user: hi\n<additionalContext>\nA hook's.\n</additionalContext>"
           (#'m.chat-title/conversation->title-transcript
            [{:role "user" :content [{:type :text :text "hi"} notes-context hook-context]}])))))

(deftest reopened-chat-without-module-contexts-test
  (testing "a reopened chat shows the user's message without the contexts modules added, as it was shown live"
    (is (match? [{:role "user" :content {:type :text :text "hi\n<additionalContext>\nA hook's.\n</additionalContext>"}}]
                (#'f.chat.replay/message-content->chat-content "user" [{:type :text :text "hi"} notes-context hook-context] nil))))
  (testing "and a tool call's output without them"
    (is (match? [{} {} {:content {:type :toolCalled :outputs [{:type :text :text "ok"}]}}]
                (#'f.chat.replay/message-content->chat-content
                 "tool_call_output"
                 {:id "t1" :name "tool_a" :output {:error false :contents [{:type :text :text "ok"} notes-context]}}
                 nil)))))

(deftest resume-after-compact-without-module-contexts-test
  (testing "the request a compaction resumes goes without the contexts modules added: they were for the old window"
    (let [sent* (atom nil)]
      (#'f.chat.compaction/resume-after-compact! {:continue-turn-fn (fn [user-messages source-type _]
                                                                      (reset! sent* [user-messages source-type])
                                                                      nil)}
                                                 [{:role "user" :content [{:type :text :text "fix it"}
                                                                          notes-context
                                                                          hook-context]}])
      (is (= [[{:role "user" :content [{:type :text :text "Continue with the task. The previous user request was:"}]}
               {:role "user" :content [{:type :text :text "fix it"} hook-context]}]
              :auto-compact]
             @sent*)))))

(deftest attached-context-expanded-from-prompt-sent-once-test
  (testing "a context-area file also expanded from the prompt text with @path is sent once (#683)"
    (h/reset-components!)
    (with-temp-file
      "A-v1"
      (fn [path]
        (let [user-msgs* (atom [])
              mocks (capturing-llm-mocks user-msgs* (atom []))
              attached [{:type "file" :path path}]
              {:keys [chat-id]} (prompt! {:message (str "check @" path) :contexts attached} mocks)]
          (is (= 1 (count (re-seq #"A-v1" (request-text user-msgs* 0)))))
          (h/reset-messenger!)
          (prompt! {:message "again" :chat-id chat-id :contexts attached} mocks)
          (is (= "again" (request-text user-msgs* 1))
              "the expanded content counts as sent"))))))

(deftest prompt-show-does-not-consume-attached-contexts-test
  (testing "/prompt-show displays attached contexts without marking them as sent (#683)"
    (h/reset-components!)
    (with-temp-file
      "A-v1"
      (fn [path]
        (let [user-msgs* (atom [])
              mocks (capturing-llm-mocks user-msgs* (atom []))
              attached [{:type "file" :path path}]
              {:keys [chat-id]} (prompt! {:message "/prompt-show" :contexts attached} mocks)]
          (is (nil? (get-in (h/db) [:chats chat-id :sent-attached-contexts])))
          (is (some #(string/includes? (str (get-in % [:content :text])) "A-v1")
                    (:chat-content-received (h/messages))))
          (h/reset-messenger!)
          (prompt! {:message "real prompt" :chat-id chat-id :contexts attached} mocks)
          (is (string/includes? (request-text user-msgs* 0) "A-v1")))))))

(deftest mcp-prompt-does-not-consume-attached-contexts-test
  (testing "MCP prompts neither send attached contexts nor mark them as sent (#683)"
    (h/reset-components!)
    (with-temp-file
      "A-v1"
      (fn [path]
        (let [user-msgs* (atom [])
              mocks (capturing-llm-mocks user-msgs* (atom []))
              attached [{:type "file" :path path}]]
          (with-redefs [m.mcp/all-prompts (constantly [{:name "my-prompt"
                                                        :server "test-server"
                                                        :arguments []}])
                        m.mcp/get-prompt! (fn [_name _arguments _db]
                                               {:messages [{:role "user"
                                                            :content [{:type :text
                                                                       :text "MCP prompt body"}]}]})]
            (let [{:keys [chat-id]} (prompt! {:message "/test-server:my-prompt" :contexts attached} mocks)]
              (is (nil? (get-in (h/db) [:chats chat-id :sent-attached-contexts])))
              (is (not (string/includes? (request-text user-msgs* 0) "A-v1")))
              (h/reset-messenger!)
              (prompt! {:message "real prompt" :chat-id chat-id :contexts attached} mocks)
              (is (string/includes? (request-text user-msgs* 1) "A-v1")))))))))

(deftest attached-contexts-resent-after-history-reset-test
  (testing "attached contexts are sent again once the history holding them is compacted, rolled back or cleared (#683)"
    (h/reset-components!)
    (with-temp-file
      "A-v1"
      (fn [path]
        (let [user-msgs* (atom [])
              mocks (capturing-llm-mocks user-msgs* (atom []))
              attached [{:type "file" :path path}]
              {:keys [chat-id]} (prompt! {:message "one" :contexts attached} mocks)
              sent-in-full? (fn [message]
                              (h/reset-messenger!)
                              (prompt! {:message message :chat-id chat-id :contexts attached} mocks)
                              (string/includes? (request-text user-msgs* (dec (count @user-msgs*))) "A-v1"))]
          (is (not (sent-in-full? "two")))
          (testing "after compaction"
            (#'m.compact-as-summary/write-summary! {:chat-id chat-id
                                                    :full-model "openai/gpt-5.2"
                                                    :db* (h/db*)
                                                    :messenger (h/messenger)}
                                                   false)
            (is (sent-in-full? "three")))
          (testing "after rollback"
            (f.chat.ops/rollback-chat {:chat-id chat-id
                                   :include ["messages"]
                                   :content-id (get-in (h/db) [:chats chat-id :messages 0 :content-id])}
                                  (h/db*) (h/messenger) (h/metrics))
            (is (sent-in-full? "four")))
          (testing "after clear"
            (f.chat.ops/clear-chat {:chat-id chat-id :messages true} (h/db*) (h/messenger) (h/metrics))
            (is (sent-in-full? "five"))))))))

(deftest attached-contexts-tracked-for-unanswered-turn-test
  (testing "attached contexts of a turn that failed before any response are tracked once its messages reach the history (#683)"
    (h/reset-components!)
    (with-temp-file
      "A-v1"
      (fn [path]
        (let [user-msgs* (atom [])
              attached [{:type "file" :path path}]
              failing-mocks {:all-tools-mock (constantly [])
                             :api-mock (fn [{:keys [user-messages on-error]}]
                                         (swap! user-msgs* conj user-messages)
                                         (on-error {:message "boom"}))}
              {:keys [chat-id]} (prompt! {:message "one" :contexts attached} failing-mocks)]
          (is (string/includes? (request-text user-msgs* 0) "A-v1"))
          (is (some #(string/includes? (str (get-in % [:content 1 :text])) "A-v1")
                    (get-in (h/db) [:chats chat-id :messages]))
              "the unanswered user message is kept in the history")
          (h/reset-messenger!)
          (prompt! {:message "two" :chat-id chat-id :contexts attached}
                   (capturing-llm-mocks user-msgs* (atom [])))
          (is (= "two" (request-text user-msgs* 1))
              "not sent twice"))))))

(deftest title-generation-image-test
  (testing "the title gets the text, but the chat keeps the attached image"
    (h/reset-components!)
    (let [calls* (atom [])
          {:keys [chat-id]} (prompt-with-title!
                             {:message "Explain this screenshot"
                              :contexts [{:type "image" :media-type "image/png" :base64 "YWJj"}]}
                             {:sync-prompt-mock (fn [params]
                                                  (swap! calls* conj (:user-messages params))
                                                  {:output-text "Screenshot"})})]
      (is (= [[{:role "user" :content [{:type :text :text "Explain this screenshot"}]}]] @calls*))
      (is (match? [{:type :text} {:type :image :base64 "YWJj"}]
                  (get-in (h/db) [:chats chat-id :messages 0 :content])))))
  (testing "an image without text skips the title request, even on the third prompt"
    (let [messages [{:role "user" :content [{:type :text :text " "} {:type :image :media-type "image/png" :base64 "YWJj"}]}]]
      (with-redefs [llm-api/sync-prompt! (fn [_] (is false "Unexpected title request"))]
        (doseq [n [1 3]]
          (is (nil? (#'m.chat-title/model-title {:db* (atom {}) :config {:chat {:title true}}}
                                                {:prompt-count n :messages messages :prompt-messages messages}))))))))

(deftest title-generation-skips-attached-contexts-test
  (testing "the first title request gets the prompt but not the attached contexts (#683)"
    (h/reset-components!)
    (with-temp-file
      "A-v1"
      (fn [path]
        (let [title-calls* (atom [])]
          (prompt-with-title! {:message "Help me debug" :contexts [{:type "file" :path path}]}
                              {:sync-prompt-mock (fn [params]
                                                   (swap! title-calls* conj params)
                                                   {:output-text "Title"})})
          (let [title-text (->> (first @title-calls*) :user-messages first :content (keep :text) (string/join "\n"))]
            (is (string/includes? title-text "Help me debug"))
            (is (not (string/includes? title-text "A-v1")))))))))

(deftest basic-tool-calling-prompt-test
  (testing "Asking to list directories, LLM will check for allowed directories and then list files"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "List the files you are allowed to see"}
           {:all-tools-mock (constantly [{:name "list_allowed_directories" :full-name "eca__list_allowed_directories" :server {:name "eca"}}])
            :api-mock
            (fn [{:keys [on-first-response-received
                         on-message-received
                         on-prepare-tool-call
                         on-tools-called]}]
              (on-first-response-received {:type :text :text "Ok,"})
              (on-message-received {:type :text :text "Ok,"})
              (on-message-received {:type :text :text " working on it"})
              (on-prepare-tool-call {:id "call-1" :full-name "eca__list_allowed_directories" :arguments-text ""})
              (on-tools-called [{:id "call-1" :full-name "eca__list_allowed_directories" :arguments {}}])
              (on-message-received {:type :text :text "I can see: \n"})
              (on-message-received {:type :text :text "/foo/bar"})
              (on-message-received {:type :finish}))
            :call-tool-mock
            (constantly {:error false
                         :contents [{:type :text :text "Allowed directories: /foo/bar"}]})})]
      (is (match?
           {chat-id {:id chat-id
                     :messages [{:role "user" :content [{:type :text :text "List the files you are allowed to see"}]}
                                {:role "assistant" :content [{:type :text :text "Ok, working on it"}]}
                                {:role "tool_call" :content {:id "call-1" :full-name "eca__list_allowed_directories" :arguments {}}}
                                {:role "tool_call_output" :content {:id "call-1" :full-name "eca__list_allowed_directories" :arguments {}
                                                                    :output {:error false
                                                                             :contents [{:text "Allowed directories: /foo/bar"
                                                                                         :type :text}]}}}
                                {:role "assistant" :content [{:type :text :text "I can see: \n/foo/bar"}]}]}}
           (:chats (h/db))))
      ;; Note: We use m/in-any-order because there's a race between progress messages
      ;; ("Calling tool", "Generating") and tool state messages (toolCallRunning,
      ;; toolCalled) - their relative order in the middle section is non-deterministic.
      (is (match?
           {:chat-content-received
            (m/in-any-order [{:role :user :content {:type :text :text "List the files you are allowed to see"}}
                             {:role :system :content {:type :progress :state :running :text "Waiting model"}}
                             {:role :system :content {:type :progress :state :running :text "Generating"}}
                             {:role :assistant :content {:type :text :text "Ok,"}}
                             {:role :assistant :content {:type :text :text " working on it"}}
                             {:role :assistant :content {:type :toolCallPrepare :id "call-1" :name "list_allowed_directories" :arguments-text ""}}
                             {:role :assistant :content {:type :toolCallRun :id "call-1" :name "list_allowed_directories" :arguments {} :manual-approval false}}
                             {:role :assistant :content {:type :toolCallRunning :id "call-1" :name "list_allowed_directories" :arguments {}}}
                             {:role :system :content {:type :progress :state :running :text "Calling tool"}}
                             {:role :assistant :content {:type :toolCalled :id "call-1" :name "list_allowed_directories" :arguments {} :total-time-ms number? :outputs [{:text "Allowed directories: /foo/bar" :type :text}]}}
                             {:role :system :content {:type :progress :state :running :text "Generating"}}
                             {:role :assistant :content {:type :text :text "I can see: "}}
                             {:role :assistant :content {:type :text :text "\n/foo/bar"}}
                             {:role :system :content {:state :finished :type :progress}}])}
           (h/messages))))))

(deftest inactive-compact-tool-error-reaches-provider-continuation-test
  (testing "inactive compact_chat result is included in the next provider request"
    (h/reset-components!)
    (let [continuation* (atom nil)
          original-all-tools f.tools/all-tools
          original-call-tool! f.tools/call-tool!
          expected-error "Chat compaction is not active for this request. This tool is available only while chat compaction is in progress. To compact manually, the user must use the `/compact` command; compaction may also start automatically when context usage reaches the configured threshold."
          {:keys [chat-id]}
          (prompt!
           {:message "Continue normally"}
           {:all-tools-mock original-all-tools
            :call-tool-mock original-call-tool!
            :api-mock
            (fn [{:keys [on-first-response-received on-message-received
                         on-prepare-tool-call on-tools-called]}]
              (on-first-response-received)
              (on-prepare-tool-call {:id "compact-call-1"
                                     :full-name "eca__compact_chat"
                                     :arguments-text "{\"summary\":\"Must not be stored\"}"})
              (reset! continuation*
                      (on-tools-called [{:id "compact-call-1"
                                         :full-name "eca__compact_chat"
                                         :arguments {"summary" "Must not be stored"}}]))
              (on-message-received {:type :text :text "Understood"})
              (on-message-received {:type :finish}))})
          tool-output (->> (:new-messages @continuation*)
                           (filter #(= "tool_call_output" (:role %)))
                           last
                           :content)]
      (is (match? {:id "compact-call-1"
                   :full-name "eca__compact_chat"
                   :error true
                   :output {:error true
                            :contents [{:type :text :text expected-error}]}}
                  tool-output)
          "the provider continuation must contain the exact inactive-compaction error for the LLM")
      (is (nil? (get-in (h/db) [:chats chat-id :last-summary])))
      (is (nil? (get-in (h/db) [:chats chat-id :compact-done?])))
      (is (not (true? (get-in (h/db) [:chats chat-id :compacting?])))
          "the accidental call must not activate or complete compaction"))))

(def ^:private steered-compact-tools
  [{:name "read_file" :full-name "eca__read_file" :server {:name "eca"}}
   {:name "compact_chat" :full-name "eca__compact_chat" :server {:name "eca"}}])

(defn ^:private steered-compact-call-tool-mock
  "Runs the real compact_chat handler so the compaction flags/summary behave as
   in production; any other tool returns a canned result."
  [full-name arguments chat-id & _]
  (if (= "eca__compact_chat" full-name)
    ((get-in m.compact-as-summary/definitions ["compact_chat" :handler]) arguments {:db* (h/db*) :chat-id chat-id})
    {:error false :contents [{:type :text :text "file contents"}]}))

(defn ^:private repeated-auto-compact-api-mock
  "API mock for a single long turn that crosses the auto-compact threshold
   again after compacting. `respond` is called with the 1-based LLM call number
   and the helpers {:usage! :read! :compact! :blank-compact! :invalid-compact! :finish! :overflow!}
   plus the raw `:on-reason` callback."
  [api-calls* respond]
  (fn [{:keys [user-messages on-first-response-received on-message-received
               on-prepare-tool-call on-tools-called on-usage-updated on-error on-reason]}]
    (swap! api-calls* conj user-messages)
    (on-first-response-received)
    (respond
     (count @api-calls*)
     {:on-reason on-reason
      :usage! (fn [input-tokens]
                (on-usage-updated {:input-tokens input-tokens :output-tokens 0}))
      :read! (fn [id]
               (on-prepare-tool-call {:id id :full-name "eca__read_file" :arguments-text "{\"path\":\"/foo\"}"})
               (on-tools-called [{:id id :full-name "eca__read_file" :arguments {"path" "/foo"}}]))
      :compact! (fn [id]
                  (on-prepare-tool-call {:id id :full-name "eca__compact_chat" :arguments-text "{\"summary\":\"Summary\"}"})
                  (on-tools-called [{:id id :full-name "eca__compact_chat" :arguments {"summary" "Summary"}}]))
      :blank-compact! (fn [id]
                        (on-prepare-tool-call {:id id :full-name "eca__compact_chat" :arguments-text "{\"summary\":\"\"}"})
                        (on-tools-called [{:id id :full-name "eca__compact_chat" :arguments {"summary" ""}}]))
      ;; A compact_chat call whose arguments are not valid JSON, as a provider passes it.
      :invalid-compact! (fn [id]
                          (let [arguments-text "{\"summary\":\"Summary</summary>"]
                            (on-prepare-tool-call {:id id :full-name "eca__compact_chat" :arguments-text arguments-text})
                            (on-tools-called [(merge {:id id :full-name "eca__compact_chat"}
                                                     (llm-util/parse-tool-call-arguments arguments-text))])))
      :finish! (fn []
                 (on-message-received {:type :text :text "Done"})
                 (on-message-received {:type :finish}))
      :overflow! (fn []
                   (on-error {:error/type :context-overflow
                              :message "token limit exceeded"}))})))

(defn ^:private repeated-auto-compact-prompt!
  ([chat-id api-calls* respond]
   (repeated-auto-compact-prompt! chat-id api-calls* respond {}))
  ([chat-id api-calls* respond config]
   (h/reset-components!)
   (h/config! (merge {:autoCompactPercentage 75
                      :prompts {:compact "Summarize the chat."}}
                     config))
   (swap! (h/db*) assoc-in [:models "openai/gpt-5.2"] {:tools true :limit {:context 1000}})
   (with-redefs [m.hooks/run-pre-compact-hooks! (constantly {:blocked? false})]
     (prompt!
      {:message "Long task" :chat-id chat-id}
      {:all-tools-mock (constantly steered-compact-tools)
       :call-tool-mock steered-compact-call-tool-mock
       :api-mock (repeated-auto-compact-api-mock api-calls* respond)}))))

(defn ^:private compact-markers [chat-id]
  (filterv #(= "compact_marker" (:role %)) (get-in (h/db) [:chats chat-id :messages])))

(deftest auto-compact-again-later-in-same-turn-test
  (testing "the threshold check compacts again when the context fills up again in the same turn"
    (let [chat-id "recompact-threshold-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! finish!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1")) "crossing the threshold compacts"))
           ;; First compaction prompt.
           2 (compact! "compact-1")
           ;; Resumed task: under the threshold at first, then above it again.
           3 (do (usage! 100)
                 (is (some? (read! "call-2")) "the compacted context is under the threshold, so the turn goes on")
                 (usage! 800)
                 (when (some? (read! "call-3"))
                   (finish!)))
           ;; Second compaction prompt.
           4 (compact! "compact-2")
           ;; Task resumed again.
           5 (finish!))))
      (is (= 5 (count @api-calls*))
          "task, compaction, resumed task, second compaction, resumed task")
      (is (= 2 (count (compact-markers chat-id))))
      (is (match? [{:role "user" :content [{:type :text :text "Continue with the task. The previous user request was:"}]}
                   {:role "user" :content [{:type :text :text "Long task"}]}]
                  (nth @api-calls* 4 nil))
          "the task resumes after the second compaction")
      (is (= :idle (get-in (h/db) [:chats chat-id :status])))))

  (testing "no second compaction when the compacted context is still above the threshold (no loop)"
    (let [chat-id "recompact-still-big-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! finish!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompt.
           2 (compact! "compact-1")
           ;; Resumed task: the compacted context is still above the threshold.
           3 (do (usage! 900)
                 (when (some? (read! "call-2"))
                   (finish!))))))
      (is (= 3 (count @api-calls*)))
      (is (= 1 (count (compact-markers chat-id))))
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest compact-chat-with-invalid-arguments-is-sent-again-test
  (testing "a compact_chat call with invalid JSON arguments gets its error back, so the LLM sends it again and the task resumes"
    (let [chat-id "invalid-compact-arguments-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! invalid-compact! finish!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompt: the first compact_chat call is broken, the next one is fine.
           2 (do (is (some? (invalid-compact! "compact-1"))
                     "the compaction goes on, with the error as the result of the call")
                 (compact! "compact-2"))
           ;; Resumed task.
           3 (finish!))))
      (is (= 3 (count @api-calls*))
          "task, compaction, resumed task: the compaction is not started again")
      (is (= 1 (count (compact-markers chat-id))))
      (is (match? (m/embeds [{:role "tool_call_output"
                              :content {:id "compact-1"
                                        :output {:error true
                                                 :contents [{:type :text :text #"not valid JSON"}]}}}
                             {:role "tool_call_output"
                              :content {:id "compact-2" :output {:contents [{:type :text :text "Compacted successfully!"}]}}}
                             {:role "user"
                              :content [{:type :text :text "The conversation was compacted/summarized, consider this summary:\nSummary"}]}])
                  (get-in (h/db) [:chats chat-id :messages])))
      (is (match? [{:role "user" :content [{:type :text :text "Continue with the task. The previous user request was:"}]}
                   {:role "user" :content [{:type :text :text "Long task"}]}]
                  (nth @api-calls* 2 nil))
          "the task resumes after the compaction")
      (is (nil? (get-in (h/db) [:chats chat-id :prompt-error])))
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest compaction-retry-prompt-test
  (testing "a reply without compact_chat gets the module's retry prompt once, then the summary is written and the task resumes"
    (let [chat-id "compaction-retry-prompt-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! finish!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompt: the model replies with text.
           2 (finish!)
           ;; The retry prompt.
           3 (compact! "compact-1")
           ;; Resumed task.
           4 (finish!))))
      (is (= 4 (count @api-calls*)))
      (is (match? [{:role "user" :content [{:type :text :text #"^Your reply was not an `eca__compact_chat` call"}]}]
                  (nth @api-calls* 2)))
      (is (= 1 (count (compact-markers chat-id))))
      (is (match? [{:role "user" :content [{:type :text :text "Continue with the task. The previous user request was:"}]}
                   {:role "user" :content [{:type :text :text "Long task"}]}]
                  (nth @api-calls* 3)))
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest steered-compact-pending-into-a-compaction-test
  (testing "a /compact steered before a compaction started is refused in its tool round, not nested"
    (let [chat-id "pending-steered-compact-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! blank-compact! finish!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompt: a /compact is pending at its first tool round.
           2 (do (swap! (h/db*) assoc-in [:chats chat-id :steer-message] "/compact keep the plan")
                 (is (some? (blank-compact! "compact-1")))
                 (compact! "compact-2"))
           ;; Resumed task.
           3 (finish!))))
      (is (= 3 (count @api-calls*)))
      (is (= 1 (count (compact-markers chat-id))))
      (is (match? (m/embeds [{:role :system :content {:type :text :text #"^`/compact` can't run"}}])
                  (:chat-content-received (h/messages)))))))

(deftest compact-chat-with-blank-summary-test
  (testing "a blank summary gets an error, the LLM sends it again and the task resumes"
    (let [chat-id "blank-compact-summary-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! blank-compact! finish!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompt: the first summary is blank, the next one is fine.
           2 (do (is (some? (blank-compact! "compact-1"))
                     "the compaction goes on, with the error as the result of the call")
                 (compact! "compact-2"))
           ;; Resumed task.
           3 (finish!))))
      (is (= 3 (count @api-calls*)))
      (is (= 1 (count (compact-markers chat-id))))
      (is (match? (m/embeds [{:role "tool_call_output"
                              :content {:id "compact-1"
                                        :output {:error true
                                                 :contents [{:type :text :text #"The summary is empty"}]}}}
                             {:role "user"
                              :content [{:type :text :text "The conversation was compacted/summarized, consider this summary:\nSummary"}]}])
                  (get-in (h/db) [:chats chat-id :messages])))
      (is (= :idle (get-in (h/db) [:chats chat-id :status])))))

  (testing "a second blank summary fails the compaction instead of replacing the chat with nothing"
    (let [chat-id "blank-compact-summary-twice-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! blank-compact!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompt: both summaries are blank.
           2 (do (is (some? (blank-compact! "compact-1")))
                 (is (nil? (blank-compact! "compact-2"))
                     "the compaction's request ends")))))
      (is (= 2 (count @api-calls*))
          "the task does not resume after a failed compaction")
      (is (empty? (compact-markers chat-id)))
      (is (match? [{:role "user" :content [{:type :text :text "Long task"}]}
                   {:role "tool_call" :content {:id "call-1"}}
                   {:role "tool_call_output" :content {:id "call-1"}}]
                  (get-in (h/db) [:chats chat-id :messages]))
          "the failed compaction's prompt and calls are dropped from the history")
      (is (match? (m/embeds [{:role :system
                              :content {:type :text :text #"^Compaction failed"}}])
                  (:chat-content-received (h/messages)))
          "not glued to the model's text")
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest failed-compaction-at-turn-start-keeps-the-prompt-test
  (testing "the prompt that started a failed auto-compaction stays in the history"
    (let [chat-id "failed-turn-start-compaction-chat"
          api-calls* (atom [])]
      ;; First turn: the context ends past the threshold.
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [_ {:keys [usage! finish!]}]
         (usage! 800)
         (finish!)))
      ;; Second turn: it compacts first, and the model writes the summary as a reply.
      (with-redefs [m.hooks/run-pre-compact-hooks! (constantly {:blocked? false})]
        (prompt! {:message "Fix X" :chat-id chat-id}
                 {:all-tools-mock (constantly steered-compact-tools)
                  :call-tool-mock steered-compact-call-tool-mock
                  :api-mock (repeated-auto-compact-api-mock api-calls* (fn [_ {:keys [finish!]}] (finish!)))}))
      (is (match? [{:role "user" :content "Summarize the chat."}]
                  (nth @api-calls* 1))
          "the second turn compacts first")
      (is (= 3 (count @api-calls*)) "after the retry, the prompt is not sent after the failed compaction")
      (is (match? [{:role "user" :content [{:type :text :text "Long task"}]}
                   {:role "assistant" :content [{:type :text :text "Done"}]}
                   {:role "user" :content [{:type :text :text "Fix X"}]}]
                  (get-in (h/db) [:chats chat-id :messages]))))))

(deftest context-overflow-later-in-same-turn-auto-compacts-test
  (testing "a context overflow after the compacted context was accepted compacts again instead of failing"
    (let [chat-id "recompact-overflow-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! finish! overflow!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; First compaction prompt.
           2 (compact! "compact-1")
           ;; Resumed task: one response under the threshold, then the provider rejects the next request.
           3 (do (usage! 100)
                 (is (some? (read! "call-2")))
                 (overflow!))
           ;; Overflow fallback compaction prompt.
           4 (compact! "compact-2")
           ;; Task resumed again.
           5 (finish!))))
      (is (= 5 (count @api-calls*)))
      (is (= 2 (count (compact-markers chat-id))))
      (is (match? {:chat-content-received
                   (m/embeds [{:role :system
                               :content {:type :text
                                         :text "Context window exceeded. Auto-compacting conversation..."}}])}
                  (h/messages)))
      (is (not-any? #(some-> % :content :text (string/includes? "Context window exceeded: this request is larger"))
                    (:chat-content-received (h/messages)))
          "the overflow is recovered, not surfaced as an error")
      (is (= :idle (get-in (h/db) [:chats chat-id :status])))))

  (testing "an overflow right after compacting still surfaces the error instead of looping (#391)"
    (let [chat-id "recompact-overflow-at-once-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! overflow!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompt.
           2 (compact! "compact-1")
           ;; Resumed task: the provider rejects the first request after the compaction.
           3 (overflow!))))
      (is (= 3 (count @api-calls*)))
      (is (= 1 (count (compact-markers chat-id))))
      (is (match? {:chat-content-received
                   (m/embeds [{:role :system
                               :content {:type :text
                                         :text #(string/includes? % "Context window exceeded: this request is larger")}}])}
                  (h/messages)))
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest auto-compact-limit-per-turn-test
  (testing "by default a turn can auto-compact a fourth time when the context refills"
    (let [chat-id "recompact-limit-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! finish!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompts.
           (2 4 6 8) (compact! (str "compact-" call-number))
           ;; Resumed tasks: the context refills above the threshold every time.
           (3 5 7) (do (usage! 100)
                       (read! (str "call-" call-number "-a"))
                       (usage! 800)
                       (is (nil? (read! (str "call-" call-number "-b")))))
           9 (finish!))))
      (is (= 9 (count @api-calls*)))
      (is (= 4 (count (compact-markers chat-id))))
      (is (= :idle (get-in (h/db) [:chats chat-id :status])))))

  (testing "autoCompactMaxPerTurn 1 compacts only once per turn"
    (let [chat-id "recompact-limit-one-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! finish!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompt.
           2 (compact! "compact-1")
           ;; Resumed task: the context refills above the threshold, but the limit is reached.
           3 (do (usage! 100)
                 (read! "call-2")
                 (usage! 800)
                 (when (some? (read! "call-3"))
                   (finish!)))))
       {:autoCompactMaxPerTurn 1})
      (is (= 3 (count @api-calls*)))
      (is (= 1 (count (compact-markers chat-id))))
      (is (= :idle (get-in (h/db) [:chats chat-id :status])))))

  (testing "after the limit, a context overflow surfaces the error instead of compacting again"
    (let [chat-id "recompact-limit-overflow-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! overflow!]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompts.
           (2 4 6) (compact! (str "compact-" call-number))
           ;; Resumed tasks: the context refills above the threshold.
           (3 5) (do (usage! 100)
                     (read! (str "call-" call-number "-a"))
                     (usage! 800)
                     (is (nil? (read! (str "call-" call-number "-b")))))
           ;; Last resumed task: the provider rejects a request.
           7 (do (usage! 100)
                 (read! "call-7-a")
                 (overflow!))))
       {:autoCompactMaxPerTurn 3})
      (is (= 7 (count @api-calls*)))
      (is (= 3 (count (compact-markers chat-id))))
      (is (match? {:chat-content-received
                   (m/embeds [{:role :system
                               :content {:type :text
                                         :text #(string/includes? % "Context window exceeded: this request is larger")}}])}
                  (h/messages)))
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest steered-compact-test
  (testing "a /compact steered while the turn runs compacts at the tool-call boundary with its instructions, then resumes the task (#600)"
    (h/reset-components!)
    ;; The test config has no resolved prompt templates; use a minimal compact one.
    (h/config! {:prompts {:compact "Summarize the chat. {{additionalUserInput}}"}})
    (let [chat-id "steered-compact-chat"
          api-calls* (atom [])
          pre-compact-hook-args* (atom nil)]
      (with-redefs [m.hooks/run-pre-compact-hooks! (fn [_chat-ctx trigger custom-instructions]
                                                      (reset! pre-compact-hook-args* {:trigger trigger
                                                                                      :custom-instructions custom-instructions})
                                                      {:blocked? false})]
        (prompt!
         {:message "Rename rfq to query" :chat-id chat-id}
         {:all-tools-mock (constantly steered-compact-tools)
          :call-tool-mock steered-compact-call-tool-mock
          :api-mock
          (fn [{:keys [user-messages on-first-response-received on-message-received
                       on-prepare-tool-call on-tools-called]}]
            (swap! api-calls* conj user-messages)
            (case (count @api-calls*)
              ;; Original task: the user steers /compact while the tool call runs.
              1 (do (on-first-response-received {:type :text :text "Reading"})
                    (on-message-received {:type :text :text "Reading"})
                    (on-prepare-tool-call {:id "call-1" :full-name "eca__read_file" :arguments-text "{\"path\":\"/foo\"}"})
                    (f.chat/prompt-steer {:chat-id chat-id :message "/compact Keep only the rename details"}
                                         (h/db*) (h/messenger) (h/config) (h/metrics))
                    (is (nil? (on-tools-called [{:id "call-1" :full-name "eca__read_file" :arguments {"path" "/foo"}}]))
                        "the compaction takes over the turn instead of continuing the LLM loop"))
              ;; Compaction prompt: the LLM submits the summary.
              2 (do (on-first-response-received)
                    (on-prepare-tool-call {:id "compact-1" :full-name "eca__compact_chat" :arguments-text "{\"summary\":\"Renamed rfq to query\"}"})
                    (on-tools-called [{:id "compact-1" :full-name "eca__compact_chat" :arguments {"summary" "Renamed rfq to query"}}]))
              ;; Resumed task.
              3 (do (on-first-response-received {:type :text :text "Done"})
                    (on-message-received {:type :text :text "Done"})
                    (on-message-received {:type :finish}))))}))
      (is (= 3 (count @api-calls*))
          "LLM is called for the task, the compaction and the resumed task")
      (is (= {:trigger "manual" :custom-instructions "Keep only the rename details"}
             @pre-compact-hook-args*)
          "preCompact hooks run as a manual compaction with the steered instructions")
      (is (match? [{:role "user" :content #(string/includes? % "Keep only the rename details")}]
                  (second @api-calls*))
          "the compact prompt carries the steered instructions")
      (is (match? [{:role "user" :content [{:type :text :text "Continue with the task. The previous user request was:"}]}
                   {:role "user" :content [{:type :text :text "Rename rfq to query"}]}]
                  (nth @api-calls* 2))
          "the original task resumes after the compaction")
      (let [messages (:chat-content-received (h/messages))
            steer-echo (some #(when (and (= :user (:role %))
                                         (= "/compact Keep only the rename details" (get-in % [:content :text])))
                                %)
                             messages)]
        (is (match? {:content {:type :text :content-id string?}} steer-echo)
            "the consumed steer is echoed to the client as the user message it was typed as")
        (is (match? {chat-id {:messages [{:role "user" :content [{:type :text :text "Rename rfq to query"}]}
                                         {:role "assistant" :content [{:type :text :text "Reading"}]}
                                         {:role "tool_call" :content {:id "call-1"}}
                                         {:role "tool_call_output" :content {:id "call-1"}}
                                         {:role "user" :content-id (get-in steer-echo [:content :content-id])}
                                         {:role "tool_call" :content {:id "compact-1"}}
                                         {:role "tool_call_output" :content {:id "compact-1"}}
                                         {:role "compact_marker" :content {:auto? false}}
                                         {:role "user" :content [{:type :text :text "The conversation was compacted/summarized, consider this summary:\nRenamed rfq to query"}]}
                                         {:role "user" :content [{:type :text :text "Continue with the task. The previous user request was:"}]}
                                         {:role "user" :content [{:type :text :text "Rename rfq to query"}]}
                                         {:role "assistant" :content [{:type :text :text "Done"}]}]}}
                    (:chats (h/db)))
            "the compaction prompt is tied to the /compact echo so rolling back to it undoes the compaction; the raw command never enters history")
        (is (match? (m/embeds [{:role :system :content {:type :text :text "Compacted chat"}}])
                    messages)
            "reported as a manual compaction"))
      (is (nil? (get-in (h/db) [:chats chat-id :steer-message])))
      (is (not (true? (get-in (h/db) [:chats chat-id :compacting?]))))
      (is (nil? (get-in (h/db) [:chats chat-id :auto-compacting?])))
      (is (nil? (get-in (h/db) [:chats chat-id :compact-done?])))
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest steered-compact-text-response-does-not-reuse-stale-summary-test
  (h/reset-components!)
  (h/config! {:prompts {:compact "Summarize the chat. {{additionalUserInput}}"}})
  (let [chat-id "steered-compact-text-only-chat"
        api-calls* (atom [])]
    (with-redefs [m.hooks/run-pre-compact-hooks! (constantly {:blocked? false})]
      (prompt!
       {:message "Rename rfq to query" :chat-id chat-id}
       {:all-tools-mock (constantly steered-compact-tools)
        :call-tool-mock steered-compact-call-tool-mock
        :api-mock
        (fn [{:keys [user-messages on-first-response-received on-message-received
                     on-prepare-tool-call on-tools-called]}]
          (swap! api-calls* conj user-messages)
          (case (count @api-calls*)
            1 (do
                (on-first-response-received {:type :text :text "Reading"})
                (on-message-received {:type :text :text "Reading"})
                (on-prepare-tool-call {:id "call-1"
                                       :full-name "eca__read_file"
                                       :arguments-text "{\"path\":\"/foo\"}"})
                (swap! (h/db*) assoc-in [:chats chat-id :last-summary] "stale summary")
                (f.chat/prompt-steer {:chat-id chat-id :message "/compact Keep only the rename details"}
                                     (h/db*) (h/messenger) (h/config) (h/metrics))
                (on-tools-called [{:id "call-1"
                                   :full-name "eca__read_file"
                                   :arguments {"path" "/foo"}}]))
            ;; the reply, then the reply to the retry prompt
            (2 3) (do
                    (on-first-response-received)
                    (on-message-received {:type :text :text "A summary without the compact tool call."})
                    (on-message-received {:type :finish}))))}))
    (let [messages (get-in (h/db) [:chats chat-id :messages])
          content (:chat-content-received (h/messages))]
      (is (= 3 (count @api-calls*))
          "the retry prompt goes once, and the original task must not resume after a failed compaction")
      (is (match? [{:role "user" :content [{:type :text :text #"^Your reply was not an `eca__compact_chat` call"}]}]
                  (nth @api-calls* 2)))
      (is (not-any? #(= "compact_marker" (:role %)) messages)
          "a textual response must not create a compact marker")
      (is (not-any? #(string/includes? (pr-str (:content %)) "stale summary") messages)
          "the prior summary must not be inserted into history")
      (is (match? [{:role "user" :content [{:type :text :text "Rename rfq to query"}]}
                   {:role "assistant" :content [{:type :text :text "Reading"}]}
                   {:role "tool_call" :content {:id "call-1"}}
                   {:role "tool_call_output" :content {:id "call-1"}}]
                  messages)
          "the failed compaction is dropped from the history")
      (is (nil? (get-in (h/db) [:chats chat-id :last-summary])))
      (is (nil? (get-in (h/db) [:chats chat-id :compact-done?])))
      (is (nil? (get-in (h/db) [:chats chat-id :auto-compacting?])))
      (is (nil? (get-in (h/db) [:chats chat-id :compacting?])))
      (is (= :idle (get-in (h/db) [:chats chat-id :status])))
      (is (match? (m/embeds [{:role :system
                              :content {:type :text
                                        :text #(and (string/includes? % "Compaction failed: the model did not submit a summary")
                                                    (string/includes? % "The conversation was not compacted."))}}])
                  content)
          "the user should see why the compaction did not happen"))))

(deftest stopped-compaction-does-not-end-later-turns-early-test
  (testing "a /compact turn stopped after compact_chat ran (here by a postToolCall hook) does not end later turns at their first tool call"
    (h/reset-components!)
    (h/config! {:prompts {:compact "Summarize the chat."}})
    (let [chat-id "stopped-compaction-chat"
          continuation* (atom ::not-called)]
      (with-redefs-fn {#'m.hooks/post-tool-call (fn [_ctx {:keys [tool-call-id]}]
                                                  (when (= "compact-1" tool-call-id)
                                                    {:stop "halt" :by "hook 'guard'"}))}
        (fn []
          (prompt!
           {:message "/compact" :chat-id chat-id}
           {:all-tools-mock (constantly steered-compact-tools)
            :call-tool-mock steered-compact-call-tool-mock
            :api-mock
            (fn [{:keys [on-first-response-received on-prepare-tool-call on-tools-called]}]
              (on-first-response-received)
              (on-prepare-tool-call {:id "compact-1" :full-name "eca__compact_chat" :arguments-text "{\"summary\":\"Renamed rfq to query\"}"})
              (on-tools-called [{:id "compact-1" :full-name "eca__compact_chat" :arguments {"summary" "Renamed rfq to query"}}]))})
          (prompt!
           {:message "Keep going" :chat-id chat-id}
           {:all-tools-mock (constantly steered-compact-tools)
            :call-tool-mock steered-compact-call-tool-mock
            :api-mock
            (fn [{:keys [on-first-response-received on-message-received on-prepare-tool-call on-tools-called]}]
              (on-first-response-received {:type :text :text "Reading"})
              (on-prepare-tool-call {:id "call-1" :full-name "eca__read_file" :arguments-text "{\"path\":\"/foo\"}"})
              (reset! continuation* (on-tools-called [{:id "call-1" :full-name "eca__read_file" :arguments {"path" "/foo"}}]))
              (on-message-received {:type :text :text "Done"})
              (on-message-received {:type :finish}))})))
      (is (match? {:new-messages (m/embeds [{:role "tool_call_output" :content {:id "call-1"}}])}
                  @continuation*)
          "the LLM loop continues with the tool results instead of ending the turn")
      (is (nil? (get-in (h/db) [:chats chat-id :compact-done?])))
      (is (nil? (get-in (h/db) [:chats chat-id :compacting?]))
          "the stopped /compact no longer blocks compactions")
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest steered-compact-blocked-by-hook-test
  (testing "a preCompact hook blocking (exit 2) a steered /compact keeps the turn going without compacting"
    (h/reset-components!)
    (let [chat-id "steered-compact-blocked-chat"
          api-call-count* (atom 0)
          continuation* (atom nil)]
      (with-redefs [m.hooks/run-pre-compact-hooks! (constantly {:blocked? true
                                                                :reason nil
                                                                :hook-name "guard"
                                                                :stop-turn? false})]
        (prompt!
         {:message "Rename rfq to query" :chat-id chat-id}
         {:all-tools-mock (constantly steered-compact-tools)
          :call-tool-mock steered-compact-call-tool-mock
          :api-mock
          (fn [{:keys [on-first-response-received on-message-received
                       on-prepare-tool-call on-tools-called]}]
            (swap! api-call-count* inc)
            (on-first-response-received {:type :text :text "Reading"})
            (on-message-received {:type :text :text "Reading"})
            (on-prepare-tool-call {:id "call-1" :full-name "eca__read_file" :arguments-text "{\"path\":\"/foo\"}"})
            (f.chat/prompt-steer {:chat-id chat-id :message "/compact Keep only the rename details"}
                                 (h/db*) (h/messenger) (h/config) (h/metrics))
            (reset! continuation* (on-tools-called [{:id "call-1" :full-name "eca__read_file" :arguments {"path" "/foo"}}]))
            (on-message-received {:type :text :text "Done"})
            (on-message-received {:type :finish}))}))
      (is (= 1 @api-call-count*) "no compaction prompt is sent")
      (is (match? {:tools steered-compact-tools
                   :new-messages (m/embeds [{:role "tool_call_output" :content {:id "call-1"}}])}
                  @continuation*)
          "the LLM loop continues normally with the tool results")
      (is (not-any? #(= "compact_marker" (:role %)) (get-in (h/db) [:chats chat-id :messages])))
      (is (not-any? #(and (= "user" (:role %))
                          (string/includes? (pr-str (:content %)) "/compact"))
                    (get-in (h/db) [:chats chat-id :messages]))
          "the blocked command is not injected as plain text either")
      (is (match? (m/embeds [{:role :user :content {:type :text :text "/compact Keep only the rename details"}}
                             {:role :system :content {:type :text :text "Compaction blocked by hook 'guard'."}}])
                  (:chat-content-received (h/messages))))
      (is (nil? (get-in (h/db) [:chats chat-id :steer-message])))
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest steered-plain-message-test
  (testing "a steered plain message is still injected as a user message at the tool-call boundary"
    (h/reset-components!)
    (let [chat-id "steered-plain-chat"
          continuation* (atom nil)]
      (prompt!
       {:message "Rename rfq to query" :chat-id chat-id}
       {:all-tools-mock (constantly steered-compact-tools)
        :call-tool-mock steered-compact-call-tool-mock
        :api-mock
        (fn [{:keys [on-first-response-received on-message-received
                     on-prepare-tool-call on-tools-called]}]
          (on-first-response-received {:type :text :text "Reading"})
          (on-message-received {:type :text :text "Reading"})
          (on-prepare-tool-call {:id "call-1" :full-name "eca__read_file" :arguments-text "{\"path\":\"/foo\"}"})
          (f.chat/prompt-steer {:chat-id chat-id :message "also check the tests"}
                               (h/db*) (h/messenger) (h/config) (h/metrics))
          (reset! continuation* (on-tools-called [{:id "call-1" :full-name "eca__read_file" :arguments {"path" "/foo"}}]))
          (on-message-received {:type :text :text "Done"})
          (on-message-received {:type :finish}))})
      (is (match? {:new-messages (m/embeds [{:role "tool_call_output" :content {:id "call-1"}}
                                            {:role "user" :content [{:type :text :text "also check the tests"}]}])}
                  @continuation*))
      (is (match? (m/embeds [{:role :user :content {:type :text :text "also check the tests" :content-id string?}}])
                  (:chat-content-received (h/messages))))
      (is (nil? (get-in (h/db) [:chats chat-id :steer-message])))
      (is (not-any? #(= "compact_marker" (:role %)) (get-in (h/db) [:chats chat-id :messages]))))))

(deftest finished-background-job-test
  (testing "a background job that finished reaches the model at the tool-call boundary, after the steered message"
    (h/reset-components!)
    (let [chat-id "finished-background-job-chat"
          continuation* (atom nil)]
      (prompt!
       {:message "Build it" :chat-id chat-id}
       {:all-tools-mock (constantly steered-compact-tools)
        :call-tool-mock steered-compact-call-tool-mock
        :api-mock
        (fn [{:keys [on-first-response-received on-message-received
                     on-prepare-tool-call on-tools-called]}]
          (on-first-response-received {:type :text :text "Reading"})
          (on-message-received {:type :text :text "Reading"})
          (on-prepare-tool-call {:id "call-1" :full-name "eca__read_file" :arguments-text "{\"path\":\"/foo\"}"})
          (f.chat/prompt-steer {:chat-id chat-id :message "also check the tests"}
                               (h/db*) (h/messenger) (h/config) (h/metrics))
          (m.shell.jobs/enqueue-job-notification! (h/db*) chat-id {:job-id "job-1" :status :completed :exit-code 0
                                                                   :label "make" :output-tail ["built"]})
          (reset! continuation* (on-tools-called [{:id "call-1" :full-name "eca__read_file" :arguments {"path" "/foo"}}]))
          (on-message-received {:type :text :text "Done"})
          (on-message-received {:type :finish}))})
      (is (match? [{:role "user" :content [{:type :text :text "also check the tests"}]}
                   {:role "user" :content [{:type :text :text (str "Background job job-1 (`make`) completed with exit code 0."
                                                                   "\nLast 20 lines of output:\nbuilt")}]}]
                  (take-last 2 (:new-messages @continuation*))))
      (is (empty? (get-in (h/db) [:chats chat-id :pending-job-notifications]))))))

(deftest steered-native-command-test
  (testing "a steer-safe native command steered while the turn runs is executed at the tool-call boundary instead of reaching the LLM as text, then the task resumes (#610)"
    (h/reset-components!)
    (let [chat-id "steered-native-command-chat"
          continuation* (atom nil)]
      (prompt!
       {:message "Rename rfq to query" :chat-id chat-id}
       {:all-tools-mock (constantly steered-compact-tools)
        :call-tool-mock steered-compact-call-tool-mock
        :api-mock
        (fn [{:keys [on-first-response-received on-message-received
                     on-prepare-tool-call on-tools-called]}]
          (on-first-response-received {:type :text :text "Reading"})
          (on-message-received {:type :text :text "Reading"})
          (on-prepare-tool-call {:id "call-1" :full-name "eca__read_file" :arguments-text "{\"path\":\"/foo\"}"})
          (is (some? (get-in (h/db) [:chats chat-id :prompt-cache])) "the prompt cache was built for this prompt")
          (f.chat/prompt-steer {:chat-id chat-id :message "/sync-system-prompt"}
                               (h/db*) (h/messenger) (h/config) (h/metrics))
          (is (= "/sync-system-prompt" (get-in (h/db) [:chats chat-id :steer-message])) "queued for the turn boundary")
          (reset! continuation* (on-tools-called [{:id "call-1" :full-name "eca__read_file" :arguments {"path" "/foo"}}]))
          (on-message-received {:type :text :text "Done"})
          (on-message-received {:type :finish}))})
      (is (match? {:tools steered-compact-tools
                   :new-messages (m/embeds [{:role "tool_call_output" :content {:id "call-1"}}])}
                  @continuation*)
          "the LLM loop continues normally with the tool results")
      (is (not-any? #(string/includes? (pr-str %) "/sync-system-prompt") (:new-messages @continuation*))
          "the command is not sent to the LLM")
      (is (not-any? #(string/includes? (pr-str (:content %)) "/sync-system-prompt")
                    (get-in (h/db) [:chats chat-id :messages]))
          "the command never enters history")
      (is (nil? (get-in (h/db) [:chats chat-id :prompt-cache])) "the command ran at the boundary")
      (is (match? (m/embeds [{:role :user :content {:type :text :text "/sync-system-prompt" :content-id string?}}
                             {:role "system" :content {:type :text :text #(string/includes? % "System prompt will be re-synced on the next message")}}])
                  (:chat-content-received (h/messages)))
          "the steer is echoed as the user message it was typed as, followed by the command output")
      (is (nil? (get-in (h/db) [:chats chat-id :steer-message])))
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest consume-steered-compact-test
  (let [consume! (fn [steer-message]
                   (h/reset-components!)
                   (swap! (h/db*) assoc-in [:chats "chat-1"]
                          (cond-> {:id "chat-1" :status :running}
                            steer-message (assoc :steer-message steer-message)))
                   (#'f.chat.steer/consume-steered-compact! "chat-1" (h/db*)
                                                      {:chat-id "chat-1" :db* (h/db*) :messenger (h/messenger) :config (h/config)}))]
    (testing "a pending /compact without instructions is consumed with empty instructions"
      (is (match? {:custom-instructions "" :content-id string?}
                  (consume! "/compact")))
      (is (nil? (get-in (h/db) [:chats "chat-1" :steer-message])))
      (is (match? [{:role :user :content {:type :text :text "/compact" :content-id string?}}]
                  (:chat-content-received (h/messages)))))
    (testing "quoted instructions are joined like a regular /compact"
      (is (match? {:custom-instructions "keep the plan only"}
                  (consume! "/compact \"keep the plan\" only"))))
    (testing "other steers are left pending untouched"
      (is (nil? (consume! "/compacting is not a command")))
      (is (= "/compacting is not a command" (get-in (h/db) [:chats "chat-1" :steer-message])))
      (is (empty? (:chat-content-received (h/messages)))))
    (testing "no pending steer"
      (is (nil? (consume! nil))))))

(deftest consume-steered-native-command-test
  (let [consume! (fn [steer-message]
                   (h/reset-components!)
                   (swap! (h/db*) assoc-in [:chats "chat-1"]
                          (cond-> {:id "chat-1" :status :running :prompt-cache {:static "cached"}}
                            steer-message (assoc :steer-message steer-message)))
                   (#'f.chat.steer/consume-steered-native-command! "chat-1" (h/db*)
                                                             {:chat-id "chat-1" :db* (h/db*) :messenger (h/messenger) :config (h/config)}))]
    (testing "a pending steer-safe native command is consumed, echoed and run with its output shown"
      (is (nil? (consume! "/sync-system-prompt")))
      (is (nil? (get-in (h/db) [:chats "chat-1" :steer-message])))
      (is (nil? (get-in (h/db) [:chats "chat-1" :prompt-cache])) "the command ran")
      (is (match? [{:role :user :content {:type :text :text "/sync-system-prompt" :content-id string?}}
                   {:role "system" :content {:type :text :text #(string/includes? % "System prompt will be re-synced on the next message")}}]
                  (:chat-content-received (h/messages)))))
    (testing "/compact, chat-changing commands and plain text are left pending untouched"
      (doseq [steer ["/compact keep the plan" "/model foo" "also check the tests"]]
        (is (nil? (consume! steer)))
        (is (= steer (get-in (h/db) [:chats "chat-1" :steer-message])))
        (is (= {:static "cached"} (get-in (h/db) [:chats "chat-1" :prompt-cache])))
        (is (empty? (:chat-content-received (h/messages))))))
    (testing "no pending steer"
      (is (nil? (consume! nil))))))

(deftest concurrent-tool-calls-test
  (testing "Running three calls simultaneously"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "Run 3 read-only tool calls simultaneously."}
           {:all-tools-mock (constantly [{:name "ro_tool_1" :full-name "eca__ro_tool_1" :server {:name "eca"} :parallel-safe? true}
                                         {:name "ro_tool_2" :full-name "eca__ro_tool_2" :server {:name "eca"} :parallel-safe? true}
                                         {:name "ro_tool_3" :full-name "eca__ro_tool_3" :server {:name "eca"} :parallel-safe? true}])
            :api-mock
            (fn [{:keys [on-first-response-received
                         on-message-received
                         on-prepare-tool-call
                         on-tools-called]}]
              (on-first-response-received {:type :text :text "Ok,"})
              (on-message-received {:type :text :text "Ok,"})
              (on-message-received {:type :text :text " working on it"})
              (on-prepare-tool-call {:id "call-1" :full-name "eca__ro_tool_1" :arguments-text ""})
              (on-prepare-tool-call {:id "call-2" :full-name "eca__ro_tool_2" :arguments-text ""})
              (on-prepare-tool-call {:id "call-3" :full-name "eca__ro_tool_3" :arguments-text ""})
              (on-tools-called [{:id "call-1" :full-name "eca__ro_tool_1" :arguments {}}
                                {:id "call-2" :full-name "eca__ro_tool_2" :arguments {}}
                                {:id "call-3" :full-name "eca__ro_tool_3" :arguments {}}])
              (on-message-received {:type :text :text "The tool calls returned: \n"})
              (on-message-received {:type :text :text "something"})
              (on-message-received {:type :finish}))
            :call-tool-mock
            ;; Ensure that the tools complete in the 3-2-1 order by adjusting sleep times
            (fn [full-name & _others]
              ;; When this is called, we are already in a future.
              (case full-name

                "eca__ro_tool_1"
                (do (deep-sleep 900)
                    {:error false
                     :contents [{:type :text :text "RO tool call 1 result"}]})

                "eca__ro_tool_2"
                (do (deep-sleep 600)
                    {:error false
                     :contents [{:type :text :text "RO tool call 2 result"}]})

                "eca__ro_tool_3"
                (do (deep-sleep 100)
                    {:error false
                     :contents [{:type :text :text "RO tool call 3 result"}]})))})]

      (is (match?
           {chat-id {:id chat-id
                     :messages [{:role "user" :content [{:type :text :text "Run 3 read-only tool calls simultaneously."}]}
                                {:role "assistant" :content [{:type :text :text "Ok, working on it"}]}
                                {:role "tool_call" :content {:id "call-3" :full-name "eca__ro_tool_3" :arguments {}}}
                                {:role "tool_call_output" :content {:id "call-3"  :full-name "eca__ro_tool_3" :arguments {}
                                                                    :output {:error false
                                                                             :contents [{:type :text, :text "RO tool call 3 result"}]}}}
                                {:role "tool_call" :content {:id "call-2" :full-name "eca__ro_tool_2" :arguments {}}}
                                {:role "tool_call_output" :content {:id "call-2" :full-name "eca__ro_tool_2" :arguments {}
                                                                    :output {:error false
                                                                             :contents [{:type :text, :text "RO tool call 2 result"}]}}}
                                {:role "tool_call" :content {:id "call-1" :full-name "eca__ro_tool_1" :arguments {}}}
                                {:role "tool_call_output" :content {:id "call-1" :full-name "eca__ro_tool_1" :arguments {}
                                                                    :output {:error false
                                                                             :contents [{:type :text, :text "RO tool call 1 result"}]}}}
                                {:role "assistant" :content [{:type :text, :text "The tool calls returned: \nsomething"}]}]}}
           (:chats (h/db))))
      (is (match?
           {:chat-content-received
            [{:role :user :content {:type :text :text "Run 3 read-only tool calls simultaneously."}}
             {:role :system :content {:type :progress :state :running, :text "Waiting model"}}
             {:role :system :content {:type :progress :state :running, :text "Generating"}}
             {:role :assistant :content {:type :text :text "Ok,"}}
             {:role :assistant :content {:type :text :text " working on it"}}
             {:role :assistant :content {:type :toolCallPrepare :id "call-1" :name "ro_tool_1" :arguments-text ""}}
             {:role :assistant :content {:type :toolCallPrepare :id "call-2" :name "ro_tool_2" :arguments-text ""}}
             {:role :assistant :content {:type :toolCallPrepare :id "call-3" :name "ro_tool_3" :arguments-text ""}}
             {:role :assistant :content {:type :toolCallRun :id "call-1" :name "ro_tool_1" :arguments {} :manual-approval false}}
             {:role :assistant :content {:type :toolCallRunning :id "call-1" :name "ro_tool_1" :arguments {}}}
             {:role :system :content {:type :progress :state :running, :text "Calling tool"}}
             {:role :assistant :content {:type :toolCallRun :id "call-2" :name "ro_tool_2" :arguments {} :manual-approval false}}
             {:role :assistant :content {:type :toolCallRunning :id "call-2" :name "ro_tool_2" :arguments {}}}
             {:role :system :content {:type :progress :state :running, :text "Calling tool"}}
             {:role :assistant :content {:type :toolCallRun :id "call-3" :name "ro_tool_3" :arguments {} :manual-approval false}}
             {:role :assistant :content {:type :toolCallRunning :id "call-3" :name "ro_tool_3" :arguments {}}}
             {:role :system :content {:type :progress :state :running, :text "Calling tool"}}
             {:role :assistant :content {:type :toolCalled :id "call-3" :name "ro_tool_3" :arguments {}
                                         :outputs [{:type :text :text "RO tool call 3 result"}]
                                         :error false}}
             {:role :assistant :content {:type :toolCalled :id "call-2" :name "ro_tool_2" :arguments {}
                                         :outputs [{:type :text :text "RO tool call 2 result"}]
                                         :error false}}
             {:role :assistant :content {:type :toolCalled :id "call-1" :name "ro_tool_1" :arguments {}
                                         :outputs [{:type :text :text "RO tool call 1 result"}]
                                         :error false}}
             {:role :system :content {:type :progress :state :running, :text "Generating"}}
             {:role :assistant :content {:type :text :text "The tool calls returned: "}}
             {:role :assistant :content {:type :text :text "\nsomething"}}
             {:role :system :content {:type :progress :state :finished}}]}
           (h/messages))))))

(deftest tool-calls-with-prompt-stop-test
  (testing "Three concurrent tool calls. Stopped before they all finished. Tool call 3 finishes. Calls 1,2 reject."
    (h/reset-components!)
    (let [wait-for-tool3 (promise)
          wait-for-tool2 (promise)
          wait-for-stop (promise)
          {:keys [chat-id]}
          (prompt!
           {:message "Run 3 read-only tool calls simultaneously."}
           {:all-tools-mock (constantly [{:name "ro_tool_1" :full-name "eca__ro_tool_1" :server {:name "eca"} :parallel-safe? true}
                                         {:name "ro_tool_2" :full-name "eca__ro_tool_2" :server {:name "eca"} :parallel-safe? true}
                                         {:name "ro_tool_3" :full-name "eca__ro_tool_3" :server {:name "eca"} :parallel-safe? true}])
            :api-mock
            (fn [{:keys [on-first-response-received
                         on-prepare-tool-call
                         on-tools-called]}]
              (let [chat-id (first (keys (:chats (h/db))))]
                (on-first-response-received {:type :text :text "Ok,"})
                (on-prepare-tool-call {:id "call-1" :full-name "eca__ro_tool_1" :arguments-text ""})
                (on-prepare-tool-call {:id "call-2" :full-name "eca__ro_tool_2" :arguments-text ""})
                (on-prepare-tool-call {:id "call-3" :full-name "eca__ro_tool_3" :arguments-text ""})
                (future (Thread/sleep 400)
                        (when (= :timeout (deref wait-for-tool3 10000 :timeout))
                          (println "tool-calls-with-prompt-stop-test: deref in prompt stop future timed out"))
                        (Thread/sleep 50)
                        (f.chat/prompt-stop {:chat-id chat-id} (h/db*) (h/messenger) (h/config) (h/metrics) {})
                        (deliver wait-for-stop true))
                (on-tools-called [{:id "call-1" :full-name "eca__ro_tool_1" :arguments {}}
                                  {:id "call-2" :full-name "eca__ro_tool_2" :arguments {}}
                                  {:id "call-3" :full-name "eca__ro_tool_3" :arguments {}}])))
            :call-tool-mock
            (fn [full-name & _others]
              ;; When this is called, we are already in a future
              (case full-name

                "eca__ro_tool_1"
                (do (deep-sleep 1000)
                    (when (= :timeout (deref wait-for-tool2 10000 :timeout))
                      (println "tool-calls-with-prompt-stop-test: deref in tool 1 timed out"))
                    {:error false
                     :contents [{:type :text :text "RO tool call 1 result"}]})

                "eca__ro_tool_2"
                (do (deep-sleep 800)
                    (when (= :timeout (deref wait-for-stop 10000 :timeout))
                      (println "tool-calls-with-prompt-stop-test: deref in tool 2 timed out"))
                    (deliver wait-for-tool2 true)
                    {:error false
                     :contents [{:type :text :text "RO tool call 2 result"}]})

                "eca__ro_tool_3"
                (do (deep-sleep 200)
                    (deliver wait-for-tool3 true)
                    {:error false
                     :contents [{:type :text :text "RO tool call 3 result"}]})))})]
      (is (match? {chat-id
                   {:id chat-id
                    :messages [{:role "user" :content [{:type :text :text "Run 3 read-only tool calls simultaneously."}]}
                               {:role "tool_call" :content {:id "call-3" :full-name "eca__ro_tool_3" :arguments {}}}
                               {:role "tool_call_output" :content {:id "call-3" :full-name "eca__ro_tool_3" :arguments {}
                                                                   :output {:error false
                                                                            :contents [{:type :text, :text "RO tool call 3 result"}]}}}
                               {:role "tool_call" :content {:id "call-2" :full-name "eca__ro_tool_2" :arguments {}}}
                               {:role "tool_call_output" :content {:id "call-2" :full-name "eca__ro_tool_2" :arguments {}
                                                                   :output {:error false
                                                                            :contents [{:type :text, :text "RO tool call 2 result"}]}}}
                               {:role "tool_call" :content {:id "call-1" :full-name "eca__ro_tool_1" :arguments {}}}
                               {:role "tool_call_output" :content {:id "call-1" :full-name "eca__ro_tool_1" :arguments {}
                                                                   :output {:error false
                                                                            :contents [{:type :text, :text "RO tool call 1 result"}]}}}]}}
                  (:chats (h/db))))
      (is (match? {:chat-content-received
                   [{:role :user :content {:type :text :text "Run 3 read-only tool calls simultaneously."}}
                    {:role :system :content {:type :progress :text "Waiting model"}}
                    {:role :system :content {:type :progress :text "Generating"}}
                    {:role :assistant :content {:type :toolCallPrepare :id "call-1" :name "ro_tool_1" :arguments-text ""}}
                    {:role :assistant :content {:type :toolCallPrepare :id "call-2" :name "ro_tool_2" :arguments-text ""}}
                    {:role :assistant :content {:type :toolCallPrepare :id "call-3" :name "ro_tool_3" :arguments-text ""}}
                    {:role :assistant :content {:type :toolCallRun :id "call-1" :name "ro_tool_1" :arguments {}}}
                    {:role :assistant :content {:type :toolCallRunning :id "call-1" :name "ro_tool_1" :arguments {}}}
                    {:role :system :content {:type :progress :state :running :text "Calling tool"}}
                    {:role :assistant :content {:type :toolCallRun :id "call-2" :name "ro_tool_2" :arguments {} :manual-approval false}}
                    {:role :assistant :content {:type :toolCallRunning :id "call-2" :name "ro_tool_2" :arguments {}}}
                    {:role :system :content {:type :progress :state :running :text "Calling tool"}}
                    {:role :assistant :content {:type :toolCallRun :id "call-3" :name "ro_tool_3" :arguments {} :manual-approval false}}
                    {:role :assistant :content {:type :toolCallRunning :id "call-3" :name "ro_tool_3" :arguments {}}}
                    {:role :system :content {:type :progress :state :running :text "Calling tool"}}
                    {:role :assistant :content {:type :toolCalled :id "call-3" :name "ro_tool_3" :arguments {}
                                                :outputs [{:type :text :text "RO tool call 3 result"}]}}
                    {:role :system :content {:type :text :text "Prompt stopped"}}
                    {:role :system :content {:type :progress :state :finished}}
                    {:role :assistant :content {:type :toolCallRejected :id "call-2" :name "ro_tool_2" :arguments {} :reason :userStop}}
                    {:role :assistant :content {:type :toolCallRejected :id "call-1" :name "ro_tool_1" :arguments {} :reason :userStop}}]}
                  (h/messages))))))

(deftest send-mcp-prompt-test
  (testing "Argument mapping for send-mcp-prompt! should map arg values to prompt argument names"
    (let [test-arguments [{:name "foo"} {:name "bar"}]
          prompt-args (atom nil)
          test-chat-ctx {:db* (atom {})}
          invoked? (atom nil)]
      (with-redefs [m.mcp/all-prompts (fn [_]
                                        [{:name "awesome-prompt" :server "srv" :arguments test-arguments}])
                    m.mcp/get-prompt! (fn [_ args-map _]
                                           (reset! prompt-args args-map)
                                           {:messages [{:role :user :content "test"}]})
                    f.chat.turn/prompt-messages! (fn [messages source-type ctx]
                                                   (reset! invoked? [messages source-type ctx]))]
        (#'f.chat/send-mcp-prompt! {:command "srv:awesome-prompt" :args [42 "yo"]} test-chat-ctx)
        (is (match?
             @prompt-args
             {"foo" 42 "bar" "yo"}))
        (is (match?
             @invoked?
             [[{:role :user :content "test"}] :mcp-prompt test-chat-ctx])))))

  (testing "shows error message and finishes chat when get-prompt! returns error-message"
    (let [test-chat-ctx {:db* (atom {})}
          sent-content (atom nil)
          finished-status (atom nil)]
      (with-redefs [m.mcp/all-prompts (fn [_]
                                        [{:name "failing-prompt" :server "srv" :arguments [{:name "arg1"}]}])
                    m.mcp/get-prompt! (fn [_ _ _]
                                           {:error-message "MCP error getting prompt: code=-32603 message=Invalid required argument: arg1"})
                    f.chat.lifecycle/send-content! (fn [_ctx _role content]
                                                     (reset! sent-content content))
                    f.chat.lifecycle/finish-chat-prompt! (fn [status _ctx]
                                                           (reset! finished-status status))]
        (#'f.chat/send-mcp-prompt! {:command "srv:failing-prompt" :args ["val1"]} test-chat-ctx)
        (is (= :text (:type @sent-content)))
        (is (string/includes? (:text @sent-content) "MCP error getting prompt"))
        (is (= :idle @finished-status)))))

  (testing "shows error message and finishes chat when get-prompt! returns nil"
    (let [test-chat-ctx {:db* (atom {})}
          sent-content (atom nil)
          finished-status (atom nil)]
      (with-redefs [m.mcp/all-prompts (fn [_]
                                        [{:name "nil-prompt" :server "srv" :arguments []}])
                    m.mcp/get-prompt! (fn [_ _ _] nil)
                    f.chat.lifecycle/send-content! (fn [_ctx _role content]
                                                     (reset! sent-content content))
                    f.chat.lifecycle/finish-chat-prompt! (fn [status _ctx]
                                                           (reset! finished-status status))]
        (#'f.chat/send-mcp-prompt! {:command "srv:nil-prompt" :args []} test-chat-ctx)
        (is (= :text (:type @sent-content)))
        (is (string/includes? (:text @sent-content) "No response from prompt"))
        (is (= :idle @finished-status))))))

(deftest delete-chat-command-test
  (testing "/delete-chat asks confirmation and /delete-chat confirm deletes the chat"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "hi"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received on-message-received]}]
              (on-first-response-received {:type :text :text "hello"})
              (on-message-received {:type :text :text "hello"})
              (on-message-received {:type :finish}))})
          llm-mock (fn [& _] (throw (ex-info "commands should not call the LLM" {})))]
      (h/reset-messenger!)
      (prompt! {:message "/delete-chat" :chat-id chat-id}
               {:all-tools-mock (constantly [])
                :api-mock llm-mock})
      (is (match?
           {:chat-content-received
            (m/embeds [{:chat-id chat-id
                        :role "system"
                        :content {:type :text
                                  :text #(string/includes? % "Run `/delete-chat confirm` to proceed.")}}])}
           (h/messages)))
      (is (some? (get-in (h/db) [:chats chat-id]))
          "chat is kept until deletion is confirmed")
      (h/reset-messenger!)
      (prompt! {:message "/delete-chat confirm" :chat-id chat-id}
               {:all-tools-mock (constantly [])
                :api-mock llm-mock})
      (is (match? {:chat-deleted [{:chat-id chat-id}]}
                  (h/messages)))
      (is (nil? (get-in (h/db) [:chats chat-id])))
      (is (contains? (:deleted-chat-ids (h/db)) chat-id)))))

(deftest unknown-command-result-test
  (testing "a command result of a type no ECA command returns ends the turn, instead of leaving the chat running"
    (h/reset-components!)
    (modules/add-external! "/tmp/acme-odd.clj" {:id :acme/odd :commands {"odd" {:handler (fn [_ _] {:type :mystery})}}})
    (let [{:keys [chat-id]} (prompt! {:message "/odd"}
                                     {:all-tools-mock (constantly [])
                                      :api-mock (fn [& _] (throw (ex-info "commands should not call the LLM" {})))})]
      (is (= :idle (get-in (h/db) [:chats chat-id :status]))))))

(deftest message->decision-test
  (testing "plain prompt message"
    (is (= {:type :prompt-message
            :message "Hello world"}
           (#'f.chat.steer/message->decision "Hello world" {} {}))))
  (testing "message starting with a absolute path"
    (is (= {:type :prompt-message
            :message "/path/to/file check this out"}
           (#'f.chat.steer/message->decision "/path/to/file check this out" {} {}))))
  (testing "ECA command without args"
    (is (= {:type :eca-command
            :command "doctor"
            :command-type :native
            :args []}
           (#'f.chat.steer/message->decision "/doctor" {} {}))))
  (testing "ECA command with args"
    (is (= {:type :eca-command
            :command "login"
            :command-type :native
            :args ["foo" "bar"]}
           (#'f.chat.steer/message->decision "/login foo bar" {} {}))))
  (testing "ECA command with args with spaces in quotes"
    (is (= {:type :eca-command
            :command "login"
            :command-type :native
            :args ["foo bar" "baz" "qux bla blow"]}
           (#'f.chat.steer/message->decision "/login \"foo bar\" baz \"qux bla blow\"" {} {}))))
  (testing "quoted file arguments with spaces remain one token"
    (is (= ["review" "@/dir/My File.clj"]
           (#'f.chat.steer/tokenize-args "review \"@/dir/My File.clj\""))))
  (with-redefs [m.mcp/all-prompts (constantly [{:name "prompt"
                                                :server "server"}])]
    (testing "MCP prompt without args"
      (is (= {:type :mcp-prompt
              :command "server:prompt"
              :args []}
             (#'f.chat.steer/message->decision "/server:prompt" {} {}))))
    (testing "MCP prompt with args"
      (is (= {:type :mcp-prompt
              :command "server:prompt"
              :args ["arg1" "arg2"]}
             (#'f.chat.steer/message->decision "/server:prompt arg1 arg2" {} {}))))))

(deftest rollback-persists-to-cache-test
  (testing "rollback flushes the trimmed history to disk so it survives an ECA restart"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "hi"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received on-message-received]}]
              (on-first-response-received {:type :text :text "hello"})
              (on-message-received {:type :text :text "hello"})
              (on-message-received {:type :finish}))})
          first-content-id (get-in (h/db) [:chats chat-id :messages 0 :content-id])
          save-calls* (atom 0)]
      (with-redefs [db.chats/save-chat! (fn [& _] (swap! save-calls* inc))]
        (f.chat.ops/rollback-chat {:chat-id chat-id
                               :include ["messages" "tools"]
                               :content-id first-content-id}
                              (h/db*) (h/messenger) (h/metrics)))
      (is (pos? @save-calls*)
          "rollback-chat should persist the trimmed history immediately"))))

(deftest rollback-chat-test
  (testing "Rollback chat removes messages after content-id"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "Count with me: 1"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received
                         on-message-received]}]
              (on-first-response-received {:type :text :text "2"})
              (on-message-received {:type :text :text "2"})
              (on-message-received {:type :finish}))})
          first-content-id (get-in (h/db) [:chats chat-id :messages 0 :content-id])
          _ (is (some? first-content-id) "first-content-id should exist")]
      ;; Verify initial state
      (is (match?
           {chat-id {:id chat-id
                     :messages [{:role "user" :content [{:type :text :text "Count with me: 1"}] :content-id first-content-id}
                                {:role "assistant" :content [{:type :text :text "2"}]}]}}
           (:chats (h/db))))

      ;; Add second message
      (h/reset-messenger!)
      (prompt!
       {:message "3"
        :chat-id chat-id}
       {:all-tools-mock (constantly [])
        :api-mock
        (fn [{:keys [on-first-response-received
                     on-message-received]}]
          (on-first-response-received {:type :text :text "4"})
          (on-message-received {:type :text :text "4"})
          (on-message-received {:type :finish}))})
      (let [second-content-id (get-in (h/db) [:chats chat-id :messages 2 :content-id])]

        ;; Verify we now have 4 messages
        (is (match?
             {chat-id {:id chat-id
                       :messages [{:role "user" :content [{:type :text :text "Count with me: 1"}] :content-id first-content-id}
                                  {:role "assistant" :content [{:type :text :text "2"}]}
                                  {:role "user" :content [{:type :text :text "3"}] :content-id second-content-id}
                                  {:role "assistant" :content [{:type :text :text "4"}]}]}}
             (:chats (h/db))))

        ;; Rollback to second message (keep first 2 messages, remove last 2)
        (h/reset-messenger!)
        (is (= {} (f.chat.ops/rollback-chat
                   {:chat-id chat-id
                    :include ["messages" "tools"]
                    :content-id second-content-id} (h/db*) (h/messenger) (h/metrics))))

        ;; Verify messages after content-id are removed (keeps messages before content-id)
        (is (match?
             {chat-id {:id chat-id
                       :messages [{:role "user" :content [{:type :text :text "Count with me: 1"}] :content-id first-content-id}
                                  {:role "assistant" :content [{:type :text :text "2"}]}]}}
             (:chats (h/db))))

        ;; Verify messenger received chat-clear and then messages
        (is (match?
             {:chat-clear [{:chat-id chat-id :messages true}]
              :chat-content-received
              [{:chat-id chat-id
                :content {:type :text :text "Count with me: 1" :content-id first-content-id}
                :role "user"}
               {:chat-id chat-id
                :content {:type :text :text "2"}
                :role "assistant"}]}
             (h/messages)))))))

(defn ^:private enable-incremental-updates!
  ([] (enable-incremental-updates! {}))
  ([capability]
   (swap! (h/db*) assoc-in
          [:client-capabilities :code-assistant :chat-capabilities :incremental-updates]
          capability)))

(defn ^:private two-turn-chat! []
  (let [api-mock (fn [reply]
                   (fn [{:keys [on-first-response-received on-message-received]}]
                     (on-first-response-received {:type :text :text reply})
                     (on-message-received {:type :text :text reply})
                     (on-message-received {:type :finish})))
        {:keys [chat-id]} (prompt! {:message "1"}
                                   {:all-tools-mock (constantly [])
                                    :api-mock (api-mock "2")})]
    (prompt! {:message "3" :chat-id chat-id}
             {:all-tools-mock (constantly [])
              :api-mock (api-mock "4")})
    chat-id))

(deftest rollback-chat-incremental-updates-test
  (testing "Clients with incrementalUpdates get chat/truncated instead of a replay"
    (h/reset-components!)
    (enable-incremental-updates!)
    (let [chat-id (two-turn-chat!)
          second-content-id (get-in (h/db) [:chats chat-id :messages 2 :content-id])]
      (h/reset-messenger!)
      (f.chat.ops/rollback-chat {:chat-id chat-id
                             :include ["messages"]
                             :content-id second-content-id}
                            (h/db*) (h/messenger) (h/metrics))
      (is (= 2 (count (get-in (h/db) [:chats chat-id :messages]))))
      (is (= {:chat-truncated [{:chat-id chat-id :content-id second-content-id}]}
             (h/messages)))))

  (testing "Unknown content-id changes nothing and sends nothing"
    (h/reset-components!)
    (enable-incremental-updates!)
    (let [chat-id (two-turn-chat!)]
      (h/reset-messenger!)
      (is (match? {:error {:code "content_not_found"}}
                  (f.chat.ops/rollback-chat {:chat-id chat-id
                                         :include ["messages"]
                                         :content-id "missing"}
                                        (h/db*) (h/messenger) (h/metrics))))
      (is (= 4 (count (get-in (h/db) [:chats chat-id :messages]))))
      (is (= {} (h/messages))))))

(defn ^:private seed-compacted-chat!
  "Seeds the history from #669: an id-bearing user message, an idless
   assistant answer, an idless compaction marker and summary, then a turn
   whose tool call recorded a change to `path` for rollback."
  [path]
  (swap! (h/db*) assoc-in [:chats "c1"]
         {:id "c1"
          :status :idle
          :messages [{:role "user" :content [{:type :text :text "first"}] :content-id "u1"}
                     {:role "assistant" :content [{:type :text :text "answer"}]}
                     {:role "compact_marker" :content {:auto? false}}
                     {:role "user" :content [{:type :text :text "summary"}]}
                     {:role "user" :content [{:type :text :text "second"}] :content-id "u2"}
                     {:role "tool_call_output" :content {:id "t1"
                                                         :name "write_file"
                                                         :output {:contents [{:type :text :text "ok"}]}}}
                     {:role "assistant" :content [{:type :text :text "done"}]}]
          :tool-calls {"t1" {:rollback-changes [{:path path :content "before"}]}}}))

(deftest rollback-chat-target-validation-test
  (let [file (str (fs/create-temp-file {:prefix "eca-rollback" :suffix ".txt"}))
        setup! (fn []
                 (h/reset-components!)
                 (spit file "after")
                 (seed-compacted-chat! file))
        rollback! (fn [params]
                    (f.chat.ops/rollback-chat (merge {:chat-id "c1" :include ["messages" "tools"]} params)
                                          (h/db*) (h/messenger) (h/metrics)))]
    (try
      (doseq [[desc params code] [["null" {:content-id nil} "invalid_request"]
                                  ["absent" {} "invalid_request"]
                                  ["blank" {:content-id " "} "invalid_request"]
                                  ["non-string" {:content-id 42} "invalid_request"]
                                  ["unknown" {:content-id "missing"} "content_not_found"]]]
        (testing (str "a " desc " content-id is rejected before touching history, files or clients")
          (setup!)
          (let [messages-before (get-in (h/db) [:chats "c1" :messages])
                save-calls* (atom 0)]
            (with-redefs [db.chats/save-chat! (fn [& _] (swap! save-calls* inc))]
              (is (match? {:error {:code code :message string?}}
                          (rollback! params))))
            (is (= messages-before (get-in (h/db) [:chats "c1" :messages])))
            (is (= "after" (slurp file)) "tool changes must not be reverted")
            (is (zero? @save-calls*))
            (is (= {} (h/messages))))))

      (testing "an unknown chat is rejected without materializing it"
        (setup!)
        (is (match? {:error {:code "chat_not_found" :message string?}}
                    (rollback! {:chat-id "ghost" :content-id "u1"})))
        (is (not (contains? (:chats (h/db)) "ghost"))))

      (testing "a valid target still rolls back the messages and tool changes from it"
        (setup!)
        (is (= {} (rollback! {:content-id "u2"})))
        (is (match? [{:role "user" :content-id "u1"}
                     {:role "assistant"}
                     {:role "compact_marker"}
                     {:role "user" :content [{:text "summary"}]}]
                    (get-in (h/db) [:chats "c1" :messages])))
        (is (= "before" (slurp file))))

      (testing "a turn stored as several messages is rolled back from its first one"
        (h/reset-components!)
        (swap! (h/db*) assoc-in [:chats "c1"]
               {:id "c1"
                :messages [{:role "user" :content [{:type :text :text "a"}] :content-id "u1"}
                           {:role "assistant" :content [{:type :text :text "b"}]}
                           {:role "user" :content [{:type :text :text "prompt 1"}] :content-id "u2"}
                           {:role "assistant" :content [{:type :text :text "prompt 2"}] :content-id "u2"}
                           {:role "assistant" :content [{:type :text :text "reply"}]}]})
        (is (= {} (rollback! {:content-id "u2" :include ["messages"]})))
        (is (= ["a" "b"]
               (mapv #(get-in % [:content 0 :text]) (get-in (h/db) [:chats "c1" :messages])))))
      (finally
        (fs/delete-if-exists file)))))

(defn ^:private seed-flagged-chat!
  "Seeds two turns whose tool calls each recorded a change to `path` for
   rollback, with a flag in between them."
  [path]
  (swap! (h/db*) assoc-in [:chats "c1"]
         {:id "c1"
          :status :idle
          :messages [{:role "user" :content [{:type :text :text "first"}] :content-id "u1"}
                     {:role "tool_call_output" :content {:id "t1"
                                                         :name "write_file"
                                                         :output {:contents [{:type :text :text "ok"}]}}}
                     {:role "assistant" :content [{:type :text :text "answer"}]}
                     {:role "flag" :content {:text "checkpoint"} :content-id "f1"}
                     {:role "user" :content [{:type :text :text "second"}] :content-id "u2"}
                     {:role "tool_call_output" :content {:id "t2"
                                                         :name "write_file"
                                                         :output {:contents [{:type :text :text "ok"}]}}}
                     {:role "assistant" :content [{:type :text :text "done"}]}]
          :tool-calls {"t1" {:rollback-changes [{:path path :content "original"}]}
                       "t2" {:rollback-changes [{:path path :content "at checkpoint"}]}}}))

(deftest rollback-chat-to-flag-test
  (let [file (str (fs/create-temp-file {:prefix "eca-rollback-flag" :suffix ".txt"}))
        setup! (fn []
                 (h/reset-components!)
                 (spit file "latest")
                 (seed-flagged-chat! file))
        rollback! (fn [content-id include]
                    (f.chat.ops/rollback-chat {:chat-id "c1" :content-id content-id :include include}
                                              (h/db*) (h/messenger) (h/metrics)))
        roles #(mapv :role (get-in (h/db) [:chats "c1" :messages]))]
    (try
      (testing "keeps the flag, removing the messages and reverting the tool changes after it"
        (setup!)
        (is (= {} (rollback! "f1" ["messages" "tools"])))
        (is (= ["user" "tool_call_output" "assistant" "flag"] (roles)))
        (is (= "at checkpoint" (slurp file))))

      (testing "replays the kept messages to legacy clients, the flag last"
        (setup!)
        (rollback! "f1" ["messages"])
        (is (match? {:chat-clear [{:chat-id "c1" :messages true}]}
                    (h/messages)))
        (is (match? {:chat-id "c1"
                     :role :system
                     :content {:type :flag :text "checkpoint" :contentId "f1"}}
                    (last (:chat-content-received (h/messages))))))

      (testing "tells incremental clients to remove what came after the flag"
        (setup!)
        (enable-incremental-updates!)
        (rollback! "f1" ["messages"])
        (is (= ["user" "tool_call_output" "assistant" "flag"] (roles)))
        (is (= {:chat-truncated [{:chat-id "c1" :after-content-id "f1"}]}
               (h/messages)))
        (is (= "latest" (slurp file)) "tool changes are only reverted with tools"))

      (testing "reverts only the tool changes after the flag, keeping the messages"
        (setup!)
        (rollback! "f1" ["tools"])
        (is (= 7 (count (roles))))
        (is (= "at checkpoint" (slurp file))))

      (testing "rolling back a message before the flag removes the flag too"
        (setup!)
        (enable-incremental-updates!)
        (rollback! "u1" ["messages" "tools"])
        (is (= [] (roles)))
        (is (= {:chat-truncated [{:chat-id "c1" :content-id "u1"}]}
               (h/messages)))
        (is (= "original" (slurp file))))
      (finally
        (fs/delete-if-exists file)))))

(deftest add-flag-test
  (testing "Legacy clients get chat/cleared and a full replay including the flag"
    (h/reset-components!)
    (let [chat-id (two-turn-chat!)
          first-content-id (get-in (h/db) [:chats chat-id :messages 0 :content-id])]
      (h/reset-messenger!)
      (f.chat.ops/add-flag {:chat-id chat-id :content-id first-content-id :text "here"}
                       (h/db*) (h/messenger) (h/metrics))
      (is (match? [{:role "user"} {:role "flag" :content {:text "here"}}
                   {:role "assistant"} {:role "user"} {:role "assistant"}]
                  (get-in (h/db) [:chats chat-id :messages])))
      (is (match? {:chat-clear [{:chat-id chat-id :messages true}]
                   :chat-content-received
                   [{:role "user"}
                    {:role :system :content {:type :flag :text "here"}}
                    {:role "assistant"}
                    {:role "user"}
                    {:role "assistant"}]}
                  (h/messages)))))

  (testing "Clients with incrementalUpdates get only the positioned flag"
    (h/reset-components!)
    (enable-incremental-updates!)
    (let [chat-id (two-turn-chat!)
          first-content-id (get-in (h/db) [:chats chat-id :messages 0 :content-id])]
      (h/reset-messenger!)
      (f.chat.ops/add-flag {:chat-id chat-id :content-id first-content-id :text "here"}
                       (h/db*) (h/messenger) (h/metrics))
      (let [flag-id (get-in (h/db) [:chats chat-id :messages 1 :content-id])]
        (is (some? flag-id))
        (is (= {:chat-content-received
                [{:chat-id chat-id
                  :role :system
                  :content {:type :flag
                            :text "here"
                            :contentId flag-id
                            :afterContentId first-content-id}}]}
               (h/messages)))))))

(deftest prompt-cache-agent-switch-test
  (testing "Static prompt cache is rebuilt when switching agents within the same chat"
    (h/reset-components!)
    (let [build-calls* (atom 0)
          real-build f.prompt/build-chat-instructions]
      (with-redefs [f.prompt/build-chat-instructions
                    (fn [& args]
                      (swap! build-calls* inc)
                      (apply real-build args))
                    ;; Test config doesn't populate :agent, so validate-agent-name
                    ;; would fall back to "code" for every input. Short-circuit it
                    ;; so the test can actually exercise an agent switch.
                    config/validate-agent-name (fn [agent-name _config] agent-name)]
        (let [mocks {:all-tools-mock (constantly [])
                     :api-mock (fn [{:keys [on-message-received]}]
                                 (on-message-received {:type :finish}))}
              {:keys [chat-id]} (prompt! {:message "Hi" :agent "code"} mocks)]
          (is (= 1 @build-calls*)
              "First prompt should build the static instructions once")
          (h/reset-messenger!)
          (prompt! {:message "Still code" :chat-id chat-id :agent "code"} mocks)
          (is (= 1 @build-calls*)
              "Second prompt with the same agent should reuse cached instructions")
          (h/reset-messenger!)
          (prompt! {:message "Switch to plan" :chat-id chat-id :agent "plan"} mocks)
          (is (= 2 @build-calls*)
              "Switching agent should invalidate the cache and rebuild instructions")
          (h/reset-messenger!)
          (prompt! {:message "Back to code" :chat-id chat-id :agent "code"} mocks)
          (is (= 3 @build-calls*)
              "Switching back to the first agent should also trigger a rebuild"))))))

(deftest prompt-cache-attached-context-change-test
  (testing "Changing a context-area file keeps the static prompt, even with autoSyncSystemPrompt: it goes in the user message (#683)"
    (h/reset-components!)
    (h/config! {:chat {:autoSyncSystemPrompt true}})
    (let [build-calls* (atom 0)
          real-build f.prompt/build-chat-instructions]
      (with-redefs [f.context/always-contexts (constantly [])
                    f.context/raw-contexts->refined (fn [contexts _db] contexts)
                    f.prompt/build-chat-instructions
                    (fn [& args]
                      (swap! build-calls* inc)
                      (apply real-build args))]
        (let [mocks {:all-tools-mock (constantly [])
                     :api-mock (fn [{:keys [on-message-received]}]
                                 (on-message-received {:type :finish}))}
              ctx-v1 {:type :file :path "foo.clj" :content "v1"}
              ctx-v2 {:type :file :path "foo.clj" :content "v2"}
              {:keys [chat-id]} (prompt! {:message "Hi" :contexts [ctx-v1]} mocks)]
          (is (= 1 @build-calls*))
          (h/reset-messenger!)
          (prompt! {:message "Changed" :chat-id chat-id :contexts [ctx-v2]} mocks)
          (is (= 1 @build-calls*) "Changed context-area file must not rebuild static instructions")
          (is (not-any? #(string/includes? (str (get-in % [:content :text])) "System prompt changed")
                        (:chat-content-received (h/messages)))
              "No system prompt changed notice"))))))

(deftest prompt-cache-absolute-prompt-file-change-test
  (testing "Static prompt cache is rebuilt when an absolute systemPromptFile changes"
    (h/reset-components!)
    (let [build-calls* (atom 0)
          real-build f.prompt/build-chat-instructions
          prompt-file (fs/create-temp-file {:prefix "eca-prompt" :suffix ".md"})]
      (try
        (spit (str prompt-file) "Prompt v1")
        (h/config! {:chat {:autoSyncSystemPrompt true}
                    :prompts {:chat nil}
                    :agent {"code" {:prompts {:chat nil}
                                      :systemPromptFile (str prompt-file)}}})
        (with-redefs [f.prompt/build-chat-instructions
                      (fn [& args]
                        (swap! build-calls* inc)
                        (apply real-build args))]
          (let [mocks {:all-tools-mock (constantly [])
                       :api-mock (fn [{:keys [on-message-received]}]
                                   (on-message-received {:type :finish}))}
                {:keys [chat-id]} (prompt! {:message "Hi" :agent "code"} mocks)]
            (is (= 1 @build-calls*))
            (h/reset-messenger!)
            (prompt! {:message "Again" :chat-id chat-id :agent "code"} mocks)
            (is (= 1 @build-calls*) "Unchanged prompt file should reuse cached static instructions")
            (spit (str prompt-file) "Prompt v2")
            (h/reset-messenger!)
            (prompt! {:message "Changed" :chat-id chat-id :agent "code"} mocks)
            (is (= 2 @build-calls*) "Changed prompt file content should rebuild static instructions")))
        (finally
          (fs/delete-if-exists prompt-file))))))

(defn ^:private system-prompt-notices []
  (->> (h/messages)
       :chat-content-received
       (filter #(= :system (:role %)))
       (keep #(get-in % [:content :text]))
       (filter #(or (string/includes? % "System prompt changed")
                    (string/includes? % "Tools changed")))))

(deftest system-prompt-changed-notice-test
  (testing "With autoSyncSystemPrompt, a system notice is sent when the system prompt changes mid-chat"
    (h/reset-components!)
    (h/config! {:chat {:autoSyncSystemPrompt true}})
    (let [rules* (atom [])
          mocks {:all-tools-mock (constantly [])
                 :api-mock (fn [{:keys [on-message-received]}]
                             (on-message-received {:type :finish}))}]
      (with-redefs [m.rules/all-rules (fn [& _] {:static @rules* :path-scoped []})]
        (let [{:keys [chat-id]} (prompt! {:message "Hi"} mocks)]
          (is (empty? (system-prompt-notices)) "No notice on the first prompt")
          (h/reset-messenger!)
          (prompt! {:message "Again" :chat-id chat-id} mocks)
          (is (empty? (system-prompt-notices)) "No notice when nothing changed")
          (h/reset-messenger!)
          (reset! rules* [{:id "r1" :name "r1" :scope :project :content "Rule v1"}])
          (prompt! {:message "Changed" :chat-id chat-id} mocks)
          (is (= ["System prompt changed (rules), prompt cache invalidated."]
                 (system-prompt-notices))
              "Notice names the changed category"))))))

(deftest module-prompt-sections-change-test
  (let [conventions* (atom "Use tabs.")
        instructions* (atom [])
        mocks (capturing-llm-mocks (atom []) instructions*)
        last-prompt #(f.prompt/instructions->str (last @instructions*))
        add-module! #(modules/add-external! "/tmp/acme-prompt.clj"
                                            {:id :acme/prompt
                                             :system-prompts [{:id :acme/conventions :content (fn [_] @conventions*)}]})]
    (testing "with autoSyncSystemPrompt, a change in a module's static section re-syncs the system prompt"
      (h/reset-components!)
      (h/config! {:chat {:autoSyncSystemPrompt true}})
      (add-module!)
      (let [{:keys [chat-id]} (prompt! {:message "Hi"} mocks)]
        (is (string/includes? (last-prompt) "Use tabs."))
        (h/reset-messenger!)
        (prompt! {:message "Again" :chat-id chat-id} mocks)
        (is (empty? (system-prompt-notices)) "No notice when nothing changed")
        (h/reset-messenger!)
        (reset! conventions* "Use spaces.")
        (prompt! {:message "Changed" :chat-id chat-id} mocks)
        (is (= ["System prompt changed (modules), prompt cache invalidated."] (system-prompt-notices)))
        (is (string/includes? (last-prompt) "Use spaces."))))
    (testing "pinned by default: it says the change applies to new chats"
      (h/reset-components!)
      (reset! conventions* "Use tabs.")
      (add-module!)
      (let [{:keys [chat-id]} (prompt! {:message "Hi"} mocks)]
        (h/reset-messenger!)
        (reset! conventions* "Use spaces.")
        (prompt! {:message "Changed" :chat-id chat-id} mocks)
        (is (= ["System prompt changed (modules), keeping current chat system prompt, changes will apply to new chats. Use /sync-system-prompt to apply now."]
               (system-prompt-notices)))
        (is (string/includes? (last-prompt) "Use tabs."))))
    (testing "turning off a built-in module with a static section is a change too"
      (h/reset-components!)
      (h/config! {:chat {:autoSyncSystemPrompt true}})
      (let [{:keys [chat-id]} (prompt! {:message "Hi"} mocks)]
        (h/reset-messenger!)
        (h/config! {:modules {:eca/skills {:enabled false}}})
        (prompt! {:message "Changed" :chat-id chat-id} mocks)
        (is (= ["System prompt changed (modules), prompt cache invalidated."] (system-prompt-notices)))))
    (testing "and turning it on again"
      (h/reset-messenger!)
      (let [chat-id (first (keys (:chats (h/db))))]
        (h/config! {:modules {:eca/skills {:enabled true}}})
        (prompt! {:message "Back" :chat-id chat-id} mocks)
        (is (= ["System prompt changed (modules), prompt cache invalidated."] (system-prompt-notices)))))))

(deftest skills-never-auto-sync-test
  (testing "Even with autoSyncSystemPrompt, skills changes keep the pinned system prompt"
    (h/reset-components!)
    (h/config! {:chat {:autoSyncSystemPrompt true}})
    (let [skills* (atom [])
          rules* (atom [])
          build-calls* (atom 0)
          real-build f.prompt/build-chat-instructions
          mocks {:all-tools-mock (constantly [])
                 :api-mock (fn [{:keys [on-message-received]}]
                             (on-message-received {:type :finish}))}]
      (with-redefs [m.skills/all (fn [& _] @skills*)
                    m.rules/all-rules (fn [& _] {:static @rules* :path-scoped []})
                    f.prompt/build-chat-instructions (fn [& args]
                                                       (swap! build-calls* inc)
                                                       (apply real-build args))]
        (let [{:keys [chat-id]} (prompt! {:message "Hi"} mocks)]
          (is (= 1 @build-calls*))
          (h/reset-messenger!)
          (reset! skills* [{:name "my-skill" :description "Does things"}])
          (prompt! {:message "Skill changed" :chat-id chat-id} mocks)
          (is (= 1 @build-calls*) "Skills-only change must not rebuild the system prompt")
          (is (= ["System prompt changed (skills), keeping current chat system prompt, changes will apply to new chats. Use /sync-system-prompt to apply now."]
                 (system-prompt-notices)))
          (h/reset-messenger!)
          (prompt! {:message "Again" :chat-id chat-id} mocks)
          (is (empty? (system-prompt-notices)) "Same drift does not re-notify every turn")
          (h/reset-messenger!)
          (reset! rules* [{:id "r1" :name "r1" :scope :project :content "Rule v1"}])
          (prompt! {:message "Rules changed too" :chat-id chat-id} mocks)
          (is (= 2 @build-calls*) "A non-skills change still re-syncs, taking skills along")
          (is (= ["System prompt changed (rules, skills), prompt cache invalidated."]
                 (system-prompt-notices))))))))

(deftest system-prompt-pinned-by-default-test
  (testing "Without autoSyncSystemPrompt (default), mid-chat changes keep the pinned system prompt"
    (h/reset-components!)
    (let [skills* (atom [])
          build-calls* (atom 0)
          real-build f.prompt/build-chat-instructions
          mocks {:all-tools-mock (constantly [])
                 :api-mock (fn [{:keys [on-message-received]}]
                             (on-message-received {:type :finish}))}]
      (with-redefs [m.skills/all (fn [& _] @skills*)
                    f.prompt/build-chat-instructions (fn [& args]
                                                       (swap! build-calls* inc)
                                                       (apply real-build args))]
        (let [{:keys [chat-id]} (prompt! {:message "Hi"} mocks)]
          (is (= 1 @build-calls*))
          (h/reset-messenger!)
          (reset! skills* [{:name "my-skill" :description "Does things"}])
          (prompt! {:message "Changed" :chat-id chat-id} mocks)
          (is (= 1 @build-calls*) "Changed skills must not rebuild the pinned system prompt")
          (is (= ["System prompt changed (skills), keeping current chat system prompt, changes will apply to new chats. Use /sync-system-prompt to apply now."]
                 (system-prompt-notices))
              "Notice tells changes apply to new chats")
          (h/reset-messenger!)
          (prompt! {:message "Again" :chat-id chat-id} mocks)
          (is (= 1 @build-calls*))
          (is (empty? (system-prompt-notices)) "Same drift does not re-notify every turn")
          (h/reset-messenger!)
          (prompt! {:message "New chat"} mocks)
          (is (= 2 @build-calls*) "A new chat picks up the changed system prompt"))))))

(deftest tools-changed-notice-test
  (testing "Tools drift notice tells changes already apply to the current chat"
    (h/reset-components!)
    (let [tools* (atom [])
          skills* (atom [])
          build-calls* (atom 0)
          real-build f.prompt/build-chat-instructions
          mocks {:all-tools-mock (fn [& _] @tools*)
                 :api-mock (fn [{:keys [on-message-received]}]
                             (on-message-received {:type :finish}))}]
      (with-redefs [m.skills/all (fn [& _] @skills*)
                    f.prompt/build-chat-instructions (fn [& args]
                                                       (swap! build-calls* inc)
                                                       (apply real-build args))]
        (let [{:keys [chat-id]} (prompt! {:message "Hi"} mocks)]
          (is (= 1 @build-calls*))
          (h/reset-messenger!)
          (reset! tools* [{:full-name "eca__new_tool"}])
          (prompt! {:message "Tool appeared" :chat-id chat-id} mocks)
          (is (= 1 @build-calls*) "Tools drift must not rebuild the pinned system prompt")
          (is (= ["Tools changed and already apply to this chat, keeping current chat system prompt text."]
                 (system-prompt-notices))
              "Tools-only drift explains tools already apply")
          (h/reset-messenger!)
          (reset! skills* [{:name "my-skill" :description "Does things"}])
          (prompt! {:message "Skill too" :chat-id chat-id} mocks)
          (is (= 1 @build-calls*))
          (is (= ["System prompt changed (skills, tools), keeping current chat system prompt, changes will apply to new chats (tools already apply). Use /sync-system-prompt to apply now."]
                 (system-prompt-notices))
              "Mixed drift keeps the tools clarification"))))))

(deftest sync-system-prompt-command-test
  (testing "/sync-system-prompt forces the pinned system prompt to be rebuilt on the next message"
    (h/reset-components!)
    (let [skills* (atom [])
          build-calls* (atom 0)
          real-build f.prompt/build-chat-instructions
          mocks {:all-tools-mock (constantly [])
                 :api-mock (fn [{:keys [on-message-received]}]
                             (on-message-received {:type :finish}))}]
      (with-redefs [m.skills/all (fn [& _] @skills*)
                    f.prompt/build-chat-instructions (fn [& args]
                                                       (swap! build-calls* inc)
                                                       (apply real-build args))]
        (let [{:keys [chat-id]} (prompt! {:message "Hi"} mocks)]
          (is (= 1 @build-calls*))
          (reset! skills* [{:name "my-skill" :description "Does things"}])
          (prompt! {:message "Changed" :chat-id chat-id} mocks)
          (is (= 1 @build-calls*) "Pinned: no rebuild before the sync command")
          (prompt! {:message "/sync-system-prompt" :chat-id chat-id} mocks)
          (is (nil? (get-in (h/db) [:chats chat-id :prompt-cache]))
              "Command clears the prompt cache")
          (h/reset-messenger!)
          (prompt! {:message "After sync" :chat-id chat-id} mocks)
          (is (= 2 @build-calls*) "Next message rebuilds the system prompt")
          (is (empty? (system-prompt-notices)) "Explicit sync rebuild does not notify"))))))

(deftest clear-chat-resets-prompt-cache-test
  (testing "Clearing a chat drops the prompt cache so a model switch does not warn (#530)"
    (h/reset-components!)
    (let [mocks {:all-tools-mock (constantly [])
                 :api-mock (fn [{:keys [on-message-received]}]
                             (on-message-received {:type :finish}))}
          {:keys [chat-id]} (prompt! {:message "Hi" :model "openai/gpt-5.2"} mocks)]
      (is (some? (get-in (h/db) [:chats chat-id :prompt-cache])))
      (f.chat.ops/clear-chat {:chat-id chat-id :messages true} (h/db*) (h/messenger) (h/metrics))
      (is (nil? (get-in (h/db) [:chats chat-id :prompt-cache]))
          "Clearing messages drops the prompt cache")
      (swap! (h/db*) update :models #(merge % {"anthropic/claude-opus-4" {:tools true}}))
      (h/reset-messenger!)
      (prompt! {:message "Fresh" :chat-id chat-id :model "anthropic/claude-opus-4"} mocks)
      (is (empty? (system-prompt-notices))
          "No prompt cache invalidation notice on an empty chat"))))

(deftest prompt-cache-key-includes-agent-test
  (testing "sync-or-async-prompt! receives prompt-cache-key scoped by active agent"
    (h/reset-components!)
    (with-redefs [config/validate-agent-name (fn [agent-name _config] agent-name)]
      (let [captured* (atom [])
            mocks {:all-tools-mock (constantly [])
                   :api-mock (fn [{:keys [on-message-received] :as params}]
                               (swap! captured* conj (:prompt-cache-key params))
                               (on-message-received {:type :finish}))}
            {:keys [chat-id]} (prompt! {:message "hi" :agent "code"} mocks)]
        (h/reset-messenger!)
        (prompt! {:message "hello" :chat-id chat-id :agent "plan"} mocks)
        (is (= 2 (count @captured*)))
        (is (every? some? @captured*))
        (is (string/ends-with? (first @captured*) "/code")
            "First prompt's cache key should be suffixed by /code")
        (is (string/ends-with? (second @captured*) "/plan")
            "Second prompt's cache key should be suffixed by /plan")))))

(defn ^:private capturing-api-mock
  "Returns an api-mock that writes the incoming sync-or-async-prompt! params
   to `captured*` and emits a minimal finish event."
  [captured*]
  (fn [{:keys [on-first-response-received on-message-received] :as params}]
    (reset! captured* params)
    (on-first-response-received {:type :text :text "x"})
    (on-message-received {:type :text :text "x"})
    (on-message-received {:type :finish})))

(deftest llm-call-re-reads-provider-key-from-current-config-test
  (testing "LLM calls get the provider key the config resolves now, not the one in the turn's config"
    ;; Compaction, auto-continue and subagents start LLM calls with the config
    ;; resolved at turn start, where a `${cmd:...}` token may have expired.
    (h/reset-components!)
    (let [captured* (atom nil)]
      (prompt! {:message "hi"}
               {:all-tools-mock (constantly [])
                :api-mock (capturing-api-mock captured*)})
      (reset! config/initialization-config* {:pureConfig true
                                             :providers {"openai" {:key "key-resolved-now"}}})
      (config/clear-cache!)
      (is (= "key-resolved-now"
             (get-in ((:refresh-config-fn @captured*)) [:providers "openai" :key]))))))

(deftest resume-preserves-stored-model-test
  (testing "Stored chat :model wins over default when no explicit model is sent (#417)"
    (h/reset-components!)
    (let [captured* (atom nil)
          chat-id "opus-chat"]
      (swap! (h/db*) update :models
             #(merge % {"anthropic/claude-opus-4" {:tools true}}))
      ;; Pre-seed a chat as if it were resumed — stored model is opus.
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :model "anthropic/claude-opus-4"
              :messages [{:role "user" :content [{:type :text :text "prior"}]}
                         {:role "assistant" :content [{:type :text :text "ok"}]}]})
      (prompt! {:message "follow up" :chat-id chat-id}
               {:all-tools-mock (constantly [])
                :api-mock (capturing-api-mock captured*)})
      (is (= "anthropic" (:provider @captured*)))
      (is (= "claude-opus-4" (:model @captured*)))
      (is (= "anthropic/claude-opus-4" (get-in (h/db) [:chats chat-id :model])))))

  (testing "Explicit request :model overrides stored chat :model"
    (h/reset-components!)
    (let [captured* (atom nil)
          chat-id "opus-chat"]
      (swap! (h/db*) update :models
             #(merge % {"anthropic/claude-opus-4" {:tools true}}))
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :model "anthropic/claude-opus-4"
              :messages [{:role "user" :content [{:type :text :text "prior"}]}]})
      (prompt! {:message "switch" :chat-id chat-id :model "openai/gpt-5.2"}
               {:all-tools-mock (constantly [])
                :api-mock (capturing-api-mock captured*)})
      (is (= "openai" (:provider @captured*)))
      (is (= "gpt-5.2" (:model @captured*)))))

  (testing "Stale stored :model (missing from (:models db)) falls through to default-model"
    (h/reset-components!)
    (let [captured* (atom nil)
          chat-id "opus-chat"]
      ;; Only gpt-5.2 is configured (by `prompt!` helper); opus is no longer
      ;; available (e.g. provider removed).
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :model "anthropic/claude-opus-4"
              :messages [{:role "user" :content [{:type :text :text "prior"}]}]})
      (prompt! {:message "follow up" :chat-id chat-id}
               {:all-tools-mock (constantly [])
                :api-mock (capturing-api-mock captured*)})
      (is (= "openai" (:provider @captured*)))
      (is (= "gpt-5.2" (:model @captured*))))))

(deftest open-chat-restores-selected-model-test
  (testing "Opening a chat with a stored :model emits config/updated select-model (#417)"
    (h/reset-components!)
    (let [chat-id "resumed"]
      (swap! (h/db*) update :models
             #(merge % {"anthropic/claude-opus-4" {:tools true}}))
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :title "My Opus thread"
              :model "anthropic/claude-opus-4"
              :messages [{:role "user" :content [{:type :text :text "hi"}]}]})
      (let [result (f.chat.ops/open-chat! {:chat-id chat-id}
                                      (h/db*) (h/messenger) (h/config))]
        (is (match? {:found true
                     :chat-id chat-id
                     :title "My Opus thread"
                     :selection {:model "anthropic/claude-opus-4"
                                 :agent "code"
                                 :variant nil
                                 :variants []
                                 :trust false}}
                    result))
        (is (match? {:config-updated [{:chat-id chat-id
                                       :chat {:select-model "anthropic/claude-opus-4"
                                              :variants []
                                              :select-variant nil}}
                                      {:chat-id chat-id
                                       :chat {:select-trust false}}]}
                    (h/messages)))
        (is (= {} (:last-config-notified (h/db)))))))

  (testing "Opening a chat returns its persisted agent and valid variant atomically"
    (h/reset-components!)
    (h/config! {:providers {"anthropic" {:models {"claude-sonnet-4-5"
                                                  {:variants {"low" {:effort "low"}
                                                              "high" {:effort "high"}}}}}}
                :defaultAgent "code"
                :agent {"code" {} "plan" {}}})
    (let [chat-id "planned"]
      (swap! (h/db*) assoc
             :models {"anthropic/claude-sonnet-4-5" {:tools true}}
             :chats {chat-id {:id chat-id
                              :model "anthropic/claude-sonnet-4-5"
                              :agent "plan"
                              :variant "low"
                              :trust true
                              :messages []}})
      (let [result (f.chat.ops/open-chat! {:chat-id chat-id}
                                      (h/db*) (h/messenger) (h/config))]
        (is (= {:model "anthropic/claude-sonnet-4-5"
                :agent "plan"
                :variant "low"
                :variants ["high" "low"]
                :trust true}
               (:selection result))))))

  (testing "Opening a chat returns the default agent's valid variant when the persisted one is stale"
    (h/reset-components!)
    (h/config! {:providers {"anthropic" {:models {"claude-sonnet-4-5"
                                                  {:variants {"low" {:effort "low"}
                                                              "high" {:effort "high"}}}}}}
                :agent {"code" {:variant "high"}}})
    (let [chat-id "stale-variant"]
      (swap! (h/db*) assoc
             :models {"anthropic/claude-sonnet-4-5" {:tools true}}
             :chats {chat-id {:id chat-id
                              :model "anthropic/claude-sonnet-4-5"
                              :variant "max"
                              :messages []}})
      (let [result (f.chat.ops/open-chat! {:chat-id chat-id}
                                      (h/db*) (h/messenger) (h/config))]
        (is (= "high" (get-in result [:selection :variant]))))))

  (testing "Opening a chat with no stored :model only emits trust config/updated"
    (h/reset-components!)
    (let [chat-id "no-model"]
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :messages [{:role "user" :content [{:type :text :text "hi"}]}]})
      (let [result (f.chat.ops/open-chat! {:chat-id chat-id}
                                      (h/db*) (h/messenger) (h/config))]
        (is (= {:model nil
                :agent "code"
                :variant nil
                :variants []
                :trust false}
               (:selection result))))
      (is (match? {:config-updated [{:chat-id chat-id
                                     :chat {:select-trust false}}]}
                  (h/messages)))))

  (testing "Opening a chat with a stale stored :model only emits trust config/updated"
    (h/reset-components!)
    (let [chat-id "stale-model"]
      ;; Opus not in (:models db), so the UI dropdown must not jump to a ghost.
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :model "anthropic/claude-opus-4"
              :messages [{:role "user" :content [{:type :text :text "hi"}]}]})
      (let [result (f.chat.ops/open-chat! {:chat-id chat-id}
                                      (h/db*) (h/messenger) (h/config))]
        (is (nil? (get-in result [:selection :model])))
        (is (= [] (get-in result [:selection :variants])))
        (is (nil? (get-in result [:selection :variant]))))
      (is (match? {:config-updated [{:chat-id chat-id
                                     :chat {:select-trust false}}]}
                  (h/messages))))))

(deftest open-chat-marks-editor-open-test
  (testing "Resuming a chat lists it on the remote endpoint without a prompt"
    (h/reset-components!)
    (let [chat-id "resumed"]
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :messages [{:role "user" :content [{:type :text :text "hi"}]}]})
      (is (not (contains? (:editor-open-chats @(h/db*)) chat-id)))
      (f.chat.ops/open-chat! {:chat-id chat-id} (h/db*) (h/messenger) (h/config))
      (is (contains? (:editor-open-chats @(h/db*)) chat-id)))))

(deftest open-chat-restores-selected-trust-test
  (testing "Opening a trusted chat emits config/updated select-trust true (#426)"
    (h/reset-components!)
    (let [chat-id "trusted"]
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :title "YOLO thread"
              :trust true
              :messages [{:role "user" :content [{:type :text :text "hi"}]}]})
      (f.chat.ops/open-chat! {:chat-id chat-id} (h/db*) (h/messenger) (h/config))
      (is (match? {:config-updated [{:chat-id chat-id
                                     :chat {:select-trust true}}]}
                  (h/messages)))))

  (testing "Opening a non-trusted chat emits config/updated select-trust false (#426)"
    (h/reset-components!)
    (let [chat-id "secured"]
      ;; Pre-seed last-config-notified so the diff actually picks up false.
      (swap! (h/db*) assoc :last-config-notified {:chat {:select-trust true}})
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :trust false
              :messages [{:role "user" :content [{:type :text :text "hi"}]}]})
      (f.chat.ops/open-chat! {:chat-id chat-id} (h/db*) (h/messenger) (h/config))
      (is (match? {:config-updated [{:chat-id chat-id
                                     :chat {:select-trust false}}]}
                  (h/messages)))))

  (testing "Opening a chat with no :trust key normalizes to false (#426)"
    (h/reset-components!)
    (let [chat-id "legacy"]
      (swap! (h/db*) assoc :last-config-notified {:chat {:select-trust true}})
      (swap! (h/db*) assoc-in [:chats chat-id]
             {:id chat-id
              :messages [{:role "user" :content [{:type :text :text "hi"}]}]})
      (f.chat.ops/open-chat! {:chat-id chat-id} (h/db*) (h/messenger) (h/config))
      (is (match? {:config-updated [{:chat-id chat-id
                                     :chat {:select-trust false}}]}
                  (h/messages))))))

(deftest fetch-history-test
  (let [text-msg (fn [text n] {:role "user" :content [{:type :text :text text}] :created-at n})
        seed! (fn [chat-id msgs]
                (h/reset-components!)
                (swap! (h/db*) assoc-in [:chats chat-id] {:id chat-id :messages msgs})
                chat-id)
        content-texts (fn [{:keys [contents]}]
                        (keep #(some-> (get-in % [:content :text]) string/trim) contents))]
    (testing "unknown chat returns an error"
      (h/reset-components!)
      (is (= "chat_not_found" (get-in (f.chat.ops/fetch-history {:chat-id "nope"} (h/db*)) [:error :code]))))

    (testing "subagent chat is not fetchable"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "sub"] {:id "sub" :subagent true :messages []})
      (is (= "chat_not_found" (get-in (f.chat.ops/fetch-history {:chat-id "sub"} (h/db*)) [:error :code]))))

    (testing "returns transformed content items plus meta"
      (let [chat-id (seed! "c1" [(text-msg "m0" 1) (text-msg "m1" 2) (text-msg "m2" 3)])
            result (f.chat.ops/fetch-history {:chat-id chat-id :limit 2} (h/db*))]
        (is (= ["m1" "m2"] (content-texts result)))
        (is (every? #(= chat-id (:chat-id %)) (:contents result)))
        (is (= 3 (get-in result [:meta :total])))
        (is (= 2 (get-in result [:meta :returned])))
        (is (some? (get-in result [:meta :before-cursor])))
        (is (nil? (get-in result [:meta :after-cursor])))))

    (testing "before cursor pages older"
      (let [chat-id (seed! "c1" [(text-msg "m0" 1) (text-msg "m1" 2) (text-msg "m2" 3)])
            before (get-in (f.chat.ops/fetch-history {:chat-id chat-id :limit 2} (h/db*)) [:meta :before-cursor])
            result (f.chat.ops/fetch-history {:chat-id chat-id :limit 2 :before before} (h/db*))]
        ;; first page was [m1 m2]; older-than-m1 is just [m0]
        (is (= ["m0"] (content-texts result)))))

    (testing "after=lastCompaction returns the active context with a compaction cursor"
      (let [chat-id (seed! "c1" [(text-msg "m0" 1)
                                 {:role "compact_marker" :content {:auto? false} :created-at 2}
                                 (text-msg "summary" 3)
                                 (text-msg "m3" 4)])
            result (f.chat.ops/fetch-history {:chat-id chat-id :after "lastCompaction"} (h/db*))]
        (is (= ["summary" "m3"] (content-texts result)))
        (is (some? (get-in result [:meta :compaction-cursor])))))

    (testing "stale cursor returns cursor_expired"
      (let [chat-id (seed! "c1" [(text-msg "m0" 1)])]
        (is (= "cursor_expired"
               (get-in (f.chat.ops/fetch-history {:chat-id chat-id :before "bogus"} (h/db*)) [:error :code])))))))

(deftest open-chat-windowed-test
  (let [msg (fn [t n] {:role "user" :content [{:type :text :text t}] :created-at n})
        replayed-texts (fn []
                         (->> (h/messages) :chat-content-received
                              (keep #(some-> (get-in % [:content :text]) string/trim))
                              vec))]
    (testing "no window params replays the full history with no meta"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "full"]
             {:id "full" :messages [(msg "m0" 1) (msg "m1" 2) (msg "m2" 3)]})
      (let [result (f.chat.ops/open-chat! {:chat-id "full"} (h/db*) (h/messenger) (h/config))]
        (is (nil? (:meta result)))
        (is (= ["m0" "m1" "m2"] (replayed-texts)))))

    (testing "limit replays only the window and returns meta"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "win"]
             {:id "win" :messages [(msg "m0" 1) (msg "m1" 2) (msg "m2" 3)]})
      (let [result (f.chat.ops/open-chat! {:chat-id "win" :limit 2} (h/db*) (h/messenger) (h/config))]
        (is (match? {:found true :chat-id "win"
                     :meta {:total 3 :returned 2 :after-cursor nil}}
                    result))
        (is (some? (get-in result [:meta :before-cursor])))
        (is (= ["m1" "m2"] (replayed-texts)))))

    (testing "expired cursor errors before any replay"
      (h/reset-components!)
      (swap! (h/db*) assoc-in [:chats "exp"]
             {:id "exp" :messages [(msg "m0" 1)]})
      (let [result (f.chat.ops/open-chat! {:chat-id "exp" :before "bogus"} (h/db*) (h/messenger) (h/config))]
        (is (= "cursor_expired" (get-in result [:error :code])))
        (is (= {} (h/messages)) "no notifications emitted on expired cursor")))))

(deftest prompt-cache-agent-and-model-switch-test
  (testing "local static prompt cache is reused only when both agent and model match"
    (h/reset-components!)
    (h/config! {:env "test"
                :agent {"code" {:mode "primary"}
                        "plan" {:mode "primary"}}})
    (swap! (h/db*) update :models
           (fn [models]
             (merge {"openai/gpt-5.2" {:tools true}
                     "openai/gpt-4.1" {:tools true}}
                    (or models {}))))
    (let [build-calls* (atom 0)
          api-mock (fn [{:keys [on-first-response-received on-message-received]}]
                     (on-first-response-received {:type :text :text "ok"})
                     (on-message-received {:type :text :text "ok"})
                     (on-message-received {:type :finish}))
          call-prompt! (fn [params]
                         (with-redefs [llm-api/sync-or-async-prompt! api-mock
                                       llm-api/sync-prompt! (constantly nil)
                                       f.tools/call-tool! (constantly nil)
                                       f.tools/all-tools (constantly [])
                                       m.approval/approval (constantly :allow)
                                       config/await-plugins-resolved! (constantly true)
                                       f.prompt/build-chat-instructions (fn [& _]
                                                                          (swap! build-calls* inc)
                                                                          {:static (str "static-" @build-calls*)
                                                                           :dynamic "dynamic"})]
                           (f.chat/prompt params (h/db*) (h/messenger) (h/config) (h/metrics))))
          resp (call-prompt! {:message "Hello"
                              :agent "code"
                              :model "openai/gpt-5.2"})
          chat-id (:chat-id resp)]
      (is (match? {:chat-id string? :status :prompting} resp))
      (is (= 1 @build-calls*) "First call should build instructions")

      (h/reset-messenger!)
      (call-prompt! {:message "Hello again"
                     :chat-id chat-id
                     :agent "code"
                     :model "openai/gpt-5.2"})
      (is (= 1 @build-calls*) "Same agent and model should reuse cached static instructions")

      (h/reset-messenger!)
      (call-prompt! {:message "Switch agent"
                     :chat-id chat-id
                     :agent "plan"
                     :model "openai/gpt-5.2"})
      (is (= 2 @build-calls*) "Changing agent should rebuild instructions")

      (h/reset-messenger!)
      (call-prompt! {:message "Switch model"
                     :chat-id chat-id
                     :agent "plan"
                     :model "openai/gpt-4.1"})
      (is (= 3 @build-calls*) "Changing model should rebuild instructions")
      (let [sha? (m/pred #(re-matches #"[0-9a-f]{64}" %))]
        (is (match? {:static "static-3"
                     :static-signature {:prompt sha?
                                        :contexts sha?
                                        :rules sha?
                                        :skills sha?
                                        :tools sha?}
                     :agent "plan"
                     :model "openai/gpt-4.1"}
                    (get-in (h/db) [:chats chat-id :prompt-cache])))))))

(deftest message-content->chat-content-image-test
  (testing "image_generation_call role replays as a single :image ChatContent under assistant"
    ;; Mirrors the shape persisted by the `:image` branch of `:on-message-received`:
    ;; {:role "image_generation_call" :content {:id ... :media-type ... :base64 ...}}
    ;; (single-map content, similar to tool_call). This is the role used for
    ;; OpenAI-emitted images and is the canonical history shape for replay.
    (is (match?
         [{:role :assistant
           :content {:type :image
                     :media-type "image/png"
                     :base64 "AAA"}}]
         (#'f.chat.replay/message-content->chat-content
          "image_generation_call"
          {:id "ig_1" :media-type "image/png" :base64 "AAA"}
          nil))))
  (testing "User-role :image content (e.g. attached via ImageContext) replays as a single :image ChatContent"
    ;; ImageContext attachments (clients without filesystem access) flow as
    ;; {:role "user" :content [{:type :image ...}]} and must still surface
    ;; as ChatImageContent on chat replay.
    (is (match?
         [{:role "user"
           :content {:type :image
                     :media-type "image/png"
                     :base64 "BBB"}}]
         (#'f.chat.replay/message-content->chat-content
          "user"
          [{:type :image :media-type "image/png" :base64 "BBB"}]
          nil))))
  (testing "User-role mixed text + image history collapses text and emits one image content"
    (let [result (#'f.chat.replay/message-content->chat-content
                  "user"
                  [{:type :text :text "look at this:"}
                   {:type :image :media-type "image/png" :base64 "CCC"}]
                  nil)]
      (is (= 2 (count result)))
      (is (= :text (get-in (first result) [:content :type])))
      (is (= :image (get-in (second result) [:content :type])))
      (is (= "CCC" (get-in (second result) [:content :base64])))))
  (testing "Multiple user-role images each emit their own ChatContent"
    (is (match?
         [{:role "user" :content {:type :image :base64 "X"}}
          {:role "user" :content {:type :image :base64 "Y"}}]
         (#'f.chat.replay/message-content->chat-content
          "user"
          [{:type :image :media-type "image/png" :base64 "X"}
           {:type :image :media-type "image/png" :base64 "Y"}]
          nil))))
  (testing "Pure text history entry still produces one collapsed text ChatContent (no regression)"
    (is (match?
         [{:role "user"
           :content {:type :text}}]
         (#'f.chat.replay/message-content->chat-content
          "user"
          [{:type :text :text "hello"}]
          nil)))))

(deftest prompt-with-client-supplied-chat-id-test
  (testing "Client-supplied unknown chat-id is accepted and emits chat/opened once"
    (h/reset-components!)
    (let [client-id "client-supplied-1234"
          {:keys [chat-id]}
          (prompt!
           {:message "Hey!" :chat-id client-id}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received on-message-received]}]
              (on-first-response-received {:type :text :text "Hey"})
              (on-message-received {:type :text :text "Hey"})
              (on-message-received {:type :finish}))})]
      (is (= client-id chat-id))
      (is (match? {client-id {:id client-id}} (:chats (h/db))))
      (is (match? [{:chat-id client-id}] (:chat-opened (h/messages))))))
  (testing "Second prompt on same client-supplied id does not re-emit chat/opened"
    (h/reset-messenger!)
    (let [client-id "client-supplied-1234"
          {:keys [chat-id]}
          (prompt!
           {:message "follow up" :chat-id client-id}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received on-message-received]}]
              (on-first-response-received {:type :text :text "ok"})
              (on-message-received {:type :text :text "ok"})
              (on-message-received {:type :finish}))})]
      (is (= client-id chat-id))
      (is (nil? (:chat-opened (h/messages)))))))

(deftest prompt-without-chat-id-does-not-emit-chat-opened-test
  (testing "Legacy null-id path mints a server-side id and does NOT emit chat/opened"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "Hey!"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received on-message-received]}]
              (on-first-response-received {:type :text :text "Hey"})
              (on-message-received {:type :text :text "Hey"})
              (on-message-received {:type :finish}))})]
      (is (string? chat-id))
      (is (nil? (:chat-opened (h/messages)))))))

(deftest prompt-rejects-invalid-client-chat-id-test
  (testing "Blank chat-id is rejected without seeding state"
    (h/reset-components!)
    (let [resp (f.chat/prompt {:message "hi" :chat-id ""}
                              (h/db*) (h/messenger) (h/config) (h/metrics))]
      (is (match? {:status :error :model "error"} resp))
      (is (= {} (:chats (h/db))))
      (is (nil? (:chat-opened (h/messages))))))
  (testing "Reserved subagent- prefix is rejected"
    (h/reset-components!)
    (let [resp (f.chat/prompt {:message "hi" :chat-id "subagent-foo"}
                              (h/db*) (h/messenger) (h/config) (h/metrics))]
      (is (match? {:chat-id "subagent-foo" :status :error} resp))
      (is (= {} (:chats (h/db))))
      (is (nil? (:chat-opened (h/messages))))))
  (testing "Server-managed subagent chat-id is accepted"
    (h/reset-components!)
    (let [chat-id "subagent-foo"]
      (swap! (h/db*) assoc-in [:chats chat-id] {:id chat-id :subagent {:mode "subagent"}})
      (is (= {:chat-id chat-id}
             (prompt!
              {:message "hi" :chat-id chat-id}
              {:all-tools-mock (constantly [])
               :api-mock
               (fn [{:keys [on-first-response-received on-message-received]}]
                 (on-first-response-received {:type :text :text "ok"})
                 (on-message-received {:type :text :text "ok"})
                 (on-message-received {:type :finish}))})))))
  (testing "Excessively long chat-id is rejected"
    (h/reset-components!)
    (let [too-long (apply str (repeat 257 "a"))
          resp (f.chat/prompt {:message "hi" :chat-id too-long}
                              (h/db*) (h/messenger) (h/config) (h/metrics))]
      (is (match? {:status :error} resp))
      (is (= {} (:chats (h/db))))))
  (testing "Embedded whitespace and control characters are rejected"
    (doseq [bad ["abc\n" "a b" "a\tb" "a\u0000b" " leading" "trailing "]]
      (h/reset-components!)
      (let [resp (f.chat/prompt {:message "hi" :chat-id bad}
                                (h/db*) (h/messenger) (h/config) (h/metrics))]
        (is (match? {:status :error} resp)
            (str "expected " (pr-str bad) " to be rejected"))
        (is (= {} (:chats (h/db))))))))

(defn ^:private inline-prompt! [params mocks]
  (with-redefs [llm-api/sync-or-async-prompt! (:api-mock mocks)
                llm-api/sync-prompt! (constantly nil)
                f.tools/call-tool! (:call-tool-mock mocks)
                f.tools/all-tools (:all-tools-mock mocks)
                m.approval/approval (constantly :allow)
                config/await-plugins-resolved! (constantly true)]
    (h/config! {:env "test"})
    (swap! (h/db*) update :models
           (fn [models]
             (merge {"openai/gpt-5.2" {:tools true}}
                    (or models {}))))
    (f.chat/inline-prompt params (h/db*) (h/messenger) (h/config) (h/metrics))))

(def ^:private inline-finish-mock
  (fn [{:keys [on-first-response-received on-message-received]}]
    (on-first-response-received {:type :text :text "ok"})
    (on-message-received {:type :text :text "ok"})
    (on-message-received {:type :finish})))

(deftest inline-prompt-new-chat-test
  (testing "new inline chat is seeded with kind, title and emits chat/opened"
    (h/reset-components!)
    (let [resp (inline-prompt! {:chat-id "inline-1" :message "what is foo?"}
                               {:all-tools-mock (constantly [])
                                :api-mock inline-finish-mock})]
      (is (match? {:chat-id "inline-1" :status :prompting} resp))
      (is (match? {:kind :inline
                   :title "inline: what is foo?"}
                  (get-in (h/db) [:chats "inline-1"])))
      (is (match? [{:chat-id "inline-1" :title "inline: what is foo?"}]
                  (:chat-opened (h/messages))))))
  (testing "long messages are truncated in the title"
    (h/reset-components!)
    (let [message (apply str (repeat 30 "abc"))
          _ (inline-prompt! {:chat-id "inline-2" :message message}
                            {:all-tools-mock (constantly [])
                             :api-mock inline-finish-mock})]
      (is (= (str "inline: " (subs message 0 40) "...")
             (get-in (h/db) [:chats "inline-2" :title])))))
  (testing "follow-up on the same id does not re-seed nor re-emit chat/opened"
    (h/reset-components!)
    (let [_ (inline-prompt! {:chat-id "inline-3" :message "first"}
                            {:all-tools-mock (constantly [])
                             :api-mock inline-finish-mock})
          title-before (get-in (h/db) [:chats "inline-3" :title])
          _ (h/reset-messenger!)
          resp (inline-prompt! {:chat-id "inline-3" :message "second"}
                               {:all-tools-mock (constantly [])
                                :api-mock inline-finish-mock})]
      (is (match? {:chat-id "inline-3" :status :prompting} resp))
      (is (= title-before (get-in (h/db) [:chats "inline-3" :title])))
      (is (nil? (:chat-opened (h/messages))))
      (is (match? (m/embeds [{:role "user" :content [{:type :text :text "first"}]}
                             {:role "user" :content [{:type :text :text "second"}]}])
                  (get-in (h/db) [:chats "inline-3" :messages]))))))

(deftest inline-prompt-fork-test
  (testing "fork copies source history server-side without replaying it to the client"
    (h/reset-components!)
    (swap! (h/db*) assoc-in [:chats "source-1"]
           {:id "source-1"
            :model "openai/gpt-5.2"
            :variant "high"
            :trust true
            :messages [{:role "user" :content [{:type :text :text "original question"}]}
                       {:role "assistant" :content [{:type :text :text "original answer"}]}
                       ;; dangling tool call without output, as mid-run forks see
                       {:role "tool_call" :content {:id "tc-1" :name "shell"}}]})
    (let [resp (inline-prompt! {:chat-id "inline-fork-1"
                                :source-chat-id "source-1"
                                :message "btw what is bar?"}
                               {:all-tools-mock (constantly [])
                                :api-mock inline-finish-mock})]
      (is (match? {:chat-id "inline-fork-1" :status :prompting} resp))
      (is (match? {:kind :inline
                   :model "openai/gpt-5.2"
                   :variant "high"
                   :trust true}
                  (get-in (h/db) [:chats "inline-fork-1"])))
      (testing "copied history + new turn, dangling tool call dropped"
        (is (match? (m/embeds [{:role "user" :content [{:type :text :text "original question"}]}
                               {:role "assistant" :content [{:type :text :text "original answer"}]}
                               {:role "user" :content [{:type :text :text "btw what is bar?"}]}])
                    (get-in (h/db) [:chats "inline-fork-1" :messages])))
        (is (not-any? #(= "tool_call" (:role %))
                      (get-in (h/db) [:chats "inline-fork-1" :messages]))))
      (testing "source chat untouched by the new turn"
        (is (= 3 (count (get-in (h/db) [:chats "source-1" :messages])))))
      (testing "copied history is not replayed via chat/contentReceived"
        (is (not-any? (fn [{:keys [chat-id content]}]
                        (and (= "inline-fork-1" chat-id)
                             (= "original question" (:text content))))
                      (:chat-content-received (h/messages)))))
      (testing "copied trust emits per-chat select-trust"
        (is (match? {:config-updated (m/embeds [{:chat {:select-trust true}
                                                 :chat-id "inline-fork-1"}])}
                    (h/messages))))
      (testing "variant stays sticky on follow-ups"
        (inline-prompt! {:chat-id "inline-fork-1" :message "follow up"}
                        {:all-tools-mock (constantly [])
                         :api-mock inline-finish-mock})
        (is (= "high" (get-in (h/db) [:chats "inline-fork-1" :variant])))))))

(deftest inline-prompt-model-resolution-test
  (testing "chatInline.model config wins over the source chat's model"
    (h/reset-components!)
    (h/config! {:chatInline {:model "openai/inline-model"}})
    (swap! (h/db*) assoc-in [:models "openai/inline-model"] {:tools true})
    (swap! (h/db*) assoc-in [:chats "source-2"]
           {:id "source-2" :model "openai/gpt-5.2" :messages []})
    (let [resp (inline-prompt! {:chat-id "inline-model-1"
                                :source-chat-id "source-2"
                                :message "hi"}
                               {:all-tools-mock (constantly [])
                                :api-mock inline-finish-mock})]
      (is (match? {:model "openai/inline-model"} resp))))
  (testing "explicit model param wins over chatInline.model"
    (h/reset-components!)
    (h/config! {:chatInline {:model "openai/inline-model"}})
    (swap! (h/db*) assoc-in [:models "openai/explicit-model"] {:tools true})
    (let [resp (inline-prompt! {:chat-id "inline-model-2"
                                :message "hi"
                                :model "openai/explicit-model"}
                               {:all-tools-mock (constantly [])
                                :api-mock inline-finish-mock})]
      (is (match? {:model "openai/explicit-model"} resp))))
  (testing "fork keeps the source chat's model when no config is set"
    (h/reset-components!)
    (swap! (h/db*) assoc-in [:chats "source-3"]
           {:id "source-3" :model "openai/gpt-5.2" :messages []})
    (let [resp (inline-prompt! {:chat-id "inline-model-3"
                                :source-chat-id "source-3"
                                :message "hi"}
                               {:all-tools-mock (constantly [])
                                :api-mock inline-finish-mock})]
      (is (match? {:model "openai/gpt-5.2"} resp))))
  (testing "chatInline.agent default drives model via the agent's defaultModel"
    (h/reset-components!)
    (h/config! {:chatInline {:agent "helper"}
                :agent {"helper" {:defaultModel "openai/helper-model"}}})
    (swap! (h/db*) assoc-in [:models "openai/helper-model"] {:tools true})
    (let [resp (inline-prompt! {:chat-id "inline-agent-1" :message "hi"}
                               {:all-tools-mock (constantly [])
                                :api-mock inline-finish-mock})]
      (is (match? {:model "openai/helper-model"} resp))))
  (testing "chatInline defaults do not apply to regular chats"
    (h/reset-components!)
    (h/config! {:chatInline {:model "openai/inline-model"}})
    (swap! (h/db*) assoc-in [:chats "regular-1"] {:id "regular-1" :messages []})
    (let [resp (inline-prompt! {:chat-id "regular-1" :message "hi"}
                               {:all-tools-mock (constantly [])
                                :api-mock inline-finish-mock})]
      (is (match? {:model "openai/gpt-5.2"} resp))
      (is (nil? (get-in (h/db) [:chats "regular-1" :kind]))))))

(deftest inline-prompt-trust-test
  (testing "chat.defaultTrust seeds trust on new inline chats"
    (h/reset-components!)
    (h/config! {:chat {:defaultTrust true}})
    (let [_ (inline-prompt! {:chat-id "inline-trust-1" :message "hi"}
                            {:all-tools-mock (constantly [])
                             :api-mock inline-finish-mock})]
      (is (true? (get-in (h/db) [:chats "inline-trust-1" :trust])))
      (is (match? {:config-updated (m/embeds [{:chat {:select-trust true}
                                               :chat-id "inline-trust-1"}])}
                  (h/messages)))))
  (testing "explicit trust param wins over chat.defaultTrust"
    (h/reset-components!)
    (h/config! {:chat {:defaultTrust true}})
    (let [_ (inline-prompt! {:chat-id "inline-trust-2" :message "hi" :trust false}
                            {:all-tools-mock (constantly [])
                             :api-mock inline-finish-mock})]
      (is (false? (get-in (h/db) [:chats "inline-trust-2" :trust]))))))

(deftest inline-prompt-invalid-params-test
  (testing "missing chatId is rejected without seeding state"
    (h/reset-components!)
    (let [resp (f.chat/inline-prompt {:message "hi"}
                                     (h/db*) (h/messenger) (h/config) (h/metrics))]
      (is (match? {:status :error :model "error"} resp))
      (is (= {} (:chats (h/db))))
      (is (nil? (:chat-opened (h/messages))))))
  (testing "invalid chatId is rejected"
    (h/reset-components!)
    (let [resp (f.chat/inline-prompt {:chat-id "subagent-foo" :message "hi"}
                                     (h/db*) (h/messenger) (h/config) (h/metrics))]
      (is (match? {:chat-id "subagent-foo" :status :error} resp))
      (is (= {} (:chats (h/db))))))
  (testing "invalid sourceChatId is rejected"
    (h/reset-components!)
    (let [resp (f.chat/inline-prompt {:chat-id "inline-x" :source-chat-id "a b" :message "hi"}
                                     (h/db*) (h/messenger) (h/config) (h/metrics))]
      (is (match? {:status :error} resp))
      (is (= {} (:chats (h/db))))))
  (testing "blank message is rejected without seeding state"
    (h/reset-components!)
    (doseq [message [nil "" "   "]]
      (let [resp (f.chat/inline-prompt {:chat-id "inline-y" :message message}
                                       (h/db*) (h/messenger) (h/config) (h/metrics))]
        (is (match? {:status :error} resp))
        (is (= {} (:chats (h/db))))
        (is (nil? (:chat-opened (h/messages))))))))

(deftest inline-prompt-source-not-found-test
  (testing "nonexistent sourceChatId starts an empty inline chat"
    (h/reset-components!)
    (let [resp (inline-prompt! {:chat-id "inline-orphan"
                                :source-chat-id "gone-1"
                                :message "hi"}
                               {:all-tools-mock (constantly [])
                                :api-mock inline-finish-mock})]
      (is (match? {:chat-id "inline-orphan" :status :prompting} resp))
      (is (match? {:kind :inline} (get-in (h/db) [:chats "inline-orphan"])))
      ;; no copied history: the first message is the new question itself
      (is (match? {:role "user" :content [{:text "hi"}]}
                  (first (get-in (h/db) [:chats "inline-orphan" :messages])))))))

(deftest inline-prompt-variant-config-test
  (testing "chatInline.variant config seeds the new inline chat's variant"
    (h/reset-components!)
    (h/config! {:chatInline {:variant "high"}})
    (let [_ (inline-prompt! {:chat-id "inline-variant-1" :message "hi"}
                            {:all-tools-mock (constantly [])
                             :api-mock inline-finish-mock})]
      (is (= "high" (get-in (h/db) [:chats "inline-variant-1" :variant]))))))

(deftest fork-chat-response-test
  (h/reset-components!)
  (swap! (h/db*) assoc-in [:chats "c1"]
         {:id "c1"
          :title "Orig"
          :messages [{:role "user"
                      :content [{:type :text :text "q"}]
                      :content-id "m1"}]})
  (testing "returns the new chat id"
    (let [{:keys [chat-id]} (f.chat.ops/fork-chat {:chat-id "c1" :content-id "m1"}
                                              (h/db*) (h/messenger) (h/metrics))]
      (is (string? chat-id))
      (is (some? (get-in (h/db) [:chats chat-id])))))
  (testing "unknown content-id returns an empty map"
    (is (= {} (f.chat.ops/fork-chat {:chat-id "c1" :content-id "nope"}
                                (h/db*) (h/messenger) (h/metrics))))))

(deftest messages->contents-merges-adjacent-reasons-test
  (let [reason (fn [id text ms] {:role "reason" :content {:id id :external-id (str "enc-" id) :text text :total-time-ms ms}})
        assistant {:role "assistant" :content [{:type :text :text "Hi"}]}
        contents (fn [messages]
                   (mapv :content (f.chat.replay/messages->contents messages {:chat-id "c1" :db {}})))]
    (testing "a run of reasons renders as one block with the first id, joined texts without blank edges and summed time"
      (is (= [{:type :reasonStarted :id "r1"}
              {:type :reasonText :id "r1" :text "Plan\n\nAct"}
              {:type :reasonFinished :id "r1" :total-time-ms 1750}
              {:type :text :text "Hi"}]
             (contents [(reason "r1" nil 1000) (reason "r2" "\n\nPlan\n" 500) (reason "r3" " \n" 0)
                        (reason "r4" "Act\n\n" 250) assistant]))))

    (testing "a single reason and texts show without blank edges; a blank one shows no text"
      (is (= [{:type :reasonStarted :id "r1"}
              {:type :reasonText :id "r1" :text "  a"}
              {:type :reasonFinished :id "r1" :total-time-ms 1}
              {:type :text :text "first\n\nsecond" :content-id "u1"}
              {:type :reasonStarted :id "r2"}
              {:type :reasonFinished :id "r2" :total-time-ms 2}
              {:type :text :text "" :content-id "u2"}]
             (contents [(reason "r1" "\n  a\n" 1)
                        {:role "user" :content [{:type :text :text "\nfirst\n"} {:type :text :text "second\n\n"}] :content-id "u1"}
                        (reason "r2" "\n \n" 2)
                        {:role "assistant" :content [{:type :text :text "\n\n"}]}
                        {:role "user" :content [{:type :text :text ""}] :content-id "u2"}]))))

    (testing "a run of empty reasons renders as one empty block"
      (is (= [{:type :reasonStarted :id "r1"}
              {:type :reasonFinished :id "r1" :total-time-ms 3}]
             (contents [(reason "r1" nil 1) (reason "r2" nil 2)]))))

    (testing "reasons separated by other messages stay separate and single reasons are unchanged"
      (is (= [{:type :reasonStarted :id "r1"}
              {:type :reasonText :id "r1" :text "a"}
              {:type :reasonFinished :id "r1" :total-time-ms 1}
              {:type :text :text "Hi"}
              {:type :reasonStarted :id "r2"}
              {:type :reasonFinished :id "r2" :total-time-ms nil}]
             (contents [(reason "r1" "a" 1) assistant (reason "r2" nil nil)]))))))

(deftest flag-and-fork-after-merged-reasons-test
  (let [messages [{:role "user" :content [{:type :text :text "q"}] :content-id "u1"}
                  {:role "reason" :content {:id "r1" :text nil :total-time-ms 1}}
                  {:role "reason" :content {:id "r2" :text "plan" :total-time-ms 2}}
                  {:role "assistant" :content [{:type :text :text "a"}]}]
        seed! (fn []
                (h/reset-components!)
                (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "Orig" :messages messages}))]
    (testing "a flag added on a merged block lands after the whole run"
      (seed!)
      (f.chat.ops/add-flag {:chat-id "c1" :content-id "r1" :text "checkpoint"} (h/db*) (h/messenger) (h/metrics))
      (is (= ["user" "reason" "reason" "flag" "assistant"]
             (mapv :role (get-in (h/db) [:chats "c1" :messages])))))

    (testing "a fork from a merged block keeps the whole run"
      (seed!)
      (let [{:keys [chat-id]} (f.chat.ops/fork-chat {:chat-id "c1" :content-id "r1"} (h/db*) (h/messenger) (h/metrics))]
        (is (= ["user" "reason" "reason"]
               (mapv :role (get-in (h/db) [:chats chat-id :messages]))))))))

(deftest prompt-groups-consecutive-reasoning-test
  (testing "consecutive reasoning blocks show as one block while history keeps every block"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "Hey!"}
           {:all-tools-mock (constantly [])
            :api-mock
            (fn [{:keys [on-first-response-received on-message-received on-reason]}]
              (on-first-response-received {:type :reason})
              (on-reason {:status :started :id "r1"})
              (on-reason {:status :finished :id "r1" :external-id "enc-1"})
              (on-reason {:status :started :id "r2"})
              (on-reason {:status :thinking :id "r2" :text "Planning"})
              (on-reason {:status :finished :id "r2" :item-id "r2-done" :external-id "enc-2"})
              (on-message-received {:type :text :text "Done"})
              (on-message-received {:type :finish}))})]
      (is (match? {:messages [{:role "user"}
                              {:role "reason" :content {:id "r1" :external-id "enc-1" :text nil}}
                              {:role "reason" :content {:id "r2" :item-id "r2-done" :external-id "enc-2" :text "Planning"}}
                              {:role "assistant" :content [{:type :text :text "Done"}]}]}
                  (get-in (h/db) [:chats chat-id])))
      (is (match? {:chat-content-received
                   [{:role :user :content {:type :text :text "Hey!"}}
                    {:role :system :content {:type :progress :state :running :text "Waiting model"}}
                    {:role :system :content {:type :progress :state :running :text "Generating"}}
                    {:role :assistant :content {:type :reasonStarted :id "r1"}}
                    {:role :assistant :content {:type :reasonText :id "r1" :text "Planning"}}
                    {:role :assistant :content {:type :reasonFinished :id "r1" :total-time-ms number?}}
                    {:role :assistant :content {:type :text :text "Done"}}
                    {:role :system :content {:type :progress :state :finished}}]}
                  (h/messages)))
      (is (nil? (get-in (h/db) [:chats chat-id :reason-group]))))))

(deftest prompt-saves-history-in-response-order-test
  (testing "text the model wrote before a thought, an image or a web search is saved before it"
    (h/reset-components!)
    (let [requests* (atom [])
          api-mock (fn [{:keys [past-messages on-first-response-received on-message-received
                                on-reason on-server-web-search]}]
                     (on-first-response-received {:type :text})
                     (if (= 1 (count (swap! requests* conj past-messages)))
                       (do (on-message-received {:type :text :text "Let me check."})
                           (on-reason {:status :started :id "r1"})
                           (on-reason {:status :thinking :id "r1" :text "Hmm."})
                           (on-reason {:status :finished :id "r1" :external-id "enc-1"})
                           (on-message-received {:type :text :text "Here is a sketch."})
                           (on-message-received {:type :image :media-type "image/png" :base64 "AAA"})
                           (on-message-received {:type :text :text "Searching more."})
                           (on-server-web-search {:status :started :id "ws"})
                           (on-server-web-search {:status :input-ready :id "ws" :input {:query "eca"}})
                           (on-server-web-search {:status :finished :id "ws"})
                           (on-message-received {:type :text :text "Done."}))
                       (on-message-received {:type :text :text "Ok."}))
                     (on-message-received {:type :finish}))
          {:keys [chat-id]} (prompt! {:message "Go"} {:all-tools-mock (constantly []) :api-mock api-mock})
          in-order [{:role "user" :content (m/embeds [{:type :text :text "Go"}])}
                    {:role "assistant" :content [{:type :text :text "Let me check."}]}
                    {:role "reason" :content {:id "r1" :text "Hmm." :external-id "enc-1"}}
                    {:role "assistant" :content [{:type :text :text "Here is a sketch."}]}
                    {:role "image_generation_call" :content {:base64 "AAA"}}
                    {:role "assistant" :content [{:type :text :text "Searching more."}]}
                    {:role "server_tool_use" :content {:id "ws"}}
                    {:role "server_tool_result" :content {:tool-use-id "ws"}}
                    {:role "assistant" :content [{:type :text :text "Done."}]}]]
      (is (match? in-order (get-in (h/db) [:chats chat-id :messages])))
      (testing ", which the next request sends"
        (prompt! {:message "Next" :chat-id chat-id} {:all-tools-mock (constantly []) :api-mock api-mock})
        (is (match? in-order (second @requests*))))))

  (testing "blank text before a thought stays with the text after it, as the model sent it"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt! {:message "Go"}
                   {:all-tools-mock (constantly [])
                    :api-mock (fn [{:keys [on-first-response-received on-message-received on-reason]}]
                                (on-first-response-received {:type :reason})
                                (on-reason {:status :started :id "r1"})
                                (on-reason {:status :finished :id "r1"})
                                (on-message-received {:type :text :text "\n"})
                                (on-reason {:status :started :id "r2"})
                                (on-reason {:status :finished :id "r2"})
                                (on-message-received {:type :text :text "Done."})
                                (on-message-received {:type :finish}))})]
      (is (match? [{:role "user"}
                   {:role "reason" :content {:id "r1"}}
                   {:role "reason" :content {:id "r2"}}
                   {:role "assistant" :content [{:type :text :text "\nDone."}]}]
                  (get-in (h/db) [:chats chat-id :messages])))))

  (testing "blank text before tools is dropped, not glued to the answer after them"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt! {:message "Go"}
                   {:all-tools-mock (constantly [{:name "list_allowed_directories"
                                                  :full-name "eca__list_allowed_directories"
                                                  :server {:name "eca"}}])
                    :call-tool-mock (constantly {:error false :contents [{:type :text :text "ok"}]})
                    ;; Like a provider, sends the request after the tools in the same call.
                    :api-mock (fn [{:keys [on-first-response-received on-message-received on-reason
                                           on-prepare-tool-call on-tools-called]}]
                                (on-first-response-received {:type :text})
                                (on-message-received {:type :text :text "Let me look."})
                                (on-reason {:status :started :id "r1"})
                                (on-reason {:status :finished :id "r1"})
                                (on-message-received {:type :text :text "    "})
                                (on-prepare-tool-call {:id "call-1" :full-name "eca__list_allowed_directories"
                                                       :arguments-text ""})
                                (on-tools-called [{:id "call-1" :full-name "eca__list_allowed_directories"
                                                   :arguments {}}])
                                (on-message-received {:type :text :text "All good."})
                                (on-message-received {:type :finish}))})]
      (is (match? [{:role "user"}
                   {:role "assistant" :content [{:type :text :text "Let me look."}]}
                   {:role "reason" :content {:id "r1"}}
                   {:role "tool_call"}
                   {:role "tool_call_output"}
                   {:role "assistant" :content [{:type :text :text "All good."}]}]
                  (get-in (h/db) [:chats chat-id :messages]))))))

(deftest prompt-response-is-whole-answer-test
  (testing "the response modules get after the request is all its text since the tools ran, thoughts or not"
    (h/reset-components!)
    (let [responses* (atom [])
          requests* (atom 0)]
      (modules/add-external! "/tmp/acme-responses.clj"
                             {:id :acme/responses
                              :event-handlers {:chat/after-request
                                               (fn [_ {:keys [response]}]
                                                 (swap! responses* conj response)
                                                 nil)}})
      (let [{:keys [chat-id]}
            (prompt! {:message "Check it"}
                     {:all-tools-mock (constantly [{:name "list_allowed_directories"
                                                    :full-name "eca__list_allowed_directories"
                                                    :server {:name "eca"}}])
                      :call-tool-mock (constantly {:error false :contents [{:type :text :text "ok"}]})
                      ;; Like a provider, sends the request after the tools in the same call.
                      :api-mock (fn [{:keys [on-first-response-received on-message-received on-reason
                                             on-prepare-tool-call on-tools-called]}]
                                  (swap! requests* inc)
                                  (on-first-response-received {:type :text})
                                  (on-message-received {:type :text :text "Let me look."})
                                  (on-prepare-tool-call {:id "call-1" :full-name "eca__list_allowed_directories"
                                                         :arguments-text ""})
                                  (on-tools-called [{:id "call-1" :full-name "eca__list_allowed_directories"
                                                     :arguments {}}])
                                  (on-message-received {:type :text :text "```clojure\n(ok)\n"})
                                  (on-reason {:status :started :id "r1"})
                                  (on-reason {:status :finished :id "r1"})
                                  (on-message-received {:type :text :text "```\nAll good."})
                                  (on-message-received {:type :finish}))})]
        (is (= 1 @requests*) "no unclosed code fence: the answer is not continued")
        (is (= ["```clojure\n(ok)\n```\nAll good."] @responses*))
        (is (match? [{:role "user"}
                     {:role "assistant" :content [{:type :text :text "Let me look."}]}
                     {:role "tool_call"}
                     {:role "tool_call_output"}
                     {:role "assistant" :content [{:type :text :text "```clojure\n(ok)\n"}]}
                     {:role "reason" :content {:id "r1"}}
                     {:role "assistant" :content [{:type :text :text "```\nAll good."}]}]
                    (get-in (h/db) [:chats chat-id :messages])))))))

(defn ^:private shown-blocks
  "The texts, reasoning and tool calls the client shows, each run of text
   parts as one block."
  [contents]
  (reduce (fn [blocks {:keys [type text id]}]
            (let [[last-type last-text] (peek blocks)]
              (case type
                (:text :reasonText) (if (= type last-type)
                                      (conj (pop blocks) [type (str last-text text)])
                                      (conj blocks [type text]))
                :toolCallPrepare (conj blocks [type id])
                blocks)))
          []
          contents))

(defn ^:private shown-texts []
  (->> (:chat-content-received (h/messages))
       (keep (fn [{:keys [role content]}] (when (= :text (:type content)) [role (:text content)])))))

(deftest prompt-shows-texts-without-blank-edges-test
  (testing "reasoning and texts show without blank edges, live and reopened, while history keeps them as sent"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt!
           {:message "Check it"}
           {:all-tools-mock (constantly [{:name "list_allowed_directories" :full-name "eca__list_allowed_directories" :server {:name "eca"}}])
            :call-tool-mock (constantly {:error false :contents [{:type :text :text "/foo"}]})
            :api-mock
            (fn [{:keys [on-first-response-received on-message-received on-reason on-prepare-tool-call on-tools-called]}]
              (on-first-response-received {:type :reason})
              (on-reason {:status :started :id "r1"})
              (on-reason {:status :thinking :id "r1" :text "\n\nPlan\n"})
              (on-reason {:status :finished :id "r1"})
              (on-reason {:status :started :id "r2"})
              (on-reason {:status :thinking :id "r2" :text "Act\n\n"})
              (on-reason {:status :finished :id "r2"})
              (on-message-received {:type :text :text "\nLet me check.\n\n"})
              (on-prepare-tool-call {:id "call-1" :full-name "eca__list_allowed_directories" :arguments-text ""})
              (on-tools-called [{:id "call-1" :full-name "eca__list_allowed_directories" :arguments {}}])
              (on-message-received {:type :text :text "\nDone\n\n"})
              (on-message-received {:type :finish}))})
          live (mapv :content (:chat-content-received (h/messages)))
          messages (get-in (h/db) [:chats chat-id :messages])]
      (is (match? [{:role "user"}
                   {:role "reason" :content {:id "r1" :text "\n\nPlan\n"}}
                   {:role "reason" :content {:id "r2" :text "Act\n\n"}}
                   {:role "assistant" :content [{:type :text :text "\nLet me check.\n\n"}]}
                   {:role "tool_call"}
                   {:role "tool_call_output"}
                   {:role "assistant" :content [{:type :text :text "\nDone\n\n"}]}]
                  messages))
      (is (= [[:text "Check it"]
              [:reasonText "Plan\n\nAct"]
              [:text "Let me check."]
              [:toolCallPrepare "call-1"]
              [:text "Done"]]
             (shown-blocks live)
             (shown-blocks (map :content (f.chat.replay/messages->contents messages {:chat-id chat-id :db (h/db)})))))))

  (testing "a response continued in the turn's next request goes on its text, a follow-up's answer starts clean"
    (h/reset-components!)
    (let [requests* (atom 0)
          follow-ups* (atom 0)]
      (modules/add-external! "/tmp/acme-follow-up.clj"
                             {:id :acme/follow-up
                              :event-handlers {:chat/after-request (fn [_ _]
                                                                     (when (= 1 (swap! follow-ups* inc))
                                                                       {:follow-up "Go on."}))}})
      (prompt!
       {:message "Go"}
       {:all-tools-mock (constantly [])
        :api-mock
        (fn [{:keys [on-first-response-received on-message-received]}]
          (on-first-response-received {:type :text})
          (case (swap! requests* inc)
            1 (do (on-message-received {:type :text :text "Hello\n\n"})
                  (on-message-received {:type :finish :premature? true}))
            2 (do (on-message-received {:type :text :text "World\n\n"})
                  (on-message-received {:type :finish}))
            3 (do (on-message-received {:type :text :text "Next"})
                  (on-message-received {:type :finish}))))})
      (is (= 3 @requests*))
      (is (= [[:user "Go"] [:assistant "Hello"] [:assistant "\n\nWorld"] [:assistant "Next"]]
             (shown-texts))))))

(def ^:private looped-block
  "100 chars a model stuck in its thinking repeats."
  (let [s "OK.\n\nLet me write the tool call.\n\nNow.\n\nWriting...\n\n"]
    (subs (str s s) 0 100)))

(def ^:private looped-thinking
  "Thinking stuck in a loop: `looped-block` over 10000 chars, past the 8000
   the guard waits for."
  (apply str (repeat 100 looped-block)))

(defn ^:private stream-thinking!
  "Streams `text` as the thinking of reasoning `id`, in 10-char pieces."
  [on-reason id text]
  (on-reason {:status :started :id id})
  (doseq [piece (map #(apply str %) (partition-all 10 text))]
    (on-reason {:status :thinking :id id :text piece})))

(def ^:private thinking-loop-nudge-text
  "Your previous response got stuck in a loop while thinking and was discarded. Avoid repeating yourself and continue.")

(deftest prompt-thinking-loop-test
  (testing "a thinking loop is dropped and the model asked to continue, once"
    (h/reset-components!)
    (let [requests* (atom [])
          api-mock (fn [{:keys [user-messages on-first-response-received on-message-received on-reason]}]
                     (if (= 1 (count (swap! requests* conj user-messages)))
                       (do (on-first-response-received {:type :reason})
                           (stream-thinking! on-reason "r1" looped-thinking))
                       (do (on-first-response-received {:type :text})
                           (on-message-received {:type :text :text "Done"})
                           (on-message-received {:type :finish}))))
          {:keys [chat-id]} (prompt! {:message "Write the file"}
                                     {:all-tools-mock (constantly [])
                                      :api-mock api-mock})
          chat (get-in (h/db) [:chats chat-id])]
      (is (= 2 (count @requests*)))
      (is (match? [{:role "user" :content [{:type :text :text thinking-loop-nudge-text}]}]
                  (second @requests*)))
      (is (match? [{:role "user" :content [{:type :text :text "Write the file"}]}
                   {:role "user" :content [{:type :text :text thinking-loop-nudge-text}]}
                   {:role "assistant" :content [{:type :text :text "Done"}]}]
                  (:messages chat)))
      (is (not-any? #(= "reason" (:role %)) (:messages chat)))
      (is (match? {:chat-content-received
                   (m/embeds [{:role :system
                               :content {:type :text
                                         :text "Model got stuck in a thinking loop. Discarded its thinking and asked it to continue."}}])}
                  (h/messages)))
      (is (= :idle (:status chat)))
      (is (nil? (:prompt-error chat)))))

  (testing "a second thinking loop in the turn stops it"
    (h/reset-components!)
    (let [requests* (atom [])
          api-mock (fn [{:keys [user-messages on-first-response-received on-reason]}]
                     (swap! requests* conj user-messages)
                     (on-first-response-received {:type :reason})
                     (stream-thinking! on-reason "r1" looped-thinking))
          {:keys [chat-id]} (prompt! {:message "Write the file"}
                                     {:all-tools-mock (constantly [])
                                      :api-mock api-mock})
          chat (get-in (h/db) [:chats chat-id])]
      (is (= 2 (count @requests*)))
      (is (not-any? #(= "reason" (:role %)) (:messages chat)))
      (is (match? {:chat-content-received
                   (m/embeds [{:role :system
                               :content {:type :text
                                         :text "Model got stuck in a thinking loop. Stopped."}}])}
                  (h/messages)))
      (is (match? {:message "Model got stuck in a thinking loop. Stopped."
                   :error-type :thinking-loop}
                  (:prompt-error chat)))
      (is (= :idle (:status chat))))))

(deftest thinking-loop-during-compaction-test
  (testing "a loop in a compaction's reply gets the module's retry prompt: the summary is written and the task resumes"
    (let [chat-id "thinking-loop-compaction-chat"
          api-calls* (atom [])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! compact! finish! on-reason]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; Compaction prompt: the model loops while thinking.
           2 (stream-thinking! on-reason "r1" looped-thinking)
           ;; The module's retry prompt: the summary is written.
           3 (compact! "compact-1")
           ;; Resumed task.
           4 (finish!))))
      (is (= 4 (count @api-calls*)) "task, compaction (looped), its retry, resumed task")
      (is (match? [{:role "user" :content [{:type :text :text #"^Your reply was not an `eca__compact_chat` call"}]}]
                  (nth @api-calls* 2)))
      (is (= 1 (count (compact-markers chat-id))))
      (is (not-any? #(= "reason" (:role %)) (get-in (h/db) [:chats chat-id :messages])))
      (is (match? [{:role "user" :content [{:type :text :text "Continue with the task. The previous user request was:"}]}
                   {:role "user" :content [{:type :text :text "Long task"}]}]
                  (nth @api-calls* 3))
          "the task resumes after the compaction")
      (is (nil? (get-in (h/db) [:chats chat-id :prompt-error])))
      (is (= :idle (get-in (h/db) [:chats chat-id :status])))))

  (testing "a loop in the retry too stops the turn, and the next request drops what the compaction left"
    (let [chat-id "thinking-loop-compaction-twice-chat"
          api-calls* (atom [])
          compaction-message? (fn [{:keys [role content]}]
                                (let [text (if (string? content) content (some-> content first :text))]
                                  (and (= "user" role)
                                       (or (= "Summarize the chat." text)
                                           (string/starts-with? (str text) "Your reply was not an `eca__compact_chat` call")))))
          messages #(get-in (h/db) [:chats chat-id :messages])]
      (repeated-auto-compact-prompt!
       chat-id api-calls*
       (fn [call-number {:keys [usage! read! on-reason]}]
         (case call-number
           ;; Original task: usage crosses the threshold, so the compaction takes over.
           1 (do (usage! 800)
                 (is (nil? (read! "call-1"))))
           ;; The compaction loops, and so does its retry.
           (2 3) (stream-thinking! on-reason "r1" looped-thinking))))
      (is (= 3 (count @api-calls*)) "task, compaction (looped), its retry (looped): one retry only")
      (is (empty? (compact-markers chat-id)))
      (is (match? {:message "Model got stuck in a thinking loop. Stopped."
                   :error-type :thinking-loop}
                  (get-in (h/db) [:chats chat-id :prompt-error])))
      (is (not (get-in (h/db) [:chats chat-id :auto-compacting?])))
      (is (= :idle (get-in (h/db) [:chats chat-id :status])))
      (is (= 2 (count (filter compaction-message? (messages))))
          "the compaction prompt and its retry")
      ;; what the module does before the next request
      (#'m.compact-as-summary/drop-failed-summary-request! {:db* (h/db*) :chat-id chat-id})
      (is (not-any? compaction-message? (messages))))))

(deftest prompt-output-limit-note-test
  (testing "a response cut by the output or context limit tells the user"
    (h/reset-components!)
    (let [{:keys [chat-id]}
          (prompt! {:message "Explain"}
                   {:all-tools-mock (constantly [])
                    :api-mock (fn [{:keys [on-first-response-received on-message-received]}]
                                (on-first-response-received {:type :text})
                                (on-message-received {:type :text :text "It works by"})
                                (on-message-received {:type :finish :finish-reason "length" :output-limit? true}))})]
      (is (match? {:chat-content-received
                   (m/embeds [{:role :assistant :content {:type :text :text "It works by"}}
                              {:role :system
                               :content {:type :text
                                         :text "Response cut off: the model reached its output or context limit."}}])}
                  (h/messages)))
      (is (= :idle (get-in (h/db) [:chats chat-id :status])))))

  (testing "a complete response gets no note"
    (h/reset-components!)
    (prompt! {:message "Explain"}
             {:all-tools-mock (constantly [])
              :api-mock (fn [{:keys [on-first-response-received on-message-received]}]
                          (on-first-response-received {:type :text})
                          (on-message-received {:type :text :text "Done."})
                          (on-message-received {:type :finish :finish-reason "stop"}))})
    (is (not-any? #(string/includes? (str (get-in % [:content :text])) "Response cut off")
                  (:chat-content-received (h/messages))))))

(deftest fork-chat-paging-test
  (h/reset-components!)
  (swap! (h/db*) assoc-in [:chats "c1"]
         {:id "c1"
          :title "Orig"
          :messages (vec (for [i (range 5)]
                           {:role "user"
                            :content [{:type :text :text (str "q" i)}]
                            :content-id (str "m" i)}))})
  (testing "incremental clients get only the declared page size, with paging meta"
    (h/reset-messenger!)
    (enable-incremental-updates! {:history-page-size 2})
    (let [{:keys [chat-id meta]} (f.chat.ops/fork-chat {:chat-id "c1" :content-id "m3"}
                                                   (h/db*) (h/messenger) (h/metrics))]
      (is (match? [{:chat-id chat-id :history {:total 4 :returned 2}}]
                  (:chat-opened (h/messages))))
      (is (= 4 (count (get-in (h/db) [:chats chat-id :messages])))
          "the fork keeps the full history")
      (is (= ["m2" "m3"]
             (->> (:chat-content-received (h/messages))
                  (filter #(= chat-id (:chat-id %)))
                  (keep #(get-in % [:content :content-id])))))
      (is (match? {:total 4 :returned 2 :before-cursor string? :after-cursor nil}
                  meta))
      (testing "the before cursor pages the older kept messages"
        (is (match? {:contents [{:content {:content-id "m0"}}
                                {:content {:content-id "m1"}}]}
                    (f.chat.ops/fetch-history {:chat-id chat-id
                                           :before (:before-cursor meta)}
                                          (h/db*)))))))
  (testing "rolling the fork back to its first loaded message keeps older pages loadable"
    (h/reset-messenger!)
    (enable-incremental-updates! {:history-page-size 2})
    (let [{:keys [chat-id meta]} (f.chat.ops/fork-chat {:chat-id "c1" :content-id "m3"}
                                                   (h/db*) (h/messenger) (h/metrics))]
      (f.chat.ops/rollback-chat {:chat-id chat-id :content-id "m2" :include ["messages"]}
                            (h/db*) (h/messenger) (h/metrics))
      (is (match? {:contents [{:content {:content-id "m0"}}
                              {:content {:content-id "m1"}}]
                   :meta {:before-cursor nil}}
                  (f.chat.ops/fetch-history {:chat-id chat-id :before (:before-cursor meta)}
                                        (h/db*))))))
  (testing "incremental clients without a page size get the default"
    (h/reset-messenger!)
    (with-redefs [f.chat.history/default-history-page-size 3]
      (enable-incremental-updates!)
      (let [{:keys [meta]} (f.chat.ops/fork-chat {:chat-id "c1" :content-id "m3"}
                                             (h/db*) (h/messenger) (h/metrics))]
        (is (match? {:total 4 :returned 3} meta))))
    (swap! (h/db*) update :client-capabilities dissoc :code-assistant))
  (testing "other clients get the whole kept history and no meta"
    (h/reset-messenger!)
    (let [{:keys [chat-id] :as res} (f.chat.ops/fork-chat {:chat-id "c1" :content-id "m3"}
                                                      (h/db*) (h/messenger) (h/metrics))]
      (is (not (contains? res :meta)))
      (is (= ["m0" "m1" "m2" "m3"]
             (->> (:chat-content-received (h/messages))
                  (filter #(= chat-id (:chat-id %)))
                  (keep #(get-in % [:content :content-id]))))))))

(deftest tool-call-approve-on-unknown-chat-is-noop-test
  (testing "Approving a tool-call against an unknown chat does not throw or mutate state"
    (h/reset-components!)
    (f.chat/tool-call-approve {:chat-id "unknown-chat" :tool-call-id "t1"}
                              (h/db*) (h/messenger) (h/config) (h/metrics))
    (is (= {} (:chats (h/db))))
    (is (= {} (h/messages)))))

(deftest tool-call-approve-remembers-in-chat-session-test
  (let [waiting-tool-call (fn [tool-call]
                            (merge {:status :waiting-approval
                                    :approved?* (promise)}
                                   tool-call))
        shell-call (waiting-tool-call {:name "shell_command" :full-name "eca__shell_command" :server "eca"
                                       :origin :native :arguments {"command" "git status && rg foo"}})
        approve! (fn [chat-id save]
                   (f.chat/tool-call-approve {:chat-id chat-id :tool-call-id "t1" :save save}
                                             (h/db*) (h/messenger) (h/config) (h/metrics)))]
    (testing "granular native tools remember the approved command keys in the chat only"
      (h/reset-components!)
      (swap! (h/db*) assoc :chats {"c1" {:id "c1" :tool-calls {"t1" shell-call}}
                                   "c2" {:id "c2"}})
      (approve! "c1" "session")
      (is (= {"eca__shell_command" {:remembered-command-keys #{"git status" "rg"}}}
             (db/remembered-approvals (h/db) "c1")))
      (is (nil? (db/remembered-approvals (h/db) "c2")) "Other chats are untouched")
      (is (not (contains? (h/db) :tool-calls)) "Nothing is remembered server-wide"))

    (testing "other tools are remembered as a whole by full tool name"
      (h/reset-components!)
      (swap! (h/db*) assoc :chats {"c1" {:id "c1" :tool-calls {"t1" (waiting-tool-call {:name "write_file" :full-name "fs__write_file"
                                                                                         :server "fs" :origin :mcp
                                                                                         :arguments {"path" "/tmp/a"}})}}})
      (approve! "c1" "session")
      (is (= {"fs__write_file" {:remember-to-approve? true}}
             (db/remembered-approvals (h/db) "c1"))))

    (testing "an MCP tool named like a native granular tool is remembered as a whole tool"
      (h/reset-components!)
      (swap! (h/db*) assoc :chats {"c1" {:id "c1" :tool-calls {"t1" (waiting-tool-call {:name "git" :full-name "gitmcp__git"
                                                                                         :server "gitmcp" :origin :mcp
                                                                                         :arguments {"command" "git status"}})}}})
      (approve! "c1" "session")
      (is (= {"gitmcp__git" {:remember-to-approve? true}}
             (db/remembered-approvals (h/db) "c1"))))

    (testing "approving a subagent tool call remembers it in the parent chat"
      (h/reset-components!)
      (swap! (h/db*) assoc :chats {"parent" {:id "parent"}
                                   "sub" {:id "sub" :parent-chat-id "parent" :tool-calls {"t1" shell-call}}})
      (approve! "sub" "session")
      (is (= {"eca__shell_command" {:remembered-command-keys #{"git status" "rg"}}}
             (get-in (h/db) [:chats "parent" :remembered-approvals])))
      (is (not (contains? (get-in (h/db) [:chats "sub"]) :remembered-approvals))))

    (testing "approving without save remembers nothing"
      (h/reset-components!)
      (swap! (h/db*) assoc :chats {"c1" {:id "c1" :tool-calls {"t1" shell-call}}})
      (approve! "c1" nil)
      (is (nil? (db/remembered-approvals (h/db) "c1"))))))

(deftest clear-chat-resets-remembered-approvals-test
  (testing "Clearing the chat messages forgets its remembered approvals (#639)"
    (h/reset-components!)
    (swap! (h/db*) assoc :chats {"c1" {:id "c1"
                                       :messages [{:role "user" :content [{:type :text :text "hi"}]}]
                                       :remembered-approvals {"eca__write_file" {:remember-to-approve? true}}}
                                 "c2" {:id "c2"
                                       :remembered-approvals {"eca__write_file" {:remember-to-approve? true}}}})
    (f.chat.ops/clear-chat {:chat-id "c1" :messages true} (h/db*) (h/messenger) (h/metrics))
    (is (nil? (db/remembered-approvals (h/db) "c1")))
    (is (= {"eca__write_file" {:remember-to-approve? true}}
           (db/remembered-approvals (h/db) "c2"))
        "Other chats keep their approvals")))

(deftest clear-chat-drops-module-chat-state-test
  (testing "a cleared chat is a fresh conversation for modules too: chat state, pending contexts, compaction request"
    (h/reset-components!)
    (let [module-data {:modules {:acme/notes {:sent 3}}
                       :module-contexts [{:module :acme/notes :content "Notes."}]
                       :compaction-request {:module :acme/notes :trigger :auto}}]
      (swap! (h/db*) assoc :chats {"c1" (merge {:id "c1" :messages [{:role "user" :content [{:type :text :text "hi"}]}]}
                                               module-data)
                                   "c2" (merge {:id "c2"} module-data)})
      (f.chat.ops/clear-chat {:chat-id "c1" :messages true} (h/db*) (h/messenger) (h/metrics))
      (is (not-any? #(contains? (get-in (h/db) [:chats "c1"]) %) [:modules :module-contexts :compaction-request]))
      (is (= module-data (select-keys (get-in (h/db) [:chats "c2"]) (keys module-data)))
          "other chats keep theirs"))))

(deftest clear-chat-drops-display-state-test
  (testing "text after a clear shows as a new block, without what the cleared text or thought held"
    (doseq [before [[{:type :text :text "Hello\n\n"}]
                    [{:type :reasonStarted :id "r1"} {:type :reasonText :id "r1" :text "Plan"}]]]
      (h/reset-components!)
      (swap! (h/db*) assoc :chats {"c1" {:id "c1" :status :running}})
      (let [send! #(f.chat.lifecycle/send-content! {:chat-id "c1" :db* (h/db*) :messenger (h/messenger)}
                                                   :assistant %)]
        (run! send! before)
        (f.chat.ops/clear-chat {:chat-id "c1" :messages true} (h/db*) (h/messenger) (h/metrics))
        (h/reset-messenger!)
        (send! {:type :text :text "World"})
        (is (= [{:type :text :text "World"}]
               (mapv :content (:chat-content-received (h/messages))))
            (pr-str before))))))

(deftest tool-call-reject-on-unknown-chat-is-noop-test
  (testing "Rejecting a tool-call against an unknown chat does not throw or mutate state"
    (h/reset-components!)
    (f.chat/tool-call-reject {:chat-id "unknown-chat" :tool-call-id "t1"}
                             (h/db*) (h/messenger) (h/config) (h/metrics))
    (is (= {} (:chats (h/db))))
    (is (= {} (h/messages)))))

(deftest resolve-full-model-alias-test
  (let [db {:models {"company-litellm/big" {}
                     "company-litellm/explorer-small" {}
                     "github-copilot/explorer-small" {}
                     "anthropic/claude-sonnet-4-6" {}}
            :chats {"main" {:id "main" :model "company-litellm/big"}
                    "sub" {:id "sub" :parent-chat-id "main"}}}
        resolve-model (fn [requested chat-id agent-config]
                        (#'f.chat/resolve-full-model requested db chat-id agent-config {}))]
    (testing "explicit bare alias resolves against the chat's selected provider"
      (is (= "company-litellm/explorer-small"
             (resolve-model "explorer-small" "main" {}))))
    (testing "subagent resolves a bare alias against its parent chat's provider"
      (is (= "company-litellm/explorer-small"
             (resolve-model "explorer-small" "sub" {}))))
    (testing "agent defaultModel bare alias resolves via the selected provider"
      (is (= "company-litellm/explorer-small"
             (resolve-model nil "sub" {:defaultModel "explorer-small"}))))
    (testing "a literal full model id is returned as-is"
      (is (= "anthropic/claude-sonnet-4-6"
             (resolve-model "anthropic/claude-sonnet-4-6" "main" {}))))
    (testing "an unknown explicit model id is kept verbatim (back-compat)"
      (is (= "totally-unknown"
             (resolve-model "totally-unknown" "main" {}))))
    (testing "a stored full model still wins over the agent defaultModel"
      (is (= "company-litellm/big"
             (resolve-model nil "main" {:defaultModel "explorer-small"}))))))

(deftest tool-call-traits-test
  (testing "a tool's :progress-text is the running text of its calls, and its :asks-user? goes into their state"
    (h/reset-components!)
    (let [asks-user* (atom {})]
      (prompt!
       {:message "Ask me."}
       {:all-tools-mock (constantly [{:name "ask" :full-name "acme__ask" :server {:name "acme"}
                                      :progress-text "Waiting for you" :asks-user? true}
                                     {:name "plain" :full-name "acme__plain" :server {:name "acme"}}])
        :api-mock
        (fn [{:keys [on-first-response-received on-message-received on-prepare-tool-call on-tools-called]}]
          (on-first-response-received {:type :text :text "Ok"})
          (on-prepare-tool-call {:id "call-1" :full-name "acme__ask" :arguments-text ""})
          (on-prepare-tool-call {:id "call-2" :full-name "acme__plain" :arguments-text ""})
          (on-tools-called [{:id "call-1" :full-name "acme__ask" :arguments {}}
                            {:id "call-2" :full-name "acme__plain" :arguments {}}])
          (on-message-received {:type :finish}))
        :call-tool-mock
        (fn [full-name _arguments chat-id tool-call-id & _]
          (swap! asks-user* assoc full-name (get-in (h/db) [:chats chat-id :tool-calls tool-call-id :asks-user?]))
          {:error false :contents [{:type :text :text "done"}]})})
      (is (= {"acme__ask" true "acme__plain" nil} @asks-user*))
      (let [progress (set (keep #(when (= :progress (get-in % [:content :type])) (get-in % [:content :text]))
                                (:chat-content-received (h/messages))))]
        (is (contains? progress "Waiting for you"))
        (is (contains? progress "Calling tool"))))))
