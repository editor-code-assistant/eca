(ns eca.modules.providers.antigravity-test
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [eca.config :as config]
   [eca.messenger :as messenger]
   [eca.modules.providers.antigravity :as m.antigravity]
   [eca.oauth :as oauth]
   [hato.client :as http]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]
   [ring.util.codec :as ring.util]))

(use-fixtures :each (fn [f]
                      ;; the process-wide project lookups would make tests depend on their order
                      (reset! @#'m.antigravity/project-lookups* {})
                      (f)
                      (reset! @#'m.antigravity/project-lookups* {})))

(defn ^:private sse
  "A streamed Cloud Code response: each event wrapped in `response`."
  [responses]
  (apply str (map #(str "data: " (json/generate-string {:response %}) "\n\n") responses)))

(defn ^:private stream-body [responses]
  (java.io.ByteArrayInputStream. (.getBytes ^String (sse responses) java.nio.charset.StandardCharsets/UTF_8)))

(defn ^:private with-responses
  "Runs `f` with Cloud Code answering each POST with the next of
   `responses` (a vector of SSE events), recording the requests."
  [responses f]
  (let [requests* (atom [])
        remaining* (atom responses)]
    (with-redefs [http/post (fn [url opts]
                              (swap! requests* conj {:url url
                                                     :headers (:headers opts)
                                                     :body (json/parse-string (:body opts) true)})
                              (let [events (first @remaining*)]
                                (swap! remaining* rest)
                                {:status 200 :body (stream-body events)}))]
      (f requests*))))

(defn ^:private callbacks [events*]
  {:on-message-received #(swap! events* conj [:message %])
   :on-error #(swap! events* conj [:error %])
   :on-reason #(swap! events* conj [:reason %])
   :on-prepare-tool-call #(swap! events* conj [:prepare %])
   :on-tools-called (fn [_] nil)
   :on-usage-updated #(swap! events* conj [:usage %])})

(def ^:private base-opts
  {:model "gemini-4-hydrogen-xhigh"
   :instructions "Be helpful."
   :user-messages [{:role "user" :content [{:type :text :text "Hi"}]}]
   :past-messages []
   :api-url "https://cloudcode-test.googleapis.com"
   :api-key "access-token"
   :project-id "my-project"
   :reason? true
   :max-output-tokens 1000
   :cancelled? (constantly false)})

(deftest streams-text-and-reasoning-test
  (with-responses
    [[{:candidates [{:content {:role "model" :parts [{:thought true :text "Thinking..."}]}}]}
      {:candidates [{:content {:role "model" :parts [{:text "Hello" :thoughtSignature "sig-1"}]}}]}
      {:candidates [{:content {:role "model" :parts [{:text " world"}]} :finishReason "STOP"}]
       :usageMetadata {:promptTokenCount 10 :cachedContentTokenCount 4 :candidatesTokenCount 3 :thoughtsTokenCount 2}}]]
    (fn [requests*]
      (let [events* (atom [])]
        (m.antigravity/chat! base-opts (callbacks events*))
        (testing "the request is Cloud Code's envelope around generateContent"
          (is (match? [{:url "https://cloudcode-test.googleapis.com/v1internal:streamGenerateContent?alt=sse"
                        :headers {"Authorization" "Bearer access-token"
                                  "User-Agent" #"^antigravity/hub/"
                                  "Accept" "text/event-stream"}
                        :body {:project "my-project"
                               :model "gemini-4-hydrogen-xhigh"
                               :userAgent "antigravity"
                               :requestType "agent"
                               :requestId #"^agent-"
                               :request {:contents [{:role "user" :parts [{:text "Hi"}]}]
                                         :systemInstruction {:role "user" :parts [{:text #"Be helpful\.$"}]}
                                         :generationConfig {:maxOutputTokens 1000
                                                            :thinkingConfig {:includeThoughts true}}
                                         :sessionId string?}}}]
                      @requests*))
          (is (not (contains? (:headers (first @requests*)) "x-goog-api-key"))))
        (testing "thoughts, text, usage and finish reach the callbacks in order"
          (is (match? [[:reason {:status :started :id string?}]
                       [:reason {:status :thinking :text "Thinking..."}]
                       [:reason {:status :finished :external-id "gemini-4-hydrogen-xhigh|sig-1"}]
                       [:message {:type :text :text "Hello"}]
                       [:message {:type :text :text " world"}]
                       [:usage {:input-tokens 6 :input-cache-read-tokens 4 :output-tokens 5}]
                       [:message {:type :finish :finish-reason "STOP"}]]
                      @events*)))))))

(deftest tool-call-loop-test
  (with-responses
    [[{:candidates [{:content {:role "model"
                               :parts [{:functionCall {:name "eca__read_file" :args {:path "/a" :opts {:n 1}}}
                                        :thoughtSignature "call-sig"}]}
                     :finishReason "STOP"}]}]
     [{:candidates [{:content {:role "model" :parts [{:text "Done"}]} :finishReason "STOP"}]}]]
    (fn [requests*]
      (let [events* (atom [])
            called* (atom nil)
            tools [{:full-name "eca__read_file"
                    :description "Reads a file"
                    :parameters {:type "object"
                                 :$schema "http://json-schema.org/draft-07/schema#"
                                 :properties {:path {:type "string" :default "x"}}
                                 :required ["path" "missing"]}}]]
        (m.antigravity/chat!
         (assoc base-opts :tools tools)
         (assoc (callbacks events*)
                :on-tools-called (fn [calls]
                                   (reset! called* calls)
                                   {:tools tools
                                    :new-messages [{:role "user" :content [{:type :text :text "Hi"}]}
                                                   {:role "tool_call" :content (first calls)}
                                                   {:role "tool_call_output"
                                                    :content (assoc (first calls)
                                                                    :output {:contents [{:type :text :text "file body"}]})}]})))
        (testing "the call reaches ECA with its arguments and thought signature"
          (is (match? [{:id string?
                        :full-name "eca__read_file"
                        :arguments {"path" "/a" "opts" {"n" 1}}
                        :external-id "gemini-4-hydrogen-xhigh|call-sig"}]
                      @called*)))
        (testing "tools go as function declarations Gemini takes"
          (is (= [{:functionDeclarations [{:name "eca__read_file"
                                           :description "Reads a file"
                                           :parameters {:type "object"
                                                        :properties {:path {:type "string"}}
                                                        :required ["path"]}}]}]
                 (get-in (first @requests*) [:body :request :tools]))))
        (testing "the next request echoes the call, its signature and its response"
          (is (match? [{:role "user" :parts [{:text "Hi"}]}
                       {:role "model" :parts [{:functionCall {:name "eca__read_file" :args {:path "/a"}}
                                               :thoughtSignature "call-sig"}]}
                       {:role "user" :parts [{:functionResponse {:name "eca__read_file"
                                                                 :response {:output "file body\n"}}}]}]
                      (get-in (second @requests*) [:body :request :contents]))))
        (is (match? (m/embeds [[:message {:type :text :text "Done"}]
                               [:message {:type :finish}]])
                    @events*))))))

(deftest contents-test
  (testing "parallel calls go in one model turn, their responses in the next user turn"
    (is (match? [{:role "model" :parts [{:text "Let me look"}
                                        {:functionCall {:name "a" :id "1"}}
                                        {:functionCall {:name "b" :id "2"}}]}
                 {:role "user" :parts [{:functionResponse {:id "1"}} {:functionResponse {:id "2"}}]}]
                (#'m.antigravity/->contents
                 [{:role "assistant" :content [{:type :text :text "Let me look"}]}
                  {:role "tool_call" :content {:id "1" :full-name "a" :arguments {} :external-id "s"}}
                  {:role "tool_call_output" :content {:id "1" :full-name "a" :output {:contents []}}}
                  {:role "tool_call" :content {:id "2" :full-name "b" :arguments {}}}
                  {:role "tool_call_output" :content {:id "2" :full-name "b" :output {:contents []}}}]
                 {:sentinel? true}))))
  (testing "a call without a signature gets the skip sentinel when the model takes it"
    (is (match? [{:role "model" :parts [{:thoughtSignature "skip_thought_signature_validator"}]}]
                (#'m.antigravity/->contents
                 [{:role "tool_call" :content {:id "1" :full-name "a" :arguments {}}}]
                 {:sentinel? true})))
    (is (match? [{:role "model" :parts [(m/equals {:functionCall map?})]}]
                (#'m.antigravity/->contents
                 [{:role "tool_call" :content {:id "1" :full-name "a" :arguments {}}}]
                 {:sentinel? false}))))
  (testing "reasoning and other APIs' entries are dropped"
    (is (= [{:role "user" :parts [{:text "q"}]}]
           (#'m.antigravity/->contents
            [{:role "user" :content "q"}
             {:role "reason" :content {:text "hmm"}}
             {:role "tool_call" :content {:id "1" :full-name "a" :api :anthropic}}]
            {:sentinel? true :model "gemini-3-flash"})))))

(deftest thought-signature-sentinel-test
  (testing "from who serves the model, as fetchAvailableModels tells"
    (is (true? (#'m.antigravity/thought-signature-sentinel?
                "gemini-4-neon-high" {:model-provider "MODEL_PROVIDER_GOOGLE"
                                      :api-provider "API_PROVIDER_GOOGLE_GEMINI"
                                      :thinking? true})))
    (is (false? (#'m.antigravity/thought-signature-sentinel?
                 "claude-opus-5-5-high" {:model-provider "MODEL_PROVIDER_ANTHROPIC"
                                         :api-provider "API_PROVIDER_ANTHROPIC_VERTEX"
                                         :thinking? true})))
    (testing "a Gemini model that doesn't think takes none, whatever its name"
      (is (false? (#'m.antigravity/thought-signature-sentinel?
                   "gemini-3.1-flash-image" {:model-provider "MODEL_PROVIDER_GOOGLE"})))))
  (testing "from the model's name when fetchAvailableModels told nothing"
    (is (true? (#'m.antigravity/thought-signature-sentinel? "gemini-3-flash" nil)))
    (is (true? (#'m.antigravity/thought-signature-sentinel? "gemini-10-pro" {})))
    (is (false? (#'m.antigravity/thought-signature-sentinel? "gemini-2.5-flash" nil)))
    (is (false? (#'m.antigravity/thought-signature-sentinel? "claude-opus-5-5-high" nil)))))

(deftest clean-schema-test
  (is (= {:type "object"
          :properties {:kind {:type "string" :enum ["email"]}
                       :tags {:type "array" :items {:type "string" :nullable true}}
                       :ref {:type "object" :properties {:x {:type "integer"}}}
                       :choice {:anyOf [{:type "string"} {:type "number"}]}}}
         (#'m.antigravity/clean-schema
          {:type "object"
           :$defs {:Thing {:type "object" :properties {:x {:type "integer"}} :additionalProperties false}}
           :properties {:kind {:type "string" :const "email" :title "Kind"}
                        :tags {:type "array" :items {:type ["string" "null"] :format "uri"}}
                        :ref {:$ref "#/$defs/Thing"}
                        :choice {:oneOf [{:type "string"} {:type "number"}]}}}))))

(deftest stream-error-test
  (testing "an error event after the 200 status ends the request as an error"
    (with-redefs [http/post (fn [_ _]
                              {:status 200
                               :body (java.io.ByteArrayInputStream.
                                      (.getBytes "data: {\"error\":{\"code\":429,\"message\":\"Slow down\",\"status\":\"RESOURCE_EXHAUSTED\"}}\n\n"))})]
      (let [events* (atom [])]
        (m.antigravity/chat! base-opts (callbacks events*))
        (is (match? [[:error {:status 429 :message #"RESOURCE_EXHAUSTED: Slow down"}]] @events*))))))

(deftest retry-after-ms-test
  (let [now (System/currentTimeMillis)
        body (json/generate-string {:error {:code 429
                                            :message "You have exhausted your capacity on this model. Your quota will reset after 3s."
                                            :details [{"@type" "type.googleapis.com/google.rpc.RetryInfo"
                                                       :retryDelay "3.5s"}]}})
        reset-ms (#'m.antigravity/retry-after-ms {:error-data {:status 429 :body body}})]
    (is (<= (+ now 3500) reset-ms (+ now 4500)))))

(deftest request-opts-refuses-api-keys-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Google login"
                        (#'m.antigravity/request-opts {} {:auth-type :auth/token :api-key "AIza-key"})))
  (is (match? {:project-id "p" :api-key "tok"}
              (#'m.antigravity/request-opts {} {:auth-type :auth/oauth :api-key "tok"
                                                :provider-auth {:project-id "p"}})))
  (testing "a login with ANTIGRAVITY_API_KEY set is refused too: ECA wouldn't renew it"
    (with-redefs [config/get-env #(when (= "ANTIGRAVITY_API_KEY" %) "AIza-key")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unset ANTIGRAVITY_API_KEY"
                            (#'m.antigravity/request-opts {} {:auth-type :auth/oauth :api-key "tok"
                                                              :provider "antigravity"
                                                              :provider-auth {:project-id "p"}}))))))

(def ^:private request-base
  "What ECA gives `request-opts` besides the model and login."
  {:api-url "https://cloudcode-test.googleapis.com"
   :provider-auth {:project-id "p"}
   :user-messages [{:role "user" :content [{:type :text :text "Hi"}]}]
   :past-messages []
   :cancelled? (constantly false)})

(defn ^:private request-opts-variant-model-cases []
  (let [base {:auth-type :auth/oauth :api-key "tok" :model "gemini-4-neon"
              :api-url (:api-url request-base)
              :provider-auth (:provider-auth request-base)
              :model-capabilities {:provider-data {:model-provider "MODEL_PROVIDER_GOOGLE" :thinking? true}}}]
    (testing "a variant's model id replaces the model's, and stays out of the request body"
      (is (match? {:model "gemini-4-neon-low"
                   :extra-payload {:generationConfig {:temperature 0.2}}
                   :provider-data {:model-provider "MODEL_PROVIDER_GOOGLE"}}
                  (#'m.antigravity/request-opts {} (assoc base :extra-payload {:model "gemini-4-neon-low"
                                                                               :generationConfig {:temperature 0.2}})))))
    (testing "without a variant, the model as it is"
      (is (match? {:model "gemini-4-neon" :extra-payload nil}
                  (#'m.antigravity/request-opts {} base)))
      (is (match? {:model "gemini-4-neon" :extra-payload nil}
                  (#'m.antigravity/request-opts {} (assoc base :extra-payload {:model ""})))))
    (testing "a variant the model doesn't have, e.g. xhigh kept from another model, sends the default level"
      (is (match? {:model "gemini-4-carbon-high" :extra-payload {:generationConfig {:temperature 0.2}}}
                  (#'m.antigravity/request-opts {} (merge base {:model "gemini-4-carbon"
                                                                :model-capabilities {:variants {"default" {:model "gemini-4-carbon-high"}
                                                                                                "low" {:model "gemini-4-carbon-low"}}}
                                                                :extra-payload {:generationConfig {:temperature 0.2}}}))))
      (testing "the configured default when none was discovered, e.g. the fallback models'"
        (is (match? {:model "gemini-4-carbon-high" :extra-payload nil}
                    (#'m.antigravity/request-opts
                     {} (merge base {:model "gemini-4-carbon"
                                     :model-capabilities {}
                                     :provider-config (get-in m.antigravity/module [:config-defaults :providers "antigravity"])})))))
      (testing "the end to end request carries the default level"
        (with-responses
          [[{:candidates [{:content {:role "model" :parts [{:text "ok"}]} :finishReason "STOP"}]}]]
          (fn [requests*]
            (m.antigravity/chat! (#'m.antigravity/request-opts {} (merge base request-base
                                                                         {:model "gemini-4-carbon"
                                                                          :provider-auth {:project-id "p"}
                                                                          :model-capabilities {:variants {"default" {:model "gemini-4-carbon-high"}}}}))
                                 (callbacks (atom [])))
            (is (match? [{:body {:model "gemini-4-carbon-high"}}] @requests*))))))
    (testing "the variant's model id goes in the envelope"
      (with-responses
        [[{:candidates [{:content {:role "model" :parts [{:text "ok"}]} :finishReason "STOP"}]}]]
        (fn [requests*]
          (let [events* (atom [])]
            (m.antigravity/chat! (#'m.antigravity/request-opts {} (merge base request-base
                                                                         {:extra-payload {:model "gemini-4-neon-low"}}))
                                 (callbacks events*))
            (is (match? [{:body {:model "gemini-4-neon-low"
                                 :request {:contents [{:role "user" :parts [{:text "Hi"}]}]}}}]
                        @requests*))
            (is (not (contains? (get-in (first @requests*) [:body :request]) :model)))))))))

(deftest request-opts-variant-model-test
  ;; the login has its project, and nothing but the stubbed chat requests goes out
  (let [stray-urls* (atom [])]
    (with-redefs [http/post (fn [url _]
                              (swap! stray-urls* conj url)
                              (throw (ex-info "No network in this test" {:url url})))]
      (request-opts-variant-model-cases))
    (is (= [] @stray-urls*))))

(deftest thinking-config-test
  (testing "a Claude model gets no budget: its model id is its level, which Cloud Code applies"
    (with-responses
      [[{:candidates [{:content {:role "model" :parts [{:text "ok"}]} :finishReason "STOP"}]}]]
      (fn [requests*]
        (m.antigravity/chat! (assoc base-opts :model "claude-opus-5-5-low") (callbacks (atom [])))
        (is (= {:includeThoughts true}
               (get-in (first @requests*) [:body :request :generationConfig :thinkingConfig])))))))

(deftest user-agent-test
  (testing "the OS and architecture as Antigravity names them"
    (is (= "linux" (#'m.antigravity/os-type "Linux")))
    (is (= "darwin" (#'m.antigravity/os-type "Mac OS X")))
    (is (= "windows" (#'m.antigravity/os-type "Windows 11")))
    (is (= "freebsd" (#'m.antigravity/os-type "FreeBSD")))
    (is (= "amd64" (#'m.antigravity/arch "amd64")))
    (is (= "amd64" (#'m.antigravity/arch "x86_64")))
    (is (= "arm64" (#'m.antigravity/arch "aarch64")))
    (is (= "arm64" (#'m.antigravity/arch "arm64"))))
  (testing "the JVM's OS and architecture, and the default release"
    (is (re-matches #"antigravity/hub/2\.24\.0 \(aidev_client; os_type=(linux|darwin|windows|[a-z0-9-]+); arch=[a-z0-9-]+; cl=1000335682\)"
                    (#'m.antigravity/user-agent nil)))
    (is (string/includes? (#'m.antigravity/user-agent nil)
                          (str "os_type=" (#'m.antigravity/os-type (System/getProperty "os.name"))
                               "; arch=" (#'m.antigravity/arch (System/getProperty "os.arch"))))))
  (testing "the release and build the provider's config says"
    (is (re-matches #"antigravity/hub/2\.30\.1 \(.*; cl=1000999999\)"
                    (#'m.antigravity/user-agent {:antigravityClient {:version "2.30.1" :build 1000999999}})))
    (is (re-matches #"antigravity/hub/2\.30\.1 \(.*; cl=1000335682\)"
                    (#'m.antigravity/user-agent {:antigravityClient {:version "2.30.1" :build " "}}))))
  (testing "requests carry it"
    (with-responses
      [[{:candidates [{:content {:role "model" :parts [{:text "ok"}]} :finishReason "STOP"}]}]]
      (fn [requests*]
        (m.antigravity/chat! (#'m.antigravity/request-opts {} (merge request-base
                                                                     {:auth-type :auth/oauth :api-key "tok" :model "m"
                                                                      :provider-auth {:project-id "p"}
                                                                      :provider-config {:antigravityClient {:version "3.0.0"}}}))
                             (callbacks (atom [])))
        ;; every request, whatever lookups (e.g. loadCodeAssist) come before the chat's
        (is (match? (m/embeds [{:url #"streamGenerateContent"}]) @requests*))
        (is (match? (m/seq-of {:headers {"User-Agent" #"^antigravity/hub/3\.0\.0 "}}) @requests*))))))

(def ^:private live-models
  "A fetchAvailableModels response shaped as Cloud Code's."
  {:models {:gemini-4-neon-low {:displayName "Gemini Neon (Low)" :maxTokens 1048576 :maxOutputTokens 262144
                                :supportsImages true :supportsThinking true :thinkingLevel 1
                                :modelProvider "MODEL_PROVIDER_GOOGLE" :apiProvider "API_PROVIDER_GOOGLE_GEMINI"}
            :gemini-4-neon-high {:displayName "Gemini Neon (High)" :maxTokens 1048576 :maxOutputTokens 262144
                                 :supportsImages true :supportsThinking true :thinkingLevel 3
                                 :modelProvider "MODEL_PROVIDER_GOOGLE" :apiProvider "API_PROVIDER_GOOGLE_GEMINI"}
            :gemini-4-neon-xhigh {:displayName "Gemini Neon (XHigh)" :maxTokens 1048576 :maxOutputTokens 262144
                                  :supportsImages true :supportsThinking true :thinkingLevel 100
                                  :modelProvider "MODEL_PROVIDER_GOOGLE" :apiProvider "API_PROVIDER_GOOGLE_GEMINI"}
            :claude-opus-5-5-low {:displayName "Claude Opus 5.5 (Low)" :maxTokens 1000000 :maxOutputTokens 128000
                                  :supportsImages true :supportsThinking true :thinkingLevel 1
                                  :modelProvider "MODEL_PROVIDER_ANTHROPIC" :apiProvider "API_PROVIDER_ANTHROPIC_VERTEX"}
            :claude-opus-5-5-medium {:displayName "Claude Opus 5.5 (Medium)" :maxTokens 1000000 :maxOutputTokens 128000
                                     :supportsImages true :supportsThinking true :thinkingLevel 2
                                     :modelProvider "MODEL_PROVIDER_ANTHROPIC" :apiProvider "API_PROVIDER_ANTHROPIC_VERTEX"}
            :gemini-3.5-flash-lite {:displayName "Gemini 3.5 Flash Lite" :maxTokens 1048576 :maxOutputTokens 65535
                                    :supportsImages true :supportsThinking true
                                    :modelProvider "MODEL_PROVIDER_GOOGLE" :apiProvider "API_PROVIDER_GOOGLE_GEMINI"}
            :gemini-nano-banana-3 {:displayName "Nano Banana 3" :maxTokens 65536 :maxOutputTokens 65536}
            :gemini-3.1-flash-image {:displayName "Gemini 3.1 Flash Image"}
            :chat_internal {:maxTokens 1}
            :gemini-old {:displayName "Old" :disabled true}}
   :defaultAgentModelId "gemini-4-neon-high"
   :imageGenerationModelIds ["gemini-nano-banana-3" "gemini-3.1-flash-image"]
   :agentModelSorts [{:groups [{:modelIds ["gemini-4-neon-high" "gemini-4-neon-xhigh" "gemini-4-neon-low"
                                           "claude-opus-5-5-low" "claude-opus-5-5-medium"
                                           "gemini-nano-banana-3" "gemini-3.1-flash-image"]}]}]
   :tieredModelIds {:flashLite ["gemini-3.5-flash-lite"]}
   :groupedModels {:gemini-4-neon {:supportedThinkingLevels [{:thinkingSuffix "low"} {:thinkingSuffix "medium"}
                                                             {:thinkingSuffix "high"} {:thinkingSuffix "xhigh"}]}
                   :claude-opus-5-5 {:supportedThinkingLevels [{:thinkingSuffix "low"} {:thinkingSuffix "medium"}
                                                               {:thinkingSuffix "high"}]}
                   :gemini-helium {:supportedThinkingLevels [{:thinkingSuffix "low"}]}}})

(deftest parse-models-test
  (let [models (#'m.antigravity/parse-models live-models)]
    (testing "the chat models: no image ones, disabled ones nor ones the picker doesn't list"
      (is (= #{"gemini-4-neon" "claude-opus-5-5" "gemini-3.5-flash-lite"} (set (keys models)))))
    (testing "a model's thinking levels are its variants, each sending its level's model id"
      (is (= {:limit {:context 1048576 :output 262144}
              :imageInput true
              :discovered-reason? true
              :discovered-provider-data {:model-provider "MODEL_PROVIDER_GOOGLE"
                                         :api-provider "API_PROVIDER_GOOGLE_GEMINI"
                                         :thinking? true
                                         :default? true}
              :discovered-variants {"default" {:model "gemini-4-neon-high"}
                                    "low" {:model "gemini-4-neon-low"}
                                    "high" {:model "gemini-4-neon-high"}
                                    "xhigh" {:model "gemini-4-neon-xhigh"}}}
             (get models "gemini-4-neon"))))
    (testing "the default variant takes the default model's level, else the highest the model has"
      (is (match? {:limit {:context 1000000 :output 128000}
                   :discovered-provider-data (m/equals {:model-provider "MODEL_PROVIDER_ANTHROPIC"
                                                        :api-provider "API_PROVIDER_ANTHROPIC_VERTEX"
                                                        :thinking? true})
                   :discovered-variants {"default" {:model "claude-opus-5-5-medium"}
                                         "low" {:model "claude-opus-5-5-low"}
                                         "medium" {:model "claude-opus-5-5-medium"}}}
                  (get models "claude-opus-5-5"))))
    (testing "a model offered at one level only is a plain model"
      (is (match? {:limit {:output 65535} :discovered-variants m/absent}
                  (get models "gemini-3.5-flash-lite")))))
  (testing "level model ids asked for, e.g. a config's from before, are models too, with their own limits and thinking"
    (let [models (#'m.antigravity/parse-models live-models #{"gemini-4-neon-low" "gemini-4-neon-medium" "gemini-3.5-flash-lite" "nope"})]
      (is (= #{"gemini-4-neon" "claude-opus-5-5" "gemini-3.5-flash-lite" "gemini-4-neon-low"} (set (keys models))))
      (is (= {:limit {:context 1048576 :output 262144}
              :imageInput true
              :discovered-reason? true
              :discovered-provider-data {:model-provider "MODEL_PROVIDER_GOOGLE"
                                         :api-provider "API_PROVIDER_GOOGLE_GEMINI"
                                         :thinking? true}}
             (get models "gemini-4-neon-low")))
      (is (= (#'m.antigravity/parse-models live-models) (dissoc models "gemini-4-neon-low")))))
  (testing "image models by name when fetchAvailableModels doesn't list them"
    (is (= #{"gemini-4-neon-xhigh"}
           (set (keys (#'m.antigravity/parse-models
                       {:models {:gemini-4-neon-xhigh {:displayName "Gemini 4 Neon" :maxTokens 1048576}
                                 :gemini-3.1-flash-image {:displayName "Image"}}
                        :agentModelSorts [{:groups [{:modelIds ["gemini-4-neon-xhigh" "gemini-3.1-flash-image"]}]}]}))))))
  (testing "an image model listed as a chat one when imageGenerationModelIds leaves it out"
    (is (contains? (#'m.antigravity/parse-models
                    {:models {:gemini-imagery {:displayName "Imagery"}}
                     :imageGenerationModelIds []})
                   "gemini-imagery"))))

(deftest configured-model-ids-test
  (is (= #{"gemini-4-neon-high" "gemini-4-neon-low"}
         (#'m.antigravity/configured-model-ids {:defaultModel "antigravity/gemini-4-neon-high"
                                                :agent {"code" {:defaultModel "gemini-4-neon-low"}
                                                        "plan" {:defaultModel "anthropic/claude-sonnet-5-5"}
                                                        "other" {}}}
                                               "antigravity")))
  (is (= #{} (#'m.antigravity/configured-model-ids {:defaultModel "antigravity/"} "antigravity"))))

(deftest models-override-old-level-ids-test
  (testing "a config's default model from before the levels were variants stays listed"
    (with-redefs-fn {#'m.antigravity/fetch-available-models! (fn [_ _ _] live-models)}
      #(let [models (#'m.antigravity/models-override {:provider "antigravity"
                                                     :config {:defaultModel "antigravity/gemini-4-neon-high"}
                                                     :auth-type :auth/oauth
                                                     :api-key "tok"
                                                     :provider-auth {:project-id "p"}})]
        (is (match? {"gemini-4-neon-high" {:limit {:output 262144}
                                            :discovered-reason? true
                                            :discovered-variants m/absent}
                     "gemini-4-neon" {:discovered-variants {"default" {:model "gemini-4-neon-high"}}}}
                    models))
        (is (not (contains? models "gemini-4-neon-low")))))))

(deftest default-model-test
  (let [db (fn [models] {:auth {"antigravity" {:type :auth/oauth}}
                         :models (merge {"anthropic/claude-sonnet-5-5" {}} models)})]
    (testing "the account's default model"
      (is (= "antigravity/gemini-4-neon"
             (#'m.antigravity/default-model
              {:db (db {"antigravity/gemini-3.5-flash-lite" {}
                        "antigravity/claude-opus-5-5" {}
                        "antigravity/gemini-4-neon" {:provider-data {:default? true}}})}))))
    (testing "until the account's models come, the fallback one"
      (is (= "antigravity/gemini-4-neon"
             (#'m.antigravity/default-model
              {:db (db {"antigravity/gemini-4-carbon" {} "antigravity/gemini-4-neon" {}})}))))
    (testing "else the first Gemini one"
      (is (= "antigravity/gemini-3.5-flash-lite"
             (#'m.antigravity/default-model
              {:db (db {"antigravity/claude-opus-5-5" {} "antigravity/gemini-3.5-flash-lite" {}})}))))
    (testing "none without a login"
      (is (nil? (#'m.antigravity/default-model {:db {:models {"antigravity/gemini-4-neon" {}}}}))))))

(deftest fallback-models-test
  (let [models (get-in m.antigravity/module [:config-defaults :providers "antigravity" :models])]
    (testing "the live output limit"
      (is (every? #(= {:context 1048576 :output 262144} (:limit %)) (vals models))))
    (testing "each level a variant, the default one high"
      (is (= {"default" {:model "gemini-4-neon-high"}
              "low" {:model "gemini-4-neon-low"}
              "medium" {:model "gemini-4-neon-medium"}
              "high" {:model "gemini-4-neon-high"}
              "xhigh" {:model "gemini-4-neon-xhigh"}}
             (get-in models ["gemini-4-neon" :variants]))))))

(deftest quota-windows-test
  (testing "a window per bucket of each group, named as Cloud Code names them"
    (is (match? (m/equals
                 [{:id "gemini-weekly" :label "Gemini Models 7d" :used-percent 40.0
                   :resets-at 1798876800 :window-minutes 10080}
                  {:id "gemini-5h" :label "Gemini Models 5h" :used-percent 0.1
                   :resets-at 1798848000 :window-minutes 300}
                  {:id "3p-weekly" :label "Claude and GPT models 7d" :used-percent 0.0 :window-minutes 10080}
                  {:id "3p-5h" :label "Claude and GPT models 5h" :used-percent 100.0 :window-minutes 300}])
                (#'m.antigravity/quota-summary->windows
                 {:groups [{:displayName "Gemini Models"
                            :buckets [{:bucketId "gemini-weekly" :window "weekly"
                                       :remainingFraction 0.6 :resetTime "2027-01-02T08:00:00Z"}
                                      {:bucketId "gemini-5h" :window "5h"
                                       :remainingFraction 0.99903107 :resetTime "2027-01-02T00:00:00Z"}]}
                           {:displayName "Claude and GPT models"
                            :buckets [{:bucketId "3p-weekly" :window "weekly" :remainingFraction 1}
                                      ;; an exhausted bucket: no remainingFraction
                                      {:bucketId "3p-5h" :window "5h"}]}]}))))
  (testing "groups and windows it doesn't know show up as they come"
    (is (match? (m/equals
                 [{:id "media-monthly" :label "Media models monthly" :used-percent 25.0 :window-minutes m/absent}
                  {:id "new-models-1d" :label "New models 1d" :used-percent 50.0 :window-minutes 1440}
                  {:id "x-daily" :label "x-daily" :used-percent 10.0 :window-minutes m/absent}])
                (#'m.antigravity/quota-summary->windows
                 {:groups [{:displayName "Media models"
                            :buckets [{:bucketId "media-monthly" :window "monthly" :remainingFraction 0.75}]}
                           {:displayName "New models"
                            :buckets [{:window "daily" :remainingFraction "0.5"}]}
                           {:buckets [{:bucketId "x-daily" :remainingFraction 0.9}
                                      {:remainingFraction 0.1}
                                      "junk"]}]}))))
  (testing "no groups, no windows"
    (is (= [] (#'m.antigravity/quota-summary->windows {})))
    (is (= [] (#'m.antigravity/quota-summary->windows {:groups []})))
    (is (= [] (#'m.antigravity/quota-summary->windows nil)))
    (is (= [] (#'m.antigravity/quota-summary->windows {:groups [{:displayName "Gemini Models" :buckets []}]}))))
  (testing "fetch-quota asks for the account's quota summary"
    (let [calls* (atom [])]
      (with-redefs [m.antigravity/cloud-code-post! (fn [_url token method body]
                                                     (swap! calls* conj [token method body])
                                                     {:groups [{:displayName "Gemini Models"
                                                                :buckets [{:bucketId "gemini-5h" :window "5h" :remainingFraction 0.5}]}]})]
        (is (match? [{:id "gemini-5h" :label "Gemini Models 5h" :used-percent 50.0}]
                    (#'m.antigravity/fetch-quota {:provider "antigravity"
                                                  :config {}
                                                  :provider-auth {:api-key "tok" :project-id "p"}})))
        (is (= [["tok" "retrieveUserQuotaSummary" {:project "p"}]] @calls*))))))

(deftest oauth-url-test
  (let [{:keys [url verifier state]} (#'m.antigravity/oauth-url)
        params (ring.util/form-decode (second (string/split url #"\?" 2)))]
    (is (string? verifier))
    (is (match? {"client_id" #"^1071006060591-"
                 "redirect_uri" "http://localhost:51121/oauth-callback"
                 "scope" #"auth/cclog"
                 "access_type" "offline"
                 "prompt" "consent"
                 "code_challenge_method" "S256"
                 "state" state}
                params))))

(deftest token-requests-test
  (let [req* (atom nil)]
    (with-redefs [http/post (fn [url opts]
                              (reset! req* {:url url :form (ring.util/form-decode (:body opts))})
                              {:status 200 :body (json/generate-string {:access_token "new-access" :expires_in 3599})})]
      (testing "a refresh keeps the refresh token when Google sends none"
        (is (match? {:access-token "new-access" :refresh-token "old-refresh" :expires-at int?}
                    (#'m.antigravity/oauth-refresh "old-refresh")))
        (is (match? {:url "https://oauth2.googleapis.com/token"
                     :form {"grant_type" "refresh_token"
                            "refresh_token" "old-refresh"
                            "client_id" #"^1071006060591-"
                            "client_secret" #"^GOCSPX-"}}
                    @req*)))
      (testing "a code exchange without a refresh token fails"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no refresh token"
                              (#'m.antigravity/oauth-authorize "code" "verifier")))))))

(defn ^:private with-cloud-code
  "Runs `f` with Cloud Code answering each method with `(answers method)`, a
   body or `{:status :body}`, recording `[method body]` calls."
  [answers f]
  (let [calls* (atom [])]
    (with-redefs [http/post (fn [url opts]
                              (let [method (second (re-find #"v1internal:(\w+)" url))
                                    answer (answers method)]
                                (swap! calls* conj [method (json/parse-string (:body opts) true)])
                                (if (and (map? answer) (:status answer))
                                  (update answer :body json/generate-string)
                                  {:status 200 :body (json/generate-string answer)})))]
      (f calls*))))

(def ^:private test-endpoint {:api-url "https://cloudcode-test.googleapis.com" :user-agent "ua"})

(deftest account-project-test
  (testing "an account with no tier yet gets onboarded to its default tier"
    (with-cloud-code
      {"loadCodeAssist" {:paidTier {:id "g1-ultra-tier"}
                         :allowedTiers [{:id "legacy-tier"} {:id "standard-tier" :isDefault true}]}
       "onboardUser" {:done true :response {:cloudaicompanionProject {:id "proj-1"}}}}
      (fn [calls*]
        (is (= {:project-id "proj-1" :paid-tier "g1-ultra-tier"}
               (#'m.antigravity/account-project! test-endpoint "tok" {:onboard? true :ide-version "9.9.9"})))
        (is (match? [["loadCodeAssist" {:metadata {:ideType "ANTIGRAVITY"}}]
                     ["onboardUser" {:tier_id "standard-tier" :metadata {:ide_type "ANTIGRAVITY"
                                                                         :ide_version "9.9.9"}}]]
                    @calls*)))))
  (testing "an account with a tier but no project isn't onboarded: it uses the fallback project"
    (with-cloud-code
      {"loadCodeAssist" {:currentTier {:id "free-tier"} :paidTier {:id "g1-ultra-tier"}}}
      (fn [calls*]
        (is (= {:tier "free-tier" :paid-tier "g1-ultra-tier"}
               (#'m.antigravity/account-project! test-endpoint "tok" {:onboard? true})))
        (is (= ["loadCodeAssist"] (map first @calls*))))))
  (testing "a failed loadCodeAssist throws, and nothing gets onboarded"
    (with-cloud-code
      {"loadCodeAssist" {:status 503 :body {:error {:status "UNAVAILABLE" :message "try later"}}}}
      (fn [calls*]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"loadCodeAssist failed \(503\): UNAVAILABLE: try later"
                              (#'m.antigravity/account-project! test-endpoint "tok" {:onboard? true})))
        (is (= ["loadCodeAssist"] (map first @calls*))))))
  (testing "without onboard?, none either"
    (with-cloud-code
      {"loadCodeAssist" {:allowedTiers [{:id "standard-tier" :isDefault true}]}}
      (fn [calls*]
        (is (= {} (#'m.antigravity/account-project! test-endpoint "tok" {:onboard? false})))
        (is (= ["loadCodeAssist"] (map first @calls*)))))))

(deftest save-login-test
  (testing "a login whose project lookup fails is still saved, without a project"
    (with-cloud-code
      {"loadCodeAssist" {:status 503 :body {:error {:status "UNAVAILABLE"}}}}
      (fn [calls*]
        (let [db* (atom {:auth {"antigravity" {:step :login/waiting-browser}}})]
          (#'m.antigravity/save-login! "antigravity" db* {} {:access-token "a" :refresh-token "r" :expires-at 1})
          (is (= {:step :login/done :type :auth/oauth :api-key "a" :refresh-token "r" :expires-at 1}
                 (get-in @db* [:auth "antigravity"])))
          (is (= ["loadCodeAssist"] (map first @calls*))))))))

(deftest auth-project-id-test
  (reset! @#'m.antigravity/project-lookups* {})
  (testing "a login's project goes as it is, with no lookup"
    (with-cloud-code {}
      (fn [calls*]
        (is (= "p" (#'m.antigravity/auth-project-id "antigravity" test-endpoint {:project-id "p" :api-key "tok"})))
        (is (= [] @calls*)))))
  (testing "a login without one looks it up once per process, without onboarding"
    (with-cloud-code
      {"loadCodeAssist" {:cloudaicompanionProject "looked-up"}}
      (fn [calls*]
        (is (= "looked-up" (#'m.antigravity/auth-project-id "antigravity" test-endpoint {:api-key "tok"})))
        (is (= "looked-up" (#'m.antigravity/auth-project-id "antigravity" test-endpoint {:api-key "tok"})))
        (is (= ["loadCodeAssist"] (map first @calls*))))))
  (testing "a failed lookup leaves it without one, and isn't retried on every request, only after a while"
    (reset! @#'m.antigravity/project-lookups* {})
    (with-cloud-code
      {"loadCodeAssist" {:status 500 :body {}}}
      (fn [calls*]
        (is (nil? (#'m.antigravity/auth-project-id "other" test-endpoint {:api-key "tok"})))
        (is (nil? (#'m.antigravity/auth-project-id "other" test-endpoint {:api-key "tok"})))
        (is (= ["loadCodeAssist"] (map first @calls*)))
        (with-redefs [m.antigravity/project-lookup-retry-ms -1]
          (is (nil? (#'m.antigravity/auth-project-id "other" test-endpoint {:api-key "tok"})))
          (is (= ["loadCodeAssist" "loadCodeAssist"] (map first @calls*))))))))

(deftest renew-token-step-test
  (doseq [[label auth] [["with a project" {:project-id "p"}]
                        ["without a project" {}]]]
    (testing (str label ", a renewal only asks Google for a token: no Cloud Code call under the lock")
      (let [urls* (atom [])
            db* (atom {:auth {"antigravity" (merge {:type :auth/oauth :api-key "old" :refresh-token "r" :expires-at 1}
                                                   auth)}})]
        (with-redefs [http/post (fn [url _]
                                  (swap! urls* conj url)
                                  {:status 200 :body (json/generate-string {:access_token "new" :expires_in 3600})})]
          (#'m.antigravity/renew-token-step {:db* db* :provider "antigravity" :config {}})
          (is (= ["https://oauth2.googleapis.com/token"] @urls*))
          (is (match? (merge {:step :login/done :type :auth/oauth :api-key "new" :refresh-token "r" :expires-at #(> % 1)}
                             auth)
                      (get-in @db* [:auth "antigravity"])))))))
  (testing "a refused renewal throws Google's reason, never the body"
    (let [db* (atom {:auth {"antigravity" {:refresh-token "r"}}})]
      (with-redefs [http/post (fn [_ _] {:status 400 :body (json/generate-string {:error "invalid_grant"
                                                                                  :id_token "secret-token"})})]
        (let [e (try (#'m.antigravity/renew-token-step {:db* db* :provider "antigravity" :config {}})
                     nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (= "Google token refresh failed (400): invalid_grant" (ex-message e)))
          (is (= {:status 400} (ex-data e))))))))

(deftest token-request-errors-test
  (testing "a non-200 answer reports only its status and error fields"
    (doseq [[body reason] [[{:error "invalid_grant" :error_description "Token has been expired or revoked."}
                            "Token has been expired or revoked."]
                           [{:error {:status "PERMISSION_DENIED" :message "nope"}} "nope"]
                           [{:access_token "leaked"} "no error details"]
                           ["<html>access_token=leaked</html>" "no error details"]]]
      (with-redefs [http/post (fn [_ _] {:status 401 :body (if (string? body) body (json/generate-string body))})]
        (let [message (try (#'m.antigravity/oauth-refresh "r") nil
                           (catch clojure.lang.ExceptionInfo e (ex-message e)))]
          (is (= (str "Google token refresh failed (401): " reason) message))
          (is (not (string/includes? message "leaked"))))))))

(deftest api-url-refusal-test
  (testing "only https googleapis.com hosts get the token"
    (doseq [url ["https://daily-cloudcode-pa.googleapis.com" "https://cloudcode-pa.googleapis.com/" "https://GOOGLEAPIS.com"]]
      (is (#'m.antigravity/google-api-url? url) url))
    (doseq [url ["http://daily-cloudcode-pa.googleapis.com" "https://evil.com" "https://googleapis.com.evil.com"
                 "https://evilgoogleapis.com" "https://x.googleapis.com@evil.com" "localhost:8080" "" nil]]
      (is (not (#'m.antigravity/google-api-url? url)) (pr-str url))))
  (testing "Cloud Code calls to another host fail before sending anything"
    (let [sent* (atom 0)]
      (with-redefs [http/post (fn [_ _] (swap! sent* inc) {:status 200 :body "{}"})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"only sends the Google login's token to https googleapis.com hosts, not to https://evil.example"
                              (#'m.antigravity/cloud-code-post! {:api-url "https://evil.example"} "tok" "loadCodeAssist" {})))
        (testing "and so do chat requests, as an error"
          (let [events* (atom [])]
            (m.antigravity/chat! (assoc base-opts :api-url "http://localhost:9999") (callbacks events*))
            (is (match? [[:error {:message #"not to http://localhost:9999"}]] @events*))))
        (is (= 0 @sent*))))))

(deftest session-id-test
  (let [chat-a [{:role "user" :content [{:type :text :text "Fix the bug"}]}]
        chat-b [{:role "user" :content "Write docs"}]
        id #(#'m.antigravity/session-id %1 %2)]
    (testing "the same across a chat's requests"
      (is (= (id "u@ECA/code" chat-a)
             (id "u@ECA/code" (into chat-a [{:role "assistant" :content "ok"} {:role "user" :content "more"}])))))
    (testing "another for another chat or agent"
      (is (not= (id "u@ECA/code" chat-a) (id "u@ECA/code" chat-b)))
      (is (not= (id "u@ECA/code" chat-a) (id "u@ECA/plan" chat-a))))
    (testing "a UUID, made at run time"
      (is (uuid? (parse-uuid (id nil []))))
      (is (delay? @#'m.antigravity/process-session-seed)))
    (testing "requests send it"
      (with-responses
        [[{:candidates [{:content {:role "model" :parts [{:text "Hi"}]} :finishReason "STOP"}]}]]
        (fn [requests*]
          (m.antigravity/chat! (assoc base-opts :prompt-cache-key "u@ECA/code") (callbacks (atom [])))
          (is (= (id "u@ECA/code" (:user-messages base-opts))
                 (get-in (first @requests*) [:body :request :sessionId]))))))))

(deftest finish-test
  (testing "a stream with content but no finishReason was cut: a premature finish, so ECA continues"
    (with-responses
      [[{:candidates [{:content {:role "model" :parts [{:text "Hel"}]}}]}]]
      (fn [_]
        (let [events* (atom [])]
          (m.antigravity/chat! base-opts (callbacks events*))
          (is (match? [[:message {:type :text :text "Hel"}]
                       [:message {:type :finish :finish-reason "STOP" :premature? true}]]
                      @events*))))))
  (testing "with a finishReason, a normal finish"
    (with-responses
      [[{:candidates [{:content {:role "model" :parts [{:text "Hello"}]} :finishReason "STOP"}]}]]
      (fn [_]
        (let [events* (atom [])]
          (m.antigravity/chat! base-opts (callbacks events*))
          (is (match? [[:message {:type :text}] [:message (m/equals {:type :finish :finish-reason "STOP"})]]
                      @events*))))))
  (testing "a prompt blocked for any reason, OTHER too, is a refusal"
    (with-responses
      [[{:promptFeedback {:blockReason "OTHER"}}]]
      (fn [_]
        (let [events* (atom [])]
          (m.antigravity/chat! base-opts (callbacks events*))
          (is (= [[:message {:type :refusal :category "OTHER"}]] @events*))))))
  (testing "a stream error after thoughts closes the reasoning first"
    (with-redefs [http/post (fn [_ _]
                              {:status 200
                               :body (java.io.ByteArrayInputStream.
                                      (.getBytes (str (sse [{:candidates [{:content {:parts [{:thought true :text "hmm"}]}}]}])
                                                      "data: {\"error\":{\"code\":500,\"message\":\"boom\"}}\n\n")))})]
      (let [events* (atom [])]
        (m.antigravity/chat! base-opts (callbacks events*))
        (is (match? [[:reason {:status :started}]
                     [:reason {:status :thinking}]
                     [:reason {:status :finished}]
                     [:error {:status 500}]]
                    @events*))))))

(deftest non-200-test
  (testing "a non-200 answer reports its status and error, not its body"
    (with-redefs [http/post (fn [_ _] {:status 403
                                       :body (java.io.ByteArrayInputStream.
                                              (.getBytes (json/generate-string {:error {:status "PERMISSION_DENIED"
                                                                                        :message "denied"
                                                                                        :details [{:token "secret"}]}})))})]
      (let [events* (atom [])]
        (m.antigravity/chat! base-opts (callbacks events*))
        (is (match? [[:error {:status 403 :message "Antigravity response status 403: PERMISSION_DENIED: denied"}]]
                    @events*)))))
  (testing "the error data ECA logs keeps only the error fields retries read, not what the body echoes"
    (with-redefs [http/post (fn [_ _] {:status 429
                                       :body (java.io.ByteArrayInputStream.
                                              (.getBytes (json/generate-string
                                                          {:error {:code 429 :status "RESOURCE_EXHAUSTED" :message "slow"
                                                                   :details [{"@type" "type.googleapis.com/google.rpc.RetryInfo" :retryDelay "2s"}
                                                                             {"@type" "x.DebugInfo" :debug "Authorization: Bearer ya29.FAKELEAK"}]}})))})]
      (let [events* (atom [])]
        (m.antigravity/chat! base-opts (callbacks events*))
        (let [[[_ error]] @events*]
          (is (not (string/includes? (pr-str error) "FAKELEAK")))
          (is (some? (#'m.antigravity/retry-after-ms {:error-data error})))
          (is (match? {:code "RESOURCE_EXHAUSTED" :message "Antigravity RESOURCE_EXHAUSTED: slow"}
                      (#'m.antigravity/enrich-error {:error-data error})))))))
  (testing "nor a stream error event's"
    (with-redefs [http/post (fn [_ _]
                              {:status 200
                               :body (java.io.ByteArrayInputStream.
                                      (.getBytes "data: {\"error\":{\"code\":500,\"message\":\"boom\",\"details\":[{\"debug\":\"ya29.FAKELEAK\"}]}}\n\n"))})]
      (let [events* (atom [])]
        (m.antigravity/chat! base-opts (callbacks events*))
        (is (match? [[:error {:status 500 :message #"boom"}]] @events*))
        (is (not (string/includes? (pr-str @events*) "FAKELEAK"))))))
  (testing "nor an HTML page's"
    (with-redefs [http/post (fn [_ _] {:status 404
                                       :body (java.io.ByteArrayInputStream. (.getBytes "<html><body>Not Found</body></html>"))})]
      (let [events* (atom [])]
        (m.antigravity/chat! base-opts (callbacks events*))
        (is (match? [[:error {:status 404 :message "Antigravity response status 404: no error details"}]]
                    @events*))))))

(deftest thought-signatures-test
  (testing "signatures are kept with the model that made them"
    (with-responses
      [[{:candidates [{:content {:parts [{:thought true :text "plan" :thoughtSignature "thought-sig"}
                                         {:functionCall {:name "eca__read_file" :args {}} :thoughtSignature "call-sig"}]}
                       :finishReason "STOP"}]}]]
      (fn [_]
        (let [events* (atom [])
              called* (atom nil)]
          (m.antigravity/chat! (assoc base-opts :model "claude-opus-4-6-thinking")
                               (assoc (callbacks events*) :on-tools-called #(do (reset! called* %) nil)))
          (is (match? (m/embeds [[:reason {:status :finished :external-id "claude-opus-4-6-thinking|thought-sig"}]])
                      @events*))
          (is (match? [{:external-id "claude-opus-4-6-thinking|call-sig"}] @called*))))))
  (let [history [{:role "user" :content "q"}
                 {:role "reason" :content {:text "plan" :external-id "claude-opus-4-6-thinking|thought-sig"}}
                 {:role "tool_call" :content {:id "1" :full-name "a" :arguments {} :external-id "claude-opus-4-6-thinking|call-sig"}}
                 {:role "tool_call_output" :content {:id "1" :full-name "a" :output {:contents []}}}]]
    (testing "a Claude model gets the latest turn's thoughts back, before its calls, with their signatures"
      (is (match? [{:role "user"}
                   {:role "model" :parts [{:thought true :text "plan" :thoughtSignature "thought-sig"}
                                          {:functionCall {:name "a"} :thoughtSignature "call-sig"}]}
                   {:role "user" :parts [{:functionResponse {:id "1"}}]}]
                  (#'m.antigravity/->contents history {:model "claude-opus-4-6-thinking"
                                                       :provider-data {:model-provider "MODEL_PROVIDER_ANTHROPIC"}}))))
    (testing "earlier turns' thoughts aren't sent"
      (is (match? [{:role "user"} {:role "model" :parts [(m/equals {:functionCall map? :thoughtSignature "call-sig"})]}
                   {:role "user"} {:role "model" :parts [{:text "done"}]} {:role "user" :parts [{:text "next"}]}]
                  (#'m.antigravity/->contents (into history [{:role "assistant" :content "done"}
                                                             {:role "user" :content "next"}])
                                              {:model "claude-opus-4-6-thinking"}))))
    (testing "after a /model switch, another model's signatures are dropped: a Gemini 3 model gets the sentinel"
      (is (match? [{:role "user"}
                   {:role "model" :parts [(m/equals {:functionCall map? :thoughtSignature "skip_thought_signature_validator"})]}
                   {:role "user"}]
                  (#'m.antigravity/->contents history {:model "gemini-3-pro-high" :sentinel? true})))
      (testing "and another Claude model gets neither the thoughts nor the call's signature"
        (is (match? [{:role "user"}
                     {:role "model" :parts [(m/equals {:functionCall map?})]}
                     {:role "user"}]
                    (#'m.antigravity/->contents history {:model "claude-sonnet-4-6"})))))
    (testing "a signature saved without its model goes as it is"
      (is (match? [{:role "model" :parts [{:thoughtSignature "legacy"}]}]
                  (#'m.antigravity/->contents [{:role "tool_call" :content {:id "1" :full-name "a" :external-id "legacy"}}]
                                              {:model "gemini-3-pro-high" :sentinel? true}))))))

(deftest variant-thinking-config-test
  (testing "with reasoning off, a variant's thinkingConfig is dropped, its other generationConfig kept"
    (let [request #(#'m.antigravity/generate-request
                    (assoc base-opts :reason? %
                           :extra-payload {:generationConfig {:temperature 0.2 :thinkingConfig {:thinkingLevel "high"}}})
                    [])]
      (is (= {:maxOutputTokens 1000 :temperature 0.2} (:generationConfig (request false))))
      (is (match? {:temperature 0.2 :thinkingConfig {:includeThoughts true :thinkingLevel "high"}}
                  (:generationConfig (request true)))))))

(deftest duration-test
  (is (= 3950 (#'m.antigravity/duration->ms "3.95s")))
  (is (= 3723000 (#'m.antigravity/duration->ms "1h2m3s")))
  (is (= 90500 (#'m.antigravity/duration->ms "1m30s500ms")))
  (is (nil? (#'m.antigravity/duration->ms "soon")))
  (let [now (System/currentTimeMillis)
        reset-ms (#'m.antigravity/retry-after-ms
                  {:error-data {:status 429
                                :body (json/generate-string {:error {:message "Your quota will reset after 1h2m3s."}})}})]
    (is (<= (+ now 3723000) reset-ms (+ now 3724000)))))

(defn ^:private oauth-callback!
  [port query]
  (slurp (str "http://127.0.0.1:" port "/oauth-callback?" query)))

(deftest start-callback-server!-test
  (let [port (oauth/get-free-port)
        logins (atom [])]
    (with-redefs [m.antigravity/callback-port port
                  m.antigravity/oauth-authorize (fn [code verifier]
                                                  (if (and (= "good-code" code) (= "v" verifier))
                                                    {:access-token "a"}
                                                    (throw (ex-info "invalid_grant" {}))))]
      (#'m.antigravity/start-callback-server! {:verifier "v" :state "s"
                                               :on-login #(swap! logins conj %)
                                               :on-failure identity})
      (try
        (testing "the redirect comes back on Antigravity's path"
          (is (string/includes? (oauth-callback! port "code=good-code&state=s") "Authentication Successful"))
          (is (= [{:access-token "a"}] @logins)))
        (finally
          (oauth/stop-oauth-server! port))))))

(defn ^:private serving? [port]
  (try (oauth-callback! port "") true
       (catch java.io.FileNotFoundException _ true) ;; a 404: still serving
       (catch java.io.IOException _ false)))

(def ^:private good-login {:type :auth/oauth :api-key "a" :refresh-token "r" :expires-at 9999999999 :step :login/done})

(deftest login-server-lifetime-test
  (let [port (oauth/get-free-port)]
    (with-redefs [m.antigravity/callback-port port]
      (testing "cancelling the login stops its callback server and gives back the earlier login"
        (let [db* (atom {:auth {"antigravity" good-login}})
              failures* (atom [])]
          (#'m.antigravity/start-login! "antigravity" db* {} (fn []) #(swap! failures* conj %))
          (try
            (is (= {:step :login/waiting-browser} (get-in @db* [:auth "antigravity"])))
            (is (serving? port))
            ;; what /login's cancel does
            (swap! db* assoc-in [:auth "antigravity"] {})
            (is (= good-login (get-in @db* [:auth "antigravity"])))
            (Thread/sleep 2500)
            (is (not (serving? port)))
            (is (= [] @failures*))
            (finally (oauth/stop-oauth-server! port)))))
      (testing "an error redirect fails the login and gives back the earlier one"
        (let [db* (atom {:auth {"antigravity" good-login}})
              failures* (atom [])
              url (#'m.antigravity/start-login! "antigravity" db* {} (fn []) #(swap! failures* conj %))
              state (get (ring.util/form-decode (second (string/split url #"\?" 2))) "state")]
          (try
            (oauth-callback! port (str "error=access_denied&state=" state))
            (Thread/sleep 800)
            (is (= ["access_denied"] @failures*))
            (is (= good-login (get-in @db* [:auth "antigravity"])))
            (finally (oauth/stop-oauth-server! port)))))
      (testing "a chat /login that is cancelled gives back the login /login kept as :previous-auth"
        (let [db* (atom {:auth {"antigravity" {:step :login/start :previous-auth good-login}}})]
          (#'m.antigravity/start-step {:db* db* :chat-id "c" :provider "antigravity" :config {}
                                       :send-msg! (fn [_]) :login-done! (fn [])})
          (try
            (is (= {:step :login/waiting-browser} (get-in @db* [:auth "antigravity"])))
            ;; what /login's cancel does
            (swap! db* assoc-in [:auth "antigravity"] {})
            (is (= good-login (get-in @db* [:auth "antigravity"])))
            (finally (oauth/stop-oauth-server! port)))))
      (testing "a chat /login that fails leaves the login mode and gives back the earlier login"
        (let [db* (atom {:auth {"antigravity" {:step :login/start :previous-auth good-login}}
                         :chats {"c" {:status :login}}})
              msgs* (atom [])
              statuses* (atom [])]
          (with-redefs [messenger/chat-status-changed (fn [_ status] (swap! statuses* conj status))]
            (let [_ (#'m.antigravity/start-step {:db* db* :chat-id "c" :provider "antigravity" :config {}
                                                 :messenger ::messenger
                                                 :send-msg! #(swap! msgs* conj %)
                                                 :login-done! (fn [])})
                  url (some #(second (re-find #"\((https://accounts[^)]+)\)" %)) @msgs*)
                  state (get (ring.util/form-decode (second (string/split url #"\?" 2))) "state")]
              (try
                (oauth-callback! port (str "error=access_denied&state=" state))
                (Thread/sleep 800)
                (is (match? {:login-provider nil :status :idle} (get-in @db* [:chats "c"])))
                (is (= [{:chat-id "c" :status :idle}] @statuses*))
                (is (some #(string/includes? % "Error logging in with Google: access_denied") @msgs*))
                (is (= good-login (get-in @db* [:auth "antigravity"])))
                (finally (oauth/stop-oauth-server! port)))))))
      (testing "with no redirect in time, it stops, and the login fails, keeping none when there was none"
        (with-redefs [m.antigravity/login-timeout-ms 100]
          (let [db* (atom {:auth {}})
                failures* (atom [])]
            (#'m.antigravity/start-login! "antigravity" db* {} (fn []) #(swap! failures* conj %))
            (try
              (Thread/sleep 2700)
              (is (not (serving? port)))
              (is (match? [#"timed out"] @failures*))
              (is (= {} (get-in @db* [:auth "antigravity"])))
              (finally (oauth/stop-oauth-server! port)))))))))

(deftest stale-redirect-test
  (let [port (oauth/get-free-port)
        logins (atom [])]
    (with-redefs [m.antigravity/callback-port port
                  m.antigravity/oauth-authorize (fn [_ _] {:access-token "a"})]
      (#'m.antigravity/start-callback-server! {:verifier "v" :state "s"
                                               :on-login #(swap! logins conj %)
                                               :on-failure #(swap! logins conj [:failure %])})
      (try
        (is (string/includes? (oauth-callback! port "error=access_denied&state=old") "earlier login attempt"))
        (is (string/includes? (oauth-callback! port "code=c&state=old") "earlier login attempt"))
        (Thread/sleep 700)
        (is (= [] @logins) "another attempt's redirect neither logs in nor fails this one")
        (finally
          (oauth/stop-oauth-server! port))))))

(deftest clean-schema-edge-test
  (testing "a type of only null leaves no type"
    (is (= {:nullable true} (#'m.antigravity/clean-schema {:type ["null"]}))))
  (testing "a const that isn't a string gives no enum"
    (is (= {:type "integer"} (#'m.antigravity/clean-schema {:type "integer" :const 3})))
    (is (= {:type "string" :enum ["a"]} (#'m.antigravity/clean-schema {:type "string" :const "a"})))))

(deftest quota-unique-ids-test
  (is (= ["models-5h" "models-5h-2" "models-5h-3"]
         (map :id (#'m.antigravity/quota-summary->windows
                   {:groups [{:displayName "Models" :buckets [{:window "5h" :remainingFraction 0.5}
                                                              {:window "5h" :remainingFraction 0.4}]}
                             {:displayName "Models" :buckets [{:window "5h" :remainingFraction 0.3}]}]})))))
