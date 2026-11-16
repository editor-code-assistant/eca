(ns integration.chat.anthropic-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [integration.eca :as eca]
   [integration.fixture :as fixture]
   [integration.helper :refer [match-content] :as h]
   [llm-mock.anthropic :as llm-mock.anthropic]
   [llm-mock.mocks :as llm.mocks]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]))

(eca/clean-after-test)

(deftest simple-text
  (eca/start-process!)

  (eca/request! (fixture/initialize-request))
  (eca/notify! (fixture/initialized-notification))
  (let [chat-id* (atom nil)]
    (testing "We send a simple hello message"
      (llm.mocks/set-case! :simple-text-0)
      (let [resp (eca/request! (fixture/chat-prompt-request
                                {:model "anthropic/claude-sonnet-4-6"
                                 :message "Tell me a joke!"}))
            chat-id (reset! chat-id* (:chatId resp))]

        (is (match?
             {:chatId (m/pred string?)
              :model "anthropic/claude-sonnet-4-6"
              :status "prompting"}
             resp))

        (match-content chat-id "user" {:type "text" :text "Tell me a joke!"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Loading config"})
        (match-content chat-id "system" {:type "metadata" :title "Some Cool Title"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Waiting model"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Generating"})
        (match-content chat-id "assistant" {:type "text" :text "Knock"})
        (match-content chat-id "assistant" {:type "text" :text " knock!"})
        (match-content chat-id "system" {:type "usage"
                                         :sessionTokens 30
                                         :lastMessageCost (m/pred string?)
                                         :sessionCost (m/pred string?)})
        (match-content chat-id "system" {:type "turnUsage"
                                         :model "anthropic/claude-sonnet-4-6"
                                         :totalTimeMs (m/pred number?)
                                         :inputTokens 10
                                         :outputTokens 20
                                         :cost (m/pred string?)})
        (match-content chat-id "system" {:type "progress" :state "finished"})
        (is (match?
             {:messages [{:role "user" :content [{:type "text" :text "Tell me a joke!"} {:type "text" :text (h/date-context)}]}]
              :system (m/pred vector?)}
             (llm.mocks/get-req-body :simple-text-0)))))

    (testing "We reply"
      (llm.mocks/set-case! :simple-text-1)
      (let [resp (eca/request! (fixture/chat-prompt-request
                                {:chat-id @chat-id*
                                 :model "anthropic/claude-sonnet-4-6"
                                 :message "Who's there?"}))
            chat-id @chat-id*]

        (is (match?
             {:chatId (m/pred string?)
              :model "anthropic/claude-sonnet-4-6"
              :status "prompting"}
             resp))

        (match-content chat-id "user" {:type "text" :text "Who's there?"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Loading config"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Waiting model"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Generating"})
        (match-content chat-id "assistant" {:type "text" :text "Foo"})
        (match-content chat-id "system" {:type "usage"
                                         :sessionTokens 15
                                         :lastMessageCost (m/pred string?)
                                         :sessionCost (m/pred string?)})
        ;; the usage of this turn only
        (match-content chat-id "system" {:type "turnUsage" :inputTokens 10 :outputTokens 5})
        (match-content chat-id "system" {:type "progress" :state "finished"})
        (is (match?
             {:messages [{:role "user" :content [{:type "text" :text "Tell me a joke!"} {:type "text" :text (h/date-context)}]}
                         {:role "assistant" :content [{:type "text" :text "Knock knock!"}]}
                         {:role "user" :content [{:type "text" :text "Who's there?"}]}]}
             (llm.mocks/get-req-body :simple-text-1)))))

    (testing "model reply again keeping context"
      (llm.mocks/set-case! :simple-text-2)
      (let [resp (eca/request! (fixture/chat-prompt-request
                                {:chat-id @chat-id*
                                 :model "anthropic/claude-sonnet-4-6"
                                 :message "What foo?"}))
            chat-id @chat-id*]

        (is (match?
             {:chatId (m/pred string?)
              :model "anthropic/claude-sonnet-4-6"
              :status "prompting"}
             resp))

        (match-content chat-id "user" {:type "text" :text "What foo?"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Loading config"})
        (match-content chat-id "system" {:type "metadata" :title "Some Cool Title"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Waiting model"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Generating"})
        (match-content chat-id "assistant" {:type "text" :text "Foo"})
        (match-content chat-id "assistant" {:type "text" :text " bar!"})
        (match-content chat-id "assistant" {:type "text" :text "\n\nHa!"})
        (match-content chat-id "system" {:type "usage"
                                         :sessionTokens 20
                                         :lastMessageCost (m/pred string?)
                                         :sessionCost (m/pred string?)})
        (match-content chat-id "system" {:type "turnUsage"})
        (match-content chat-id "system" {:type "progress" :state "finished"})
        (is (match?
             {:messages [{:role "user" :content [{:type "text" :text "Tell me a joke!"} {:type "text" :text (h/date-context)}]}
                         {:role "assistant" :content [{:type "text" :text "Knock knock!"}]}
                         {:role "user" :content [{:type "text" :text "Who's there?"}]}
                         {:role "assistant" :content [{:type "text" :text "Foo"}]}
                         {:role "user" :content [{:type "text" :text "What foo?"}]}]}
             (llm.mocks/get-req-body :simple-text-2)))))))

(deftest reasoning-text
  (eca/start-process!)

  (eca/request! (fixture/initialize-request))
  (eca/notify! (fixture/initialized-notification))
  (let [chat-id* (atom nil)]
    (testing "We send a hello message"
      (llm.mocks/set-case! :reasoning-0)
      (let [resp (eca/request! (fixture/chat-prompt-request
                                {:model "anthropic/claude-sonnet-4-6"
                                 :message "hello!"}))
            chat-id (reset! chat-id* (:chatId resp))]

        (is (match?
             {:chatId (m/pred string?)
              :model "anthropic/claude-sonnet-4-6"
              :status "prompting"}
             resp))

        (match-content chat-id "user" {:type "text" :text "hello!"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Loading config"})
        (match-content chat-id "system" {:type "metadata" :title "Some Cool Title"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Waiting model"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Generating"})
        (match-content chat-id "assistant" {:type "reasonStarted" :id (m/pred string?)})
        (match-content chat-id "assistant" {:type "reasonText" :id (m/pred string?) :text "I should say"})
        (match-content chat-id "assistant" {:type "reasonText" :id (m/pred string?) :text " hello"})
        (match-content chat-id "assistant" {:type "reasonFinished" :id (m/pred string?) :totalTimeMs (m/pred number?)})
        (match-content chat-id "assistant" {:type "text" :text "hello"})
        (match-content chat-id "assistant" {:type "text" :text " there!"})
        (match-content chat-id "system" {:type "usage"
                                         :sessionTokens 35
                                         :lastMessageCost (m/pred string?)
                                         :sessionCost (m/pred string?)})
        (match-content chat-id "system" {:type "turnUsage"})
        (match-content chat-id "system" {:type "progress" :state "finished"})
        (is (match?
             {:messages [{:role "user" :content [{:type "text" :text "hello!"} {:type "text" :text (h/date-context)}]}]
              :system (m/pred vector?)}
             (llm.mocks/get-req-body :reasoning-0)))))

    (testing "We reply"
      (llm.mocks/set-case! :reasoning-1)
      (let [resp (eca/request! (fixture/chat-prompt-request
                                {:chat-id @chat-id*
                                 :model "anthropic/claude-sonnet-4-6"
                                 :message "how are you?"}))
            chat-id @chat-id*]

        (is (match?
             {:chatId (m/pred string?)
              :model "anthropic/claude-sonnet-4-6"
              :status "prompting"}
             resp))

        (match-content chat-id "user" {:type "text" :text "how are you?"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Loading config"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Waiting model"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Generating"})
        (match-content chat-id "assistant" {:type "reasonStarted" :id (m/pred string?)})
        (match-content chat-id "assistant" {:type "reasonText" :id (m/pred string?) :text "I should say"})
        (match-content chat-id "assistant" {:type "reasonText" :id (m/pred string?) :text " fine"})
        (match-content chat-id "assistant" {:type "reasonFinished" :id (m/pred string?) :totalTimeMs (m/pred number?)})
        (match-content chat-id "assistant" {:type "text" :text "I'm "})
        (match-content chat-id "assistant" {:type "text" :text " fine"})
        (match-content chat-id "system" {:type "usage"
                                         :sessionTokens 30
                                         :lastMessageCost (m/pred string?)
                                         :sessionCost (m/pred string?)})
        (match-content chat-id "system" {:type "turnUsage"})
        (match-content chat-id "system" {:type "progress" :state "finished"})
        (is (match?
             {:messages [{:role "user" :content [{:type "text" :text "hello!"} {:type "text" :text (h/date-context)}]}
                         {:role "assistant"
                          :content [{:type "thinking"
                                     :signature "enc-123"
                                     :thinking "I should say hello"}
                                    {:type "text" :text "hello there!"}]}
                         {:role "user" :content [{:type "text" :text "how are you?"}]}]
              :system (m/pred vector?)}
             (llm.mocks/get-req-body :reasoning-1)))))))

(deftest tool-calling
  (eca/start-process!)

  (eca/request! (fixture/initialize-request))
  (eca/notify! (fixture/initialized-notification))
  (let [chat-id* (atom nil)]
    (testing "We ask what files LLM see"
      (llm.mocks/set-case! :tool-calling-0)
      (let [resp (eca/request! (fixture/chat-prompt-request
                                {:model "anthropic/claude-sonnet-4-6"
                                 :message "What files you see?"}))
            chat-id (reset! chat-id* (:chatId resp))]

        (is (match?
             {:chatId (m/pred string?)
              :model "anthropic/claude-sonnet-4-6"
              :status "prompting"}
             resp))

        (match-content chat-id "user" {:type "text" :text "What files you see?"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Loading config"})
        (match-content chat-id "system" {:type "metadata" :title "Some Cool Title"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Waiting model"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Generating"})
        (match-content chat-id "assistant" {:type "reasonStarted" :id (m/pred string?)})
        (match-content chat-id "assistant" {:type "reasonText" :id (m/pred string?) :text "I should call tool"})
        (match-content chat-id "assistant" {:type "reasonText" :id (m/pred string?) :text " eca__directory_tree"})
        (match-content chat-id "assistant" {:type "reasonFinished" :id (m/pred string?) :totalTimeMs (m/pred number?)})
        (match-content chat-id "assistant" {:type "text" :text "I will list files"})
        (match-content chat-id "assistant" {:type "toolCallPrepare"
                                            :origin "native"
                                            :id "tool-1"
                                            :name "directory_tree"
                                            :argumentsText ""
                                            :summary "Listing tree"})
        (match-content chat-id "assistant" {:type "toolCallPrepare"
                                            :origin "native"
                                            :id "tool-1"
                                            :name "directory_tree"
                                            :argumentsText "{\"pat"
                                            :summary "Listing tree"})
        (match-content chat-id "assistant" {:type "toolCallPrepare"
                                            :origin "native"
                                            :id "tool-1"
                                            :name "directory_tree"
                                            :argumentsText (str "h\":\"" (h/json-escape-path (h/project-path->canon-path "resources")) "\"}")
                                            :summary "Listing tree"})
        (match-content chat-id "system" {:type "usage"
                                         :sessionTokens 35
                                         :lastMessageCost (m/pred string?)
                                         :sessionCost (m/pred string?)})
        (match-content chat-id "assistant" {:type "toolCallRun"
                                            :origin "native"
                                            :id "tool-1"
                                            :name "directory_tree"
                                            :arguments {:path (h/project-path->canon-path "resources")}
                                            :manualApproval false
                                            :summary "Listing tree: resources"})
        (match-content chat-id "assistant" {:type "toolCallRunning"
                                            :origin "native"
                                            :id "tool-1"
                                            :name "directory_tree"
                                            :arguments {:path (h/project-path->canon-path "resources")}
                                            :summary "Listing tree: resources"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Calling tool"})
        (match-content chat-id "assistant" {:type "toolCalled"
                                            :origin "native"
                                            :id "tool-1"
                                            :name "directory_tree"
                                            :arguments {:path (h/project-path->canon-path "resources")}
                                            :summary "Listing tree: resources"
                                            :totalTimeMs (m/pred number?)
                                            :error false
                                            :outputs [{:type "text" :text (str (h/project-path->canon-path "resources") "\n"
                                                                               " file1.md\n"
                                                                               " file2.md\n\n"
                                                                               "0 directories, 2 files")}]})
        (match-content chat-id "assistant" {:type "text" :text "The files I see:"})
        (match-content chat-id "assistant" {:type "text" :text "\nfile1\nfile2"})
        ;; Second LLM call (post tool-result) reports its own usage; now carries a
        ;; distinct context breakdown so it is no longer deduped by the test helper.
        (match-content chat-id "system" {:type "usage"})
        ;; both requests of the turn
        (match-content chat-id "system" {:type "turnUsage" :inputTokens 10 :outputTokens 60})
        (match-content chat-id "system" {:type "progress" :state "finished"})
        (is (match?
             {:messages [{:role "user" :content [{:type "text" :text "What files you see?"} {:type "text" :text (h/date-context)}]}
                         {:role "assistant"
                          :content [{:type "thinking"
                                     :signature "enc-123"
                                     :thinking "I should call tool eca__directory_tree"}
                                    {:type "text" :text "I will list files"}
                                    {:type "tool_use"
                                     :id "tool-1"
                                     :name "eca__directory_tree"
                                     :input {:path (h/project-path->canon-path "resources")}}]}
                         {:role "user"
                          :content [{:type "tool_result"
                                     :tool_use_id "tool-1"
                                     :content (str (h/project-path->canon-path "resources") "\n"
                                                   " file1.md\n"
                                                   " file2.md\n\n"
                                                   "0 directories, 2 files\n")}]}]
              :tools (m/embeds
                      [{:name "eca__directory_tree"}])
              :system (m/pred vector?)}
             (llm.mocks/get-req-body :tool-calling-0)))))))

(deftest rate-limited-retry
  (eca/start-process!)

  (eca/request! (fixture/initialize-request))
  (eca/notify! (fixture/initialized-notification))
  (testing "429 with retry-after header waits for reset then auto-resumes"
    (llm-mock.anthropic/reset-rate-limited-count!)
    (llm.mocks/set-case! :rate-limited-0)
    (let [resp (eca/request! (fixture/chat-prompt-request
                              {:model "anthropic/claude-sonnet-4-6"
                               :message "Tell me a joke!"}))
          chat-id (:chatId resp)]

      (is (match?
           {:chatId (m/pred string?)
            :model "anthropic/claude-sonnet-4-6"
            :status "prompting"}
           resp))

      (match-content chat-id "user" {:type "text" :text "Tell me a joke!"})
      (match-content chat-id "system" {:type "progress" :state "running" :text "Loading config"})
      (match-content chat-id "system" {:type "metadata" :title "Some Cool Title"})
      (match-content chat-id "system" {:type "progress" :state "running" :text "Waiting model"})
      (match-content chat-id "system" {:type "progress"
                                       :state "running"
                                       :text (m/pred #(re-matches #"⏳ Rate limited\. Resuming at \d{2}:\d{2} \(in \d+s, attempt 1/10\)" (str %)))})
      (match-content chat-id "system" {:type "progress" :state "running" :text "Generating"})
      (match-content chat-id "assistant" {:type "text" :text "Knock"})
      (match-content chat-id "assistant" {:type "text" :text " knock!"})
      (match-content chat-id "system" {:type "usage"})
      (match-content chat-id "system" {:type "turnUsage"})
      (match-content chat-id "system" {:type "progress" :state "finished"}))))

(deftest claude-5-requests
  (eca/start-process!)

  (eca/request! (fixture/initialize-request))
  (eca/notify! (fixture/initialized-notification))
  (doseq [model ["claude-sonnet-5-5" "claude-sonnet-5-6" "claude-opus-5-6"]
          :let [full-model (str "anthropic/" model)]]
    (testing (str model " gets the hosted web search tool, and summarized adaptive thinking without the budget it rejects")
      (llm.mocks/set-case! :simple-text-0)
      (let [resp (eca/request! (fixture/chat-prompt-request
                                {:model full-model
                                 :message "Tell me a joke!"}))
            chat-id (:chatId resp)]

        (is (match?
             {:chatId (m/pred string?)
              :model full-model
              :status "prompting"}
             resp))

        (match-content chat-id "user" {:type "text" :text "Tell me a joke!"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Loading config"})
        (match-content chat-id "system" {:type "metadata" :title "Some Cool Title"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Waiting model"})
        (match-content chat-id "system" {:type "progress" :state "running" :text "Generating"})
        (match-content chat-id "assistant" {:type "text" :text "Knock"})
        (match-content chat-id "assistant" {:type "text" :text " knock!"})
        (match-content chat-id "system" {:type "usage"})
        (match-content chat-id "system" {:type "turnUsage" :model full-model})
        (match-content chat-id "system" {:type "progress" :state "finished"})
        (is (match?
             {:model model
              :tools (m/embeds [{:type "web_search_20250305" :name "web_search"}])
              :thinking {:type "adaptive" :display "summarized" :budget_tokens m/absent}}
             (llm.mocks/get-req-body :simple-text-0)))))))
