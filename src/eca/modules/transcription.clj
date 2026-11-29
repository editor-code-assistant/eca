(ns eca.modules.transcription
  "The `:eca/transcription` module: speech to text, for the editors' voice
   dictation. `audio/transcribe` turns a recording into text with the
   provider of the chat's model, and `config/updated` tells clients the
   providers that can (`chat.transcription.providers`), so they offer
   dictation only in the chats whose model is one of theirs.

   A provider transcribes when its declaration (`:providers`) has
   `:transcription`:

   - `:transcribe` `(fn [ctx request])`: `ctx` has `:provider`, `:auth-type`
     (`:auth/oauth` or `:auth/token`), `:api-key`, `:api-url`,
     `:provider-auth` and `:config`; `request` has `:audio` (bytes),
     `:mime-type` (e.g. \"audio/wav\"), `:language` (ISO-639-1, or nil to
     detect it) and `:model` (`transcription.model`, or nil for the
     provider's own). Returns `{:text \"..\"}`, maybe with the `:model` that
     transcribed. An `ex-info` with an `:error-response` `{:message ..}` is
     the error the user sees.
   - `:supported?`, optional `(fn [{:keys [provider auth-type config db]}])`:
     whether this login or key can transcribe, e.g. only a subscription
     login. Every login can by default.

   Only the provider ids that declare it transcribe that way: a provider
   inheriting one (`inherit`) may point at an API without audio. Any provider
   transcribes through an OpenAI-compatible endpoint its config opts into
   (`providers.<name>.transcription.model`, maybe `.url`), e.g. a gateway like
   LiteLLM in front of Anthropic, whenever it doesn't by its declaration."
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [eca.client-http :as client]
   [eca.config :as config]
   [eca.llm-api :as llm-api]
   [eca.llm-api.auth :as llm-api.auth]
   [eca.llm-util :as llm-util]
   [eca.logger :as logger]
   [eca.metrics :as metrics]
   [eca.shared :as shared]
   [hato.client :as http])
  (:import
   [java.util Base64]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[TRANSCRIPTION]")

(def max-audio-bytes
  "The largest recording `audio/transcribe` takes: OpenAI's limit."
  (* 25 1024 1024))

(def ^:private mime-types
  "The audio formats `audio/transcribe` takes, by the names clients may give
   them. 16 kHz mono 16-bit WAV is the one every provider takes."
  {"audio/wav" "audio/wav"
   "audio/x-wav" "audio/wav"
   "audio/wave" "audio/wav"
   "audio/webm" "audio/webm"
   "audio/ogg" "audio/ogg"
   "audio/mpeg" "audio/mpeg"
   "audio/mp3" "audio/mpeg"
   "audio/mp4" "audio/mp4"
   "audio/m4a" "audio/mp4"
   "audio/x-m4a" "audio/mp4"
   "audio/flac" "audio/flac"})

(defn normalize-mime-type
  "`mime-type` as providers get it, without its parameters (`;codecs=opus`):
   one of `mime-types`' values, or nil when it isn't one ECA takes."
  [mime-type]
  (some-> mime-type
          (string/split #";" 2)
          first
          string/trim
          string/lower-case
          mime-types))

(defn ^:private fail!
  "Stops `audio/transcribe` with `message`, the error clients show."
  [message]
  (throw (ex-info message {:error-response {:type "error" :message message}})))

;; --- OpenAI-compatible endpoints (`providers.<name>.transcription`)
;;
;; A provider ECA doesn't transcribe with itself, e.g. a gateway like LiteLLM
;; in front of Anthropic, transcribes through the OpenAI-compatible
;; `/audio/transcriptions` endpoint its config opts into, with a model
;; (`transcription.model`) and the provider's key.

(def ^:private openai-compatible-timeout-ms
  "Uploading and transcribing a long recording takes a while."
  120000)

(def ^:private audio-extensions
  {"audio/wav" "wav" "audio/webm" "webm" "audio/ogg" "ogg"
   "audio/mpeg" "mp3" "audio/mp4" "m4a" "audio/flac" "flac"})

(defn ^:private configured-model
  "The model `provider`'s `transcription.model` config transcribes with, or nil."
  [provider config]
  (shared/not-blank (get-in config [:providers provider :transcription :model])))

(defn transcription-url
  "Where `provider` posts recordings for its OpenAI-compatible endpoint: its
   `transcription.url`, else its URL plus `/v1/audio/transcriptions`, or plus
   `/audio/transcriptions` for `openai-chat` providers, whose URLs end with
   the `/v1`. Nil without either."
  [provider config]
  (or (shared/not-blank (get-in config [:providers provider :transcription :url]))
      (some-> (llm-util/provider-api-url provider config)
              (shared/join-api-url (if (= "openai-chat" (get-in config [:providers provider :api]))
                                     "/audio/transcriptions"
                                     "/v1/audio/transcriptions")))))

(defn ^:private some-text [v]
  (when (string? v)
    (not-empty (string/trim v))))

(defn ^:private error-detail
  "What an error response's `body` says: an OpenAI-style `error.message`, a
   `detail` or `message`, else the body itself, shortened."
  [body]
  (let [parsed (try (json/parse-string (str body) true) (catch Exception _ nil))
        error (when (map? parsed) (:error parsed))]
    (or (when (map? error) (some-text (:message error)))
        (some-text error)
        (when (map? parsed) (or (some-text (:detail parsed)) (some-text (:message parsed))))
        (some-> (some-text (str body)) (#(subs % 0 (min 200 (count %))))))))

(defn ^:private openai-compatible-error-message [provider url status body]
  (let [detail (some->> (error-detail body) (str ": "))]
    (case (long status)
      (401 403) (str provider " rejected the key (" status ")" detail)
      404 (str provider " has no transcription endpoint at " url " (404)" detail
               ". Set providers." provider ".transcription.url to the right one.")
      413 (str "The recording is too large for " provider " (413)" detail)
      429 (str provider " is limiting transcriptions right now (429)" detail)
      (if (>= (long status) 500)
        (str provider " couldn't transcribe the recording (" status ")" detail)
        (str provider " transcription failed (" status ")" detail)))))

(defn ^:private transcribe-openai-compatible
  "`:transcribe` of the providers whose config opts into an OpenAI-compatible
   endpoint: posts the recording, the model and the language there with the
   provider's key and headers, as OpenAI's API takes them."
  [{:keys [provider api-key config]} {:keys [audio mime-type language model]}]
  (let [url (or (transcription-url provider config)
                (fail! (format "Set providers.%s.url or providers.%s.transcription.url to transcribe audio."
                               provider provider)))
        {:keys [status body]}
        (try
          (http/post url (client/multipart-request
                          {:headers (client/merge-llm-headers
                                     (merge (get-in config [:providers provider :extraHeaders])
                                            {"Authorization" (str "Bearer " api-key)}))
                           :multipart (cond-> [{:name "file"
                                                :content audio
                                                :file-name (str "audio." (get audio-extensions mime-type "wav"))
                                                :content-type mime-type}
                                               {:name "model" :content model}
                                               {:name "response_format" :content "json"}]
                                        language (conj {:name "language" :content language}))
                           :throw-exceptions? false
                           :as :string
                           :timeout openai-compatible-timeout-ms
                           :http-client (client/merge-with-global-http-client {})}))
          (catch Exception e
            (fail! (str "Could not reach " provider " to transcribe: " (llm-util/connection-error-message e)))))
        parsed (when (= 200 status)
                 (try (json/parse-string (str body) true) (catch Exception _ nil)))]
    (cond
      (and (map? parsed) (contains? parsed :text)) {:text (str (:text parsed)) :model model}
      (= 200 status) (fail! (str provider " answered the transcription with something ECA doesn't understand."))
      :else (fail! (openai-compatible-error-message provider url status body)))))

(def ^:private openai-compatible
  "The `:transcription` of the providers that opt into an OpenAI-compatible
   endpoint."
  {:transcribe #'transcribe-openai-compatible})

;; --- Which providers transcribe

(defn ^:private provider-transcription
  "The `:transcription` the provider `provider` declares, or nil."
  [provider config]
  (:transcription (llm-util/provider-declaration config provider)))

(defn ^:private provider-credential
  "The auth type and key requests to `provider` use, as `[auth-type api-key]`,
   following `llm-util/provider-api-key`'s precedence; nil without one."
  [provider db config]
  (llm-util/provider-api-key provider (get-in db [:auth provider]) config))

(defn ^:private supported?
  "Whether `provider`'s login or key can transcribe, per its `:supported?`."
  [{:keys [supported?]} provider auth-type db config]
  (or (nil? supported?)
      (boolean
       (try
         (supported? {:provider provider :auth-type auth-type :config config :db db})
         (catch Exception e
           (logger/warn logger-tag (format "Could not tell whether %s transcribes:" provider) (ex-message e))
           false)))))

(defn ^:private usable-transcription
  "How `provider` transcribes with the `auth-type` login or key: the way its
   declaration has, when that login or key can, else the OpenAI-compatible
   endpoint its config opts into; nil when neither."
  [provider auth-type db config]
  (let [declared (provider-transcription provider config)]
    (or (when (and declared (supported? declared provider auth-type db config))
          declared)
        (when (configured-model provider config)
          openai-compatible))))

(defn ^:private provider-available?
  "Whether `provider` transcribes with the login or key the user has."
  [provider db config]
  (boolean
   (when-let [[auth-type api-key] (provider-credential provider db config)]
     (when-not (string/blank? api-key)
       (when-let [transcription (usable-transcription provider auth-type db config)]
         (or (not (identical? openai-compatible transcription))
             (some? (transcription-url provider config))))))))

(defn available-providers
  "The providers that can transcribe audio with the logins and keys the user
   has, sorted: a model `provider/model` transcribes when its provider is one
   of them. The providers that declare a way to transcribe, and those whose
   config opts into an OpenAI-compatible endpoint."
  [db config]
  (->> (concat (keep (fn [[provider {:keys [transcription]}]] (when transcription provider))
                     (llm-util/provider-declarations config))
               (keep (fn [[provider _]] (when (configured-model provider config) provider))
                     (:providers config)))
       distinct
       (filter #(provider-available? % db config))
       sort
       vec))

;; --- audio/transcribe

(defn ^:private decode-audio
  "The bytes of the base64 `audio`, or nil when it isn't base64."
  ^bytes [^String audio]
  (try
    (.decode (Base64/getMimeDecoder) audio)
    (catch IllegalArgumentException _ nil)))

(defn ^:private mb [n]
  (format "%.1f MB" (/ (double n) 1024 1024)))

(defn ^:private checked-audio
  "The audio of `params` as `{:audio bytes :mime-type ..}`, or `fail!`s."
  [{:keys [audio mime-type]}]
  (when (string/blank? audio)
    (fail! "There's no audio to transcribe."))
  (let [normalized (normalize-mime-type mime-type)
        _ (when-not normalized
            (fail! (format "ECA can't transcribe %s audio. Send audio/wav (16 kHz, mono, 16-bit), audio/webm, audio/ogg, audio/mpeg, audio/mp4 or audio/flac."
                           (or (shared/not-blank mime-type) "this"))))
        audio-bytes (decode-audio audio)]
    (when (or (nil? audio-bytes) (zero? (alength audio-bytes)))
      (fail! "The audio isn't valid base64."))
    (when (> (alength audio-bytes) max-audio-bytes)
      (fail! (format "The recording is too long to transcribe: %s, the limit is %s."
                     (mb (alength audio-bytes)) (mb max-audio-bytes))))
    {:audio audio-bytes :mime-type normalized}))

(defn ^:private transcribing-model
  "The full model whose provider transcribes: the one the client gives, else
   the chat's, else the default one."
  [{:keys [model chat-id]} db config]
  (or (shared/not-blank model)
      (when chat-id (get-in db [:chats chat-id :model]))
      (llm-api/default-model db config)))

(defn ^:private renew-token!
  "Renews `provider`'s login token when it's about to expire."
  [provider ctx]
  (llm-api.auth/maybe-renew-auth-token!
   {:provider provider
    :on-error (fn [message]
                (fail! (format "Could not renew the %s login: %s" provider message)))}
   ctx))

(defn transcribe
  "`audio/transcribe`: the text of `params`' recording, as `{:text :provider
   :model}`, by the provider of the chat's model. Never logs the audio nor
   its text."
  [{:keys [db* config] :as ctx} {:keys [language] :as params}]
  (let [{:keys [audio mime-type]} (checked-audio params)
        full-model (or (transcribing-model params @db* config)
                       (fail! "There's no model to transcribe with: log into a provider first."))
        [provider _] (shared/full-model->provider+model full-model)
        _ (when-not (or (provider-transcription provider config)
                        (configured-model provider config))
            (fail! (format "%s can't transcribe audio: its provider, %s, doesn't support it." full-model provider)))
        _ (when-not (provider-credential provider @db* config)
            (fail! (format "Log into %s to transcribe audio." provider)))
        _ (renew-token! provider ctx)
        db @db*
        [auth-type api-key] (provider-credential provider db config)
        transcription (or (usable-transcription provider auth-type db config)
                          (fail! (format "Your %s login can't transcribe audio." provider)))
        start-ms (System/currentTimeMillis)
        _ (logger/info logger-tag (format "Transcribing %s of %s with %s" (mb (alength ^bytes audio)) mime-type provider))
        result ((:transcribe transcription)
                {:provider provider
                 :auth-type auth-type
                 :api-key api-key
                 :api-url (llm-util/provider-api-url provider config)
                 :provider-auth (get-in db [:auth provider])
                 :config config}
                {:audio audio
                 :mime-type mime-type
                 :language (or (shared/not-blank language)
                               (shared/not-blank (get-in config [:transcription :language])))
                 :model (or (configured-model provider config)
                            (shared/not-blank (get-in config [:transcription :model])))})
        text (string/trim (str (:text result)))]
    (logger/info logger-tag (format "Transcribed with %s in %d ms: %d characters"
                                    provider (- (System/currentTimeMillis) start-ms) (count text)))
    (shared/assoc-some {:text text :provider provider}
                       :model (some->> (:model result) shared/not-blank (str provider "/")))))

(defn ^:private audio-transcribe
  "`audio/transcribe`: an error the user should see is the answer's `:error`."
  [{:keys [metrics] :as ctx} {:keys [chat-id] :as params}]
  (metrics/task metrics :eca/audio-transcribe
    (logger/with-chat-context chat-id nil
      (try
        (transcribe ctx params)
        (catch clojure.lang.ExceptionInfo e
          (if-let [error-response (:error-response (ex-data e))]
            {:error error-response}
            (do (logger/error logger-tag "Transcription failed:" (ex-message e))
                {:error {:type "error" :message (str "Transcription failed: " (ex-message e))}})))
        (catch Exception e
          (logger/error logger-tag "Transcription failed:" (ex-message e))
          {:error {:type "error" :message (str "Transcription failed: " (ex-message e))}})))))

;; --- Telling clients

(defn ^:private add-transcription-providers
  "`:config/before-notify`: the providers that transcribe, in every
   session-wide update, so clients offer dictation in the chats whose model
   is one of theirs. The session diff sends them only when they changed, e.g.
   after a login; a `:transcription` already there stays."
  [{:keys [db* config]} {:keys [params chat-id]}]
  (when-not (or chat-id (contains? (:chat params) :transcription))
    {:params (assoc-in params [:chat :transcription] {:providers (available-providers @db* config)})}))

(defn ^:private announce!
  "Tells clients the providers that transcribe, `providers` overriding them,
   once they got the chat config and unless ECA is stopping."
  [{:keys [db* messenger config]} providers]
  (when (and db* messenger
             (not (:stopping @db*))
             (get-in @db* [:last-config-notified :chat]))
    (try
      (config/notify-fields-changed-only!
       {:chat {:transcription {:providers (or providers (available-providers @db* config))}}}
       messenger
       db*)
      (catch Exception e
        (logger/warn logger-tag "Could not tell clients about transcription:" (ex-message e))))))

(def module
  {:id :eca/transcription
   :description "Speech to text with the chat model's provider, for voice dictation (audio/transcribe)."
   :config-spec {:transcription {:model {:type :string
                                         :doc (str "The model providers that offer several transcribe with, "
                                                   "e.g. gpt-transcribe for an OpenAI API key. Else their default.")}
                                 :language {:type :string
                                            :doc (str "The language of the speech, an ISO-639-1 code like en. "
                                                      "Else providers detect it.")}}}
   :rpc {"audio/transcribe" {:kind :request :handler #'audio-transcribe}}
   :event-handlers {:config/before-notify {:handler #'add-transcription-providers}}
   ;; turned on or off while ECA runs: clients show or hide dictation
   :start (fn [ctx] (announce! ctx nil) nil)
   :stop (fn [ctx] (announce! ctx []))})
