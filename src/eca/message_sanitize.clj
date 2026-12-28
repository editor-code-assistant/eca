(ns eca.message-sanitize
  "What ECA keeps in a chat message that only ECA reads, and how messages
   leave without it: for providers, titles, exports and clients.")

(set! *warn-on-reflection* true)

(def invalid-tool-call-name
  "The name providers get for a tool call saved with one that can't be a name."
  "invalid_tool_call")

(defn invalid-tool-name?
  "Whether `tool-name`, of no tool ECA knows, can't be a tool's: providers
   refuse a history with it (a 400), so every later request of the chat."
  [tool-name]
  (not (re-matches #"[a-zA-Z0-9_-]{1,64}" (str tool-name))))

(defn ^:private with-sendable-tool-name
  "`message` with `invalid-tool-call-name` if it's a tool call no provider
   takes, in chats saved before ECA rejected these. Looser than
   `invalid-tool-name?`: here the tools aren't known, and some providers take
   longer names, dots and colons."
  [{:keys [role content] :as message}]
  (if (and (contains? #{"tool_call" "tool_call_output"} role)
           (string? (:full-name content))
           (not (re-matches #"[a-zA-Z0-9_.:-]{1,128}" (:full-name content))))
    (assoc-in message [:content :full-name] invalid-tool-call-name)
    message))

(defn module-context?
  "Whether `block`, a message content block, is context a module added: a
   text block with the module's id, `:module`, and maybe its `:data`."
  [block]
  (and (map? block)
       (some? (:module block))
       (contains? #{:text "text"} (:type block))))

(defn ^:private update-blocks
  "`message` with `f` applied to its content blocks: its content, when a
   vector of blocks, or a tool call's output contents."
  [message f]
  (cond
    (sequential? (:content message))
    (update message :content (comp vec f))

    (sequential? (get-in message [:content :output :contents]))
    (update-in message [:content :output :contents] (comp vec f))

    :else message))

(defn without-module-contexts
  "`message` without the contexts modules added, see `module-context?`."
  [message]
  (update-blocks message #(remove module-context? %)))

(defn without-image-payloads
  "For text estimates only: keep image metadata, not the encoded bytes in
   attachments and tool results. The provider reports the actual token count."
  [message]
  (let [strip (fn [block]
                (if (#{:image "image"} (:type block))
                  (dissoc block :base64 :data)
                  block))]
    (update-blocks message #(map strip %))))

(defn strip-internal-message-fields
  "Removes internal ECA metadata from a message map: the top-level
   :created-at, :content-id and :turn-usage (the record of the turn the
   message ends), and the :module and :data of the contexts modules added,
   whose text stays for the model."
  [message]
  (-> (dissoc message :created-at :content-id :turn-usage)
      (update-blocks (fn [blocks]
                       (map #(if (module-context? %) (dissoc % :module :data) %) blocks)))))

(defn sanitize-outbound-message
  "`message` as providers may get it: without internal ECA metadata, and with a
   tool name they accept."
  [message]
  (with-sendable-tool-name (strip-internal-message-fields message)))

(defn sanitize-outbound-messages
  "`sanitize-outbound-message` for a message collection, before provider
   serialization."
  [messages]
  (mapv sanitize-outbound-message messages))
