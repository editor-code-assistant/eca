(ns eca.modules.tools.shell-test
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.test :refer [are deftest is testing]]
   [eca.modules.tools.shell :as m.shell]
   [eca.shared :as shared]
   [eca.shell :as shell]
   [eca.test-helper :as h]
   [matcher-combinators.test :refer [match?]]))

(def ^:private call-state-fn (constantly {:status :executing}))
(def ^:private state-transition-fn (constantly nil))

(deftest background-command-is-not-a-tool-resource-test
  (testing "a background job is never a tool-call resource, so stopping the chat neither waits for it nor kills it"
    (let [events* (atom [])
          ;; An existing dir: on Windows a temp dir that the job still uses cannot be deleted.
          dir (System/getProperty "user.dir")
          result ((get-in m.shell/definitions ["shell_command" :handler])
                  {"command" "echo started" "background" "test job"}
                  {:db {:workspace-folders [{:uri (shared/filename->uri dir) :name "project"}]}
                   :db* (atom {})
                   :chat-id "chat"
                   :messenger (h/messenger)
                   :call-state-fn call-state-fn
                   :state-transition-fn (fn [event & _] (swap! events* conj event))})]
      (is (match? {:contents [{:text #"Background job \S+ started"}]} result))
      (is (empty? @events*)))))

(deftest shell-command-test
  (testing "non-existent working_directory"
    (is (match?
         {:error true
          :contents [{:type :text
                      :text (format "working directory %s does not exist" (h/file-path "/baz"))}]}
         (with-redefs [fs/exists? (constantly false)]
           ((get-in m.shell/definitions ["shell_command" :handler])
            {"command" "ls -lh"
             "working_directory" (h/file-path "/baz")}
            {:db {:workspace-folders [{:uri (h/file-uri "file:///project/foo") :name "foo"}]}
             :call-state-fn call-state-fn
             :state-transition-fn state-transition-fn})))))
  (testing "command exited with non-zero exit code"
    (is (match?
         {:error true
          :contents [{:type :text
                      :text "Exit code: 1"}
                     {:type :text
                      :text "Stderr:\nSome error"}]}
         (with-redefs [fs/exists? (constantly true)
                       shell/start-shell-process! (constantly (future {:exit 1 :err "Some error"}))]
           ((get-in m.shell/definitions ["shell_command" :handler])
            {"command" "ls -lh"}
            {:db {:workspace-folders [{:uri (h/file-uri "file:///project/foo") :name "foo"}]}
             :call-state-fn call-state-fn
             :state-transition-fn state-transition-fn})))))
  (testing "command succeeds"
    (is (match?
         {:error false
          :contents [{:type :text
                      :text "Exit code: 0"}
                     {:type :text
                      :text "Stderr:\nOther text"}
                     {:type :text
                      :text "Stdout:\nSome text"}]}
         (with-redefs [fs/exists? (constantly true)
                       shell/start-shell-process! (constantly (future {:exit 0 :out "Some text" :err "Other text"}))]
           ((get-in m.shell/definitions ["shell_command" :handler])
            {"command" "ls -lh"}
            {:db {:workspace-folders [{:uri (h/file-uri "file:///project/foo") :name "foo"}]}
             :call-state-fn call-state-fn
             :state-transition-fn state-transition-fn})))))
  (testing "command succeeds with different working directory"
    (is (match?
         {:error false
          :contents [{:type :text
                      :text "Exit code: 0"}
                     {:type :text
                      :text "Stdout:\nSome text"}]}
         (with-redefs [fs/exists? (constantly true)
                       shell/start-shell-process! (constantly (future {:exit 0 :out "Some text"}))]
           ((get-in m.shell/definitions ["shell_command" :handler])
            {"command" "ls -lh"
             "working_directory" (h/file-path "/project/foo/src")}
            {:db {:workspace-folders [{:uri (h/file-uri "file:///project/foo") :name "foo"}]}
             :call-state-fn call-state-fn
             :state-transition-fn state-transition-fn})))))
  (testing "command exceeds timeout"
    (is (match?
         {:error true
          :contents [{:type :text
                      :text "Command timed out after 50 ms"}]}
         (with-redefs [fs/exists? (constantly true)
                       shell/start-shell-process! (constantly (promise))]
           ((get-in m.shell/definitions ["shell_command" :handler])
            {"command" "ls -lh"
             "timeout" 50}
            {:db {:workspace-folders [{:uri (h/file-uri "file:///project/foo") :name "foo"}]}
             :call-state-fn call-state-fn
             :state-transition-fn state-transition-fn}))))))

(deftest foreground-shell-large-output-test
  (testing "capture both outputs beyond the pipe buffer, including stderr on Windows"
    (let [script (if h/windows?
                   "[Console]::Out.Write('0' * 131072); [Console]::Error.Write('0' * 262144)"
                   "printf '%0131072d' 0; printf '%0262144d' 0 >&2")
          proc (shell/start-shell-process! {:cwd (System/getProperty "user.dir") :script script})
          {:keys [exit out err]} (deref proc 10000 nil)]
      (is (= 0 exit))
      (is (= 131072 (count out)))
      (is (= 262144 (count err))))))

(when-not h/windows?
  (deftest foreground-shell-process-test
    (let [handler (get-in m.shell/definitions ["shell_command" :handler])
          run-command (fn [command timeout started]
                        (let [state* (atom {:status :executing})]
                          (handler {"command" command "timeout" timeout "working_directory" (System/getProperty "user.dir")}
                                   {:call-state-fn #(deref state*)
                                    :state-transition-fn (fn [event {:keys [resources]}]
                                                           (case event
                                                             :resources-created (do (swap! state* assoc :resources resources)
                                                                                    (deliver started (:process resources)))
                                                             :resources-destroyed (swap! state* dissoc :resources)))})))]
      (testing "an exited shell returns its output without waiting for a child holding both pipes"
        ;; Give the readers time to start before the shell exits. The child outlives the timeout.
        (is (match? {:error true
                     :contents [{:text "Exit code: 7"}
                                {:text "Stderr:\nwarning"}
                                {:text "Stdout:\nready"}]}
                    (run-command "(sleep 3; echo late) & sleep 0.1; echo ready; echo warning >&2; exit 7" 1500 (promise)))))
      (testing "timeout stops a running command even if it closed its outputs"
        (let [started (promise)]
          (is (match? {:error true :contents [{:text "Command timed out after 100 ms"}]}
                      (run-command "exec sleep 5 >/dev/null 2>&1" 100 started)))
          (is (some? (some-> (deref started 1000 nil) (deref 1500 nil) :exit)))))
      (testing "timeout releases both readers even if the command ignores termination"
        (let [started (promise)]
          (run-command "trap '' TERM; exec sleep 3 >/dev/null 2>&1" 100 started)
          (let [proc (deref started 1000 nil)]
            (is (= "" (deref (:out proc) 500 nil)))
            (is (= "" (deref (:err proc) 500 nil))))))
      (testing "Stop interrupts the wait and releases the process and both readers"
        (let [started (promise)
              call (future (run-command "exec sleep 5" 10000 started))
              proc (deref started 3000 nil)]
          (is (future-cancel call))
          (is (some? (some-> proc (deref 1500 nil) :exit))))))))

(deftest shell-env-injection-test
  (let [spawn p/process
        command-env (fn [chat-id]
                      (let [env* (atom nil)]
                        (with-redefs [p/process (fn [opts]
                                                  (reset! env* (:extra-env opts))
                                                  (spawn opts))]
                          (is (match? {:error false}
                                      ((get-in m.shell/definitions ["shell_command" :handler])
                                       {"command" "echo ok" "working_directory" (System/getProperty "user.dir")}
                                       {:chat-id chat-id
                                        :call-state-fn call-state-fn
                                        :state-transition-fn state-transition-fn}))))
                        @env*))]
    (testing "spawned process env marks ECA-spawned commands with chat id"
      (is (match? {"ECA_AGENT" "1" "ECA_CHAT_ID" "chat-123"} (command-env "chat-123"))))
    (testing "ECA_CHAT_ID is omitted when there is no chat id"
      (let [env (command-env nil)]
        (is (= "1" (get env "ECA_AGENT")))
        (is (not (contains? env "ECA_CHAT_ID")))))))

(deftest shell-stores-process-test
  (testing "Shell command stores the process as a resource in the tool call state"
    (let [call-state (atom nil)
          proc (atom nil)
          state-transition-fn (fn [event event-data]
                                (when-not (= :resources-destroyed event)
                                  (reset! call-state event-data)))]
      (is (match?
           {:error false
            :contents [{:type :text
                        :text "Exit code: 0"}
                       {:type :text
                        :text "Stdout:\nalso ok"}]}
           (with-redefs [fs/exists? (constantly true)
                         shell/start-shell-process! (constantly (reset! proc (future {:exit 0 :out "also ok"})))]
             ((get-in m.shell/definitions ["shell_command" :handler])
              {"command" "ls -lh"}
              {:db {:workspace-folders [{:uri (h/file-uri "file:///project/foo") :name "foo"}]}
               :call-state-fn call-state-fn
               :state-transition-fn state-transition-fn})))
          "Expected the shell command to return the expected values")
      (is (= {:resources {:process @proc}}
             @call-state)
          "Expected the resource in the call state to match the process"))))

(deftest shell-require-approval-fn-test
  (let [approval-fn (get-in m.shell/definitions ["shell_command" :require-approval-fn])
        db {:workspace-folders [{:uri (h/file-uri "file:///project/foo") :name "foo"}]}]
    (testing "returns nil when working_directory is not provided"
      (is (nil? (approval-fn nil {:db db})))
      (is (nil? (approval-fn {} {:db db}))))
    (testing "returns nil when working_directory equals a workspace root"
      (is (nil? (approval-fn {"working_directory" (h/file-path "/project/foo")} {:db db}))))
    (testing "returns nil when working_directory is a subdirectory of a workspace root"
      (is (nil? (approval-fn {"working_directory" (h/file-path "/project/foo/src")} {:db db}))))
    (testing "returns true when working_directory is outside any workspace root"
      (is (true? (approval-fn {"working_directory" (h/file-path "/other/place")} {:db db}))))))

(deftest plan-mode-restrictions-test
  (testing "safe commands allowed in plan mode"
    (are [command] (match?
                    {:error false
                     :contents [{:type :text
                                 :text "Exit code: 0"}
                                {:type :text
                                 :text "Stdout:\nSome output"}]}
                    (with-redefs [fs/exists? (constantly true)
                                  shell/start-shell-process! (constantly (future {:exit 0 :out "Some output"}))]
                      ((get-in m.shell/definitions ["shell_command" :handler])
                       {"command" command}
                       {:db {:workspace-folders [{:uri (h/file-uri "file:///project/foo") :name "foo"}]}
                        :agent "plan"
                        :call-state-fn call-state-fn
                        :state-transition-fn state-transition-fn})))
      "git status"
      "ls -la"
      "find . -name '*.clj'"
      "grep 'test' file.txt"
      "cat file.txt"
      "head -10 file.txt"
      "pwd"
      "date"
      "env")))

(deftest shell-command-summary-test
  (let [summary-fn (get-in m.shell/definitions ["shell_command" :summary-fn])
        config {:toolCall {:shellCommand {:summaryMaxLength 80}}}
        db {:workspace-folders [{:uri (h/file-uri "file:///project/foo") :name "foo"}]}]
    (testing "strips cd prefix when path matches a workspace root"
      (is (= "$ clojure -M:test"
             (summary-fn {:args {"command" (str "cd " (h/file-path "/project/foo") " && clojure -M:test")}
                          :config config
                          :db db}))))
    (testing "strips cd prefix with semicolon separator"
      (is (= "$ clojure -M:test"
             (summary-fn {:args {"command" (str "cd " (h/file-path "/project/foo") " ; clojure -M:test")}
                          :config config
                          :db db}))))
    (testing "does not strip cd prefix when path is not a workspace root"
      (is (= (format "$ cd %s && clojure -M:test" (h/file-path "/other/dir"))
             (summary-fn {:args {"command" (str "cd " (h/file-path "/other/dir") " && clojure -M:test")}
                          :config config
                          :db db}))))
    (testing "handles command without cd prefix"
      (is (= "$ ls -la"
             (summary-fn {:args {"command" "ls -la"}
                          :config config
                          :db db}))))
    (testing "handles no command argument"
      (is (= "Preparing shell command"
             (summary-fn {:args {}
                          :config config
                          :db db}))))
    (testing "truncates long commands"
      (is (= "$ aaaaaaaaaa..."
             (summary-fn {:args {"command" "aaaaaaaaaaaaaaaaaaa"}
                          :config {:toolCall {:shellCommand {:summaryMaxLength 10}}}
                          :db db}))))
    (testing "handles nil db gracefully"
      (is (= (format "$ cd %s && clojure -M:test" (h/file-path "/project/foo"))
             (summary-fn {:args {"command" (str "cd " (h/file-path "/project/foo") " && clojure -M:test")}
                          :config config
                          :db nil}))))
    (testing "trims newlines in command"
      (is (= "$ echo hello && echo world"
             (summary-fn {:args {"command" "echo hello\n&& echo world"}
                          :config config
                          :db db}))))
    (testing "trims leading and trailing whitespace"
      (is (= "$ echo hello"
             (summary-fn {:args {"command" "\n echo hello \n"}
                          :config config
                          :db db}))))))

(deftest shell-command-details-test
  (let [db {:chats {"c1" {:id "c1"
                          :remembered-approvals {"eca__shell_command" {:remembered-command-keys #{"git status"}}}}
                    "c1-sub" {:id "c1-sub" :parent-chat-id "c1"}
                    "c2" {:id "c2"}}}]
    (testing "marks remembered and not remembered commands"
      (is (= {:type :shellCommand
              :commands [{:command "git" :args ["status"] :approvalKey "git status" :remembered true}
                         {:command "rg" :args ["foo"] :approvalKey "rg" :remembered false}]}
             (m.shell/shell-command-details "eca__shell_command" "git status && rg foo" db "c1"))))
    (testing "remembered set is per tool name"
      (is (= [{:command "git" :args ["status"] :approvalKey "git status" :remembered false}]
             (:commands (m.shell/shell-command-details "eca__git" "git status" db "c1")))))
    (testing "remembered set is per chat session, shared with its subagents"
      (is (= [{:command "git" :args ["status"] :approvalKey "git status" :remembered true}]
             (:commands (m.shell/shell-command-details "eca__shell_command" "git status" db "c1-sub"))))
      (is (= [{:command "git" :args ["status"] :approvalKey "git status" :remembered false}]
             (:commands (m.shell/shell-command-details "eca__shell_command" "git status" db "c2")))))
    (testing "commands without approval key have no remembered flag"
      (is (= {:type :shellCommand
              :commands [{:command "sudo" :args ["ls"]}]}
             (m.shell/shell-command-details "eca__shell_command" "sudo ls" db "c1"))))
    (testing "unparseable command returns nil"
      (is (nil? (m.shell/shell-command-details "eca__shell_command" "echo $(x)" db "c1"))))))
