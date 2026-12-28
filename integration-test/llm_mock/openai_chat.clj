(ns llm-mock.openai-chat
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [integration.helper :as h]
   [llm-mock.mocks :as llm.mocks]
   [org.httpkit.server :as hk]))

(def ^:dynamic *thinking-tag* "think")

;; Matches the real OpenAI streaming contract: a `usage` chunk is only emitted
;; when the request opted in via `stream_options.include_usage = true`.
(def ^:dynamic *include-usage?* false)

(defn set-thinking-tag! [tag]
  (alter-var-root #'*thinking-tag* (constantly tag)))

(defn ^:private send-sse!
  "Send a single SSE data line with a JSON payload, followed by a blank line."
  [ch m]
  (hk/send! ch (str "data: " (json/generate-string m) "\n\n") false))

(defn ^:private send-usage!
  "Send a usage SSE chunk only when the client requested it."
  [ch payload]
  (when *include-usage?*
    (send-sse! ch {:usage payload})))

(defn ^:private messages->normalized-input
  "Transforms OpenAI Chat messages into the canonical ECA :input + :instructions format
  used by tests for assertions. We extract the first system message as :instructions
  and convert remaining messages into :input entries with input_text/output_text."
  [messages]
  (let [instructions (some (fn [{:keys [role content]}]
                             (when (= role "system")
                               (if (string? content)
                                 (string/trim content)
                                 (->> content (map :text) (remove nil?) (string/join "\n")))))
                           messages)
        to-entry (fn [{:keys [role content]}]
                   (when (#{"user" "assistant"} role)
                     (let [text (cond
                                  (string? content) (string/trim content)
                                  (sequential? content) (->> content (map :text) (remove nil?) (string/join "\n"))
                                  :else (str content))]
                       (when-not (string/blank? text)
                         {:role role
                          :content [(if (= role "user")
                                      {:type "input_text" :text text}
                                      {:type "output_text" :text text})]}))))]
    {:instructions instructions
     :input (->> messages
                 (remove #(= "system" (:role %)))
                 (map to-entry)
                 (remove nil?)
                 vec)}))

(defn ^:private simple-text-0 [ch]
  ;; Stream two content chunks, then a usage chunk, then a finish chunk
  (send-sse! ch {:choices [{:delta {:content "Knock"}}]})
  (send-sse! ch {:choices [{:delta {:content " knock!"}}]})
  (send-usage! ch {:prompt_tokens 10 :completion_tokens 20})
  (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
  (hk/close ch))

(defn ^:private simple-text-1 [ch]
  (send-sse! ch {:choices [{:delta {:content "Foo"}}]})
  (send-usage! ch {:prompt_tokens 10 :completion_tokens 5})
  (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
  (hk/close ch))

(defn ^:private simple-text-2 [ch]
  (send-sse! ch {:choices [{:delta {:content "Foo"}}]})
  (send-sse! ch {:choices [{:delta {:content " bar!"}}]})
  (send-sse! ch {:choices [{:delta {:content "\n\n"}}]})
  (send-sse! ch {:choices [{:delta {:content "Ha!"}}]})
  (send-usage! ch {:prompt_tokens 5 :completion_tokens 15})
  (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
  (hk/close ch))

(defn ^:private reasoning-text-0 [ch]
  (send-sse! ch {:choices [{:delta {:content (str "<" *thinking-tag* ">")}}]})
  (send-sse! ch {:choices [{:delta {:content "I should say"}}]})
  (send-sse! ch {:choices [{:delta {:content " hello"}}]})
  (send-sse! ch {:choices [{:delta {:content (str "</" *thinking-tag* ">")}}]})
  (send-sse! ch {:choices [{:delta {:content "hello"}}]})
  (send-sse! ch {:choices [{:delta {:content " there!"}}]})
  (send-usage! ch {:prompt_tokens 10 :completion_tokens 20})
  (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
  (hk/close ch))

(defn ^:private reasoning-text-1 [ch]
  (send-sse! ch {:choices [{:delta {:content (str "<" *thinking-tag* ">")}}]})
  (send-sse! ch {:choices [{:delta {:content "I should say"}}]})
  (send-sse! ch {:choices [{:delta {:content " fine"}}]})
  (send-sse! ch {:choices [{:delta {:content (str "</" *thinking-tag* ">")}}]})
  (send-sse! ch {:choices [{:delta {:content "I'm "}}]})
  (send-sse! ch {:choices [{:delta {:content " fine"}}]})
  (send-usage! ch {:prompt_tokens 10 :completion_tokens 20})
  (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
  (hk/close ch))

(defn ^:private chat-title-text-0 [ch]
  (hk/send! ch
            (json/generate-string
             {:choices [{:message {:content "Some Cool Title"}}]})
            true))

(defn ^:private tool-calling-with-thought-signature-0 [ch path]
  ;; Send reasoning content first (thinking)
  (send-sse! ch {:choices [{:delta {:content (str "<" *thinking-tag* ">")}}]})
  (send-sse! ch {:choices [{:delta {:content "I s"}}]})
  (send-sse! ch {:choices [{:delta {:content "hould call tool"}}]})
  (send-sse! ch {:choices [{:delta {:content " eca__directory_tree"}}]})
  (send-sse! ch {:choices [{:delta {:content (str "</" *thinking-tag* ">")}}]})
  ;; Send text before tool call
  (send-sse! ch {:choices [{:delta {:content "I will list files"}}]})
  ;; Send tool call with thought signature
  (send-sse! ch {:choices [{:delta {:tool_calls [{:index 0
                                                   :id "tool-1"
                                                   :function {:name "eca__directory_tree"
                                                              :arguments ""}
                                                   :extra_content {:google {:thought_signature "thought-sig-abc123"}}}]}}]})
  (send-sse! ch {:choices [{:delta {:tool_calls [{:index 0
                                                   :function {:arguments "{\"pat"}}]}}]})
  (send-sse! ch {:choices [{:delta {:tool_calls [{:index 0
                                                   :function {:arguments (str "h\":\"" (h/json-escape-path path) "\"}")}}]}}]})
  (send-usage! ch {:prompt_tokens 5 :completion_tokens 30})
  (send-sse! ch {:choices [{:delta {} :finish_reason "tool_calls"}]})
  (hk/close ch))

(defn ^:private tool-calling-with-thought-signature-1 [ch]
  ;; Second stage response after tool output
  (send-sse! ch {:choices [{:delta {:content "The files I see:\n"}}]})
  (send-sse! ch {:choices [{:delta {:content "file1\nfile2\n"}}]})
  (send-usage! ch {:prompt_tokens 5 :completion_tokens 30})
  (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
  (hk/close ch))

(defn ^:private send-text-response! [ch text]
  (send-sse! ch {:choices [{:delta {:content text}}]})
  (send-usage! ch {:prompt_tokens 10 :completion_tokens 5})
  (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
  (hk/close ch))

(defn ^:private send-tool-call-response! [ch call-id tool-name arguments]
  (send-sse! ch {:choices [{:delta {:tool_calls [{:index 0
                                                   :id call-id
                                                   :type "function"
                                                   :function {:name tool-name
                                                              :arguments (json/generate-string arguments)}}]}}]})
  (send-usage! ch {:prompt_tokens 10 :completion_tokens 5})
  (send-sse! ch {:choices [{:delta {} :finish_reason "tool_calls"}]})
  (hk/close ch))

(defn ^:private tool-call-ids [messages]
  (->> messages
       (filter #(= "tool" (:role %)))
       (keep :tool_call_id)
       set))

(defonce ^:private subagent-follow-up-attempt* (atom 0))

(defn ^:private subagent-follow-up-bad-gateway?
  "The subagent's first post-tool request hits a flaky gateway returning an nginx 502."
  [messages]
  (and (= :subagent-bad-gateway-0 llm.mocks/*case*)
       (contains? (tool-call-ids messages) "sub-tool-1")
       (= 1 (swap! subagent-follow-up-attempt* inc))))

(def ^:private bad-gateway-response
  {:status 502
   :headers {"Content-Type" "text/html"}
   :body (str "<html>\r\n<head><title>502 Bad Gateway</title></head>\r\n"
              "<body>\r\n<center><h1>502 Bad Gateway</h1></center>\r\n"
              "<hr><center>nginx</center>\r\n</body>\r\n</html>\r\n")})

(defn ^:private subagent-bad-gateway-0 [ch messages]
  (let [tool-ids (tool-call-ids messages)
        first-user-content (some #(when (= "user" (:role %)) (:content %)) messages)
        subagent-call? (and (empty? tool-ids)
                            (string? first-user-content)
                            (string/includes? first-user-content "find files"))]
    (cond
      (contains? tool-ids "sub-tool-1")
      (send-text-response! ch "Subagent done")

      (contains? tool-ids "tool-1")
      (send-text-response! ch "Final answer")

      subagent-call?
      (send-tool-call-response! ch "sub-tool-1" "eca__directory_tree"
                                {:path h/default-root-project-path
                                 :max_depth 1})

      :else
      (do
        (reset! subagent-follow-up-attempt* 0)
        (send-tool-call-response! ch "tool-1" "eca__spawn_agent"
                                  {:agent "explorer"
                                   :task "find files"
                                   :activity "exploring"})))))

(def thinking-loop-block
  "Let me check the config file again to see whether the parser handles this case. Wait, maybe not. ")

(def thinking-loop-total-chunks
  "Chunks, one `thinking-loop-block` each, a looping stream sends at most."
  3000)

(defonce ^:private thinking-loop-streams* (atom []))
(defonce ^:private thinking-loop-requests* (atom []))

(defn reset-thinking-loop!
  "Forgets the recorded thinking-loop streams and requests."
  []
  (reset! thinking-loop-streams* [])
  (reset! thinking-loop-requests* []))

(defn thinking-loop-streams
  "For each looping stream that ended, the chunks it sent before the client
   closed the connection (`thinking-loop-total-chunks` when it never did)."
  []
  @thinking-loop-streams*)

(defn thinking-loop-requests
  "The raw messages of each request of the thinking-loop cases, title
   requests excluded."
  []
  @thinking-loop-requests*)

(defn ^:private content-text [content]
  (cond
    (string? content) content
    (sequential? content) (->> content (keep :text) (string/join "\n"))
    :else ""))

(defn ^:private thinking-loop-nudged?
  "Whether the last user message is ECA's nudge after a thinking loop."
  [messages]
  (let [last-user (last (filter #(= "user" (:role %)) messages))]
    (string/includes? (content-text (:content last-user)) "stuck in a loop while thinking")))

(defn ^:private stream-thinking-loop!
  "Streams thinking made of `thinking-loop-block` repeated, a chunk every
   ~2 ms, until the client closes the connection (`hk/send!` returns false)
   or all chunks went out. Runs on its own thread, not blocking the server's."
  [ch]
  (let [tag *thinking-tag*]
    (future
      (let [sent (if (send-sse! ch {:choices [{:delta {:content (str "<" tag ">")}}]})
                   (loop [n 0]
                     (if (and (< n thinking-loop-total-chunks)
                              (send-sse! ch {:choices [{:delta {:content thinking-loop-block}}]}))
                       (do (Thread/sleep 2)
                           (recur (inc n)))
                       n))
                   0)]
        (swap! thinking-loop-streams* conj sent)
        ;; the client never closed it: end the response properly
        (when (= sent thinking-loop-total-chunks)
          (send-sse! ch {:choices [{:delta {:content (str "</" tag ">")}}]})
          (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
          (hk/close ch))))))

(defn ^:private thinking-loop-once [ch messages]
  (if (thinking-loop-nudged? messages)
    (send-text-response! ch "Recovered after the loop.")
    (stream-thinking-loop! ch)))

(def invalid-tool-name
  "Not a tool's name: a call's arguments and the model's talk to itself."
  "read_file:\"/a.txt\"} - not a valid tool call. Let me use the correct name. \"}eca__read_file__")

(def invalid-tool-name-total-chunks
  "Chunks of arguments the call with `invalid-tool-name` sends at most."
  3000)

(defonce ^:private invalid-tool-name-streams* (atom []))
(defonce ^:private invalid-tool-name-requests* (atom []))

(defn reset-invalid-tool-name!
  "Forgets the recorded streams and requests of the invalid-tool-name case."
  []
  (reset! invalid-tool-name-streams* [])
  (reset! invalid-tool-name-requests* []))

(defn invalid-tool-name-streams
  "For each broken stream that ended, the chunks of arguments it sent before
   the client closed the connection (`invalid-tool-name-total-chunks` when it
   never did)."
  []
  @invalid-tool-name-streams*)

(defn invalid-tool-name-requests
  "The raw messages of each request of the invalid-tool-name case, title
   requests excluded."
  []
  @invalid-tool-name-requests*)

(defn ^:private invalid-tool-name-0
  "First a tool call with `invalid-tool-name` and arguments that go on until
   the client closes the connection; asked again, a text answer."
  [ch messages]
  (if (= 1 (count (swap! invalid-tool-name-requests* conj messages)))
    (let [chunk! (fn [function]
                   (send-sse! ch {:choices [{:delta {:tool_calls [(merge {:index 0} function)]}}]}))]
      (future
        (let [sent (if (chunk! {:id "tool-1" :type "function" :function {:name invalid-tool-name :arguments ""}})
                     (loop [n 0]
                       (if (and (< n invalid-tool-name-total-chunks)
                                (chunk! {:function {:arguments "I'll call `eca__read_file`. "}}))
                         (do (Thread/sleep 2)
                             (recur (inc n)))
                         n))
                     0)]
          (swap! invalid-tool-name-streams* conj sent)
          ;; the client never closed it: end the response properly
          (when (= sent invalid-tool-name-total-chunks)
            (send-sse! ch {:choices [{:delta {} :finish_reason "length"}]})
            (hk/close ch)))))
    (send-text-response! ch "Recovered after the broken call.")))

(defn ^:private subagent-thinking-loop-0
  "The parent spawns a subagent, whose first request loops while thinking;
   nudged, the subagent answers, then so does the parent."
  [ch messages]
  (let [tool-ids (tool-call-ids messages)
        first-user-text (some #(when (= "user" (:role %)) (content-text (:content %))) messages)
        subagent-call? (and (empty? tool-ids)
                            (string/includes? (or first-user-text "") "find files"))]
    (cond
      (contains? tool-ids "tool-1")
      (send-text-response! ch "Final answer")

      (and subagent-call? (thinking-loop-nudged? messages))
      (send-text-response! ch "Subagent recovered")

      subagent-call?
      (stream-thinking-loop! ch)

      :else
      (send-tool-call-response! ch "tool-1" "eca__spawn_agent"
                                {:agent "explorer"
                                 :task "find files"
                                 :activity "exploring"}))))

(def tiny-png-base64
  "A 1x1 PNG, the image the image-output case answers with."
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")

(defn ^:private image-output-0
  "OpenRouter's shape for a model that outputs images: its text, then the
   image in its own delta.images chunk."
  [ch]
  (send-sse! ch {:choices [{:delta {:content "Here is the icon:"}}]})
  (send-sse! ch {:choices [{:delta {:images [{:type "image_url"
                                              :image_url {:url (str "data:image/png;base64," tiny-png-base64)}}]}}]})
  (send-usage! ch {:prompt_tokens 10 :completion_tokens 20})
  (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
  (hk/close ch))

(defn ^:private stream-error-0
  "A failure after the 200 status, as OpenRouter reports one: a chunk with an
   error and finish_reason \"error\"."
  [ch]
  (send-sse! ch {:choices [{:delta {:content "Here is the icon:"}}]})
  (send-sse! ch {:error {:code 400 :message "Unhandled generated data mime type: image/jpeg"}
                 :choices [{:delta {:content ""} :finish_reason "error"}]})
  (hk/close ch))

(defn ^:private stream-error-1
  "A failure after the 200 status, as Google's OpenAI-compatible endpoint
   reports one: its HTTP error body, over several lines and without `data:`,
   after the thoughts streamed so far."
  [ch]
  (send-sse! ch {:choices [{:delta {:content "<think>A round, blue icon</think>"}}]})
  (hk/send! ch
            (str "[{\n"
                 "  \"error\": {\n"
                 "    \"code\": 400,\n"
                 "    \"message\": \"Unhandled generated data mime type: image/jpeg\",\n"
                 "    \"status\": \"INVALID_ARGUMENT\"\n"
                 "  }\n"
                 "}\n"
                 "]")
            false)
  (hk/close ch))

(defn ^:private continuation-request?
  "Whether the last user message is ECA's request to go on with a response
   that was cut."
  [messages]
  (let [last-user (last (filter #(= "user" (:role %)) messages))]
    (string/includes? (content-text (:content last-user)) "interrupted mid-stream")))

(defn ^:private premature-stop-0
  "The stream closes before its finish_reason chunk; the continuation ECA
   asks for then finishes."
  [ch messages]
  (if (continuation-request? messages)
    (send-text-response! ch "Done")
    (do
      (send-sse! ch {:choices [{:delta {:content "Here is the icon:"}}]})
      (hk/close ch))))

(defn handle-openai-chat [req]
  ;; Capture and normalize the request body for assertions in tests
  (let [body (some-> (slurp (:body req)) (json/parse-string true))
        messages (:messages body)
        normalized (messages->normalized-input messages)
        normalized-body (merge normalized (select-keys body [:tools :modalities]))
        include-usage? (boolean (get-in body [:stream_options :include_usage]))]
    (if (subagent-follow-up-bad-gateway? messages)
      bad-gateway-response
      (hk/as-channel
       req
       {:on-open (fn [ch]
                   (binding [*include-usage?* include-usage?]
                     ;; Send initial response headers for SSE
                     (hk/send! ch {:status 200
                                   :headers {"Content-Type" "text/event-stream; charset=utf-8"
                                             "Cache-Control" "no-cache"
                                             "Connection" "keep-alive"}}
                               false)
                     (if (string/includes? (:content (first (:messages body))) llm.mocks/chat-title-generator-str)
                       (chat-title-text-0 ch)
                       (do
                         (llm.mocks/set-req-body! llm.mocks/*case* normalized-body)
                         (llm.mocks/set-raw-messages! llm.mocks/*case* messages)
                         (when (#{:thinking-loop-once :subagent-thinking-loop-0} llm.mocks/*case*)
                           (swap! thinking-loop-requests* conj messages))
                         (let [has-tool-message? (some #(= "tool" (:role %)) messages)]
                           (case llm.mocks/*case*
                             :simple-text-0 (simple-text-0 ch)
                             :simple-text-1 (simple-text-1 ch)
                             :simple-text-2 (simple-text-2 ch)
                             :reasoning-0 (reasoning-text-0 ch)
                             :reasoning-1 (reasoning-text-1 ch)
                             :tool-calling-with-thought-signature-0
                             (if has-tool-message?
                               (tool-calling-with-thought-signature-1 ch)
                               (tool-calling-with-thought-signature-0 ch (h/project-path->canon-path "resources")))
                             :subagent-bad-gateway-0 (subagent-bad-gateway-0 ch messages)
                             :thinking-loop-once (thinking-loop-once ch messages)
                             :subagent-thinking-loop-0 (subagent-thinking-loop-0 ch messages)
                             :invalid-tool-name-0 (invalid-tool-name-0 ch messages)
                             :image-output-0 (image-output-0 ch)
                             :image-output-1 (send-text-response! ch "Done")
                             :stream-error-0 (stream-error-0 ch)
                             :stream-error-1 (stream-error-1 ch)
                             :premature-stop-0 (premature-stop-0 ch messages)
                             ;; default fallback
                             (do
                               (send-sse! ch {:choices [{:delta {:content "hello"}}]})
                               (send-sse! ch {:choices [{:delta {} :finish_reason "stop"}]})
                               (hk/close ch))))))))}))))