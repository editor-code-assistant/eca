(ns eca.modules.remote.handlers-test
  (:require
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing]]
   [eca.cache :as cache]
   [eca.config :as config]
   [eca.features.chat :as f.chat]
   [eca.features.chat.history :as f.chat.history]
   [eca.messenger :as messenger]
   [eca.modules.mcp :as m.mcp]
   [eca.modules.remote.handlers :as m.remote.handlers]
   [eca.modules.remote.messenger :as m.remote.messenger]
   [eca.modules.remote.push :as m.remote.push]
   [eca.modules.remote.push-store :as m.remote.push-store]
   [eca.modules.remote.sse :as m.remote.sse]
   [eca.modules.transcription :as m.transcription]
   [eca.server :as server]
   [eca.test-helper :as h]
   [matcher-combinators.test :refer [match?]]))

(h/reset-components-before-test)

(defn- components
  "The test session's components, with its config and the server's
   `:call-method`, as eca/remote gets them."
  []
  (let [c (h/components)]
    (assoc c
           :config (config/all @(:db* c))
           :call-method (partial #'server/call-method c))))

(deftest handle-health-test
  (testing "returns ok with version"
    (let [response (m.remote.handlers/handle-health nil nil)
          body (json/parse-string (:body response) true)]
      (is (= 200 (:status response)))
      (is (= "ok" (:status body)))
      (is (string? (:version body))))))

(deftest handle-root-test
  (testing "redirects to web.eca.dev for public hosts"
    (let [response (m.remote.handlers/handle-root (components) nil {:host "100.64.0.1:7888" :password "abc123"})]
      (is (= 302 (:status response)))
      (is (= "https://web.eca.dev?host=100.64.0.1:7888&pass=abc123"
             (get-in response [:headers "Location"])))))

  (testing "redirects to docs for private hosts"
    (swap! (h/db*) assoc :remote-private-host? true)
    (let [response (m.remote.handlers/handle-root (components) nil {:host "192.168.1.1:7888" :password "abc123"})]
      (is (= 302 (:status response)))
      (is (= "https://eca.dev/config/remote"
             (get-in response [:headers "Location"]))))))

(deftest handle-list-chats-test
  (testing "returns empty list when no chats"
    (let [response (m.remote.handlers/handle-list-chats (components) nil)
          body (json/parse-string (:body response) true)]
      (is (= 200 (:status response)))
      (is (= [] body))))

  (testing "returns chats excluding subagents"
    (swap! (h/db*) assoc :chats {"c1" {:id "c1" :title "Test" :status :idle :created-at 123}
                                   "c2" {:id "c2" :title "Sub" :status :running :subagent true}}
                                 :editor-open-chats #{"c1" "c2"})
    (let [response (m.remote.handlers/handle-list-chats (components) nil)
          body (json/parse-string (:body response) true)]
      (is (= 1 (count body)))
      (is (= "c1" (:id (first body))))
      (is (= 0 (:pendingApprovalCount (first body))))))

  (testing "pendingApprovalCount reflects only :waiting-approval tool calls"
    (swap! (h/db*) assoc
           :chats {"c1" {:id "c1"
                         :title "Has pending"
                         :status :running
                         :tool-calls {"tc-1" {:status :waiting-approval}
                                      "tc-2" {:status :waiting-approval}
                                      "tc-3" {:status :executing}
                                      "tc-4" {:status :completed}}}
                   "c2" {:id "c2" :title "No pending" :status :idle}}
           :editor-open-chats #{"c1" "c2"})
    (let [response (m.remote.handlers/handle-list-chats (components) nil)
          body (json/parse-string (:body response) true)
          by-id (into {} (map (juxt :id identity) body))]
      (is (= 2 (count body)))
      (is (= 2 (get-in by-id ["c1" :pendingApprovalCount])))
      (is (= 0 (get-in by-id ["c2" :pendingApprovalCount])))))

  (testing "uses the map key as the authoritative id when the :id field has drifted"
    ;; editor-open-chats is keyed by the map key; a runtime chat's :id field
    ;; may differ from its key. The list must still surface it, reported by key.
    (swap! (h/db*) assoc
           :chats {"key-1" {:id "stale-id" :title "Drifted" :status :idle}}
           :editor-open-chats #{"key-1"})
    (let [response (m.remote.handlers/handle-list-chats (components) nil)
          body (json/parse-string (:body response) true)]
      (is (= 1 (count body)))
      (is (= "key-1" (:id (first body)))))))

(deftest handle-get-chat-test
  (testing "returns 404 for missing chat"
    (let [response (m.remote.handlers/handle-get-chat (components) nil "nonexistent")
          body (json/parse-string (:body response) true)]
      (is (= 404 (:status response)))
      (is (= "chat_not_found" (get-in body [:error :code])))))

  (testing "returns chat data for existing chat"
    (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "My Chat" :status :idle :messages []})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "c1")
          body (json/parse-string (:body response) true)]
      (is (= 200 (:status response)))
      (is (= "c1" (:id body)))
      (is (= "My Chat" (:title body)))))

  (testing "returns the requested key as id even when the stored :id field has drifted"
    ;; The map key (path param) is authoritative; the client selects/restores
    ;; by it, so the response must echo it rather than the stale :id field.
    (swap! (h/db*) assoc-in [:chats "key-1"]
           {:id "stale-id" :title "Drifted" :status :idle
            :messages [{:role "user" :content [{:type "text" :text "hi"}]}]})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "key-1")
          body (json/parse-string (:body response) true)]
      (is (= 200 (:status response)))
      (is (= "key-1" (:id body)))
      (is (= 1 (count (:messages body))))))

  (testing "pendingToolCalls is an empty array when no tool calls are waiting"
    (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "c1")
          body (json/parse-string (:body response) true)]
      (is (= 200 (:status response)))
      (is (= [] (:pendingToolCalls body)))))

  (testing "pendingToolCalls surfaces tool calls in :waiting-approval, excluding other statuses"
    (swap! (h/db*) assoc-in [:chats "c1"]
           {:id "c1"
            :title "T"
            :status :running
            :tool-calls {"tc-1" {:status :waiting-approval
                                 :name "shell_command"
                                 :server "eca"
                                 :origin :native
                                 :arguments {:command "ls"}
                                 :manual-approval true
                                 :summary "Run ls"
                                 :details {:type "shellCommand"}}
                         "tc-2" {:status :executing
                                 :name "read_file"
                                 :server "eca"
                                 :origin :native
                                 :arguments {:path "/tmp/x"}}
                         "tc-3" {:status :completed
                                 :name "write_file"}}})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "c1")
          body (json/parse-string (:body response) true)
          pending (:pendingToolCalls body)]
      (is (= 200 (:status response)))
      (is (= 1 (count pending)))
      (is (= {:id "tc-1"
              :name "shell_command"
              :server "eca"
              :origin "native"
              :arguments {:command "ls"}
              :manualApproval true
              :summary "Run ls"
              :details {:type "shellCommand"}}
             (first pending)))))

  (testing "approved/rejected tool calls drop out of pendingToolCalls"
    (swap! (h/db*) assoc-in [:chats "c1"]
           {:id "c1"
            :tool-calls {"tc-1" {:status :rejected :name "x"}
                         "tc-2" {:status :completed :name "y"}}})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "c1")
          body (json/parse-string (:body response) true)]
      (is (= [] (:pendingToolCalls body)))))

  (testing "executing ask_user tool call appears in pendingToolCalls with requestId"
    (swap! (h/db*) assoc-in [:chats "c1"]
           {:id "c1"
            :title "T"
            :status :running
            :tool-calls {"tc-ask" {:status :executing
                                   :name "ask_user"
                                   :server "eca"
                                   :origin :native
                                   :asks-user? true
                                   :arguments {"question" "Proceed?" "allowFreeform" true}
                                   :manual-approval false
                                   :ask-question-request-id "req-123"
                                   :summary "Q: Proceed?"}
                         "tc-run" {:status :executing
                                   :name "shell_command"
                                   :server "eca"
                                   :origin :native
                                   :arguments {:command "ls"}}}})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "c1")
          body (json/parse-string (:body response) true)
          pending (:pendingToolCalls body)]
      (is (= 1 (count pending)) "only ask_user :executing should appear, not other :executing tool calls")
      (is (= "tc-ask" (:id (first pending)))
          "ask_user tool call should appear")
      (is (= "ask_user" (:name (first pending))))
      (is (= false (:manualApproval (first pending))))
      (is (= "req-123" (:requestId (first pending))))
      (is (= "Q: Proceed?" (:summary (first pending))))
      (is (= "Proceed?" (get-in (first pending) [:arguments :question]))
          "arguments are keywordized after JSON round-trip")))

  (testing "executing ask_user without requestId yet omits requestId from pendingToolCalls"
    (swap! (h/db*) assoc-in [:chats "c1"]
           {:id "c1"
            :title "T"
            :status :running
            :tool-calls {"tc-ask" {:status :executing
                                   :name "ask_user"
                                   :server "eca"
                                   :origin :native
                                   :asks-user? true
                                   :arguments {"question" "Ready?"}
                                   :manual-approval false}}})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "c1")
          body (json/parse-string (:body response) true)
          pending (:pendingToolCalls body)]
      (is (= 1 (count pending)))
      (is (nil? (:requestId (first pending))))))

  (testing "returns per-chat model/variant/agent overrides when set"
    (swap! (h/db*) assoc-in [:chats "c1"]
           {:id "c1" :title "T" :status :idle
            :model "claude-custom" :variant "high" :agent "plan"})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "c1")
          body (json/parse-string (:body response) true)]
      (is (= 200 (:status response)))
      (is (= "claude-custom" (:model body)))
      (is (= "high" (:variant body)))
      (is (= "plan" (:agent body)))))

  (testing "falls back to resolved session-level defaults when chat has no override"
    (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "c1")
          body (json/parse-string (:body response) true)
          session (json/parse-string (:body (m.remote.handlers/handle-session (components) nil)) true)]
      (is (= 200 (:status response)))
      (is (= (:selectModel session) (:model body)))
      (is (= (:selectAgent session) (:agent body)))
      (is (= (:selectedVariant session) (:variant body)))))

  (testing "per-chat overrides take precedence over session-level defaults"
    (swap! (h/db*) assoc
           :last-config-notified {:chat {:select-model "session-model"
                                         :select-agent "session-agent"
                                         :select-variant "session-variant"}})
    (swap! (h/db*) assoc-in [:chats "c1"]
           {:id "c1" :title "T" :status :idle :model "chat-model" :agent "chat-agent"})
    (let [response (m.remote.handlers/handle-get-chat (components) nil "c1")
          body (json/parse-string (:body response) true)]
      (is (= "chat-model" (:model body)))
      (is (= "chat-agent" (:agent body)))
            ;; variant has no per-chat override, so it falls back to the session value
            (is (= "session-variant" (:variant body))))))
      
      (defn- msg [role text created-at]
        {:role role :content [{:type :text :text text}] :created-at created-at})
      
      (defn- texts [body]
        (mapv #(get-in % [:content 0 :text]) (:messages body)))
      
      (defn- get-chat [params]
        (let [response (m.remote.handlers/handle-get-chat (components) {:params params} "c1")]
          (assoc response :parsed (json/parse-string (:body response) true))))
      
      (deftest handle-get-chat-pagination-test
        (let [messages [(msg "user" "m0" 1)
                        (msg "assistant" "m1" 2)
                        (msg "user" "m2" 3)
                        (msg "assistant" "m3" 4)
                        (msg "user" "m4" 5)]]
      
          (testing "no query params returns the legacy shape: full messages, no messagesMeta"
            (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle :messages messages})
            (let [{:keys [parsed]} (get-chat {})]
              (is (= ["m0" "m1" "m2" "m3" "m4"] (texts parsed)))
              (is (not (contains? parsed :messagesMeta)))))
      
          (testing "limit returns the newest N messages with meta and cursors"
            (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle :messages messages})
            (let [{:keys [parsed]} (get-chat {:limit "2"})
                  meta (:messagesMeta parsed)]
              (is (= ["m3" "m4"] (texts parsed)))
              (is (= 5 (:total meta)))
              (is (= 2 (:returned meta)))
              (is (some? (:beforeCursor meta)) "older messages exist -> beforeCursor present")
              (is (nil? (:afterCursor meta)) "at the tail -> afterCursor nil")
              (is (nil? (:compactionCursor meta)) "never compacted -> compactionCursor nil")))
      
          (testing "before cursor loads the previous (older) page"
            (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle :messages messages})
            (let [before-cursor (get-in (get-chat {:limit "2"}) [:parsed :messagesMeta :beforeCursor])
                  {:keys [parsed]} (get-chat {:limit "2" :before before-cursor})
                  meta (:messagesMeta parsed)]
              (is (= ["m1" "m2"] (texts parsed)))
              (is (some? (:beforeCursor meta)) "more older messages still exist")
              (is (some? (:afterCursor meta)) "newer messages exist -> afterCursor present")))
      
          (testing "opaque after cursor forward-pages the messages right after it"
            (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle :messages messages})
            (let [after-cursor (#'f.chat.history/encode-cursor 0 (nth messages 0))
                  {:keys [parsed]} (get-chat {:limit "2" :after after-cursor})]
              (is (= ["m1" "m2"] (texts parsed)))))
      
          (testing "nil-punning: beforeCursor nil at the start of history"
            (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle :messages messages})
            (let [meta (get-in (get-chat {:limit "10"}) [:parsed :messagesMeta])]
              (is (= ["m0" "m1" "m2" "m3" "m4"] (texts (:parsed (get-chat {:limit "10"})))))
              (is (nil? (:beforeCursor meta)))
              (is (nil? (:afterCursor meta)))))
      
          (testing "expired cursor returns 409"
            (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle :messages messages})
            ;; In range but not matching any message (past-the-end cursors
            ;; resolve to the end, as after a rollback).
            (let [bogus (#'f.chat.history/encode-cursor 1 {:role "x" :content "gone" :created-at 999999})
                  response (m.remote.handlers/handle-get-chat (components) {:params {:before bogus}} "c1")
                  body (json/parse-string (:body response) true)]
              (is (= 409 (:status response)))
              (is (= "cursor_expired" (get-in body [:error :code])))))))
      
      (deftest handle-get-chat-compaction-window-test
        ;; indices: 0 user, 1 assistant, 2 compact_marker, 3 user(summary), 4 assistant
        (let [messages [(msg "user" "m0" 1)
                        (msg "assistant" "m1" 2)
                        {:role "compact_marker" :content {:auto? false} :created-at 3}
                        (msg "user" "summary" 4)
                        (msg "assistant" "m4" 5)]]
      
          (testing "after=lastCompaction returns only post-compaction messages, newest-anchored"
            (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle :messages messages})
            (let [{:keys [parsed]} (get-chat {:after "lastCompaction"})
                  meta (:messagesMeta parsed)]
              (is (= ["summary" "m4"] (texts parsed)) "pre-compaction messages excluded")
              (is (nil? (:afterCursor meta)) "at the tail")
              (is (some? (:beforeCursor meta)) "can still page across the compaction boundary")
              (is (some? (:compactionCursor meta)))))
      
          (testing "after=lastCompaction honors limit"
            (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle :messages messages})
            (let [{:keys [parsed]} (get-chat {:after "lastCompaction" :limit "1"})]
              (is (= ["m4"] (texts parsed)))))
      
          (testing "before=lastCompaction returns the summarized-away history"
            (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :title "T" :status :idle :messages messages})
            (let [{:keys [parsed]} (get-chat {:before "lastCompaction"})
                  meta (:messagesMeta parsed)]
              (is (= ["m0" "m1"] (texts parsed)))
              (is (nil? (:beforeCursor meta)))
              (is (some? (:afterCursor meta)))))
      
          (testing "after=lastCompaction with no compaction marker falls back to full window"
            (swap! (h/db*) assoc-in [:chats "c1"]
                   {:id "c1" :title "T" :status :idle
                    :messages [(msg "user" "a" 1) (msg "assistant" "b" 2)]})
            (let [{:keys [parsed]} (get-chat {:after "lastCompaction"})]
              (is (= ["a" "b"] (texts parsed)))
              (is (nil? (get-in parsed [:messagesMeta :compactionCursor])))))))
      
      (deftest handle-stop-test
  (testing "returns 404 for missing chat"
    (let [response (m.remote.handlers/handle-stop (components) nil "nonexistent")]
      (is (= 404 (:status response)))))

  (testing "returns 409 for non-running chat"
    (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :status :idle})
    (let [response (m.remote.handlers/handle-stop (components) nil "c1")]
      (is (= 409 (:status response))))))

(deftest handle-rollback-test
  (let [request (fn [body]
                  {:body (java.io.ByteArrayInputStream.
                          (.getBytes ^String (json/generate-string body) "UTF-8"))})
        seed! #(swap! (h/db*) assoc-in [:chats "c1"]
                      {:id "c1"
                       :status :idle
                       :messages [{:role "user" :content [{:type :text :text "hi"}] :content-id "u1"}
                                  {:role "assistant" :content [{:type :text :text "hello"}]}]})
        error-code #(get-in (json/parse-string (:body %) true) [:error :code])]
    (testing "returns 404 for missing chat"
      (let [response (m.remote.handlers/handle-rollback (components) (request {:contentId "u1"}) "nonexistent")]
        (is (= 404 (:status response)))
        (is (= "chat_not_found" (error-code response)))))

    (testing "returns 400 without touching history for a null contentId"
      (seed!)
      (let [response (m.remote.handlers/handle-rollback (components) (request {:contentId nil}) "c1")]
        (is (= 400 (:status response)))
        (is (= "invalid_request" (error-code response)))
        (is (= 2 (count (get-in (h/db) [:chats "c1" :messages]))))))

    (testing "returns 404 without touching history for an unknown contentId"
      (seed!)
      (let [response (m.remote.handlers/handle-rollback (components) (request {:contentId "missing"}) "c1")]
        (is (= 404 (:status response)))
        (is (= "content_not_found" (error-code response)))
        (is (= 2 (count (get-in (h/db) [:chats "c1" :messages]))))))

    (testing "returns 204 and rolls back to a known contentId"
      (seed!)
      (let [response (m.remote.handlers/handle-rollback (components) (request {:contentId "u1"}) "c1")]
        (is (= 204 (:status response)))
        (is (= [] (get-in (h/db) [:chats "c1" :messages])))))))

(deftest handle-prompt-test
  (testing "returns 400 for missing message"
    (let [request {:body (java.io.ByteArrayInputStream. (.getBytes "{}" "UTF-8"))}
          response (m.remote.handlers/handle-prompt (components) request "c1")]
      (is (= 400 (:status response))))))

(deftest handle-change-agent-test
  (let [request (fn [body]
                  {:body (java.io.ByteArrayInputStream.
                          (.getBytes ^String (json/generate-string body) "UTF-8"))})
        ;; config/all may pick up a local global config (e.g. a defaultModel
        ;; adding model updates), so only look at agent updates.
        select-agent-updates (fn []
                               (filterv #(contains? (:chat %) :select-agent)
                                        (:config-updated (h/messages))))]
    (testing "tells the editor the chat's new agent so its next prompt doesn't revert it"
      (swap! (h/db*) assoc :chats {"c1" {:id "c1" :agent "code"}})
      (let [response (m.remote.handlers/handle-change-agent (components) (request {:agent "plan"}) "c1")]
        (is (= 204 (:status response)))
        (is (= "plan" (get-in (h/db) [:chats "c1" :agent])))
        (is (= [{:chat-id "c1" :chat {:select-agent "plan"}}]
               (select-agent-updates)))))

    (testing "pushes the agent the server persisted when the requested one is unknown"
      (h/reset-components!)
      (swap! (h/db*) assoc :chats {"c1" {:id "c1" :agent "plan"}})
      (m.remote.handlers/handle-change-agent (components) (request {:agent "nonexistent"}) "c1")
      (is (= "code" (get-in (h/db) [:chats "c1" :agent])))
      (is (= [{:chat-id "c1" :chat {:select-agent "code"}}]
             (select-agent-updates))))

    (testing "does not notify for a missing chat"
      (h/reset-components!)
      (let [response (m.remote.handlers/handle-change-agent (components) (request {:agent "plan"}) "ghost")]
        (is (= 404 (:status response)))
        (is (empty? (select-agent-updates)))))))

(deftest handle-mcp-actions-test
  (let [error-code #(get-in (json/parse-string (:body %) true) [:error :code])]
    (testing "an MCP server action runs eca/mcp's method, as an editor's does"
      (let [stopped* (atom [])]
        (with-redefs [m.mcp/stop-server! (fn [server-name & _] (swap! stopped* conj server-name))]
          (is (= 204 (:status (m.remote.handlers/handle-mcp-stop (components) nil "github"))))
          (is (= ["github"] @stopped*)))))
    (testing "with eca/mcp off, its methods are gone for web clients too"
      (reset! config/initialization-config* {:pureConfig true :modules {:eca/mcp {:enabled false}}})
      (config/clear-cache!)
      (let [response (m.remote.handlers/handle-mcp-stop (components) nil "github")]
        (is (= 404 (:status response)))
        (is (= "method_not_found" (error-code response))))
      (let [request {:body (java.io.ByteArrayInputStream. (.getBytes "{\"name\":\"github\"}" "UTF-8"))}]
        (is (= "method_not_found" (error-code (m.remote.handlers/handle-mcp-add (components) request))))))))

(deftest handle-session-test
  (testing "returns session info"
    (let [response (m.remote.handlers/handle-session (components) nil)
          body (json/parse-string (:body response) true)]
      (is (= 200 (:status response)))
      (is (string? (:version body)))
      (is (= "1.0" (:protocolVersion body)))))

  (testing "chat entries include pendingApprovalCount"
    (swap! (h/db*) assoc
           :chats {"c1" {:id "c1" :title "Has pending" :status :running
                         :tool-calls {"tc-1" {:status :waiting-approval}
                                      "tc-2" {:status :executing}}}}
           :editor-open-chats #{"c1"})
    (let [response (m.remote.handlers/handle-session (components) nil)
          body (json/parse-string (:body response) true)
          chat (first (:chats body))]
      (is (= "c1" (:id chat)))
      (is (= 1 (:pendingApprovalCount chat)))))

  (testing "transcription providers: none before config/updated told any"
    (is (= {:providers []}
           (:transcription (json/parse-string (:body (m.remote.handlers/handle-session (components) nil)) true)))))

  (testing "transcription providers: the ones config/updated last told, for web clients connecting later"
    (swap! (h/db*) assoc-in [:last-config-notified :chat :transcription] {:providers ["anthropic" "openai"]})
    (is (= {:providers ["anthropic" "openai"]}
           (:transcription (json/parse-string (:body (m.remote.handlers/handle-session (components) nil)) true))))))

(deftest handle-answer-question-test
  (let [inner (h/messenger)
        ;; Editor doesn't answer; isolates the SSE path (inner is also asked).
        _ (reset! (:ask-question-response* inner) :block)
        sse-connections* (m.remote.sse/create-connections)
        broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)
        os (java.io.ByteArrayOutputStream.)
        _client (m.remote.sse/add-client! sse-connections* os)
        request-with-body (fn [body]
                            {:body (java.io.ByteArrayInputStream.
                                    (.getBytes ^String (json/generate-string body) "UTF-8"))})]

    (testing "returns 400 when requestId is missing"
      (let [response (m.remote.handlers/handle-answer-question
                      {:messenger broadcast-messenger}
                      (request-with-body {:answer "x"}))
            body (json/parse-string (:body response) true)]
        (is (= 400 (:status response)))
        (is (= "invalid_request" (get-in body [:error :code])))))

    (testing "returns 404 when requestId is unknown"
      (let [response (m.remote.handlers/handle-answer-question
                      {:messenger broadcast-messenger}
                      (request-with-body {:requestId "nonexistent" :answer "x"}))
            body (json/parse-string (:body response) true)]
        (is (= 404 (:status response)))
        (is (= "question_not_found" (get-in body [:error :code])))))

    (testing "returns 204 and resolves the pending promise on a successful answer"
      (let [p (messenger/ask-question broadcast-messenger {:chat-id "c1" :question "Q?"})]
        (Thread/sleep 100)
        (let [pending @(:pending-questions* broadcast-messenger)
              [request-id _] (first pending)
              response (m.remote.handlers/handle-answer-question
                        {:messenger broadcast-messenger}
                        (request-with-body {:requestId request-id :answer "ok" :cancelled false}))]
          (is (= 204 (:status response)))
          (is (realized? p))
          (is (= {:answer "ok" :cancelled false} @p)))))

    (m.remote.sse/close-all! sse-connections*)))

(defn- json-request [body]
  {:body (java.io.ByteArrayInputStream. (.getBytes ^String (json/generate-string body) "UTF-8"))})

(defn- seed-chat! []
  (swap! (h/db*) assoc-in [:chats "c1"]
         {:id "c1"
          :status :idle
          :messages [{:role "user" :content [{:type :text :text "hi"}] :content-id "u1"}
                     {:role "assistant" :content [{:type :text :text "hello"}]}]}))

(deftest handle-approve-test
  (let [approved* (atom [])]
    (with-redefs [f.chat/tool-call-approve (fn [params & _] (swap! approved* conj params))]
      (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :status :running
                                             :tool-calls {"tc1" {:status :waiting-approval}}})
      (testing "approves the tool call"
        (is (= 204 (:status (m.remote.handlers/handle-approve (components) nil "c1" "tc1"))))
        (is (= [{:chat-id "c1" :tool-call-id "tc1"}] @approved*)))
      (testing "remembers the approval for the session when asked, as editors' \"Accept and remember\""
        (reset! approved* [])
        (is (= 204 (:status (m.remote.handlers/handle-approve (components) (json-request {:save "session"}) "c1" "tc1"))))
        (is (= [{:chat-id "c1" :tool-call-id "tc1" :save "session"}] @approved*)))
      (testing "404 for an unknown tool call"
        (is (= 404 (:status (m.remote.handlers/handle-approve (components) nil "c1" "nope"))))))))

(deftest handle-steer-test
  (testing "404 for a missing chat"
    (is (= 404 (:status (m.remote.handlers/handle-steer (components) (json-request {:message "x"}) "ghost")))))
  (testing "400 without a message"
    (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :status :running})
    (is (= 400 (:status (m.remote.handlers/handle-steer (components) (json-request {}) "c1")))))
  (testing "queues the message for the running prompt's next turn, as chat/promptSteer"
    (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1" :status :running})
    (is (= 204 (:status (m.remote.handlers/handle-steer (components) (json-request {:message "check the tests too"}) "c1"))))
    (is (= "check the tests too" (get-in (h/db) [:chats "c1" :steer-message]))))
  (testing "drops the message the prompt hasn't taken yet, as chat/promptSteerRemove"
    (is (= 204 (:status (m.remote.handlers/handle-remove-steer (components) nil "c1"))))
    (is (nil? (get-in (h/db) [:chats "c1" :steer-message])))
    (is (= 404 (:status (m.remote.handlers/handle-remove-steer (components) nil "ghost"))))))

(deftest handle-flags-test
  (let [flags #(filterv (fn [m] (= "flag" (:role m))) (get-in (h/db) [:chats "c1" :messages]))]
    (testing "404 for a missing chat"
      (is (= 404 (:status (m.remote.handlers/handle-add-flag (components) (json-request {:contentId "u1" :text "f"}) "ghost"))))
      (is (= 404 (:status (m.remote.handlers/handle-remove-flag (components) nil "ghost" "f1")))))
    (testing "400 without contentId or text"
      (seed-chat!)
      (is (= 400 (:status (m.remote.handlers/handle-add-flag (components) (json-request {:text "f"}) "c1"))))
      (is (= 400 (:status (m.remote.handlers/handle-add-flag (components) (json-request {:contentId "u1"}) "c1")))))
    (testing "adds a flag after the message, as chat/addFlag"
      (seed-chat!)
      (is (= 204 (:status (m.remote.handlers/handle-add-flag (components) (json-request {:contentId "u1" :text "checkpoint"}) "c1"))))
      (is (= ["user" "flag" "assistant"] (mapv :role (get-in (h/db) [:chats "c1" :messages]))))
      (is (= [{:text "checkpoint"}] (mapv :content (flags)))))
    (testing "removes it, as chat/removeFlag"
      (let [flag-id (:content-id (first (flags)))]
        (is (= 204 (:status (m.remote.handlers/handle-remove-flag (components) nil "c1" flag-id))))
        (is (= [] (flags)))))))

(deftest handle-fork-test
  (let [error-code #(get-in (json/parse-string (:body %) true) [:error :code])]
    (testing "404 for a missing chat"
      (is (= 404 (:status (m.remote.handlers/handle-fork (components) (json-request {:contentId "u1"}) "ghost")))))
    (testing "400 without contentId"
      (seed-chat!)
      (is (= 400 (:status (m.remote.handlers/handle-fork (components) (json-request {}) "c1")))))
    (testing "404 when no message has the contentId"
      (seed-chat!)
      (is (= "content_not_found" (error-code (m.remote.handlers/handle-fork (components) (json-request {:contentId "nope"}) "c1")))))
    (testing "a new chat with the messages up to the given one, as chat/fork"
      (seed-chat!)
      (let [response (m.remote.handlers/handle-fork (components) (json-request {:contentId "u1"}) "c1")
            new-id (:chatId (json/parse-string (:body response) true))]
        (is (= 200 (:status response)))
        (is (not= "c1" new-id))
        (is (= ["hi"] (mapv #(get-in % [:content 0 :text]) (get-in (h/db) [:chats new-id :messages]))))))))

(deftest handle-transcribe-test
  (let [body #(json/parse-string (:body %) true)]
    (testing "the recording's text, as audio/transcribe answers editors, with the params it takes"
      (let [params* (atom nil)]
        (with-redefs [m.transcription/transcribe (fn [_ctx params]
                                                   (reset! params* params)
                                                   {:text "hello" :provider "openai" :model "openai/whisper-1"})]
          (let [response (m.remote.handlers/handle-transcribe
                          (components)
                          (json-request {:chatId "c1" :model "openai/gpt-5" :audio "UklGRg==" :mimeType "audio/wav" :language "en"}))]
            (is (= 200 (:status response)))
            (is (match? {:text "hello" :provider "openai" :model "openai/whisper-1"} (body response)))
            (is (= {:chat-id "c1" :model "openai/gpt-5" :audio "UklGRg==" :mime-type "audio/wav" :language "en"}
                   @params*))))))
    (testing "422 with the message users see when it can't transcribe"
      (let [response (m.remote.handlers/handle-transcribe (components) (json-request {:audio "" :mimeType "audio/wav"}))]
        (is (= 422 (:status response)))
        (is (match? {:error {:code "transcription_failed" :message "There's no audio to transcribe."}}
                    (body response)))))
    (testing "400 when the body isn't a JSON object"
      (is (= 400 (:status (m.remote.handlers/handle-transcribe (components) {:body (java.io.ByteArrayInputStream. (.getBytes "nope" "UTF-8"))}))))))
  (testing "with eca/transcription off, audio/transcribe is gone for web clients too"
    (reset! config/initialization-config* {:pureConfig true :modules {:eca/transcription {:enabled false}}})
    (config/clear-cache!)
    (let [response (m.remote.handlers/handle-transcribe (components) (json-request {:audio "UklGRg==" :mimeType "audio/wav"}))]
      (is (= 404 (:status response)))
      (is (= "method_not_found" (get-in (json/parse-string (:body response) true) [:error :code]))))))

(deftest handle-jobs-test
  (let [body #(json/parse-string (:body %) true)]
    (testing "lists the background jobs, as jobs/list"
      (let [response (m.remote.handlers/handle-jobs-list (components) nil)]
        (is (= 200 (:status response)))
        (is (vector? (:jobs (body response))))))
    (testing "an unknown job has no output and can't be killed"
      (is (= {:lines [] :status nil :exitCode nil}
             (body (m.remote.handlers/handle-job-output (components) nil "job-404"))))
      (is (= {:killed false} (body (m.remote.handlers/handle-job-kill (components) nil "job-404")))))
    (testing "with eca/shell off, its methods are gone for web clients too"
      (reset! config/initialization-config* {:pureConfig true :modules {:eca/shell {:enabled false}}})
      (config/clear-cache!)
      (let [response (m.remote.handlers/handle-jobs-list (components) nil)]
        (is (= 404 (:status response)))
        (is (= "method_not_found" (get-in (body response) [:error :code])))))))

(defn- b64url [^bytes bs]
  (.encodeToString (.withoutPadding (java.util.Base64/getUrlEncoder)) bs))

(defn- push-subscription [endpoint]
  {:endpoint endpoint
   :keys {:p256dh (b64url (m.remote.push/public-key->bytes (.getPublic (m.remote.push/gen-p256-keypair))))
          :auth (b64url (byte-array 16))}})

(deftest handle-push-test
  (let [dir (str (java.nio.file.Files/createTempDirectory "eca-push-test" (make-array java.nio.file.attribute.FileAttribute 0)))
        body #(json/parse-string (:body %) true)
        subscribe #(m.remote.handlers/handle-push-subscribe (components) (json-request %))]
    (with-redefs [cache/global-dir (constantly dir)]
      (testing "the VAPID public key"
        (let [response (m.remote.handlers/handle-push-vapid-public-key (components) nil)]
          (is (= 200 (:status response)))
          (is (= (:public-key (m.remote.push-store/vapid-keys!)) (:publicKey (body response))))))
      (testing "the config's default kinds"
        (is (= {:kinds m.remote.push-store/default-kinds}
               (body (m.remote.handlers/handle-push-config (components) nil))))
        (with-redefs [config/all (constantly {:remote {:enabled true :push {:kinds ["question"]}}})]
          (is (= {:kinds ["question"]} (body (m.remote.handlers/handle-push-config (components) nil)))))
        (testing "a mistyped remote.push.kinds falls back to the default kinds"
          (with-redefs [config/all (constantly {:remote {:enabled true :push {:kinds "question"}}})]
            (is (= {:kinds m.remote.push-store/default-kinds}
                   (body (m.remote.handlers/handle-push-config (components) nil)))))
          (with-redefs [config/all (constantly {:remote {:enabled true :push {:kinds [1]}}})]
            (is (= {:kinds m.remote.push-store/default-kinds}
                   (body (m.remote.handlers/handle-push-config (components) nil)))))))
      (testing "subscribe stores the subscription, seeding its prefs from the config"
        (let [sub (push-subscription "https://push.example/h")]
          (is (= 204 (:status (subscribe (assoc sub :unknown "dropped")))))
          (is (= [(assoc sub :transport :web-push :prefs {:kinds m.remote.push-store/default-kinds})]
                 (m.remote.push-store/subscriptions)))))
      (testing "prefs without kinds get the config's kinds"
        (with-redefs [config/all (constantly {:remote {:enabled true :push {:kinds ["question"]}}})]
          (subscribe (assoc (push-subscription "https://push.example/h") :prefs {})))
        (is (= [["question"]] (mapv #(get-in % [:prefs :kinds]) (m.remote.push-store/subscriptions)))))
      (testing "subscribe keeps the client's prefs"
        (subscribe (assoc (push-subscription "https://push.example/h") :prefs {:kinds ["approval"]}))
        (is (= [["approval"]] (mapv #(get-in % [:prefs :kinds]) (m.remote.push-store/subscriptions)))))
      (testing "subscribe rejects what a push service wouldn't accept"
        (let [sub (push-subscription "https://push.example/bad")]
          (is (= 400 (:status (subscribe {:endpoint "https://push.example/bad"}))))
          (is (= 400 (:status (subscribe (assoc sub :endpoint "http://push.example/bad")))) "not https")
          (is (= 400 (:status (subscribe (assoc sub :endpoint "https:///nohost")))))
          (is (= 400 (:status (subscribe (assoc sub :endpoint "not a url")))))
          (is (= 400 (:status (subscribe (assoc sub :endpoint 42)))))
          (is (= 400 (:status (subscribe (assoc-in sub [:keys :p256dh] "BFakeKey")))))
          (is (= 400 (:status (subscribe (assoc-in sub [:keys :auth] "c2hvcnQ")))) "auth isn't 16 bytes")
          (is (= 400 (:status (subscribe (assoc sub :transport "carrier-pigeon")))))
          (is (= 400 (:status (subscribe (assoc sub :prefs {:kinds "approval"})))))
          (is (= 400 (:status (subscribe (assoc sub :prefs {:kinds [1 2]})))))
          (is (= 400 (:status (m.remote.handlers/handle-push-subscribe (components) {:body "not json"}))))
          (is (= ["https://push.example/h"] (mapv :endpoint (m.remote.push-store/subscriptions))))))
      (testing "unsubscribe removes it, and needs the endpoint"
        (is (= 204 (:status (m.remote.handlers/handle-push-unsubscribe (components) (json-request {:endpoint "https://push.example/h"})))))
        (is (= [] (m.remote.push-store/subscriptions)))
        (is (= 400 (:status (m.remote.handlers/handle-push-unsubscribe (components) (json-request {})))))))))
