(ns eca.modules.providers.anthropic
  "The `:eca/anthropic` module. Claude models from Anthropic: a Max
   subscription, a Console key or a pasted key. And the `:eca/api-anthropic`
   module. The Anthropic Messages API."
  (:require
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [eca.client-http :as client]
   [eca.config :as config]
   [eca.llm-api.errors :as llm-api.errors]
   [eca.llm-util :as llm-util]
   [eca.logger :as logger]
   [eca.message-sanitize :as message-sanitize]
   [eca.models :as models]
   [eca.modules.providers.variants :as m.variants]
   [eca.oauth :as oauth]
   [eca.shared :as shared :refer [assoc-some join-api-url multi-str]]
   [hato.client :as http]
   [hato.websocket :as ws]
   [ring.util.codec :as ring.util])
  (:import
   [java.net URLEncoder]
   [java.net.http WebSocket WebSocketHandshakeException]
   [java.util Arrays]
   [java.util.concurrent CompletableFuture ExecutionException TimeUnit TimeoutException]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[ANTHROPIC]")

(def ^:private messages-path "/v1/messages")

(defn ^:private any-assistant-message-without-thinking-previously?
  "If there is a assistant message, which has no previous any role message with thinking content, returns true."
  [messages]
  (loop [msgs messages
         seen-thinking? false]
    (if-let [msg (first msgs)]
      (let [is-assistant? (= "assistant" (:role msg))
            has-thinking? (and (vector? (:content msg))
                               (some #(= "thinking" (:type %)) (:content msg)))]
        (cond
          ;; If this is an assistant message and we haven't seen thinking before, return true
          (and is-assistant? (not seen-thinking?) (not has-thinking?))
          true

          ;; If this message has thinking content, mark it as seen
          has-thinking?
          (recur (rest msgs) true)

          ;; Otherwise continue
          :else
          (recur (rest msgs) seen-thinking?)))
      ;; No assistant message found without previous thinking
      false)))

(defn ^:private fix-non-thinking-assistant-messages [messages]
  (if (any-assistant-message-without-thinking-previously? messages)
    ;; Anthropic doesn't like assistant messages without thinking blocks,
    ;; we force to be a user one when this happens
    ;; (MCP prompts that return assistant messages as initial step like clojureMCP)
    ;; https://clojurians.slack.com/archives/C093426FPUG/p1757622242502969
    (mapv (fn [{:keys [role content] :as msg}]
            (if (= "assistant" role)
              {:role "user"
               :content content}
              msg))
          messages)
    messages))

(def ^:private schema-combinators
  "Rejected by Anthropic at the top level of a tool input_schema, in hint preference order."
  [:oneOf :anyOf :allOf])

(def ^:private flattened-schema-kept-keys
  [:$defs :definitions :$schema :additionalProperties :description :title])

(defn ^:private schema-branches [schema combinator]
  (let [branches (get schema combinator)]
    (when (sequential? branches)
      (filter map? branches))))

(defn ^:private required-params [schema]
  (let [required (:required schema)]
    (when (sequential? required)
      (filter string? required))))

(defn ^:private combinator-branch-summary
  "Names a combinator branch by its required params, or else by its properties."
  [branch]
  (let [required (required-params branch)
        properties (:properties branch)]
    (cond
      (seq required) (string/join ", " required)
      (and (map? properties) (seq properties)) (string/join ", " (map name (keys properties))))))

(defn ^:private combinator-hint
  "Plain text version of the oneOf/anyOf constraint lost when flattening the schema."
  [schema combinators]
  (when-let [combinator (some #{:oneOf :anyOf} combinators)]
    (let [quantifier (if (= :oneOf combinator) "exactly one of" "at least one of")
          groups (->> (schema-branches schema combinator)
                      (keep combinator-branch-summary)
                      distinct
                      (map #(str "(" % ")")))]
      (if (seq groups)
        (format "Input constraint: provide parameters for %s: %s." quantifier (string/join " or " groups))
        (format "Input constraint: provide parameters for %s the documented parameter groups." quantifier)))))

(defn ^:private flatten-schema-combinators
  "Anthropic rejects a tool input_schema with oneOf/anyOf/allOf at the top level,
   failing the whole request. Like Claude Code, flattens them: branch properties are
   merged into the top level and branch required params are only kept for allOf.
   Returns the schema and, for oneOf/anyOf, a hint describing the lost constraint."
  [schema]
  (let [combinators (when (map? schema)
                      (filterv #(contains? schema %) schema-combinators))]
    (if (empty? combinators)
      {:schema schema}
      (let [properties (reduce (fn [acc [k v]]
                                 (cond-> acc (not (contains? acc k)) (assoc k v)))
                               (if (map? (:properties schema)) (:properties schema) {})
                               (->> combinators
                                    (mapcat #(schema-branches schema %))
                                    (map :properties)
                                    (filter map?)
                                    (mapcat seq)))
            required (->> (schema-branches schema :allOf)
                          (mapcat required-params)
                          (concat (required-params schema))
                          distinct
                          vec)]
        {:schema (merge (cond-> {:type "object" :properties properties}
                          (seq required) (assoc :required required))
                        (select-keys schema flattened-schema-kept-keys))
         :hint (combinator-hint schema combinators)}))))

(defn ^:private ->tools [tools web-search]
  (cond->
   (mapv (fn [tool]
           (let [{:keys [schema hint]} (flatten-schema-combinators (:parameters tool))]
             {:description (if hint
                             (string/join "\n\n" (remove string/blank? [(:description tool) hint]))
                             (:description tool))
              :input_schema schema
              :name (:full-name tool)}))
         tools)
    web-search (conj {:type "web_search_20250305"
                      :name "web_search"
                      :max_uses 10})))

(defn ^:private cache-control-value
  "Returns the cache_control map based on cache retention config and API URL.
   Only applies 1-hour TTL when hitting the direct Anthropic API."
  [api-url cache-retention]
  (if (and (= "long" cache-retention)
           (or (nil? api-url)
               (string/includes? api-url "api.anthropic.com")))
    {:type "ephemeral" :ttl "1h"}
    {:type "ephemeral"}))

(defn ^:private add-cache-to-last-tool
  "Adds cache_control to the last tool in the tools array, ensuring
   the full tools list is part of the cached prefix."
  [tools cache-control]
  (if (seq tools)
    (shared/update-last
     (vec tools)
     (fn [tool] (assoc tool :cache_control cache-control)))
    tools))

(defn ^:private base-request! [{:keys [rid body api-url api-key auth-type url-relative-path content-block* on-error on-stream on-response-headers http-client extra-headers cancelled? response-headers-timeout-seconds stream-idle-timeout-seconds]}]
  (let [url (join-api-url api-url (or url-relative-path messages-path))
        reason-id* (atom (str (random-uuid)))
        oauth? (= :auth/oauth auth-type)
        extra-headers (if (fn? extra-headers)
                        (extra-headers {:body body})
                        extra-headers)
        headers (client/merge-llm-headers
                 (merge
                  (assoc-some
                   {"anthropic-version" "2023-06-01"
                    "Content-Type" "application/json"
                    ;; Keep SSE uncompressed so it streams token-by-token (see :decompress-body below).
                    "accept-encoding" "identity"}
                   "x-api-key" (when-not oauth? api-key)
                   "Authorization" (when oauth? (str "Bearer " api-key))
                   "anthropic-beta" (when oauth? "oauth-2025-04-20"))
                  extra-headers))
        response* (atom nil)
        on-error (if on-stream
                   on-error
                   (fn [error-data]
                     (llm-util/log-response logger-tag rid "response-error" body)
                     (reset! response* error-data)))]
    (llm-util/log-request logger-tag rid url body headers)
    (try
      (let [{:keys [status body] resp-headers :headers} (http/post
                                                         url
                                                         {:headers headers
                                                          :body (json/generate-string body)
                                                          :throw-exceptions? false
                                                          :decompress-body false
                                                          :http-client (client/merge-with-global-http-client http-client)
                                                          :middleware (when on-stream
                                                                        (client/stream-middleware cancelled? response-headers-timeout-seconds))
                                                          :as (if on-stream :stream :json)})]
        (when on-response-headers
          (on-response-headers resp-headers))
        (if (not= 200 status)
          (let [body-str (if on-stream (slurp body) body)]
            (logger/warn logger-tag "Unexpected response status: %s body: %s" status body-str)
            (on-error {:message (format "Anthropic response status: %s body: %s" status body-str)
                       :status status
                       :body body-str
                       :headers resp-headers}))
          (if on-stream
            (let [{:keys [touch-fn set-reading-fn stop-fn reason*]}
                  (llm-util/start-stream-watchdog! body cancelled?
                                                   (when stream-idle-timeout-seconds
                                                     {:idle-timeout-ms (* 1000 stream-idle-timeout-seconds)}))
                  completed?* (atom false)]
              (try
                (with-open [rdr (io/reader body)]
                  (doseq [[event data] (llm-util/event-data-seq rdr)]
                    (set-reading-fn false)
                    ;; Pings keep coming every 15s while a stalled generation sends
                    ;; nothing else, so they must not reset the idle timer.
                    (when-not (= "ping" event)
                      (touch-fn))
                    (llm-util/log-response logger-tag rid event data)
                    (on-stream event data content-block* reason-id*)
                    (set-reading-fn true)
                    (when (= "message_stop" event)
                      (reset! completed?* true))))
                (when-not (or @completed?* (cancelled?))
                  (logger/warn logger-tag "Stream ended without message_stop, retrying")
                  (on-error {:message "Stream ended without completion signal"
                             :error/type :premature-stop}))
                (catch clojure.lang.ExceptionInfo e
                  (if (= :premature-stop (:error/type (ex-data e)))
                    (do
                      (logger/warn logger-tag "Stream ended with empty response, retrying")
                      (on-error (merge {:message (ex-message e)} (ex-data e))))
                    (throw e)))
                (catch java.io.IOException e
                  (let [reason @reason*]
                    (cond
                      (= :cancelled reason)
                      (throw (ex-info "Stream cancelled" {:silent? true}))

                      (= :idle-timeout reason)
                      (on-error (llm-util/idle-timeout-error stream-idle-timeout-seconds e))

                      :else
                      (on-error {:exception e
                                 :message (llm-util/connection-error-message e)}))))
                (finally
                  (stop-fn))))
            (do
              (llm-util/log-response logger-tag rid "response" body)
              (reset! response*
                      {:output-text (:text (last (:content body)))})))))
      (catch Exception e
        (on-error (llm-util/request-error e))))
    @response*))

(def ^:private transient-stream-error-types
  "Anthropic SSE `error` event types equivalent to transient 5xx statuses."
  #{"api_error" "overloaded_error" "timeout_error"})

(defn ^:private request-with-retry!
  "Retries one exact post-tool request, never the tool execution that built it.
   Defer retry decisions until the failed stream and its watchdog are closed."
  [{:keys [on-error make-on-stream retry-request] :as request-opts}]
  (letfn [(request! [attempt]
            (let [replay-safe?* (atom true)
                  error* (atom nil)
                  capture-error! #(compare-and-set! error* nil %)
                  on-stream (make-on-stream capture-error!)]
              (base-request!
               (assoc request-opts
                      :content-block* (atom nil)
                      :on-error capture-error!
                      :on-stream (fn [event data & args]
                                   ;; Only bookkeeping and errors are safe to replay. Mark before
                                   ;; dispatch, including tool preparation and completion callbacks.
                                   (when-not (contains? #{"message_start" "ping" "error"} event)
                                     (reset! replay-safe?* false))
                                   (apply on-stream event data args)
                                   (when-let [error @error*]
                                     ;; Stop parsing after an SSE error. The first error wins over
                                     ;; this unwind signal or any later reader/cleanup exception.
                                     (throw (ex-info "Stream request failed" {} (:exception error)))))))
              (when-let [error-data @error*]
                (if retry-request
                  (retry-request {:error-data error-data
                                  :attempt attempt
                                  :replay-safe? @replay-safe?*
                                  :on-give-up on-error
                                  :retry-fn request!})
                  (on-error error-data)))))]
    (request! 0)))

(defn ^:private normalize-messages [past-messages supports-image?]
  (keep (fn [{:keys [role content] :as msg}]
          ;; Defense-in-depth against #209: entries whose :content :api was
          ;; tagged by a different provider (toolu_*/call_*, OpenAI rs_*/
          ;; encrypted_content, Anthropic signatures) are unsafe to forward to
          ;; Anthropic. The primary safeguard is the central sanitizer in
          ;; eca.llm-api/sanitize-past-messages-for-api; this check protects
          ;; direct callers that bypass it.
          (let [foreign-api? (let [origin (:api content)]
                               (and origin (not= :anthropic origin)))]
            (case role
              "tool_call" (when-not foreign-api?
                            {:role "assistant"
                             :content [{:type "tool_use"
                                        :id (:id content)
                                        :name (:full-name content)
                                        :input (or (:arguments content) {})}]})

              "tool_call_output"
              ;; Anthropic's tool_result `content` field accepts a list of
              ;; mixed text + image blocks natively, so when the tool returned
              ;; image content and the model supports image input, emit a
              ;; single tool_result whose content is the textual portion plus
              ;; one image block per image. Falls back to the legacy text-only
              ;; string shape when there are no images or the model is not
              ;; multimodal (preserves prior behavior).
              (when-not foreign-api?
                (let [contents (-> content :output :contents)
                      image-contents (when supports-image?
                                       (seq (filter #(= :image (:type %)) contents)))
                      text (llm-util/stringfy-tool-result content)]
                  {:role "user"
                   :content [{:type "tool_result"
                              :tool_use_id (:id content)
                              :content (if image-contents
                                         (into [{:type "text" :text text}]
                                               (map (fn [img]
                                                      {:type "image"
                                                       :source {:type "base64"
                                                                :media_type (or (:media-type img) "image/png")
                                                                :data (:base64 img)}}))
                                               image-contents)
                                         text)}]}))

              ;; OpenAI-emitted image_generation_call history entries are
              ;; replayed for Anthropic as user-role image blocks (Anthropic
              ;; doesn't have an analogous tool, but it accepts inline base64
              ;; images, so the model can still see prior generations).
              "image_generation_call" (when supports-image?
                                        {:role "user"
                                         :content [{:type "image"
                                                    :source {:data (:base64 content)
                                                             :media_type (:media-type content)
                                                             :type "base64"}}]})
              "reason"
              (when-not foreign-api?
                {:role "assistant"
                 :content [(if (:redacted? content)
                             {:type "redacted_thinking"
                              :data (:data content)}
                             {:type "thinking"
                              :signature (:external-id content)
                              :thinking (or (:text content) "")})]})

              "server_tool_use"
              (when-not foreign-api?
                {:role "assistant"
                 :content [{:type "server_tool_use"
                            :id (:id content)
                            :name (:name content)
                            :input (or (:input content) {})}]})

              "server_tool_result"
              (when-not foreign-api?
                {:role "assistant"
                 :content [{:type "web_search_tool_result"
                            :tool_use_id (:tool-use-id content)
                            :content (:raw-content content)}]})

            (-> msg
                (update :content (fn [c]
                                   (if (string? c)
                                     (string/trim c)
                                     (vec
                                      (keep #(when-let [t (:type %)]
                                               (case (name t)

                                                 "text"
                                                 (update % :text string/trim)

                                                 "image"
                                                 (when supports-image?
                                                   {:type "image"
                                                    :source {:data (:base64 %)
                                                             :media_type (:media-type %)
                                                             :type "base64"}})

                                                 %))
                                            c)))))))))
        past-messages))

(defn ^:private add-waiting-searches
  "Adds to `messages` the web searches of the last response, made of
   `content-blocks`, which have no result: Anthropic runs them in this request.
   It rejects them before a user message, which cancels them."
  [messages content-blocks]
  (let [finished-ids (into #{} (keep :tool_use_id) content-blocks)
        searches (for [{:keys [type id name input]} content-blocks
                       :when (and (= "server_tool_use" type)
                                  (= "web_search" name)
                                  (not (contains? finished-ids id)))]
                   {:role "server_tool_use" :content {:id id :name name :input input}})
        ;; in the message of the response's tool calls, before their outputs
        [tool-messages others] (split-with #(contains? #{"tool_call" "tool_call_output"} (:role %))
                                           (reverse messages))]
    (if (= "user" (:role (last messages)))
      messages
      (concat (reverse others) searches (reverse tool-messages)))))

(defn ^:private group-parallel-tool-calls
  "Reorder messages so that within each group of consecutive tool_call/tool_call_output
   messages, all tool_calls come before all tool_call_outputs. This ensures that after
   normalization, adjacent assistant tool_use blocks merge into one message with all
   corresponding tool_results following together."
  [messages]
  (let [tool-msg? #(contains? #{"tool_call" "tool_call_output"} (:role %))]
    (->> messages
         (partition-by tool-msg?)
         (mapcat (fn [group]
                   (if-not (tool-msg? (first group))
                     group
                     (let [{calls "tool_call" outputs "tool_call_output"} (group-by :role group)
                           call-id->pos (into {} (map-indexed (fn [i m] [(get-in m [:content :id]) i]) calls))]
                       (concat calls (sort-by #(call-id->pos (get-in % [:content :id])) outputs)))))))))

(defn ^:private merge-adjacent-assistants
  "Merge consecutive assistant messages into a single message.
   This is required when thinking blocks precede tool_use blocks -
   they must be in the same assistant message for Anthropic-compatible APIs
   (like Kimi) that require reasoning_content alongside tool calls."
  [messages]
  (reduce
   (fn [acc msg]
     (let [prev (peek acc)]
       (if (and (= "assistant" (:role prev))
                (= "assistant" (:role msg)))
         ;; Merge: combine content arrays
         (let [prev-content (:content prev)
               msg-content (:content msg)
               combined (cond
                          (and (vector? prev-content) (vector? msg-content))
                          (vec (concat prev-content msg-content))

                          (vector? prev-content)
                          (conj prev-content {:type "text" :text (str msg-content)})

                          (vector? msg-content)
                          (into [{:type "text" :text (str prev-content)}] msg-content)

                          :else
                          [{:type "text" :text (str prev-content "\n" msg-content)}])]
           (conj (pop acc) {:role "assistant" :content combined}))
         (conj acc msg))))
   []
   messages))

(defn ^:private merge-adjacent-tool-results
  "Merge consecutive user messages that contain only tool_result blocks into a single
   user message. Anthropic requires all tool_results for a batch of tool_use blocks
   to appear in one user message immediately after the assistant message."
  [messages]
  (reduce
   (fn [acc msg]
     (let [prev (peek acc)]
       (if (and (= "user" (:role prev))
                (= "user" (:role msg))
                (vector? (:content prev))
                (vector? (:content msg))
                (every? #(= "tool_result" (:type %)) (:content prev))
                (every? #(= "tool_result" (:type %)) (:content msg)))
         (conj (pop acc) {:role "user" :content (vec (concat (:content prev) (:content msg)))})
         (conj acc msg))))
   []
   messages))

(def ^:private many-images-threshold
  "Anthropic lowers the per-image size limit for requests with more images."
  20)

(def ^:private many-images-max-px
  "The largest width or height Anthropic accepts per image in a request with
   more than 20 images. Its direct API may accept more (3000 px), but other
   platforms such as Bedrock may not, and gateways can fail over to them."
  2000)

(defn ^:private block-type [block]
  (when (map? block)
    (let [type (:type block)]
      (when (or (string? type) (keyword? type))
        (name type)))))

(defn ^:private nested-tool-result-content? [block]
  (and (= "tool_result" (block-type block))
       (sequential? (:content block))))

(defn ^:private count-image-blocks
  "Counts the image blocks of `messages`, including those in tool_result content."
  [messages]
  (count
   (for [{:keys [content]} messages
         :when (sequential? content)
         block content
         nested (if (nested-tool-result-content? block) (:content block) [block])
         :when (= "image" (block-type nested))]
     nested)))

(defn ^:private update-image-blocks
  "Applies `f` to the image blocks of `messages`, including those in
   tool_result content."
  [messages f]
  (letfn [(update-block [block]
            (cond
              (= "image" (block-type block)) (f block)
              (nested-tool-result-content? block) (update block :content #(mapv update-block %))
              :else block))]
    (mapv (fn [message]
            (cond-> message
              (sequential? (:content message)) (update :content #(mapv update-block %))))
          messages)))

(defn ^:private omit-oversized-images
  "Anthropic rejects a request with more than 20 images when any of them is
   over 2000 px per side, and the history is resent every turn, so the chat
   would keep failing. Swaps those images for a text block with their size.
   Requests with 20 images or fewer are left as they are."
  [messages]
  (if (<= (count-image-blocks messages) many-images-threshold)
    messages
    (update-image-blocks
     messages
     (fn [block]
       (let [[width height] (when (= "base64" (get-in block [:source :type]))
                              (llm-util/base64-image-size (get-in block [:source :data])))]
         (if (and width (> (max width height) many-images-max-px))
           {:type "text"
            :text (format (str "[Image omitted: it is %dx%d px, and requests with more than %d images "
                               "only accept images up to %d px per side. View a smaller copy if you still need it.]")
                          width height many-images-threshold many-images-max-px)}
           block))))))

(defn ^:private add-cache-to-last-message [messages cache-control]
  ;; TODO add cache_control to last non thinking message
  (shared/update-last
   (vec messages)
   (fn [message]
     (let [content (get-in message [:content])]
       (if (string? content)
         (assoc-in message [:content] [{:type :text
                                        :text content
                                        :cache_control cache-control}])
         (assoc-in message [:content (dec (count content)) :cache_control] cache-control))))))

(defn ^:private finalize-messages
  "Adds the trailing cache breakpoint and, when `mid-system?`, appends the
   volatile `dynamic` instructions as a `role: \"system\"` entry after the last
   (user) turn. The cache breakpoint stays on the last real user/tool turn so
   the volatile system entry is left uncached and the stable history prefix
   keeps being cached across turns instead of being invalidated whenever
   `dynamic` changes. Only a paused response comes after the entry, which is
   then cached with it."
  [messages cache-control mid-system? dynamic]
  (let [cached (add-cache-to-last-message messages cache-control)
        system {:role "system" :content [{:type "text" :text dynamic}]}]
    (cond
      (not mid-system?) cached
      ;; a paused response: Anthropic rejects the entry after a search it has to run
      (= "assistant" (:role (peek cached))) (conj (pop cached) system (peek cached))
      :else (conj cached system))))

(defn ^:private max-tokens-input-overflow?
  "Heuristic: when stop_reason is 'max_tokens' but output was barely
   produced relative to the requested cap, the underlying cause is
   almost certainly input-side context overflow rather than a genuine
   output cap. Some Anthropic-compatible providers (e.g. Z.AI) signal
   context overflow this way instead of returning HTTP 400."
  [usage requested-max-tokens]
  (let [output-tokens (or (:output_tokens usage) 0)]
    (and (>= requested-max-tokens 4000)
         (< output-tokens (quot requested-max-tokens 2)))))

(defn ^:private normalize-stop-reason
  "Some Anthropic-compatible providers report stop_reason 'end_turn' (or the
   OpenAI-ism 'stop') even when the response contains complete tool_use blocks,
   which would silently drop the tool calls. Coerce to 'tool_use' in that case.
   'max_tokens' is never coerced since a truncated tool call is genuinely
   incomplete. 'pause_turn', Anthropic's pause after 10 rounds of searches,
   is also coerced: the response goes on as after tools, with none to run.
   Without a search result it would send the same request again, so it ends."
  [stop-reason content-blocks]
  (cond
    (and (= "pause_turn" stop-reason)
         (some #(= "web_search_tool_result" (:type %)) (vals content-blocks)))
    "tool_use"

    (and (contains? #{"end_turn" "stop"} stop-reason)
         (some #(= "tool_use" (:type %)) (vals content-blocks)))
    (do
      (logger/warn logger-tag (format "Provider reported stop_reason '%s' with pending tool calls, coercing to 'tool_use'" stop-reason))
      "tool_use")

    :else
    stop-reason))

(defn ^:private start-or-delta-tokens
  "Prefers the count reported at message_start, which reflects the context sent,
   over the message_delta one, which is cumulative across server tool sub-requests
   (web search) and inflates the context counter (#307).
   Falls back to the message_delta count when message_start reported it as missing
   or zero, as anthropic-compatible endpoints like Z.AI do (#604)."
  [start-tokens delta-tokens]
  (if (and start-tokens (pos? start-tokens))
    start-tokens
    (or delta-tokens start-tokens)))

(defn chat!
  [{:keys [model user-messages instructions max-output-tokens
           api-url api-key auth-type url-relative-path reason? past-messages
           tools web-search mid-conversation-system? extra-payload extra-headers supports-image? http-client cancelled?
           response-headers-timeout-seconds stream-idle-timeout-seconds cache-retention]}
   {:keys [on-message-received on-error on-reason on-prepare-tool-call on-tools-called on-usage-updated on-server-web-search
           on-response-headers retry-request] :as callbacks}]
  (let [messages (-> (concat past-messages (fix-non-thinking-assistant-messages user-messages))
                     group-parallel-tool-calls
                     (normalize-messages supports-image?)
                     merge-adjacent-assistants
                     merge-adjacent-tool-results
                     omit-oversized-images)
        stream? (boolean callbacks)
        cache-control (cache-control-value api-url cache-retention)
        {:keys [static dynamic]} (if (map? instructions)
                                    instructions
                                    {:static instructions :dynamic nil})
        ;; Opus 4.8+ accepts `role: system` entries inside the messages array.
        ;; When supported, the volatile dynamic instructions move out of the
        ;; cached :system prefix into a trailing system message, so a changing
        ;; dynamic block no longer invalidates the cached conversation history.
        mid-system? (and mid-conversation-system?
                         (not (string/blank? dynamic))
                         (= "user" (:role (last messages))))
        ;; Send the Claude Code identity block only with subscription (OAuth)
        ;; tokens. With an API key, Anthropic rejects a request carrying it
        ;; with "credit balance is too low", even when the key has credits.
        system-blocks (cond-> []
                        (= :auth/oauth auth-type)
                        (conj {:type "text" :text "You are Claude Code, Anthropic's official CLI for Claude."})

                        :always
                        (conj {:type "text" :text static :cache_control cache-control})

                        (and (not (string/blank? dynamic)) (not mid-system?))
                        (conj {:type "text" :text dynamic :cache_control cache-control}))
        body (merge
              (assoc-some
               {:model model
                :messages (finalize-messages messages cache-control mid-system? dynamic)
                :max_tokens (or max-output-tokens 32000)
                :stream stream?
                :tools (add-cache-to-last-tool (->tools tools web-search) cache-control)
                :system system-blocks}
               :thinking (when reason?
                           {:type "enabled" :budget_tokens 2048}))
              extra-payload)
        make-on-stream
        (fn make-on-stream [on-error]
          ;; Each HTTP attempt owns its parser state, including while parent
          ;; streams remain suspended inside on-tools-called continuations.
          (let [context-usage* (atom nil)
                has-content?* (atom false)
                has-stop-reason?* (atom false)]
            (fn [event data content-block* reason-id*]
              (case event
              "message_start" (do
                                (reset! has-content?* false)
                                (reset! has-stop-reason?* false)
                                (let [usage (-> data :message :usage)]
                                  (reset! context-usage*
                                          {:input-tokens (or (:input_tokens usage) 0)
                                           :cache-creation-input-tokens (or (:cache_creation_input_tokens usage) 0)
                                           :cache-read-input-tokens (or (:cache_read_input_tokens usage) 0)})))
              "content_block_start" (case (-> data :content_block :type)
                                      "thinking" (let [new-id (str (random-uuid))]
                                                   (reset! reason-id* new-id)
                                                   (on-reason {:status :started
                                                               :id new-id})
                                                   (swap! content-block* assoc (:index data) (:content_block data)))
                                      "redacted_thinking" (let [new-id (str (random-uuid))]
                                                            (reset! reason-id* new-id)
                                                            (on-reason {:status :started
                                                                        :id new-id
                                                                        :redacted? true
                                                                        :data (-> data :content_block :data)})
                                                            (swap! content-block* assoc (:index data) (:content_block data)))
                                      "tool_use" (do
                                                   (reset! has-content?* true)
                                                   (on-prepare-tool-call {:full-name (-> data :content_block :name)
                                                                          :id (-> data :content_block :id)
                                                                          :arguments-text ""})
                                                   (swap! content-block* assoc (:index data) (:content_block data)))
                                      "server_tool_use" (let [content-block (:content_block data)]
                                                          (reset! has-content?* true)
                                                          (swap! content-block* assoc (:index data) content-block)
                                                          (on-server-web-search {:status :started
                                                                                  :id (:id content-block)
                                                                                  :name (:name content-block)
                                                                                  :input (:input content-block)}))
                                      "web_search_tool_result" (let [content-block (:content_block data)
                                                                     results (keep (fn [{:keys [type title url]}]
                                                                                     (when (= "web_search_result" type)
                                                                                       {:title title :url url}))
                                                                                   (:content content-block))]
                                                                 (swap! content-block* assoc (:index data) content-block)
                                                                 (on-server-web-search {:status :finished
                                                                                        :id (:tool_use_id content-block)
                                                                                        :output results
                                                                                        :raw-content (:content content-block)}))
                                      nil)
              "content_block_delta" (case (-> data :delta :type)
                                      "text_delta" (do
                                                     (reset! has-content?* true)
                                                     (on-message-received {:type :text
                                                                           :text (-> data :delta :text)}))
                                      "input_json_delta" (let [text (-> data :delta :partial_json)
                                                               _ (swap! content-block* update-in [(:index data) :input-json] str text)
                                                               content-block (get @content-block* (:index data))]
                                                           (when (= "tool_use" (:type content-block))
                                                             (on-prepare-tool-call {:full-name (:name content-block)
                                                                                    :id (:id content-block)
                                                                                    :arguments-text text})))
                                      "citations_delta" (case (-> data :delta :citation :type)
                                                          "web_search_result_location" (on-message-received
                                                                                        {:type :url
                                                                                         :title (-> data :delta :citation :title)
                                                                                         :url (-> data :delta :citation :url)})
                                                          nil)
                                      ;; Claude 5.6 models send their summarized thinking after
                                      ;; reasoning, and an empty delta about once a second until
                                      ;; then: it only keeps the stream alive (`base-request!`
                                      ;; resets the idle timer on any event but pings).
                                      "thinking_delta" (let [text (-> data :delta :thinking)]
                                                         (when (seq text)
                                                           (on-reason {:status :thinking
                                                                       :id @reason-id*
                                                                       :text text})))
                                      "signature_delta" (on-reason {:status :finished
                                                                    :external-id (-> data :delta :signature)
                                                                    :id @reason-id*})
                                      nil)
              "content_block_stop" (when-let [content-block (get @content-block* (:index data))]
                                    (case (:type content-block)
                                      "redacted_thinking" (on-reason {:status :finished
                                                                      :id @reason-id*})
                                      "server_tool_use" (let [input (or (some-> (:input-json content-block) json/parse-string)
                                                                        (:input content-block)
                                                                        {})]
                                                          (swap! content-block* assoc-in [(:index data) :input] input)
                                                          (on-server-web-search {:status :input-ready
                                                                                 :id (:id content-block)
                                                                                 :name (:name content-block)
                                                                                 :input input}))
                                      nil))
              "message_delta" (do
                                (when (-> data :delta :stop_reason)
                                  (reset! has-stop-reason?* true))
                                (when-let [usage (and (-> data :delta :stop_reason)
                                                      (:usage data))]
                                  (let [ctx @context-usage*]
                                    (on-usage-updated {:input-tokens (start-or-delta-tokens (:input-tokens ctx) (:input_tokens usage))
                                                       :input-cache-creation-tokens (start-or-delta-tokens (:cache-creation-input-tokens ctx) (:cache_creation_input_tokens usage))
                                                       :input-cache-read-tokens (start-or-delta-tokens (:cache-read-input-tokens ctx) (:cache_read_input_tokens usage))
                                                       :output-tokens (:output_tokens usage)})))
                                (case (normalize-stop-reason (-> data :delta :stop_reason) @content-block*)
                                  "tool_use" (let [content-blocks (map val (sort-by key @content-block*))
                                                   tool-calls (keep
                                                               (fn [content-block]
                                                                 (when (= "tool_use" (:type content-block))
                                                                   (merge {:id (:id content-block)
                                                                           :full-name (:name content-block)}
                                                                          (llm-util/parse-tool-call-arguments (:input-json content-block)))))
                                                               content-blocks)]
                                               (when-let [{:keys [new-messages tools fresh-api-key]} (on-tools-called tool-calls)]
                                                 (let [messages (-> new-messages
                                                                    message-sanitize/sanitize-outbound-messages
                                                                    (add-waiting-searches content-blocks)
                                                                    group-parallel-tool-calls
                                                                    (normalize-messages supports-image?)
                                                                    merge-adjacent-assistants
                                                                    merge-adjacent-tool-results
                                                                    omit-oversized-images
                                                                    (finalize-messages cache-control mid-system? dynamic))]
                                                   (reset! content-block* {})
                                                   (request-with-retry!
                                                    {:rid (llm-util/gen-rid)
                                                     :body (assoc body
                                                                  :messages messages
                                                                  :tools (or (:tools extra-payload)
                                                                             (->tools tools web-search)))
                                                     :api-url api-url
                                                     :api-key (or fresh-api-key api-key)
                                                     :http-client http-client
                                                     :extra-headers extra-headers
                                                     :auth-type auth-type
                                                     :url-relative-path url-relative-path
                                                     :content-block* (atom nil)
                                                     :cancelled? cancelled?
                                                     :on-error on-error
                                                     :on-response-headers on-response-headers
                                                     :make-on-stream make-on-stream
                                                     :retry-request retry-request
                                                     :response-headers-timeout-seconds response-headers-timeout-seconds
                                                     :stream-idle-timeout-seconds stream-idle-timeout-seconds}))))
                                  "end_turn" (if @has-content?*
                                               (do
                                                 (reset! content-block* {})
                                                 (on-message-received {:type :finish
                                                                       :finish-reason (-> data :delta :stop_reason)}))
                                               (throw (ex-info "Stream ended with empty response"
                                                               {:error/type :premature-stop})))
                                  "max_tokens" (let [usage (:usage data)
                                                     requested-max-tokens (or max-output-tokens 32000)]
                                                 (if (max-tokens-input-overflow? usage requested-max-tokens)
                                                   (on-error {:error/type :context-overflow
                                                              :message (format "Context overflow detected (input_tokens=%d, output_tokens=%d, max_tokens=%d)"
                                                                               (or (:input_tokens usage) 0)
                                                                               (or (:output_tokens usage) 0)
                                                                               requested-max-tokens)})
                                                   (on-message-received {:type :limit-reached
                                                                         :tokens usage})))
                                  "refusal" (let [stop-details (-> data :delta :stop_details)]
                                              (reset! content-block* {})
                                              (on-message-received {:type :refusal
                                                                    :category (:category stop-details)
                                                                    :explanation (:explanation stop-details)}))
                                  nil))
              "message_stop" (when-not @has-stop-reason?*
                               (if @has-content?*
                                 (on-message-received {:type :finish
                                                       :finish-reason "end_turn"
                                                       :premature? true})
                                 (throw (ex-info "Stream ended without completion"
                                                 {:error/type :premature-stop}))))
              "error" (on-error (cond-> {:message (format "\nAnthropic error response: %s" (:error data))}
                                  (contains? transient-stream-error-types (-> data :error :type))
                                  (assoc :error/type :overloaded)))
              nil))))]
    (base-request!
     {:rid (llm-util/gen-rid)
      :body body
      :api-url api-url
      :api-key api-key
      :http-client http-client
      :extra-headers extra-headers
      :auth-type auth-type
      :url-relative-path url-relative-path
      :content-block* (atom nil)
      :cancelled? cancelled?
      :on-error on-error
      :on-response-headers on-response-headers
      :on-stream (when stream? (make-on-stream on-error))
      :response-headers-timeout-seconds response-headers-timeout-seconds
      :stream-idle-timeout-seconds stream-idle-timeout-seconds})))

(def ^:private oauth-usage-url "https://api.anthropic.com/api/oauth/usage")

(defn ^:private quota-windows
  "Claude subscription windows from `anthropic-ratelimit-unified-<window>-*`
   headers (e.g. 5h and 7d), utilization being a 0-1 fraction and resets
   epoch seconds: the declaration's `:quota :headers`."
  [headers]
  (keep (fn [[k v]]
          (when-let [[_ id] (re-matches #"anthropic-ratelimit-unified-(\d+[a-z]+)-utilization" k)]
            (when-let [utilization (llm-util/parse-number v)]
              (assoc-some
               {:id id
                :label id
                :used-percent (llm-util/round1 (* 100 utilization))}
               :resets-at (some-> (get headers (str "anthropic-ratelimit-unified-" id "-reset")) llm-util/parse-number long)
               :window-minutes (llm-util/duration-id->minutes id)))))
        headers))

(def ^:private number-words
  {"one" 1 "two" 2 "three" 3 "four" 4 "five" 5 "six" 6 "seven" 7
   "eight" 8 "nine" 9 "ten" 10 "eleven" 11 "twelve" 12})

(def ^:private unit-minutes
  {"minute" 1 "minutes" 1 "hour" 60 "hours" 60
   "day" 1440 "days" 1440 "week" 10080 "weeks" 10080})

(defn ^:private usage->windows
  "Quota windows from Claude's `api/oauth/usage` response, keyed by their
   duration (e.g. `five_hour`, `seven_day`, `seven_day_opus`), with
   utilization as a 0-100 percentage and ISO-8601 resets."
  [body]
  (keep (fn [[k v]]
          (let [[amount unit & scope] (string/split (name k) #"_")
                n (or (get number-words amount) (some-> amount parse-long))
                unit-mins (get unit-minutes unit)
                utilization (when (map? v) (llm-util/parse-number (:utilization v)))]
            (when (and n unit-mins utilization)
              (let [minutes (* n unit-mins)
                    duration (llm-util/minutes->label minutes)
                    scope (when (seq scope) (string/join " " scope))]
                (assoc-some
                 {:id (cond-> duration scope (str "-" (string/replace scope " " "-")))
                  :label (cond-> duration scope (str " " (string/capitalize scope)))
                  :used-percent (llm-util/round1 utilization)
                  :window-minutes minutes}
                 :resets-at (llm-util/->epoch-seconds (:resets_at v)))))))
        body))

(defn ^:private fetch-quota
  "`:quota :fetch`: the subscription's usage windows."
  [{:keys [provider-auth]}]
  (let [{:keys [status body]} (http/get oauth-usage-url
                                        {:headers {"Authorization" (str "Bearer " (:api-key provider-auth))
                                                   "anthropic-beta" "oauth-2025-04-20"}
                                         :throw-exceptions? false
                                         :as :json
                                         :http-client (client/merge-with-global-http-client {})
                                         :timeout 10000})]
    (if (= 200 status)
      (usage->windows body)
      (throw (ex-info (format "Anthropic usage endpoint returned status %s" status) {:status status})))))

;; --- Transcription (eca/transcription's `:transcription`)
;;
;; A Claude subscription login transcribes through the speech-to-text
;; websocket Claude Code's /voice uses: `voice_stream` on api.anthropic.com.
;; It isn't a public API, and Anthropic's API has no audio: an API key can't
;; transcribe.
;;
;; The protocol, as Claude Code speaks it: the client sends `KeepAlive`, the
;; recording as binary frames of 16 kHz mono 16-bit PCM, then `CloseStream`;
;; the server answers `TranscriptText`/`TranscriptInterim` (the utterance so
;; far, each replacing the last), `TranscriptEndpoint` (the utterance is
;; done) and `TranscriptError`.

(def ^:private voice-stream-path "/api/ws/speech_to_text/voice_stream")

(def ^:private claude-code-version
  "The Claude Code version ECA presents as to voice_stream."
  "2.1.304")

(def ^:private voice-sample-rate 16000)

(def ^:private voice-chunk-bytes
  "100 ms of 16 kHz mono 16-bit audio, as Claude Code sends it."
  3200)

(def ^:private voice-pace
  "How much faster than real time the recording goes out: the server
   transcribes at about that speed, so sending faster ends no sooner."
  4.0)

(def ^:private voice-connect-timeout-ms 15000)
(def ^:private voice-send-timeout-ms 30000)

(def ^:private voice-idle-timeout-ms
  "After `CloseStream`, how long without a message ends the wait."
  10000)

(defn ^:private fail-transcription!
  "Stops the transcription with `message`, the error the user sees."
  [message]
  (throw (ex-info message {:error-response {:type "error" :message message}})))

(defn ^:private u8 ^long [^bytes bs ^long i]
  (bit-and (long (aget bs i)) 0xff))

(defn ^:private le16 ^long [^bytes bs ^long i]
  (bit-or (u8 bs i) (bit-shift-left (u8 bs (inc i)) 8)))

(defn ^:private le32 ^long [^bytes bs ^long i]
  (bit-or (le16 bs i) (bit-shift-left (le16 bs (+ i 2)) 16)))

(defn ^:private fourcc
  "The 4-letter id at `i`, as RIFF chunks start with."
  [^bytes bs ^long i]
  (String. bs (int i) (int 4) "US-ASCII"))

(defn ^:private parse-wav
  "The format and samples of the WAV file `audio`: `{:format :channels
   :sample-rate :bits :pcm}`, or nil when it isn't one. A data chunk whose
   size wasn't written (a recorder stopped abruptly) runs to the end."
  [^bytes audio]
  (let [n (alength audio)]
    (when (and (>= n 12) (= "RIFF" (fourcc audio 0)) (= "WAVE" (fourcc audio 8)))
      (loop [i 12 fmt nil]
        (when (<= (+ i 8) n)
          (let [id (fourcc audio i)
                size (le32 audio (+ i 4))
                body (+ i 8)
                next-chunk (+ body size (rem size 2))]
            (cond
              (and (= "fmt " id) (<= (+ body 16) n))
              (recur next-chunk {:format (le16 audio body)
                                 :channels (le16 audio (+ body 2))
                                 :sample-rate (le32 audio (+ body 4))
                                 :bits (le16 audio (+ body 14))})

              (= "data" id)
              (when fmt
                (let [end (if (or (zero? size) (> (+ body size) n)) n (+ body size))]
                  (assoc fmt :pcm (Arrays/copyOfRange audio (int body) (int end)))))

              :else (recur next-chunk fmt))))))))

(defn ^:private pcm-16k-mono
  "The samples of the WAV `audio` when it's 16 kHz mono 16-bit PCM, as
   voice_stream takes them, else `fail-transcription!`s saying what it is."
  ^bytes [^bytes audio]
  (let [{audio-format :format :keys [channels sample-rate bits pcm] :as wav} (parse-wav audio)]
    (cond
      (nil? wav)
      (fail-transcription! "Anthropic transcribes WAV recordings only, and this one isn't a WAV file.")

      (not (#{1 0xFFFE} audio-format))
      (fail-transcription! "Anthropic transcribes uncompressed (PCM) WAV recordings only.")

      (not (and (= 1 channels) (= 16000 sample-rate) (= 16 bits)))
      (fail-transcription! (format "Anthropic transcribes 16 kHz mono 16-bit recordings only, and this one is %s Hz, %s channel(s), %s-bit."
                                   sample-rate channels bits))

      :else pcm)))

(defn ^:private voice-error-text [{:keys [description error_code message error]}]
  (or (some #(when (and (string? %) (not (string/blank? %))) %)
            [description error_code message error (when (map? error) (:message error))])
      "unknown error"))

(defn ^:private transcript-step
  "`state` after voice_stream's `message`, as Claude Code reads them:
   `:final`, the utterances done; `:pending`, the one in progress; `:error`;
   `:done?` once an endpoint came after `CloseStream` (`:closing?`)."
  [state {:keys [type data] :as message}]
  (let [flush (fn [{:keys [pending] :as s}]
                (cond-> (assoc s :pending "")
                  (not (string/blank? pending)) (update :final (fnil conj []) (string/trim pending))))]
    (case type
      ("TranscriptText" "TranscriptInterim") (if (string/blank? data) state (assoc state :pending data))
      "TranscriptEndpoint" (cond-> (flush state)
                             (:closing? state) (assoc :done? true))
      ("TranscriptError" "error") (assoc (flush state) :error (voice-error-text message))
      state)))

(defn ^:private transcript-text [{:keys [final pending]}]
  (string/join " " (cond-> (vec final)
                     (not (string/blank? pending)) (conj (string/trim pending)))))

(defn ^:private voice-stream-url
  "voice_stream's URL on the host of the provider's `api-url`."
  [api-url language]
  (str (-> (or (not-empty api-url) "https://api.anthropic.com")
           (string/replace #"/+$" "")
           (string/replace #"^http" "ws"))
       voice-stream-path
       "?encoding=linear16&sample_rate=" voice-sample-rate "&channels=1"
       "&endpointing_ms=300&utterance_end_ms=1000"
       "&language=" (URLEncoder/encode (str (or (not-empty language) "en")) "UTF-8")
       "&use_conversation_engine=true"))

(defn ^:private voice-stream-headers [api-key]
  {"Authorization" (str "Bearer " api-key)
   "User-Agent" (str "claude-cli/" claude-code-version " (external, cli)")
   "x-app" "cli"
   "anthropic-client-platform" "claude_code_cli"})

(defn ^:private voice-stream-refused-message [status]
  (case (long status)
    (401 403) (str "Anthropic rejected the Claude login (" status "). Log in again with /login anthropic.")
    404 "Anthropic's speech-to-text isn't where ECA expects it (404): it isn't a public API, so it may have moved."
    (str "Anthropic's speech-to-text refused the connection (" status ").")))

(defn ^:private connect-voice-stream!
  "Opens voice_stream, its events folded into `state*`, `on-event` called
   after each one."
  ^WebSocket [url api-key state* on-event]
  (let [text (StringBuilder.)
        listener {:on-message (fn [_ data last?]
                                (when (instance? CharSequence data)
                                  (when-let [message (locking text
                                                       (.append text ^CharSequence data)
                                                       (when last?
                                                         (let [s (str text)]
                                                           (.setLength text 0)
                                                           s)))]
                                    (when-let [parsed (try (json/parse-string message true) (catch Exception _ nil))]
                                      (when (map? parsed)
                                        (swap! state* transcript-step parsed)))
                                    (on-event))))
                  :on-close (fn [_ status reason]
                              (swap! state* assoc :closed {:status status :reason reason})
                              (on-event))
                  :on-error (fn [_ e]
                              (swap! state* assoc :failure e)
                              (on-event))}]
    (try
      (.get ^CompletableFuture
       (ws/websocket url (assoc listener
                                :headers (voice-stream-headers api-key)
                                :http-client (http/build-http-client (client/merge-with-global-http-client {}))
                                :connect-timeout voice-connect-timeout-ms))
            (long (+ voice-connect-timeout-ms 5000)) TimeUnit/MILLISECONDS)
      (catch ExecutionException e
        (let [cause (or (.getCause e) e)]
          (if (instance? WebSocketHandshakeException cause)
            (fail-transcription! (voice-stream-refused-message (.statusCode (.getResponse ^WebSocketHandshakeException cause))))
            (fail-transcription! (str "Could not reach Anthropic's speech-to-text: " (or (ex-message cause) (str cause)))))))
      (catch TimeoutException _
        (fail-transcription! "Anthropic's speech-to-text didn't answer in time.")))))

(defn ^:private voice-stream-send! [socket data]
  (.get ^CompletableFuture (ws/send! socket data) (long voice-send-timeout-ms) TimeUnit/MILLISECONDS))

(defn ^:private voice-stream-failure
  "Why the stream ended early, from what the server said, else `e`."
  [state ^Throwable e]
  (let [{:keys [error closed]} state]
    (cond
      error (str "Anthropic couldn't transcribe the recording: " error)
      (and closed (= 1008 (:status closed))) (str "Anthropic rejected the Claude login (" (:reason closed) "). Log in again with /login anthropic.")
      closed (str "Anthropic's speech-to-text closed the connection (" (:status closed) " " (:reason closed) ").")
      :else (str "The connection to Anthropic's speech-to-text failed: " (or (some-> e ex-message) e)))))

(def ^:private voice-done-grace-ms
  "How long the final endpoint waits for the socket to close: the server
   may send more of the transcript after it, e.g. another utterance, then
   closes."
  500)

(defn ^:private await-transcript!
  "Waits for the transcript once `CloseStream` went out: until the socket
   closes or fails, `voice-done-grace-ms` after the final endpoint,
   `voice-idle-timeout-ms` without a message, or `cap-ms`."
  [state* events cap-ms]
  (let [deadline (+ (System/currentTimeMillis) (long cap-ms))]
    (loop [idle-since (System/currentTimeMillis) seen @events done-at nil]
      (let [{:keys [done? closed failure]} @state*
            now (System/currentTimeMillis)
            done-at (or done-at (when done? now))]
        (when-not (or closed failure
                      (and done-at (>= (- now (long done-at)) (long voice-done-grace-ms)))
                      (>= now deadline)
                      (>= (- now idle-since) (long voice-idle-timeout-ms)))
          (Thread/sleep 50)
          (let [current @events]
            (recur (if (= current seen) idle-since (System/currentTimeMillis)) current done-at)))))))

(defn ^:private transcribe-audio
  "`:transcription :transcribe` of a Claude subscription login: streams the
   recording to voice_stream at `voice-pace`, and gives its transcript."
  [{:keys [api-key api-url]} {:keys [audio mime-type language]}]
  (when-not (= "audio/wav" mime-type)
    (fail-transcription! "Anthropic transcribes WAV recordings only (16 kHz, mono, 16-bit)."))
  (let [pcm (pcm-16k-mono audio)
        state* (atom {:final [] :pending ""})
        events (atom 0)
        ^WebSocket socket (connect-voice-stream! (voice-stream-url api-url language) api-key state* #(swap! events inc))
        chunk-ms (/ (* 1000.0 voice-chunk-bytes) (* 2 voice-sample-rate) voice-pace)
        audio-ms (/ (* 1000.0 (alength pcm)) (* 2 voice-sample-rate))]
    (try
      (try
        (voice-stream-send! socket (json/generate-string {:type "KeepAlive"}))
        (let [start (System/currentTimeMillis)]
          (doseq [[i offset] (map-indexed vector (range 0 (alength pcm) voice-chunk-bytes))]
            (voice-stream-send! socket (Arrays/copyOfRange pcm (int offset) (int (min (alength pcm) (+ offset voice-chunk-bytes)))))
            (let [wait (- (+ start (* (inc i) chunk-ms)) (System/currentTimeMillis))]
              (when (pos? wait) (Thread/sleep (long wait))))))
        (voice-stream-send! socket (json/generate-string {:type "CloseStream"}))
        ;; an endpoint from now on is the last one
        (swap! state* assoc :closing? true)
        (catch ExecutionException e
          (fail-transcription! (voice-stream-failure @state* (.getCause e))))
        (catch TimeoutException e
          (fail-transcription! (voice-stream-failure @state* e))))
      (await-transcript! state* events (+ 30000 audio-ms))
      (let [{:keys [error done? closed failure] :as state} @state*]
        (cond
          error (fail-transcription! (voice-stream-failure state nil))
          (and (not done?) failure) (fail-transcription! (voice-stream-failure state failure))
          (and (not done?) closed (not= 1000 (:status closed))) (fail-transcription! (voice-stream-failure state nil))
          :else (do (when-not done?
                      (logger/info logger-tag "No final endpoint from voice_stream: using the text so far"))
                    {:text (transcript-text state)})))
      (finally
        (ws/abort! socket)))))

(defn ^:private transcription-supported?
  "`:transcription :supported?`: only a subscription login (OAuth)
   transcribes, as voice_stream takes Claude logins only."
  [{:keys [auth-type]}]
  (= :auth/oauth auth-type))

(def ^:private client-id "9d1c250a-e61b-44d9-88ed-5944d1962f5e")

(defn ^:private oauth-url [mode]
  (let [url (str (if (= :console mode) "https://console.anthropic.com" "https://claude.ai") "/oauth/authorize")
        {:keys [challenge verifier]} (oauth/generate-pkce)]
    {:verifier verifier
     :url (str url "?" (ring.util/form-encode {:code true
                                               :client_id client-id
                                               :response_type "code"
                                               :redirect_uri "https://console.anthropic.com/oauth/code/callback"
                                               :scope "org:create_api_key user:profile user:inference"
                                               :code_challenge challenge
                                               :code_challenge_method "S256"
                                               :state verifier}))}))

(def ^:private oauth-token-url
  "https://console.anthropic.com/v1/oauth/token")

(defn ^:private oauth-authorize [code verifier]
  (let [[code state] (string/split code #"#")
        url oauth-token-url
        body {:grant_type "authorization_code"
              :code code
              :state state
              :client_id client-id
              :redirect_uri "https://console.anthropic.com/oauth/code/callback"
              :code_verifier verifier}
        {:keys [status body]} (http/post
                               url
                               {:headers {"Content-Type" "application/json"}
                                :body (json/generate-string body)
                                :http-client (client/merge-with-global-http-client {})
                                :as :json})]
    (if (= 200 status)
      {:refresh-token (:refresh_token body)
       :access-token (:access_token body)
       :expires-at (+ (quot (System/currentTimeMillis) 1000) (:expires_in body))}
      (throw (ex-info (format "Anthropic token exchange failed: %s" (pr-str body))
                      {:status status
                       :body body})))))

(defn ^:private oauth-refresh [refresh-token]
  (let [url oauth-token-url
        body {:grant_type "refresh_token"
              :refresh_token refresh-token
              :client_id client-id}
        {:keys [status body]} (http/post
                               url
                               {:headers {"Content-Type" "application/json"}
                                :body (json/generate-string body)
                                :throw-exceptions? false
                                :http-client (client/merge-with-global-http-client {})
                                :as :json})]
    (if (= 200 status)
      {:refresh-token (:refresh_token body)
       :access-token (:access_token body)
       :expires-at (+ (quot (System/currentTimeMillis) 1000) (:expires_in body))}
      (throw (ex-info (format "Anthropic refresh token failed: %s" (pr-str body))
                      {:status status
                       :body body})))))

(def ^:private create-api-key-url
  "https://api.anthropic.com/api/oauth/claude_cli/create_api_key")

(defn ^:private create-api-key [access-token]
  (let [url create-api-key-url
        {:keys [status body]} (http/post
                               url
                               {:headers {"Authorization" (str "Bearer " access-token)
                                          "Content-Type" "application/x-www-form-urlencoded"
                                          "Accept" "application/json, text/plain, */*"}
                                :http-client (client/merge-with-global-http-client {})
                                :as :json})]
    (if (= 200 status)
      (let [raw-key (:raw_key body)]
        (when-not (string/blank? raw-key)
          raw-key))
      (throw (ex-info (format "Anthropic create API token failed: %s" (pr-str body))
                      {:status status
                       :body body})))))

;; --- Settings-based login (providers/login flow) ---

(defn ^:private start-max-login!
  "The `max` login method's `:start`: OAuth, for a Claude subscription."
  [provider db* _config _done!]
  (let [{:keys [verifier url]} (oauth-url :max)]
    (swap! db* assoc-in [:auth provider] {:step :login/waiting-provider-code
                                          :mode :max
                                          :verifier verifier})
    {:action "authorize"
     :url url
     :message "Complete authentication in your browser, then paste the authorization code"
     :fields [{:key "code" :label "Authorization code" :type "text"}]}))

(defn ^:private start-console-login!
  "The `console` login method's `:start`: OAuth, creating an API key."
  [provider db* _config _done!]
  (let [{:keys [verifier url]} (oauth-url :console)]
    (swap! db* assoc-in [:auth provider] {:step :login/waiting-provider-code
                                          :mode :console
                                          :verifier verifier})
    {:action "authorize"
     :url url
     :message "Complete authentication in your browser, then paste the authorization code"
     :fields [{:key "code" :label "Authorization code" :type "text"}]}))

(defn ^:private complete-oauth-code!
  "`:login :complete-oauth-code`: the code pasted after the browser login."
  [provider data db* _config done!]
  (let [code (:code data)
        {:keys [mode verifier]} (get-in @db* [:auth provider])]
    (case mode
      :console
      (let [{:keys [access-token]} (oauth-authorize code verifier)
            raw-key (create-api-key access-token)]
        (swap! db* update-in [:auth provider] merge {:step :login/done
                                                     :type :auth/token
                                                     :api-key raw-key}))
      :max
      (let [{:keys [access-token refresh-token expires-at]} (oauth-authorize code verifier)]
        (swap! db* update-in [:auth provider] merge {:step :login/done
                                                     :type :auth/oauth
                                                     :refresh-token refresh-token
                                                     :api-key access-token
                                                     :expires-at expires-at})))
    (done!)
    {:action "done"}))

;; --- Chat-based login (legacy /login command) ---

(defn ^:private start-step [{:keys [db* chat-id provider send-msg! ask!]}]
  (swap! db* assoc-in [:chats chat-id :login-provider] provider)
  (swap! db* assoc-in [:auth provider] {:step :login/waiting-login-method})
  (if ask!
    (ask! {:question "Select the Anthropic login method:"
           :options [{:label "max" :description "Claude Pro/Max (for claude.ai accounts, subscription)"}
                     {:label "console" :description "Automatically create API Key and use it (non subscription)"}
                     {:label "manual" :description "Manually enter API Key (non subscriptions)"}]})
    (send-msg! (multi-str "Now, inform the login method:"
                          ""
                          "- max: Claude Pro/Max (for claude.ai accounts, subscription)"
                          "- console: Automatically create API Key and use it (non subscription)"
                          "- manual: Manually enter API Key (non subscriptions)"))))

(defn ^:private waiting-login-method-step [{:keys [db* input provider send-msg!]}]
  (case input
    "max"
    (let [{:keys [verifier url]} (oauth-url :max)]
      (swap! db* assoc-in [:auth provider] {:step :login/waiting-provider-code
                                            :mode :max
                                            :verifier verifier})
      (send-msg! (format "Open your browser at: [Anthropic login](%s)\n\nAuthenticate at Anthropic, then paste the code generated in the chat and send it to continue the authentication."
                         url)))
    "console"
    (let [{:keys [verifier url]} (oauth-url :console)]
      (swap! db* assoc-in [:auth provider] {:step :login/waiting-provider-code
                                            :mode :console
                                            :verifier verifier})
      (send-msg! (format "Open your browser at: [Anthropic login](%s)\n\nAuthenticate at Anthropic, then paste the code generated in the chat and send it to continue the authentication."
                         url)))
    "manual"
    (do
      (swap! db* assoc-in [:auth provider] {:step :login/waiting-api-key
                                            :mode :manual})
      (send-msg! "Paste your Anthropic API Key"))
    (send-msg! (format "Unknown login method '%s'. Inform one of the options: max, console, manual" input))))

(defn ^:private waiting-provider-code-step [{:keys [db* input provider login-done!]}]
  (let [provider-code input
        {:keys [mode verifier]} (get-in @db* [:auth provider])]
    (case mode
      :console
      (let [{:keys [access-token]} (oauth-authorize provider-code verifier)
            api-key (create-api-key access-token)]
        (swap! db* update-in [:auth provider] merge {:step :login/done
                                                     :type :auth/token
                                                     :api-key api-key})
        (login-done!))
      :max
      (let [{:keys [access-token refresh-token expires-at]} (oauth-authorize provider-code verifier)]
        (swap! db* update-in [:auth provider] merge {:step :login/done
                                                     :type :auth/oauth
                                                     :refresh-token refresh-token
                                                     :api-key access-token
                                                     :expires-at expires-at})
        (login-done!)))))

(defn ^:private waiting-api-key-step [{:keys [db* input provider send-msg! login-done!]}]
  (if (string/starts-with? input "sk-")
    (do
      (config/update-global-config! {:providers {provider {:key input}}})
      (swap! db* assoc-in [:auth provider] {:step :login/done :type :auth/token})
      (send-msg! (format "API key and models saved to %s" (.getCanonicalPath (config/global-config-file))))
      (login-done!))
    (send-msg! "Invalid API key, it should start with 'sk-'")))

(defn ^:private renew-token-step [{:keys [db* provider]}]
  (let [{:keys [refresh-token]} (get-in @db* [:auth provider])
        {:keys [refresh-token access-token expires-at]} (oauth-refresh refresh-token)]
    (swap! db* update-in [:auth provider] merge {:step :login/done
                                                 :type :auth/oauth
                                                 :refresh-token refresh-token
                                                 :api-key access-token
                                                 :expires-at expires-at})))

(defn ^:private structured-error
  "Parses Anthropic's structured error body, e.g.
   {\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"...\"},\"request_id\":\"...\"}.
   Returns {:code .. :message .. :request-id ..} or nil when not parseable."
  [body]
  (when (string? body)
    (let [parsed (try (json/parse-string body) (catch Exception _ nil))
          error (when (map? parsed) (get parsed "error"))
          code (when (map? error) (get error "type"))
          message (when (map? error) (get error "message"))]
      (when (or code message)
        (cond-> {}
          code (assoc :code code)
          message (assoc :message message)
          (get parsed "request_id") (assoc :request-id (get parsed "request_id")))))))

(defn ^:private enrich-error
  "`:errors :enrich`: the code, message and request id of a structured error body."
  [{:keys [error-data]}]
  (if-let [{:keys [code message request-id]} (structured-error (:body error-data))]
    (cond-> error-data
      code (assoc :code code)
      message (assoc :message (str "Anthropic " (or code "error") ": " message))
      request-id (assoc :request-id request-id))
    error-data))

(defn ^:private unified-reset-ms
  "`:errors :retry-after-ms`: a Claude subscription's session-limit reset, from
   the `anthropic-ratelimit-unified-reset` header (epoch seconds)."
  [{:keys [error-data]}]
  (llm-api.errors/epoch-str->ms
   (llm-api.errors/header-str (:headers error-data) "anthropic-ratelimit-unified-reset")))

(defn ^:private list-models
  "The models of `/v1/models` (the API's `:list-models`): an API key goes as
   `x-api-key`, an OAuth token as a bearer token, with the OAuth beta."
  [_ctx {:keys [provider api-url auth-type api-key extra-headers]}]
  (let [oauth? (= :auth/oauth auth-type)]
    (models/fetch-models-endpoint
     provider
     (join-api-url api-url "/v1/models")
     (client/merge-llm-headers
      (merge
       (assoc-some
        {"Content-Type" "application/json"}
        "anthropic-version" "2023-06-01"
        "x-api-key" (when (and api-key (not oauth?)) api-key)
        "Authorization" (when (and api-key oauth?) (str "Bearer " api-key))
        "anthropic-beta" (when oauth? "oauth-2025-04-20"))
       extra-headers))
     (fn [models-data]
       (not-empty (into {} (keep models/parse-native-model-entry models-data)))))))

(def api-module
  {:id :eca/api-anthropic
   :description "The Anthropic Messages API."
   :apis {"anthropic" {:handler (fn [_ctx request callbacks] (chat! request callbacks))
                       :reasoning-keys [:thinking]
                       :list-models #'list-models}}
   :config-defaults {:variantsByModel (merge m.variants/anthropic-messages m.variants/any-api)}})

(defn messages-request
  "The Messages API's options of a request, from a provider declaration's
   `:request-opts` second argument, with the structured instructions its
   prompt cache uses: eca/anthropic's, and those of providers that send some
   models through this API, like Copilot."
  [{:keys [model instructions user-messages max-output-tokens reason? supports-image? past-messages tools
           web-search model-capabilities extra-payload extra-headers api-url api-key auth-type cancelled?
           provider-config response-headers-timeout-seconds stream-idle-timeout-seconds]}]
  {:model model
   :instructions instructions
   :user-messages user-messages
   :max-output-tokens max-output-tokens
   :reason? reason?
   :supports-image? supports-image?
   :past-messages past-messages
   :tools tools
   :web-search web-search
   :mid-conversation-system? (:mid-conversation-system? model-capabilities)
   :extra-payload extra-payload
   :extra-headers extra-headers
   :api-url api-url
   :api-key api-key
   :auth-type auth-type
   :cancelled? cancelled?
   :cache-retention (:cacheRetention provider-config)
   :response-headers-timeout-seconds response-headers-timeout-seconds
   :stream-idle-timeout-seconds stream-idle-timeout-seconds})

(defn ^:private request-opts
  "A request's options (the declaration's `:request-opts`): the Messages
   API's (see `messages-request`)."
  [_opts request]
  (messages-request request))

(def ^:private default-full-model
  "Claude Sonnet 5.5, Anthropic's everyday model: the default with a key and
   the last resort."
  "anthropic/claude-sonnet-5-5")

(defn ^:private default-model
  "With an Anthropic key, Claude Sonnet 5.5 (the declaration's `:default-model`)."
  [{:keys [db config]}]
  (when (llm-util/provider-api-key "anthropic" (get-in db [:auth "anthropic"]) config)
    default-full-model))

(def ^:private web-search-models
  "Claude models that support the built-in web-search tool (the declaration's
   `:capabilities`): the ones Anthropic's web search docs list. They all take
   the basic `web_search_20250305` that `->tools` sends, which Claude Code
   also sends to every model."
  #{"claude-sonnet-4-5"
    "claude-sonnet-4-6"
    "claude-opus-4.1"
    "claude-opus-4.5"
    "claude-opus-4.6"
    "claude-opus-4-6"
    "claude-haiku-4.5"
    "claude-sonnet-4-5-20250929"
    "claude-sonnet-4-20250514"
    "claude-opus-4-20250514"
    "claude-opus-4-1-20250805"
    "claude-opus-4-5-20251101"
    "claude-opus-4.7"
    "claude-opus-4-7"
    "claude-opus-4.8"
    "claude-opus-4-8"
    "claude-opus-5"
    "claude-opus-5-5"
    "claude-opus-5-6"
    "claude-sonnet-5"
    "claude-sonnet-5-5"
    "claude-sonnet-5-6"
    "claude-fable-5"
    "claude-fable-5-1"
    "claude-fable-5-2"
    "claude-mythos-5"
    "claude-mythos-5-1"
    "claude-mythos-5-2"
    "claude-haiku-4-5-20251001"
    "claude-haiku-5-5"})

(def ^:private mid-conversation-system-models
  "Claude models that accept `role: \"system\"` entries inside the messages
   array (mid-conversation system messages), letting volatile instructions be
   sent after a user turn without invalidating the cached history prefix (the
   declaration's `:capabilities`). Documented for Claude Opus 4.8."
  #{"claude-opus-4.8"
    "claude-opus-4-8"})

(def module
  {:id :eca/anthropic
   :description "Claude models from Anthropic: a Max subscription, a Console key or a pasted key."
   :requires #{:eca/api-anthropic}
   :providers {"anthropic" {:label "Anthropic"
                            :login {:methods [{:key "max" :label "Max (subscription via OAuth)" :start #'start-max-login!}
                                              {:key "console" :label "Console (API key via OAuth)" :start #'start-console-login!}
                                              {:key "manual" :label "Manual (paste API key)"}]
                                    :complete-oauth-code #'complete-oauth-code!
                                    ;; the chat's /login
                                    :steps {:login/start #'start-step
                                            :login/waiting-login-method #'waiting-login-method-step
                                            :login/waiting-provider-code #'waiting-provider-code-step
                                            :login/waiting-api-key #'waiting-api-key-step
                                            :login/renew-token #'renew-token-step}}
                            :quota {:fetch #'fetch-quota :headers #'quota-windows}
                            ;; eca/transcription: a Max login only, through Claude Code's voice_stream
                            :transcription {:supported? #'transcription-supported?
                                            :transcribe #'transcribe-audio}
                            :request-opts #'request-opts
                            :api-fn (constantly :anthropic)
                            ;; Claude Sonnet with a key first; also the last resort
                            :default-model [{:rank 1 :fn #'default-model}
                                            {:rank 100 :decision :default :fn (constantly default-full-model)}]
                            :capabilities {:web-search web-search-models
                                           :mid-conversation-system? mid-conversation-system-models}
                            :errors {:enrich #'enrich-error
                                     :retry-after-ms #'unified-reset-ms}}}
   :config-defaults {:providers {"anthropic" {:api "anthropic"
                                              :url "${env:ANTHROPIC_API_URL:https://api.anthropic.com}"
                                              :key "${env:ANTHROPIC_API_KEY}"
                                              :requiresAuth? true
                                              :models {"claude-sonnet-4-6" {}
                                                       "claude-sonnet-5" {}
                                                       "claude-sonnet-5-5" {}
                                                       "claude-sonnet-5-6" {}
                                                       "claude-opus-4-6" {}
                                                       "claude-opus-4-7" {}
                                                       "claude-opus-4-8" {}
                                                       "claude-opus-5" {}
                                                       "claude-opus-5-5" {}
                                                       "claude-opus-5-6" {}
                                                       "claude-fable-5" {}
                                                       "claude-fable-5-1" {}
                                                       "claude-mythos-5" {}
                                                       "claude-mythos-5-1" {}}}}}})