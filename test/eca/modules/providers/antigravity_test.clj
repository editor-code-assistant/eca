(ns eca.modules.providers.antigravity-test
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.modules.providers.antigravity :as m.antigravity]
   [eca.oauth :as oauth]
   [hato.client :as http]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]
   [ring.util.codec :as ring.util]))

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
   :api-url "https://cloudcode.test"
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
          (is (match? [{:url "https://cloudcode.test/v1internal:streamGenerateContent?alt=sse"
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
                       [:reason {:status :finished :external-id "sig-1"}]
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
                        :external-id "call-sig"}]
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
                 false true))))
  (testing "a call without a signature gets the skip sentinel when the model takes it"
    (is (match? [{:role "model" :parts [{:thoughtSignature "skip_thought_signature_validator"}]}]
                (#'m.antigravity/->contents
                 [{:role "tool_call" :content {:id "1" :full-name "a" :arguments {}}}]
                 false true)))
    (is (match? [{:role "model" :parts [(m/equals {:functionCall map?})]}]
                (#'m.antigravity/->contents
                 [{:role "tool_call" :content {:id "1" :full-name "a" :arguments {}}}]
                 false false))))
  (testing "reasoning and other APIs' entries are dropped"
    (is (= [{:role "user" :parts [{:text "q"}]}]
           (#'m.antigravity/->contents
            [{:role "user" :content "q"}
             {:role "reason" :content {:text "hmm"}}
             {:role "tool_call" :content {:id "1" :full-name "a" :api :anthropic}}]
            false true)))))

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
                                                :provider-auth {:project-id "p"}}))))

(def ^:private request-base
  "What ECA gives `request-opts` besides the model and login."
  {:api-url "https://cloudcode.test"
   :user-messages [{:role "user" :content [{:type :text :text "Hi"}]}]
   :past-messages []
   :cancelled? (constantly false)})

(deftest request-opts-variant-model-test
  (let [base {:auth-type :auth/oauth :api-key "tok" :model "gemini-4-neon"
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
                                                                      :provider-config {:antigravityClient {:version "3.0.0"}}}))
                             (callbacks (atom [])))
        (is (match? [{:headers {"User-Agent" #"^antigravity/hub/3\.0\.0 "}}] @requests*))))))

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

(deftest account-project-test
  (testing "an account without a project gets onboarded to its default tier"
    (let [calls* (atom [])]
      (with-redefs [http/post (fn [url opts]
                                (let [method (second (re-find #"v1internal:(\w+)" url))]
                                  (swap! calls* conj [method (json/parse-string (:body opts) true)])
                                  {:status 200
                                   :body (json/generate-string
                                          (case method
                                            "loadCodeAssist" {:currentTier {:id "free-tier"}
                                                              :paidTier {:id "g1-ultra-tier"}
                                                              :allowedTiers [{:id "legacy-tier"} {:id "standard-tier" :isDefault true}]}
                                            "onboardUser" {:done true :response {:cloudaicompanionProject {:id "proj-1"}}}))}))]
        (is (= {:project-id "proj-1" :tier "free-tier" :paid-tier "g1-ultra-tier"}
               (#'m.antigravity/account-project! "antigravity"
                                                 {:providers {"antigravity" {:url "https://cloudcode.test"
                                                                             :antigravityClient {:version "9.9.9"}}}}
                                                 "tok")))
        (is (match? [["loadCodeAssist" {:metadata {:ideType "ANTIGRAVITY"}}]
                     ["onboardUser" {:tier_id "standard-tier" :metadata {:ide_type "ANTIGRAVITY"
                                                                         :ide_version "9.9.9"}}]]
                    @calls*))))))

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
