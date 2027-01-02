(ns eca.modules.rules.path-rules-test
  "Path-scoped rules in whole chats: the real file tools on real files, with a
   scripted LLM."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [eca.config :as config]
   [eca.features.chat :as f.chat]
   [eca.features.chat.ops :as f.chat.ops]
   [eca.llm-api :as llm-api]
   [eca.modules.hooks :as m.hooks]
   [eca.shared :as shared]
   [eca.test-helper :as h]))

(def ^:private workspace* (atom nil))

(defn- path [file] (str (fs/path @workspace* file)))

(defn- file! [file text]
  (fs/create-dirs (fs/parent (path file)))
  (spit (path file) text))

(defn- rule!
  "A rule file with `BODY-<file name>` as its text."
  ([file frontmatter] (rule! file frontmatter (str "BODY-" (fs/file-name file))))
  ([file frontmatter text] (file! file (str "---\n" frontmatter "\n---\n\n" text "\n"))))

(use-fixtures :each
  (fn [f]
    (fs/with-temp-dir [dir {:prefix "eca-path-rules"}]
      (h/reset-components!)
      (reset! workspace* (str (fs/path (shared/normalize-path dir) "project")))
      (file! "src/a.clj" "(ns a)")
      (file! "src/b.clj" "(ns b)")
      (file! "notes.txt" "notes")
      (swap! (h/db*) assoc
             :workspace-folders [{:uri (shared/filename->uri @workspace*)}]
             :models {"openai/gpt-5.2" {:tools true}})
      ;; the user's own global rules stay out
      (with-redefs [config/get-env #(when (= "XDG_CONFIG_HOME" %) (path "../config"))]
        (f))
      (h/reset-components!))))

;; --- The scripted LLM

(defn- call [tool args]
  {:id (str (random-uuid)) :full-name (str "eca__" tool) :arguments args})

(defn- read-call [file]
  (call "read_file" {"path" (path file)}))

(defn- write-call [file]
  (call "write_file" {"path" (path file) "content" "new"}))

(defn- llm
  "Answers a prompt with each of `responses`, a list of tool calls, then with a
   text. Modules see every request, as with a real provider."
  [responses]
  (fn [{:keys [on-before-request on-first-response-received on-prepare-tool-call on-tools-called on-message-received]
        :as request}]
    (on-before-request (select-keys request [:past-messages :user-messages :instructions :tools]))
    (on-first-response-received)
    (when (every? (fn [calls]
                    (doseq [{:keys [id full-name arguments]} calls]
                      (on-prepare-tool-call {:id id :full-name full-name :arguments-text (json/generate-string arguments)}))
                    (when-let [next-request (on-tools-called calls)]
                      (#'llm-api/tool-loop-request next-request on-before-request nil)))
                  responses)
      (on-message-received {:type :text :text "done"})
      (on-message-received {:type :finish}))))

(defn- history [chat-id]
  (get-in (h/db) [:chats chat-id :messages]))

(defn- rules-of
  "The rule texts a call's output has for the model."
  [chat-id {:keys [id]}]
  (->> (history chat-id)
       (filter #(and (= "tool_call_output" (:role %)) (= id (get-in % [:content :id]))))
       (mapcat #(get-in % [:content :output :contents]))
       (mapcat #(re-seq #"BODY-[\w.]+" (str (:text %))))))

(defn- chat!
  "Prompts chat `chat-id`, or a new one, the LLM answering with `responses`.
   Returns the chat's id and the rules each call brought, by response."
  ([responses] (chat! nil responses))
  ([chat-id responses]
   (h/config! (shared/deep-merge (#'config/initial-config)
                                 {:env "test"
                                  :customTools {"fmt" {:command "echo {{file_path}}"
                                                       :schema {:properties {"file_path" {:type "string"}}
                                                                :required ["file_path"]}}}}))
   (let [{:keys [chat-id]} (with-redefs [llm-api/sync-or-async-prompt! (llm responses)
                                         llm-api/sync-prompt! (constantly nil)
                                         config/await-plugins-resolved! (constantly true)]
                             (f.chat/prompt {:message "go" :chat-id chat-id :trust true}
                                            (h/db*) (h/messenger) (h/config) (h/metrics)))]
     {:chat-id chat-id
      :rules (mapv #(mapv (partial rules-of chat-id) %) responses)})))

(defn- rules [& responses]
  (:rules (chat! responses)))

(defn- shown-texts
  "The system texts the user sees."
  []
  (->> (:chat-content-received (h/messages))
       (filter #(and (= :system (:role %)) (= :text (get-in % [:content :type]))))
       (mapv #(get-in % [:content :text]))))

;; ---

(deftest first-call-test
  (rule! ".eca/rules/style.md" "paths: src/**.clj")
  (testing "the rule comes once, with the first matching file the model reads"
    (is (= [[[]] [["BODY-style.md"]] [[]] [[]]]
           (rules [(read-call "notes.txt")]
                  [(read-call "src/a.clj")]
                  [(read-call "src/b.clj")]
                  [(write-call "src/a.clj")])))
    (is (= ["Rule loaded: style.md"] (shown-texts))))
  (testing "or changes"
    (is (= [[["BODY-style.md"]] [[]]]
           (rules [(write-call "src/new.clj")]
                  [(read-call "src/new.clj")])))
    (is (= "new" (slurp (path "src/new.clj")))))
  (testing "or names for any other tool, e.g. an MCP server's"
    (is (= [[["BODY-style.md"]] [[]]]
           (rules [(call "fmt" {"file_text" "not a path \u0000" "file_path" "src/a.clj"})]
                  [(read-call "src/a.clj")]))))
  (testing "parallel calls bring it once"
    (is (= ["BODY-style.md"]
           (flatten (rules (repeatedly 8 #(read-call "src/a.clj"))))))))

(deftest shell-command-test
  (rule! ".eca/rules/style.md" "paths: src/**.clj")
  (testing "a shell command that names a matching file brings the rule"
    (is (= [[[]] [["BODY-style.md"]] [[]]]
           (rules [(call "shell_command" {"command" "ls src; grep -rl ns --include='*.clj' ."})]
                  [(call "shell_command" {"command" (str "sed -i 's/ns/NS/' '" (h/file-path "src/a.clj") "' && cat notes.txt")})]
                  [(read-call "src/b.clj")])))
    (is (= [[["BODY-style.md"]]]
           (rules [(call "shell_command" {"command" "cat a.clj" "working_directory" (path "src")})])))))

(deftest rule-gone-from-history-test
  (rule! ".eca/rules/style.md" "paths: src/**.clj")
  (let [seen-in-chat! (fn []
                        (let [{:keys [chat-id rules]} (chat! [[(read-call "src/a.clj")]])]
                          (is (= [[["BODY-style.md"]]] rules))
                          chat-id))
        rules-again (fn [chat-id] (ffirst (:rules (chat! chat-id [[(read-call "src/a.clj")]]))))]
    (testing "the next prompt of the chat still has the rule"
      (is (= [] (rules-again (seen-in-chat!)))))
    (testing "a rollback takes it away"
      (let [chat-id (seen-in-chat!)
            content-id (some #(when (= "user" (:role %)) (:content-id %)) (history chat-id))]
        (f.chat.ops/rollback-chat {:chat-id chat-id :content-id content-id} (h/db*) (h/messenger) (h/metrics))
        (is (= ["BODY-style.md"] (rules-again chat-id)))))
    (testing "/clear takes it away"
      (let [chat-id (seen-in-chat!)]
        (f.chat.ops/clear-chat {:chat-id chat-id :messages true} (h/db*) (h/messenger) (h/metrics))
        (is (= ["BODY-style.md"] (rules-again chat-id)))))
    (testing "a compaction takes it away"
      (let [chat-id (seen-in-chat!)]
        (swap! (h/db*) update-in [:chats chat-id :messages] conj
               {:role "compact_marker" :content {:auto? false}}
               {:role "user" :content [{:type :text :text "summary"}]})
        (is (= ["BODY-style.md"] (rules-again chat-id)))))))

(deftest hooks-test
  (rule! ".eca/rules/style.md" "paths: src/**.clj")
  (h/config! {:hooks {"hook" {:type "postToolCall" :actions [{:type "shell" :shell "true"}]}}})
  (doseq [[what output] {"stops the turn" {"continue" false}
                         "replaces the output" {"replacedOutput" "short"}}]
    (testing (str "the rule stays when a hook " what)
      (with-redefs [m.hooks/run-shell-cmd (constantly {:exit 0 :out (json/generate-string output)})]
        (is (= [[["BODY-style.md"]]] (rules [(read-call "src/a.clj")])))))))

(deftest rendered-rule-test
  (testing "a rule that renders to nothing doesn't come"
    (rule! ".eca/rules/style.md" "paths: src/**.clj" "{% if isSubagent %}BODY-subagent{% endif %}")
    (is (= [[[]]] (rules [(read-call "src/a.clj")])))
    (is (empty? (shown-texts))))
  (testing "the rule's template is rendered, also for a model that read the rule's own file"
    (rule! ".eca/rules/style.md" "paths: src/**.clj"
           "{% if toolEnabled_eca__read_file %}BODY-main{% endif %}{% if isSubagent %} BODY-subagent{% endif %}")
    (is (= [[["BODY-main" "BODY-subagent"]] [["BODY-main"]]]
           (rules [(read-call ".eca/rules/style.md")]
                  [(read-call "src/a.clj")])))))

;; On Windows fs/glob itself throws on such a link.
(when-not h/windows?
  (deftest unreadable-rule-test
    (testing "a rule file that can't be read doesn't turn off the other rules"
      (rule! ".eca/rules/style.md" "paths: src/**.clj")
      (fs/create-sym-link (path ".eca/rules/gone.md") (path "gone.md"))
      (is (= [[["BODY-style.md"]]] (rules [(read-call "src/a.clj")]))))))
