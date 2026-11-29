(ns eca.modules.transcription-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [eca.client-test-helpers :refer [multipart-parts]]
   [eca.config :as config]
   [eca.db.global-cache :as db.global-cache]
   [eca.llm-api :as llm-api]
   [eca.llm-api.auth :as llm-api.auth]
   [eca.models :as models]
   [eca.modules :as modules]
   [eca.modules.llm-providers.login :as m.llm-providers.login]
   [eca.modules.llm-providers.providers :as m.llm-providers.providers]
   [eca.modules.transcription :as m.transcription]
   [eca.test-helper :as h]
   [hato.client :as http]
   [matcher-combinators.test :refer [match?]])
  (:import
   [java.net ConnectException]
   [java.nio.charset StandardCharsets]
   [java.util Arrays Base64]))

(h/reset-components-before-test)

(def ^:private calls* (atom []))

(def ^:private voice-provider
  "A provider module whose `voice` provider transcribes with a subscription
   login only, whose `echo` provider transcribes with any login or key, and
   whose `mute` provider doesn't transcribe."
  {:id :eca/test-voice
   :providers {"voice" {:label "Voice"
                        :transcription {:supported? (fn [{:keys [auth-type]}] (= :auth/oauth auth-type))
                                        :transcribe (fn [ctx request]
                                                      (swap! calls* conj [ctx request])
                                                      {:text "  hello world \n" :model "ears-1"})}}
               "echo" {:label "Echo"
                       :transcription {:transcribe (fn [_ _] {:text "echo"})}}
               "mute" {:label "Mute"}}})

(defmacro ^:private with-voice
  "Runs body with eca/transcription and the voice provider as the built-in
   modules."
  [& body]
  `(with-redefs [modules/built-in-modules (constantly (conj (h/built-in-modules-with :eca/transcription) voice-provider))]
     (reset! calls* [])
     ~@body))

(defn- base64 [^bytes bs]
  (.encodeToString (Base64/getEncoder) bs))

(def ^:private wav-bytes (.getBytes "RIFF....WAVEfmt fake pcm"))

(def ^:private gateway-config
  "A gateway in front of Anthropic, like LiteLLM, whose config opts into its
   OpenAI-compatible transcription endpoint."
  {:providers {"my-gateway" {:api "anthropic"
                             :url "https://gw.test/"
                             :key "gw-key"
                             :extraHeaders {"x-team" "dx"}
                             :transcription {:model "openai/gpt-transcribe"}}}})

(defn- logged-in!
  "Logs into `provider` with a subscription login."
  [provider]
  (swap! (h/db*) assoc-in [:auth provider] {:type :auth/oauth :api-key "oauth-token" :expires-at 9999999999}))

(defn- ctx [config]
  {:db* (h/db*) :messenger (h/messenger) :metrics (h/metrics) :config config})

(defn- transcribe [config params]
  (#'m.transcription/audio-transcribe (ctx config) params))

(deftest normalize-mime-type-test
  (is (= "audio/webm" (m.transcription/normalize-mime-type "audio/webm;codecs=opus")))
  (is (= "audio/wav" (m.transcription/normalize-mime-type "audio/x-wav")))
  (is (= "audio/wav" (m.transcription/normalize-mime-type " AUDIO/WAV ")))
  (is (= "audio/mp4" (m.transcription/normalize-mime-type "audio/m4a")))
  (is (nil? (m.transcription/normalize-mime-type "video/mp4")))
  (is (nil? (m.transcription/normalize-mime-type nil))))

(deftest available-providers-test
  (with-voice
    (testing "none without logins or keys"
      (is (= [] (m.transcription/available-providers (h/db) {}))))
    (testing "the providers that declare transcription, with a login or key they support, sorted"
      (logged-in! "voice")
      (is (= ["voice"] (m.transcription/available-providers (h/db) {})))
      (is (= ["echo" "voice"] (m.transcription/available-providers (h/db) {:providers {"echo" {:key "k"}}}))))
    (testing "not with a key a provider's :supported? refuses, nor a blank one"
      (is (= [] (m.transcription/available-providers {} {:providers {"voice" {:key "sk-1"}}})))
      (is (= [] (m.transcription/available-providers {:auth {"voice" {:type :auth/oauth :api-key " "}}} {}))))
    (testing "not a provider that doesn't declare it, nor one that inherits it"
      (swap! (h/db*) assoc-in [:auth "mute"] {:type :auth/oauth :api-key "t"})
      (is (= ["voice"] (m.transcription/available-providers (h/db) {:providers {"my-voice" {:inherit "voice" :key "k"}}}))))
    (testing "a :supported? that fails counts as false"
      (with-redefs [modules/built-in-modules (constantly (conj (h/built-in-modules-with :eca/transcription)
                                                               (assoc-in voice-provider [:providers "voice" :transcription :supported?]
                                                                         (fn [_] (throw (ex-info "boom" {}))))))]
        (is (= [] (m.transcription/available-providers (h/db) {})))))
    (testing "the providers whose config opts into an OpenAI-compatible endpoint, with a key and an URL"
      (is (= ["my-gateway"] (m.transcription/available-providers {} gateway-config)))
      (is (= [] (m.transcription/available-providers {} (update-in gateway-config [:providers "my-gateway"] dissoc :key))))
      (is (= [] (m.transcription/available-providers {} (update-in gateway-config [:providers "my-gateway" :transcription] dissoc :model))))
      (is (= [] (m.transcription/available-providers {} (update-in gateway-config [:providers "my-gateway"] dissoc :url))))
      (is (= ["my-gateway"] (m.transcription/available-providers
                             {} (-> gateway-config
                                    (update-in [:providers "my-gateway"] dissoc :url)
                                    (assoc-in [:providers "my-gateway" :transcription :url] "https://stt.test/v1/audio/transcriptions"))))))
    (testing "a declared provider whose declaration refuses the key, through the endpoint its config opts into"
      (is (= ["voice"] (m.transcription/available-providers
                        {} {:providers {"voice" {:key "sk-1" :url "https://voice.test" :transcription {:model "ears-2"}}}}))))))

(deftest transcription-url-test
  (testing "the provider's URL plus /v1/audio/transcriptions"
    (is (= "https://gw.test/v1/audio/transcriptions"
           (m.transcription/transcription-url "my-gateway" gateway-config)))
    (is (= "https://gw.test/v1/audio/transcriptions"
           (m.transcription/transcription-url "my-gateway" {:providers {"my-gateway" {:api "openai-responses" :url "https://gw.test"}}}))))
  (testing "openai-chat providers' URLs end with the /v1 already"
    (is (= "https://api.groq.test/openai/v1/audio/transcriptions"
           (m.transcription/transcription-url "my-groq" {:providers {"my-groq" {:api "openai-chat" :url "https://api.groq.test/openai/v1/"}}}))))
  (testing "transcription.url wins"
    (is (= "https://stt.test/audio"
           (m.transcription/transcription-url "my-gateway" (assoc-in gateway-config [:providers "my-gateway" :transcription :url] "https://stt.test/audio")))))
  (testing "nil without either"
    (is (nil? (m.transcription/transcription-url "my-gateway" {:providers {"my-gateway" {:api "anthropic"}}})))))

(deftest transcribe-test
  (with-voice
    (logged-in! "voice")
    (with-redefs [llm-api.auth/maybe-renew-auth-token! (fn [& _] nil)]
      (testing "the provider of the client's model transcribes; the text comes back trimmed"
        (is (= {:text "hello world" :provider "voice" :model "voice/ears-1"}
               (transcribe {:providers {"voice" {:url "https://voice.test/"}}
                            :transcription {:language "pt" :model "ears-2"}}
                           {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/wav;codec=pcm"})))
        (let [[provider-ctx request] (first @calls*)]
          (is (match? {:provider "voice" :auth-type :auth/oauth :api-key "oauth-token"
                       :api-url "https://voice.test" :provider-auth {:type :auth/oauth}}
                      provider-ctx))
          (is (match? {:mime-type "audio/wav" :language "pt" :model "ears-2"} request))
          (is (Arrays/equals ^bytes wav-bytes ^bytes (:audio request)))))
      (testing "the client's language wins over the config's; neither is nil"
        (reset! calls* [])
        (transcribe {:transcription {:language "pt"}}
                    {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/webm" :language "en"})
        (transcribe {} {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/webm"})
        (is (match? [[map? {:language "en" :model nil}]
                     [map? {:language nil}]]
                    @calls*)))
      (testing "the provider's transcription.model wins over the global one"
        (reset! calls* [])
        (transcribe {:providers {"voice" {:transcription {:model "ears-3"}}} :transcription {:model "ears-2"}}
                    {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/wav"})
        (is (match? [[map? {:model "ears-3"}]] @calls*)))
      (testing "without a model from the client: the chat's, else the default one"
        (swap! (h/db*) assoc-in [:chats "c1" :model] "mute/m")
        (is (match? {:error {:message "mute/m can't transcribe audio: its provider, mute, doesn't support it."}}
                    (transcribe {} {:chat-id "c1" :audio (base64 wav-bytes) :mime-type "audio/wav"})))
        (with-redefs [llm-api/default-model (constantly "voice/talk-1")]
          (is (match? {:text "hello world"}
                      (transcribe {} {:chat-id "unknown" :audio (base64 wav-bytes) :mime-type "audio/wav"}))))))
    (testing "errors the user sees"
      (with-redefs [llm-api.auth/maybe-renew-auth-token! (fn [& _] nil)
                    llm-api/default-model (constantly nil)]
        (doseq [[params message] [[{:audio "" :mime-type "audio/wav"} "There's no audio to transcribe."]
                                  [{:audio (base64 wav-bytes) :mime-type "video/mp4"} #"ECA can't transcribe video/mp4 audio"]
                                  [{:audio "%%%" :mime-type "audio/wav"} "The audio isn't valid base64."]
                                  [{:audio (base64 wav-bytes) :mime-type "audio/wav"}
                                   "There's no model to transcribe with: log into a provider first."]
                                  [{:model "other/x" :audio (base64 wav-bytes) :mime-type "audio/wav"}
                                   "other/x can't transcribe audio: its provider, other, doesn't support it."]]]
          (is (match? {:error {:type "error" :message message}} (transcribe {} params)) (pr-str params)))
        (swap! (h/db*) update :auth dissoc "voice")
        (is (match? {:error {:type "error" :message "Log into voice to transcribe audio."}}
                    (transcribe {} {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/wav"})))
        (is (match? {:error {:message "Your voice login can't transcribe audio."}}
                    (transcribe {:providers {"voice" {:key "sk-1"}}}
                                {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/wav"})))
        (with-redefs [m.transcription/max-audio-bytes 4]
          (is (match? {:error {:message #"The recording is too long to transcribe: .* the limit is"}}
                      (transcribe {} {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/wav"}))))))
    (testing "a login that can't be renewed"
      (logged-in! "voice")
      (with-redefs [llm-api.auth/maybe-renew-auth-token! (fn [{:keys [on-error]} _ctx] (on-error "refresh token revoked"))]
        (is (match? {:error {:message "Could not renew the voice login: refresh token revoked"}}
                    (transcribe {} {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/wav"})))))
    (testing "the provider's own errors"
      (with-redefs [llm-api.auth/maybe-renew-auth-token! (fn [& _] nil)]
        (with-redefs [modules/built-in-modules
                      (constantly (conj (h/built-in-modules-with :eca/transcription)
                                        (assoc-in voice-provider [:providers "voice" :transcription :transcribe]
                                                  (fn [_ _] (throw (ex-info "x" {:error-response {:type "error" :message "Voice is down"}}))))))]
          (is (= {:error {:type "error" :message "Voice is down"}}
                 (transcribe {} {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/wav"}))))
        (with-redefs [modules/built-in-modules
                      (constantly (conj (h/built-in-modules-with :eca/transcription)
                                        (assoc-in voice-provider [:providers "voice" :transcription :transcribe]
                                                  (fn [_ _] (throw (RuntimeException. "connection reset"))))))]
          (is (= {:error {:type "error" :message "Transcription failed: connection reset"}}
                 (transcribe {} {:model "voice/talk-1" :audio (base64 wav-bytes) :mime-type "audio/wav"}))))))))

(deftest openai-compatible-test
  (with-voice
    (let [post* (atom nil)
          respond (fn [status body] (fn [url opts] (reset! post* [url opts]) {:status status :body body}))
          dictate (fn [config model] (transcribe config {:model model :audio (base64 wav-bytes) :mime-type "audio/wav"}))]
      (with-redefs [llm-api.auth/maybe-renew-auth-token! (fn [& _] nil)]
        (testing "posts the recording to the provider's OpenAI-compatible endpoint, with its key and headers"
          (with-redefs [http/post (respond 200 "{\"text\":\" Please refactor the login handler. \",\"usage\":{}}")]
            (is (= {:text "Please refactor the login handler." :provider "my-gateway" :model "my-gateway/openai/gpt-transcribe"}
                   (transcribe gateway-config {:model "my-gateway/sonnet-5" :audio (base64 wav-bytes)
                                               :mime-type "audio/wav" :language "en"}))))
          (let [[url opts] @post*]
            (is (= "https://gw.test/v1/audio/transcriptions" url))
            (is (= {"Authorization" "Bearer gw-key" "x-team" "dx" "x-llm-application-name" "eca"}
                   (dissoc (:headers opts) "content-type")))
            (is (match? [{:name "file" :file-name "audio.wav" :content-type "audio/wav"
                          :content (String. ^bytes wav-bytes StandardCharsets/ISO_8859_1)}
                         {:name "model" :content "openai/gpt-transcribe"}
                         {:name "response_format" :content "json"}
                         {:name "language" :content "en"}]
                        (multipart-parts opts)))))
        (testing "a declared provider whose declaration refuses the key uses the endpoint its config opts into"
          (reset! calls* [])
          (with-redefs [http/post (respond 200 "{\"text\":\"hi\"}")]
            (is (match? {:text "hi" :provider "voice" :model "voice/ears-2"}
                        (dictate {:providers {"voice" {:key "sk-1" :url "https://voice.test" :transcription {:model "ears-2"}}}}
                                 "voice/talk-1"))))
          (is (= [] @calls*) "not the declaration's way")
          (is (= "https://voice.test/v1/audio/transcriptions" (first @post*))))
        (testing "errors the user sees"
          (doseq [[status body message]
                  [[401 "{\"error\":{\"message\":\"Authentication Error, Invalid proxy server token passed.\",\"code\":\"401\"}}"
                    "my-gateway rejected the key (401): Authentication Error, Invalid proxy server token passed."]
                   [404 "Not Found"
                    "my-gateway has no transcription endpoint at https://gw.test/v1/audio/transcriptions (404): Not Found. Set providers.my-gateway.transcription.url to the right one."]
                   [400 "{\"error\":{\"message\":\"Invalid model name passed in model=nope\"}}"
                    "my-gateway transcription failed (400): Invalid model name passed in model=nope"]
                   [429 "" "my-gateway is limiting transcriptions right now (429)"]
                   [500 "{\"detail\":\"upstream error\"}" "my-gateway couldn't transcribe the recording (500): upstream error"]
                   [200 "<html>oops</html>" "my-gateway answered the transcription with something ECA doesn't understand."]]]
            (with-redefs [http/post (respond status body)]
              (is (= {:error {:type "error" :message message}} (dictate gateway-config "my-gateway/sonnet-5"))
                  (str status))))
          (with-redefs [http/post (fn [_ _] (throw (ConnectException. "Connection refused")))]
            (is (match? {:error {:message #"^Could not reach my-gateway to transcribe: Could not connect: Connection refused"}}
                        (dictate gateway-config "my-gateway/sonnet-5"))))
          (is (= {:error {:type "error" :message "my-other/m can't transcribe audio: its provider, my-other, doesn't support it."}}
                 (dictate (assoc-in gateway-config [:providers "my-other"] {:api "anthropic" :url "https://x.test" :key "k"})
                          "my-other/m"))
              "without the opt-in"))))))

(deftest config-updated-test
  (with-voice
    (logged-in! "voice")
    (testing "session-wide updates carry the providers that transcribe, when they changed"
      (config/notify-fields-changed-only! {:chat {:select-model "voice/talk-1" :variants []}} (h/messenger) (h/db*))
      (config/notify-fields-changed-only! {:chat {:select-model "mute/m"}} (h/messenger) (h/db*))
      (swap! (h/db*) update :auth dissoc "voice")
      (config/notify-fields-changed-only! {:chat {:models ["voice/talk-1"]}} (h/messenger) (h/db*))
      (is (= [{:chat {:select-model "voice/talk-1" :variants [] :transcription {:providers ["voice"]}}}
              {:chat {:select-model "mute/m"}}
              {:chat {:models ["voice/talk-1"] :transcription {:providers []}}}]
             (:config-updated (h/messages)))))
    (testing "not the updates scoped to a chat: the providers are the session's"
      (h/reset-messenger!)
      (logged-in! "voice")
      (config/notify-fields-changed-only! {:chat {:select-model "voice/talk-1"}} (h/messenger) (h/db*) "c1")
      (is (= [{:chat {:select-model "voice/talk-1"} :chat-id "c1"}]
             (:config-updated (h/messages)))))
    (testing "turned off: clients hear no provider transcribes; turned on again, which do"
      (config/notify-fields-changed-only! {:chat {}} (h/messenger) (h/db*))
      (h/reset-messenger!)
      ((:stop m.transcription/module) (ctx {}))
      ((:start m.transcription/module) (ctx {}))
      (is (= [{:chat {:transcription {:providers []}}}
              {:chat {:transcription {:providers ["voice"]}}}]
             (:config-updated (h/messages)))))
    (testing "nothing before clients got the chat config, nor while ECA stops"
      (h/reset-messenger!)
      (swap! (h/db*) dissoc :last-config-notified)
      ((:start m.transcription/module) (ctx {}))
      (swap! (h/db*) assoc :last-config-notified {:chat {:models []}} :stopping true)
      ((:stop m.transcription/module) (ctx {}))
      (is (nil? (:config-updated (h/messages)))))))

(deftest login-test
  (with-voice
    (with-redefs [db.global-cache/update-global-auth-cache! (fn [& _] nil)
                  m.llm-providers.providers/reset-quota! (fn [& _] nil)
                  m.llm-providers.providers/notify-provider-updated! (fn [& _] nil)
                  models/sync-models! (fn [_db* _config on-models-updated]
                                        (on-models-updated {"voice/talk-1" {}}))]
      (testing "a login tells clients the providers that transcribe now"
        (logged-in! "voice")
        (m.llm-providers.providers/sync-and-notify! "voice" (h/db*) (h/messenger) (h/metrics))
        (is (= [{:chat {:models ["voice/talk-1"] :transcription {:providers ["voice"]}}}]
               (:config-updated (h/messages)))))
      (testing "a logout too, the unchanged models left out"
        (h/reset-messenger!)
        (swap! (h/db*) assoc-in [:auth "voice"] {})
        (m.llm-providers.providers/sync-and-notify! "voice" (h/db*) (h/messenger) (h/metrics))
        (is (= [{:chat {:transcription {:providers []}}}]
               (:config-updated (h/messages)))))
      (testing "the chat's /login too"
        (h/reset-messenger!)
        (logged-in! "voice")
        (m.llm-providers.login/login-done! {:chat-id "c1" :db* (h/db*) :messenger (h/messenger) :metrics (h/metrics)
                                            :provider "voice" :send-msg! (fn [_] nil)})
        (is (= [{:chat {:transcription {:providers ["voice"]}}}]
               (:config-updated (h/messages))))))))
