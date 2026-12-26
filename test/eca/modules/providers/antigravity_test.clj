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
                 false "gemini-4-neon-xhigh"))))
  (testing "a Gemini 3+ call without a signature gets the skip sentinel"
    (is (match? [{:role "model" :parts [{:thoughtSignature "skip_thought_signature_validator"}]}]
                (#'m.antigravity/->contents
                 [{:role "tool_call" :content {:id "1" :full-name "a" :arguments {}}}]
                 false "gemini-3-flash"))))
  (testing "reasoning and other APIs' entries are dropped"
    (is (= [{:role "user" :parts [{:text "q"}]}]
           (#'m.antigravity/->contents
            [{:role "user" :content "q"}
             {:role "reason" :content {:text "hmm"}}
             {:role "tool_call" :content {:id "1" :full-name "a" :api :anthropic}}]
            false "gemini-3-flash")))))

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

(deftest parse-models-test
  (is (= {"gemini-4-neon-xhigh" {:limit {:context 1048576 :output 65536}
                                 :imageInput true
                                 :discovered-reason? true}}
         (#'m.antigravity/parse-models
          {:models {:gemini-4-neon-xhigh {:displayName "Gemini 4 Neon" :maxTokens 1048576 :maxOutputTokens 65536
                                          :supportsImages true :supportsThinking true}
                    :gemini-3.1-flash-image {:displayName "Image"}
                    :chat_internal {:maxTokens 1}
                    :gemini-old {:displayName "Old" :disabled true}}
           :agentModelSorts [{:groups [{:modelIds ["gemini-4-neon-xhigh" "gemini-3.1-flash-image"]}]}]}))))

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
               (#'m.antigravity/account-project! "https://cloudcode.test" "tok")))
        (is (match? [["loadCodeAssist" {:metadata {:ideType "ANTIGRAVITY"}}]
                     ["onboardUser" {:tier_id "standard-tier" :metadata {:ide_type "ANTIGRAVITY"}}]]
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
