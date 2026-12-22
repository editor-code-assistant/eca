(ns llm-mock.openai
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [integration.helper :as h]
   [llm-mock.mocks :as llm.mocks]
   [org.httpkit.server :as hk]))

(defonce ^:private transcription-requests* (atom []))

(defn transcription-requests
  "The `/v1/audio/transcriptions` requests the mock got: `:authorization`,
   `:content-type` and the multipart `:body`, its bytes as ISO-8859-1 chars."
  []
  @transcription-requests*)

(defn clean-transcription-requests! []
  (reset! transcription-requests* []))

(defn handle-openai-transcriptions
  "OpenAI's `/v1/audio/transcriptions`: records the request and answers a
   fixed transcript."
  [req]
  (swap! transcription-requests* conj {:authorization (get-in req [:headers "authorization"])
                                       :content-type (get-in req [:headers "content-type"])
                                       :body (slurp (:body req) :encoding "ISO-8859-1")})
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body (json/generate-string {:text "Hello from the mock transcription."})})

(defn ^:private sse-send!
  "Send one SSE event line pair: event + data, followed by a blank line.
  Keep the connection open until the scenario finishes."
  [ch event m]
  (hk/send! ch (str "event: " event "\n") false)
  (hk/send! ch (str "data: " (json/generate-string m) "\n\n") false))

(defn ^:private simple-text-0 [ch]
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "Knock"})
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta " knock!"})
  (sse-send! ch "response.completed"
             {:type "response.completed"
              :response {:output []
                         :usage {:input_tokens 10
                                 :output_tokens 20}
                         :status "completed"}})
  (hk/close ch))

(defn ^:private simple-text-1 [ch]
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "Foo"})
  (sse-send! ch "response.completed"
             {:type "response.completed"
              :response {:output []
                         :usage {:input_tokens 10
                                 :output_tokens 5}
                         :status "completed"}})
  (hk/close ch))

(defn ^:private simple-text-2 [ch]
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "Foo"})
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta " bar!"})
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "\n\n"})
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "Ha!"})
  (sse-send! ch "response.completed"
             {:type "response.completed"
              :response {:output []
                         :usage {:input_tokens 5
                                 :output_tokens 15}
                         :status "completed"}})
  (hk/close ch))

(defn ^:private reasoning-0 [ch]
  (sse-send! ch "response.output_item.added"
             {:type "response.output_item.added"
              :item {:type "reasoning" :id "123"}})
  (sse-send! ch "response.reasoning_summary_text.delta"
             {:type "response.reasoning_summary_text.delta"
              :item_id "123"
              :delta "I should say"})
  (sse-send! ch "response.reasoning_summary_text.delta"
             {:type "response.reasoning_summary_text.delta"
              :item_id "123"
              :delta " hello"})
  (sse-send! ch "response.output_item.done"
             {:type "response.output_item.done"
              ;; Copilot ends an item with another id than it starts it with
              :item {:type "reasoning"
                     :id "123-done"
                     :encrypted_content "enc-123"}})
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "hello"})
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta " there!"})
  (sse-send! ch "response.completed"
             {:type "response.completed"
              :response {:output []
                         :usage {:input_tokens 5
                                 :output_tokens 30}
                         :status "completed"}})
  (hk/close ch))

(defn ^:private reasoning-1 [ch]
  (sse-send! ch "response.output_item.added"
             {:type "response.output_item.added"
              :item {:type "reasoning" :id "234"}})
  (sse-send! ch "response.reasoning_summary_text.delta"
             {:type "response.reasoning_summary_text.delta"
              :item_id "234"
              :delta "I should say"})
  (sse-send! ch "response.reasoning_summary_text.delta"
             {:type "response.reasoning_summary_text.delta"
              :item_id "234"
              :delta " fine"})
  (sse-send! ch "response.output_item.done"
             {:type "response.output_item.done"
              :item {:type "reasoning"
                     :id "234"
                     :encrypted_content "enc-234"}})
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "I'm "})
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta " fine"})
  (sse-send! ch "response.completed"
             {:type "response.completed"
              :response {:output []
                         :usage {:input_tokens 10
                                 :output_tokens 20}
                         :status "completed"}})
  (hk/close ch))

(defn ^:private reasoning-between-0
  "A message, a reasoning item, then another message, in one response."
  [ch]
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "Let me think."})
  (sse-send! ch "response.output_item.added"
             {:type "response.output_item.added"
              :item {:type "reasoning" :id "345"}})
  (sse-send! ch "response.reasoning_summary_text.delta"
             {:type "response.reasoning_summary_text.delta"
              :item_id "345"
              :delta "Hello is enough"})
  (sse-send! ch "response.output_item.done"
             {:type "response.output_item.done"
              :item {:type "reasoning"
                     :id "345"
                     :encrypted_content "enc-345"}})
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "Hello!"})
  (sse-send! ch "response.completed"
             {:type "response.completed"
              :response {:output []
                         :usage {:input_tokens 5
                                 :output_tokens 10}
                         :status "completed"}})
  (hk/close ch))

(defn ^:private tool-calling-0 [ch body]
  (let [second-stage? (some #(= "function_call_output" (:type %)) (:input body))]
    (if-not second-stage?
      (let [args-json (json/generate-string {:path (h/project-path->canon-path "resources")})]
        ;; Reasoning prelude
        (sse-send! ch "response.output_item.added"
                   {:type "response.output_item.added"
                    :item {:type "reasoning" :id "123"}})
        (sse-send! ch "response.reasoning_summary_text.delta"
                   {:type "response.reasoning_summary_text.delta"
                    :item_id "123"
                    :delta "I should call tool"})
        (sse-send! ch "response.reasoning_summary_text.delta"
                   {:type "response.reasoning_summary_text.delta"
                    :item_id "123"
                    :delta " eca__directory_tree"})
        (sse-send! ch "response.output_item.done"
                   {:type "response.output_item.done"
                    :item {:type "reasoning"
                           :id "123"
                           :encrypted_content "enc-123"}})
        ;; Short text before tool call
        (sse-send! ch "response.output_text.delta"
                   {:type "response.output_text.delta" :delta "I will list files"})
        ;; Function call announced
        (sse-send! ch "response.output_item.added"
                   {:type "response.output_item.added"
                    :item {:type "function_call"
                           :id "item-1"
                           :call_id "tool-1"
                           :name "eca__directory_tree"
                           :arguments ""}})
        ;; Stream arguments in two chunks
        (sse-send! ch "response.function_call_arguments.delta"
                   {:type "response.function_call_arguments.delta"
                    :item_id "item-1"
                    :delta "{\"pat"})
        (sse-send! ch "response.function_call_arguments.delta"
                   {:type "response.function_call_arguments.delta"
                    :item_id "item-1"
                    :delta (str "h\":\"" (h/json-escape-path (h/project-path->canon-path "resources")) "\"}")})
        ;; Complete with the function call present so the client triggers tools
        (sse-send! ch "response.completed"
                   {:type "response.completed"
                    :response {:output [{:type "function_call"
                                         :id "item-1"
                                         :call_id "tool-1"
                                         :name "eca__directory_tree"
                                         :arguments args-json}]
                               :usage {:input_tokens 5
                                       :output_tokens 30}
                               :status "completed"}})
        (hk/close ch))
      ;; Second stage: after tool outputs are supplied back to the model
      (do
        (sse-send! ch "response.output_text.delta"
                   {:type "response.output_text.delta" :delta "The files I see:\n"})
        (sse-send! ch "response.output_text.delta"
                   {:type "response.output_text.delta" :delta "file1\nfile2\n"})
        (sse-send! ch "response.completed"
                   {:type "response.completed"
                    :response {:output []
                               :usage {:input_tokens 5
                                       :output_tokens 30}
                               :status "completed"}})
        (hk/close ch)))))

(defn ^:private chat-title-text-0 [ch]
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta "Some Cool Title"})
  (sse-send! ch "response.completed"
             {:type "response.completed"
              :response {:output []
                         :usage {:input_tokens 5
                                 :output_tokens 5}
                         :status "completed"}})
  (hk/close ch))

(defn ^:private send-text-response! [ch text]
  (sse-send! ch "response.output_text.delta"
             {:type "response.output_text.delta" :delta text})
  (sse-send! ch "response.completed"
             {:type "response.completed"
              :response {:output []
                         :usage {:input_tokens 10
                                 :output_tokens 5}
                         :status "completed"}})
  (hk/close ch))

(defn ^:private send-function-call-response! [ch item-id call-id tool-name arguments]
  (let [args-json (json/generate-string arguments)]
    (sse-send! ch "response.output_item.added"
               {:type "response.output_item.added"
                :item {:type "function_call"
                       :id item-id
                       :call_id call-id
                       :name tool-name
                       :arguments ""}})
    (sse-send! ch "response.function_call_arguments.delta"
               {:type "response.function_call_arguments.delta"
                :item_id item-id
                :delta args-json})
    (sse-send! ch "response.completed"
               {:type "response.completed"
                :response {:output [{:type "function_call"
                                     :id item-id
                                     :call_id call-id
                                     :name tool-name
                                     :arguments args-json}]
                           :usage {:input_tokens 10
                                   :output_tokens 5}
                           :status "completed"}})
    (hk/close ch)))

(defn ^:private editor-lsp-0 [ch body]
  (if (some #(= "function_call_output" (:type %)) (:input body))
    (send-text-response! ch "Found it")
    (send-function-call-response! ch "item-1" "tool-1" "eca__editor_definition"
                                  {:path (h/project-path->canon-path "resources/file1.md")
                                   :line 1
                                   :symbol "Something"})))

(defn ^:private editor-lsp-1 [ch body]
  (if (some #(= "function_call_output" (:type %)) (:input body))
    (send-text-response! ch "Could not check references")
    (send-function-call-response! ch "item-1" "tool-1" "eca__editor_references"
                                  {:path (h/project-path->canon-path "resources/file1.md")
                                   :line 1
                                   :symbol "Something"
                                   :include_declaration false})))

(defonce ^:private subagent-follow-up-attempt* (atom 0))

(defn ^:private subagent-spawn-0
  "Parent/subagent scenario, optionally overloading the child's first post-tool request."
  ([ch body] (subagent-spawn-0 ch body false))
  ([ch body overload-subagent-follow-up?]
   (let [input (:input body)
         tool-output-call-ids (->> input
                                   (filter #(= "function_call_output" (:type %)))
                                   (keep :call_id)
                                   set)
         parent-follow-up? (contains? tool-output-call-ids "tool-1")
         subagent-follow-up? (contains? tool-output-call-ids "sub-tool-1")
         first-user-text (some->> input
                                  (filter #(= "user" (:role %)))
                                  first
                                  :content
                                  first
                                  :text)
         subagent-call? (and (empty? tool-output-call-ids)
                             (= "find files" first-user-text))]
     (cond
       subagent-follow-up?
       (if (and overload-subagent-follow-up?
                (= 1 (swap! subagent-follow-up-attempt* inc)))
         (do
           (sse-send! ch "error"
                      {:type "service_unavailable_error"
                       :code "server_is_overloaded"
                       :message "Our servers are currently overloaded. Please try again later."})
           (hk/close ch))
         (send-text-response! ch "Subagent done"))

       parent-follow-up?
       (send-text-response! ch "Final answer")

       subagent-call?
       (if overload-subagent-follow-up?
         (send-function-call-response! ch "sub-item-1" "sub-tool-1"
                                       "eca__directory_tree"
                                       {:path h/default-root-project-path
                                        :max_depth 1})
         (send-text-response! ch "Subagent done"))

       :else
       (do
         (when overload-subagent-follow-up?
           (reset! subagent-follow-up-attempt* 0))
         (send-function-call-response! ch "item-1" "tool-1" "eca__spawn_agent"
                                       {:agent "explorer"
                                        :task "find files"
                                        :activity "exploring"}))))))

(defn handle-openai-responses [req]
  (let [body (some-> (slurp (:body req))
                     (json/parse-string true))]
    (hk/as-channel
     req
     {:on-open (fn [ch]
                  ;; initial SSE handshake
                 (hk/send! ch {:status 200
                               :headers {"Content-Type" "text/event-stream; charset=utf-8"
                                         "Cache-Control" "no-cache"
                                         "Connection" "keep-alive"}}
                           false)
                 (if (string/includes? (:instructions body) llm.mocks/chat-title-generator-str)
                   (chat-title-text-0 ch)
                   (do
                     (llm.mocks/set-req-body! llm.mocks/*case* body)
                     (case llm.mocks/*case*
                       :simple-text-0 (simple-text-0 ch)
                       :simple-text-1 (simple-text-1 ch)
                       :simple-text-2 (simple-text-2 ch)
                       :reasoning-0 (reasoning-0 ch)
                       :reasoning-1 (reasoning-1 ch)
                       :reasoning-between-0 (reasoning-between-0 ch)
                       :reasoning-between-1 (send-text-response! ch "Fine.")
                       :tool-calling-0 (tool-calling-0 ch body)
                       :editor-lsp-0 (editor-lsp-0 ch body)
                       :editor-lsp-1 (editor-lsp-1 ch body)
                       :subagent-spawn-0 (subagent-spawn-0 ch body)
                       :subagent-retry-0 (subagent-spawn-0 ch body true)))))})))
