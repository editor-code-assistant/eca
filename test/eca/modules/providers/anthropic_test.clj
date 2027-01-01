(ns eca.modules.providers.anthropic-test
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.client-test-helpers :refer [with-client-proxied]]
   [eca.llm-api :as llm-api]
   [eca.modules.providers.anthropic :as m.anthropic]
   [hato.client :as http]
   [matcher-combinators.test :refer [match?]]
   [org.httpkit.server :as hk])
  (:import
   [java.io ByteArrayOutputStream]
   [java.nio ByteBuffer ByteOrder]
   [java.util Arrays]))

(defn ^:private sse [events]
  (apply str (map (fn [[event data]]
                    (str "event: " event "\ndata: " (json/generate-string data) "\n\n"))
                  events)))

(def ^:private tool-events
  [["message_start" {:message {:usage {:input_tokens 1}}}]
   ["content_block_start" {:index 0 :content_block {:type "tool_use" :id "call-1" :name "test_tool"}}]
   ["content_block_delta" {:index 0 :delta {:type "input_json_delta" :partial_json "{}"}}]
   ["content_block_stop" {:index 0}]
   ["message_delta" {:delta {:stop_reason "tool_use"} :usage {:output_tokens 1}}]
   ["message_stop" {}]])

(def ^:private final-events
  [["message_start" {:message {:usage {:input_tokens 2}}}]
   ["content_block_delta" {:index 0 :delta {:type "text_delta" :text "done"}}]
   ["message_delta" {:delta {:stop_reason "end_turn"} :usage {:output_tokens 1}}]
   ["message_stop" {}]])

(defn ^:private post-tool-scenario! [{:keys [child-response initial-response sleep-fn max-retries cancelled?
                                            new-messages model-capabilities model-config instructions]
                                    :or {max-retries 2 cancelled? (constantly false) instructions "test"}}]
  (let [requests* (atom [])
        tools-called* (atom 0)
        messages* (atom [])
        reasons* (atom [])
        preparations* (atom [])
        searches* (atom [])
        errors* (atom [])
        retries* (atom [])
        sleeps* (atom [])
        closed* (atom [])
        tool-calls* (atom [])
        stream-response (fn [request-number events]
                          {:status 200
                           :body (proxy [java.io.ByteArrayInputStream]
                                        [(.getBytes ^String (sse events) java.nio.charset.StandardCharsets/UTF_8)]
                                   (close []
                                     (swap! closed* conj request-number)
                                     (proxy-super close)))})]
    (with-redefs [http/post (fn [_ opts]
                              (swap! requests* conj (:body opts))
                              (let [n (count @requests*)]
                                (if (= 1 n)
                                  (if initial-response
                                    (initial-response n #(stream-response n %))
                                    (stream-response n tool-events))
                                  (child-response n #(stream-response n %)))))
                  eca.llm-api/sleep-with-cancel (fn [delay-ms cancelled?]
                                                (swap! sleeps* conj delay-ms)
                                                (if sleep-fn
                                                  (sleep-fn cancelled?)
                                                  (not (cancelled?))))]
      (llm-api/sync-or-async-prompt!
       {:provider "anthropic"
        :model "claude-test"
        :model-capabilities (merge {:tools true :reason? true :web-search true} model-capabilities)
        :instructions instructions
        :user-messages [{:role "user" :content [{:type :text :text "hello"}]}]
        :past-messages []
        :tools [{:full-name "test_tool" :description "test" :parameters {:type "object"}}]
        :config {:providers {"anthropic" {:api "anthropic"
                                         :url "http://test.invalid"
                                         :retry {:maxRetries max-retries :prematureStopMaxRetries max-retries :baseDelayMs 0}
                                         :models {"claude-test" (or model-config {})}}}}
        :provider-auth {:api-key "test-key"}
        :cancelled? cancelled?
        :on-message-received #(swap! messages* conj %)
        :on-reason #(swap! reasons* conj %)
        :on-prepare-tool-call #(swap! preparations* conj %)
        :on-server-web-search #(swap! searches* conj %)
        :on-error #(swap! errors* conj %)
        :on-retry #(swap! retries* conj %)
        :on-tools-called (fn [calls]
                           (swap! tools-called* inc)
                           (swap! tool-calls* conj calls)
                           {:new-messages (or new-messages
                                              [{:role "tool_call" :content (first calls)}
                                               {:role "tool_call_output"
                                                :content {:id "call-1" :output {:contents [{:type :text :text "result"}]}}}])
                            :tools []})}))
    {:requests @requests* :tools-called @tools-called* :messages @messages*
     :reasons @reasons* :preparations @preparations* :searches @searches*
     :errors @errors* :retries @retries* :sleeps @sleeps* :closed @closed*
     :tool-calls @tool-calls*}))

(deftest tool-order-test
  (let [blocks (mapcat (fn [i]
                         [["content_block_start" {:index i :content_block {:type "tool_use" :id (str i) :name "tool"}}]
                          ["content_block_delta" {:index i :delta {:type "input_json_delta" :partial_json "{}"}}]
                          ["content_block_stop" {:index i}]])
                       (reverse (range 12)))
        events (concat (take 1 tool-events) blocks (drop 4 tool-events))
        {:keys [tool-calls]} (post-tool-scenario! {:initial-response (fn [_ respond] (respond events))
                                                  :child-response (fn [_ respond] (respond final-events))})]
    (is (= [(mapv str (range 12))] (mapv #(mapv :id %) tool-calls)))))

(deftest invalid-tool-arguments-test
  (testing "a tool call with invalid JSON arguments reaches the chat marked with :arguments-error instead of failing the response"
    (let [{:keys [requests tool-calls messages errors retries]}
          (post-tool-scenario!
           {:initial-response (fn [_ respond]
                                (respond (assoc-in tool-events [2 1 :delta :partial_json] "{\"path\": \"/tmp/a")))
            :child-response (fn [_ respond] (respond final-events))})]
      (is (match? [[{:id "call-1"
                     :full-name "test_tool"
                     :arguments {}
                     :arguments-error #"^Unexpected end-of-input.* The arguments ended with: \{\"path\": \"/tmp/a$"}]]
                  tool-calls))
      (is (empty? errors) "not reported as a connection error")
      (is (empty? retries))
      (is (= 2 (count requests)) "the tool loop goes on with the error as the call's result")
      (is (= [{:type :text :text "done"} {:type :finish :finish-reason "end_turn"}] messages)))))

(deftest post-tool-network-retry-test
  (let [failure (javax.net.ssl.SSLException. "(bad_record_mac) Received fatal alert: bad_record_mac")
        {:keys [requests tools-called messages errors retries sleeps]}
        (post-tool-scenario! {:child-response (fn [n respond]
                                                (if (= 2 n)
                                                  (throw failure)
                                                  (respond final-events)))})]
    (is (= 3 (count requests)))
    (is (= 1 tools-called))
    (is (= 2 (count (rest requests))))
    (is (apply = (rest requests)) "replay the exact serialized tool-result request")
    (is (= [:network] (mapv #(get-in % [:classified :error/type]) retries)))
    (is (= [0] sleeps))
    (is (empty? errors))
    (is (= [{:type :text :text "done"} {:type :finish :finish-reason "end_turn"}] messages))))

(defn ^:private failing-stream [events failure closed*]
  (proxy [java.io.ByteArrayInputStream]
         [(.getBytes ^String (sse events) java.nio.charset.StandardCharsets/UTF_8)]
    (read
      ([] (if (zero? (.available ^java.io.ByteArrayInputStream this))
            (throw failure)
            (proxy-super read)))
      ([buffer offset length]
       (if (zero? (.available ^java.io.ByteArrayInputStream this))
         (throw failure)
         (proxy-super read buffer offset length))))
    (close []
      (reset! closed* true)
      (proxy-super close))))

(deftest post-tool-retry-exhaustion-test
  (doseq [budget [0 1 2]]
    (testing (str "shared controller retry budget " budget)
      (let [failure (javax.net.ssl.SSLException. "bad_record_mac")
            {:keys [requests tools-called errors retries sleeps messages]}
            (post-tool-scenario! {:max-retries budget
                                 :child-response (fn [_ _] (throw failure))})]
        (is (= (+ 2 budget) (count requests)))
        (is (= 1 tools-called))
        (is (apply = (rest requests)))
        (is (= (range 1 (inc budget)) (map :attempt retries)))
        (is (= budget (count sleeps)))
        (is (= 1 (count errors)))
        (is (identical? failure (:exception (first errors))))
        (is (empty? messages))))))

(deftest post-tool-retry-cancellation-test
  (doseq [during-backoff? [false true]]
    (testing (if during-backoff? "cancel during backoff" "cancel before retry decision")
      (let [cancelled* (atom false)
            failure (javax.net.ssl.SSLException. "bad_record_mac")
            {:keys [requests tools-called errors retries sleeps]}
            (post-tool-scenario!
             {:cancelled? #(deref cancelled*)
              :child-response (fn [_ _]
                                (when-not during-backoff? (reset! cancelled* true))
                                (throw failure))
              :sleep-fn (fn [cancelled?]
                          (reset! cancelled* true)
                          (not (cancelled?)))})]
        (is (= 2 (count requests)))
        (is (= 1 tools-called))
        (is (= (if during-backoff? 1 0) (count retries) (count sleeps)))
        (is (= 1 (count errors)))
        (is (identical? failure (:exception (first errors))))))))

(deftest post-tool-trust-error-not-retried-test
  (let [failure (javax.net.ssl.SSLHandshakeException. "PKIX path building failed")
        {:keys [requests tools-called errors retries sleeps]}
        (post-tool-scenario! {:child-response (fn [_ _] (throw failure))})]
    (is (= 2 (count requests)))
    (is (= 1 tools-called))
    (is (empty? retries))
    (is (empty? sleeps))
    (is (= 1 (count errors)))
    (is (identical? failure (:exception (first errors))))))

(deftest post-tool-read-error-retry-test
  (let [closed* (atom false)
        failure (javax.net.ssl.SSLException. "bad_record_mac")
        {:keys [requests tools-called errors retries messages closed]}
        (post-tool-scenario!
         {:child-response (fn [n respond]
                            (if (= 2 n)
                              {:status 200 :body (failing-stream [(first final-events)] failure closed*)}
                              (do
                                (is @closed* "failed reader is closed before replay")
                                (respond final-events))))})]
    (is (= 3 (count requests)))
    (is (= 1 tools-called))
    (is (apply = (rest requests)))
    (is (= [:network] (mapv #(get-in % [:classified :error/type]) retries)))
    (is (identical? failure (get-in retries [0 :error-data :exception])))
    (is (empty? errors))
    (is (= [:text :finish] (mapv :type messages)))
    (is (= [3 1] closed) "child closes before the suspended parent")))

(deftest post-tool-side-effects-prevent-replay-test
  (doseq [[label events result-key expected-count]
          [["partial text" [(second final-events)] :messages 1]
           ["reasoning start" [["content_block_start" {:index 0 :content_block {:type "thinking"}}]] :reasons 1]
           ["partial reasoning" [["content_block_start" {:index 0 :content_block {:type "thinking"}}]
                                 ["content_block_delta" {:index 0 :delta {:type "thinking_delta" :thinking "partial"}}]] :reasons 2]
           ["redacted reasoning" [["content_block_start" {:index 0 :content_block {:type "redacted_thinking" :data "secret"}}]] :reasons 1]
           ["tool preparation" [(second tool-events)] :preparations 3]
           ["server tool" [["content_block_start" {:index 0 :content_block {:type "server_tool_use" :id "web-1" :name "web_search"}}]] :searches 1]
           ["citation" [["content_block_delta" {:delta {:type "citations_delta" :citation {:type "web_search_result_location" :title "test" :url "https://test.invalid"}}}]] :messages 1]]]
    (testing label
      (let [failure (javax.net.ssl.SSLException. "bad_record_mac")
            closed* (atom false)
            {:keys [requests tools-called errors retries sleeps] :as result}
            (post-tool-scenario!
             {:child-response (fn [_ _]
                                {:status 200
                                 :body (failing-stream (cons (first final-events) events) failure closed*)})})]
        (is (= 2 (count requests)))
        (is (= 1 tools-called))
        (is (empty? retries))
        (is (empty? sleeps))
        (is (= 1 (count errors)))
        (is (identical? failure (:exception (first errors))))
        (is (= expected-count (count (get result result-key))))
        (is @closed*)))))

(deftest post-tool-parser-state-isolation-test
  (testing "an empty child stream cannot inherit the parent's content or stop reason"
    (let [{:keys [requests tools-called errors messages retries]}
          (post-tool-scenario! {:max-retries 0
                               :child-response (fn [_ respond] (respond [["message_stop" {}]]))})]
      (is (= 2 (count requests)))
      (is (= 1 tools-called))
      (is (= 1 (count errors)))
      (is (empty? messages) "neither child nor parent invents a finish")
      (is (empty? retries))))
  (testing "a failed child cannot clear the parent's stop reason"
    (let [{:keys [requests tools-called errors messages]}
          (post-tool-scenario! {:max-retries 0
                               :child-response (fn [_ respond] (respond [(first final-events)]))})]
      (is (= 2 (count requests)))
      (is (= 1 tools-called))
      (is (= 1 (count errors)))
      (is (empty? messages)))))

(deftest nested-post-tool-failure-not-replayed-test
  (let [failure (javax.net.ssl.SSLException. "bad_record_mac")
        parent-failure (java.io.IOException. "parent connection closed")
        closed* (atom false)
        {:keys [requests tools-called errors retries messages]}
        (post-tool-scenario!
         {:max-retries 1
          :child-response (fn [n _]
                            (if (= 2 n)
                              {:status 200 :body (failing-stream (butlast tool-events) parent-failure closed*)}
                              (throw failure)))})]
    (is (= 4 (count requests)))
    (is (= 2 tools-called) "neither ancestor request reruns its tools")
    (is (= (nth requests 2) (nth requests 3)))
    (is (= 1 (count retries)))
    (is (= 1 (count errors)))
    (is (identical? failure (:exception (first errors))) "keep the child's original error on unwind")
    (is (empty? messages))
    (is @closed*)))

(deftest post-tool-sse-error-retry-test
  (let [{:keys [requests tools-called errors retries messages closed]}
        (post-tool-scenario!
         {:child-response (fn [n respond]
                            (if (= 2 n)
                              (respond (concat [["error" {:error {:type "overloaded_error" :message "Overloaded"}}]]
                                               tool-events))
                              (respond final-events)))})]
    (is (= 3 (count requests)))
    (is (= 1 tools-called) "events after the SSE error are not dispatched")
    (is (apply = (rest requests)))
    (is (= [:overloaded] (mapv #(get-in % [:classified :error/type]) retries)))
    (is (nil? (get-in retries [0 :error-data :exception])) "do not replace the SSE error with the unwind exception")
    (is (empty? errors))
    (is (= [:text :finish] (mapv :type messages)))
    (is (= [2 3 1] closed))))

(deftest post-tool-sse-transient-error-test
  (doseq [error-type ["api_error" "overloaded_error" "timeout_error"]]
    (testing (str error-type " before content is retried as overloaded")
      (let [{:keys [requests errors retries messages]}
            (post-tool-scenario!
             {:child-response (fn [n respond]
                                (if (= 2 n)
                                  (respond [["error" {:error {:type error-type :message "read: operation timed out"}}]])
                                  (respond final-events)))})]
        (is (= 3 (count requests)))
        (is (= [:overloaded] (mapv #(get-in % [:classified :error/type]) retries)))
        (is (empty? errors))
        (is (= [:text :finish] (mapv :type messages)))))
    (testing (str error-type " after reasoning started surfaces as overloaded for chat recovery")
      (let [{:keys [requests errors retries]}
            (post-tool-scenario!
             {:child-response (fn [_ respond]
                                (respond [(first final-events)
                                          ["content_block_start" {:index 0 :content_block {:type "thinking"}}]
                                          ["error" {:error {:type error-type :message "read: operation timed out"}}]]))})]
        (is (= 2 (count requests)))
        (is (empty? retries))
        (is (= [:overloaded] (mapv :error/type errors)))))))

(deftest post-tool-sse-non-transient-error-test
  (let [{:keys [requests errors retries]}
        (post-tool-scenario!
         {:child-response (fn [_ respond]
                            (respond [["error" {:error {:type "invalid_request_error" :message "bad request"}}]]))})]
    (is (= 2 (count requests)))
    (is (empty? retries))
    (is (= [nil] (mapv :error/type errors)))))

(deftest post-tool-rate-limit-delay-test
  (let [{:keys [requests tools-called errors retries sleeps]}
        (post-tool-scenario!
         {:child-response (fn [n respond]
                            (if (= 2 n)
                              {:status 429
                               :headers {"retry-after" "7"}
                               :body (java.io.ByteArrayInputStream.
                                      (.getBytes "rate limited" java.nio.charset.StandardCharsets/UTF_8))}
                              (respond final-events)))})]
    (is (= 3 (count requests)))
    (is (= 1 tools-called))
    (is (apply = (rest requests)))
    (is (= [:rate-limited] (mapv #(get-in % [:classified :error/type]) retries)))
    (is (= [8000] sleeps) "shared controller owns provider-header delay and buffer")
    (is (empty? errors))))

(deftest initial-request-retry-budget-unchanged-test
  (let [failure (javax.net.ssl.SSLException. "bad_record_mac")
        fail (fn [_ _] (throw failure))
        {:keys [requests tools-called errors retries]}
        (post-tool-scenario! {:max-retries 1 :initial-response fail :child-response fail})]
    (is (= 2 (count requests)) "no extra request-scoped budget for the initial prompt")
    (is (apply = requests))
    (is (zero? tools-called))
    (is (= 1 (count retries)))
    (is (= 1 (count errors)))
    (is (identical? failure (:exception (first errors))))))

(deftest base-request-test
  (testing "constructs an Anthropics API request and extracts completion text"
    (let [req* (atom nil)
          fake-response {:content [{:text "Hello from Anthropics proxy!"}]}]
      (with-client-proxied {}

        (fn handler [req]
          (reset! req* req)
          {:status 200
           :body fake-response})

        (let [body {:model "claude-v1"
                    :input "hi"
                    :stream false}
              response (#'m.anthropic/base-request!
                        {:rid "r1"
                         :api-key "fake-key"
                         :api-url "http://localhost:1"
                         :body body
                         :url-relative-path "/v1/messages"
                         :auth-type :auth/key})]

          (is (= {:method "POST"
                  :uri "/v1/messages"
                  :body body}
                 (select-keys @req* [:method :uri :body])))

          (is (= {:output-text "Hello from Anthropics proxy!"}
                 (select-keys response [:output-text]))))))))

(deftest base-request-error-includes-response-headers-test
  (testing "non-200 error-data includes response headers for rate-limit handling"
    (with-client-proxied {}
      (fn handler [_req]
        {:status 429
         :body {:type "error" :error {:type "rate_limit_error" :message "Rate limit exceeded"}}
         :headers {"retry-after" "7"
                   "anthropic-ratelimit-unified-reset" "1783958400"}})
      (let [response (#'m.anthropic/base-request!
                      {:rid "r1"
                       :api-key "fake-key"
                       :api-url "http://localhost:1"
                       :body {:model "claude-v1"
                              :input "hi"
                              :stream false}
                       :url-relative-path "/v1/messages"
                       :auth-type :auth/key})]
        (is (= 429 (:status response)))
        (is (match? {"retry-after" "7"
                     "anthropic-ratelimit-unified-reset" "1783958400"}
                    (:headers response)))))))

(deftest base-request-resolves-dynamic-extra-headers-test
  (let [seen-body* (atom nil)
        req* (atom nil)]
    (with-client-proxied {}
      (fn handler [req]
        (reset! req* req)
        {:status 200
         :body {:content [{:text "ok"}]}})
      (#'m.anthropic/base-request!
       {:rid "r1"
        :api-key "oauth-token"
        :api-url "http://localhost:1"
        :body {:model "claude" :messages [{:role "user"}] :stream false}
        :auth-type :auth/oauth
        :extra-headers (fn [{:keys [body]}]
                         (reset! seen-body* body)
                         {"anthropic-beta" "interleaved-thinking-2025-05-14"
                          "x-initiator" "user"})})
      (is (= {:model "claude" :messages [{:role "user"}] :stream false}
             @seen-body*))
            (is (= "interleaved-thinking-2025-05-14"
                   (get-in @req* [:headers "anthropic-beta"])))
            (is (not (string/includes? (get-in @req* [:headers "anthropic-beta"])
                                       "oauth-2025-04-20"))
                "Copilot's GitHub bearer must not opt into Anthropic OAuth beta behavior")
            (is (= "user" (get-in @req* [:headers "x-initiator"]))))))

(deftest oauth-authorize-test
  (testing "exchanges an OAuth code for tokens and returns refresh/access tokens with expiry"
    (let [req* (atom nil)
          now-seconds (quot (System/currentTimeMillis) 1000)]
      (with-client-proxied {}

        (fn handler [req]
          (reset! req* req)
          {:status 200
           :body {:refresh_token "r-token"
                  :access_token  "a-token"
                  :expires_in    3600}})

        (let [raw-code   "abc123#stateXYZ"
              verifier   "verifierXYZ"
              [code state] (string/split raw-code #"#")
              result     (with-redefs [m.anthropic/oauth-token-url
                                       "http://localhost:99/v1/oauth/token"]
                           (#'m.anthropic/oauth-authorize
                            raw-code verifier))]

          (is (= {:method "POST"
                  :uri    "/v1/oauth/token"}
                 (select-keys @req* [:method :uri])))

          (is (= {:grant_type    "authorization_code"
                  :code          code
                  :state         state
                  :client_id     @#'m.anthropic/client-id
                  :redirect_uri  "https://console.anthropic.com/oauth/code/callback"
                  :code_verifier verifier}
                 (:body @req*))
              "Outgoing payload should match token-exchange fields")

          (is (= "r-token" (:refresh-token result)))
          (is (= "a-token" (:access-token result)))

          ;; expires-at should be > now
          (is (> (:expires-at result) now-seconds)
              "expires-at should be computed relative to current time"))))))

(deftest oauth-refresh-test
  (testing "refreshes an OAuth token and returns new refresh/access tokens with expiry"
    (let [req* (atom nil)
          now-seconds (quot (System/currentTimeMillis) 1000)]
      (with-client-proxied {}

        (fn handler [req]
          (reset! req* req)
          {:status 200
           :body {:refresh_token "new-r-token"
                  :access_token  "new-a-token"
                  :expires_in    3600}})

        (let [refresh-token "old-r-token"
              result        (with-redefs [m.anthropic/oauth-token-url
                                          "http://localhost:99/v1/oauth/token"]
                              (#'m.anthropic/oauth-refresh refresh-token))]

          (is (= {:method "POST"
                  :uri    "/v1/oauth/token"}
                 (select-keys @req* [:method :uri])))

          (is (= {:grant_type    "refresh_token"
                  :refresh_token refresh-token
                  :client_id     @#'m.anthropic/client-id}
                 (:body @req*))
              "Outgoing payload should match refresh-token fields")

          (is (= "new-r-token" (:refresh-token result)))
          (is (= "new-a-token" (:access-token result)))

          ;; expires-at should be > now
          (is (> (:expires-at result) now-seconds)
              "expires-at should be computed relative to current time"))))))

(deftest create-api-key-test
  (testing "creates a new API key and sets the appropriate authorization headers"
    (let [req* (atom nil)]
      (with-client-proxied {}

        (fn handler [req]
          (reset! req* req)
          {:status 200
           :body {:raw_key "sk-ant-test-key"}})

        (let [access-token "access-123"
              result       (with-redefs [m.anthropic/create-api-key-url
                                         "http://localhost:99/api/oauth/claude_cli/create_api_key"]
                             (#'m.anthropic/create-api-key access-token))]

          (is (= {:method "POST"
                  :uri    "/api/oauth/claude_cli/create_api_key"}
                 (select-keys @req* [:method :uri])))

          (is (= {"Authorization" "Bearer access-123"
                  "Content-Type"  "application/x-www-form-urlencoded"
                  "Accept"        "application/json, text/plain, */*"}
                 (select-keys (:headers @req*) ["Authorization" "Content-Type" "Accept"]))
              "Authorization and content headers should be set")
          (is (= "sk-ant-test-key" result)))))))

(deftest ->normalize-messages-test
  (testing "no previous history"
    (is (match?
         []
         (#'m.anthropic/normalize-messages [] true))))
  (testing "With basic text history"
    (is (match?
         [{:role "user" :content "Count with me: 1"}
          {:role "assistant" :content "2"}]
         (#'m.anthropic/normalize-messages
          [{:role "user" :content "Count with me: 1"}
           {:role "assistant" :content "2"}]
          true))))
  (testing "With tool_call history"
    (is (match?
         [{:role "user" :content "List the files you are allowed"}
          {:role "assistant" :content "Ok!"}
          {:role "assistant" :content [{:type "tool_use"
                                        :id "call-1"
                                        :name "eca__list_allowed_directories"
                                        :input {}}]}
          {:role "user" :content [{:type "tool_result"
                                   :tool_use_id "call-1"
                                   :content "Allowed directories: /foo/bar\n"}]}
          {:role "assistant" :content "I see /foo/bar"}]
         (#'m.anthropic/normalize-messages
          [{:role "user" :content "List the files you are allowed"}
           {:role "assistant" :content "Ok!"}
           {:role "tool_call" :content {:id "call-1" :full-name "eca__list_allowed_directories" :arguments {}}}
           {:role "tool_call_output" :content {:id "call-1"
                                               :full-name "eca__list_allowed_directories"
                                               :arguments {}
                                               :output {:contents [{:type :text
                                                                    :error false
                                                                    :text "Allowed directories: /foo/bar"}]}}}
           {:role "assistant" :content "I see /foo/bar"}]
          true)))
    (testing "With server_tool_use and server_tool_result history"
      (is (match?
           [{:role "assistant" :content [{:type "server_tool_use"
                                          :id "srvtoolu_123"
                                          :name "web_search"
                                          :input {:query "test"}}]}
            {:role "assistant" :content [{:type "web_search_tool_result"
                                          :tool_use_id "srvtoolu_123"
                                          :content [{:type "web_search_result" :title "Test" :url "https://test.com"}]}]}]
           (#'m.anthropic/normalize-messages
            [{:role "server_tool_use" :content {:id "srvtoolu_123" :name "web_search" :input {:query "test"}}}
             {:role "server_tool_result" :content {:tool-use-id "srvtoolu_123"
                                                   :raw-content [{:type "web_search_result" :title "Test" :url "https://test.com"}]}}]
            true))))))

(deftest normalize-messages-nil-type-resilience-test
  (testing "content blocks with nil :type are filtered out"
    (is (match?
         [{:role "user"
           :content [{:type :text :text "hello"}]}]
         (#'m.anthropic/normalize-messages
          [{:role "user"
            :content [{:type :text :text "hello"}
                      {:text "orphan without type"}
                      nil]}]
          true))))
  (testing "message with keyword :type content works (additionalContext injection)"
    (is (match?
         [{:role "user"
           :content [{:type :text :text "compact the chat"}
                     {:type :text :text "<additionalContext>\ntoday is monday\n</additionalContext>"}]}]
         (#'m.anthropic/normalize-messages
          [{:role "user"
            :content [{:type :text :text "compact the chat"}
                      {:type :text :text "<additionalContext>\ntoday is monday\n</additionalContext>"}]}]
          true)))))

(deftest server-web-search-full-pipeline-test
  (testing "thinking + server web search + thinking + text normalizes to single assistant message"
    (let [input [{:role "user" :content "search for something"}
                 {:role "reason" :content {:id "r1" :external-id "sig1" :text "Let me search."}}
                 {:role "server_tool_use" :content {:id "srvtoolu_1" :name "web_search" :input {:query "test"}}}
                 {:role "server_tool_result" :content {:tool-use-id "srvtoolu_1"
                                                       :raw-content [{:type "web_search_result"
                                                                      :title "Result"
                                                                      :url "https://example.com"
                                                                      :encrypted_content "abc123"}]}}
                 {:role "reason" :content {:id "r2" :external-id "sig2" :text "Now I'll summarize."}}
                 {:role "assistant" :content [{:type :text :text "Here are the results."}]}]
          result (-> input
                     (#'m.anthropic/group-parallel-tool-calls)
                     (#'m.anthropic/normalize-messages true)
                     (#'m.anthropic/merge-adjacent-assistants)
                     (#'m.anthropic/merge-adjacent-tool-results))]
      (is (match?
           [{:role "user" :content "search for something"}
            {:role "assistant"
             :content [{:type "thinking" :signature "sig1" :thinking "Let me search."}
                       {:type "server_tool_use" :id "srvtoolu_1" :name "web_search" :input {:query "test"}}
                       {:type "web_search_tool_result" :tool_use_id "srvtoolu_1"
                        :content [{:type "web_search_result" :title "Result" :url "https://example.com" :encrypted_content "abc123"}]}
                       {:type "thinking" :signature "sig2" :thinking "Now I'll summarize."}
                       {:type :text :text "Here are the results."}]}]
           result)))))

(defn ^:private block-ids
  "Each message of a request `body`, as its role and the ids of its blocks."
  [body]
  (for [{:keys [role content]} (:messages (json/parse-string body true))]
    (into [role] (keep #(or (:id %) (:tool_use_id %))) content)))

(defn ^:private server-tool-events [index tool-name id]
  [["content_block_start" {:index index :content_block {:type "server_tool_use" :id id :name tool-name :input {}}}]
   ["content_block_delta" {:index index :delta {:type "input_json_delta" :partial_json "{\"query\":\"eca\"}"}}]
   ["content_block_stop" {:index index}]])

(def ^:private waiting-search-events
  "A response's start: the search \"done\" with its result, then two without one."
  (concat (take 1 tool-events)
          (server-tool-events 1 "web_search" "done")
          [["content_block_start" {:index 2 :content_block {:type "web_search_tool_result" :tool_use_id "done" :content []}}]
           ["content_block_stop" {:index 2}]]
          ;; only the index tells the order, as in `tool-order-test`
          (server-tool-events 4 "web_search" "waiting-2")
          (server-tool-events 3 "web_search" "waiting-1")))

(def ^:private waiting-search-history
  "What the chat saved of `waiting-search-events`."
  [{:role "user" :content [{:type :text :text "hello"}]}
   {:role "server_tool_use" :content {:id "done" :name "web_search" :input {:query "eca"}}}
   {:role "server_tool_result" :content {:tool-use-id "done" :raw-content []}}])

(deftest waiting-web-search-test
  (let [history (conj waiting-search-history
                      {:role "tool_call" :content {:id "call-1" :full-name "test_tool" :arguments {}}}
                      {:role "tool_call_output" :content {:id "call-1" :output {:contents [{:type :text :text "ok"}]}}})
        next-request (fn [new-messages]
                       (-> (post-tool-scenario! {:initial-response (fn [_ respond]
                                                                     (respond (concat waiting-search-events
                                                                                      (server-tool-events 5 "web_fetch" "fetch")
                                                                                      (rest tool-events))))
                                                 :new-messages new-messages
                                                 :child-response (fn [_ respond] (respond final-events))})
                           :requests second))]
    (testing "searches called with a local tool are in the next request, in which Anthropic runs them"
      (is (= [["user"] ["assistant" "done" "done" "waiting-1" "waiting-2" "call-1"] ["user" "call-1"]]
             (block-ids (next-request history)))))
    (testing "not before a user message, as Anthropic rejects that"
      (is (= [["user"] ["assistant" "done" "done" "call-1"] ["user" "call-1"] ["user"]]
             (block-ids (next-request (conj history {:role "user" :content [{:type :text :text "stop"}]}))))))))

(deftest paused-response-test
  (let [tools [{:type "web_search_20250305" :name "web_search" :allowed_domains ["eca.dev"]}]
        paused-with (fn [events]
                      (post-tool-scenario! {:model-capabilities {:mid-conversation-system? true}
                                            :model-config {:extraPayload {:tools tools}}
                                            :instructions {:static "STATIC" :dynamic "DYNAMIC"}
                                            :initial-response (fn [_ respond]
                                                                (respond (concat events
                                                                                 [["message_delta" {:delta {:stop_reason "pause_turn"} :usage {:output_tokens 1}}]
                                                                                  ["message_stop" {}]])))
                                            :new-messages waiting-search-history
                                            :child-response (fn [_ respond] (respond final-events))}))]
    (testing "a response Anthropic paused goes on in the next request, without local tools to run"
      (let [{:keys [tool-calls messages requests]} (paused-with waiting-search-events)]
        (is (= [[]] tool-calls))
        (is (match? [{:text "done"} {:type :finish}] messages))
        (is (= [[["user"] ["system"]]
                [["user"] ["system"] ["assistant" "done" "done" "waiting-1" "waiting-2"]]]
               (map block-ids requests))
            "Anthropic rejects a system message after a search it hasn't run")
        (is (match? {:type "server_tool_use" :name "web_search" :input {:query "eca"}}
                    (-> (second requests) (json/parse-string true) :messages last :content last)))
        (is (= [tools tools] (map #(:tools (json/parse-string % true)) requests))
            "the search keeps its configured limits")))
    (testing "but not without a search result, which would repeat the request"
      (is (= 1 (count (:requests (paused-with (server-tool-events 0 "web_search" "waiting")))))))))

(deftest reason-empty-thinking-test
  (testing "reason message with nil :text serializes :thinking to \"\" (not nil)"
    ;; Regression: Anthropic rejects requests where a replayed thinking block
    ;; has a non-string :thinking field with
    ;;   400 messages.N.content.0.thinking.thinking: Input should be a valid string
    ;; This happens when a content_block_start of type "thinking" arrived with no
    ;; thinking_delta before content_block_stop, leaving (:text content) nil.
    (let [out (vec (#'m.anthropic/normalize-messages
                    [{:role "reason" :content {:id "r1" :external-id "sig1" :text nil}}]
                    true))
          thinking-block (-> out first :content first)]
      (is (= 1 (count out)))
      (is (match? {:role "assistant"
                   :content [{:type "thinking" :signature "sig1" :thinking ""}]}
                  (first out)))
      (is (= "" (:thinking thinking-block)))
      (is (string? (:thinking thinking-block)))))
  (testing "reason message with missing :text key also serializes :thinking to \"\""
    (let [out (vec (#'m.anthropic/normalize-messages
                    [{:role "reason" :content {:id "r1" :external-id "sig1"}}]
                    true))]
      (is (= "" (-> out first :content first :thinking)))))
  (testing "reason message with present :text is preserved verbatim"
    (let [out (vec (#'m.anthropic/normalize-messages
                    [{:role "reason" :content {:id "r1" :external-id "sig1" :text "Let me think."}}]
                    true))]
      (is (= "Let me think." (-> out first :content first :thinking)))))
  (testing "redacted reason message is unaffected (no :thinking field)"
    (let [out (vec (#'m.anthropic/normalize-messages
                    [{:role "reason" :content {:id "r1" :redacted? true :data "enc"}}]
                    true))]
      (is (match? {:role "assistant"
                   :content [{:type "redacted_thinking" :data "enc"}]}
                  (first out))))))

(deftest group-parallel-tool-calls-test
  (testing "single tool call passes through unchanged")
  (is (match?
       [{:role "user" :content "do something"}
        {:role "assistant" :content "ok"}
        {:role "tool_call" :content {:id "c1"}}
        {:role "tool_call_output" :content {:id "c1"}}
        {:role "assistant" :content "done"}]
       (#'m.anthropic/group-parallel-tool-calls
        [{:role "user" :content "do something"}
         {:role "assistant" :content "ok"}
         {:role "tool_call" :content {:id "c1"}}
         {:role "tool_call_output" :content {:id "c1"}}
         {:role "assistant" :content "done"}])))
  (testing "interleaved parallel tool calls are reordered: calls first, then outputs"
    (is (match?
         [{:role "tool_call" :content {:id "c1"}}
          {:role "tool_call" :content {:id "c2"}}
          {:role "tool_call_output" :content {:id "c1"}}
          {:role "tool_call_output" :content {:id "c2"}}]
         (#'m.anthropic/group-parallel-tool-calls
          [{:role "tool_call" :content {:id "c1"}}
           {:role "tool_call_output" :content {:id "c1"}}
           {:role "tool_call" :content {:id "c2"}}
           {:role "tool_call_output" :content {:id "c2"}}]))))
  (testing "outputs are sorted to match call order"
    (is (match?
         [{:role "tool_call" :content {:id "c2"}}
          {:role "tool_call" :content {:id "c1"}}
          {:role "tool_call_output" :content {:id "c2"}}
          {:role "tool_call_output" :content {:id "c1"}}]
         (#'m.anthropic/group-parallel-tool-calls
          [{:role "tool_call" :content {:id "c2"}}
           {:role "tool_call_output" :content {:id "c2"}}
           {:role "tool_call" :content {:id "c1"}}
           {:role "tool_call_output" :content {:id "c1"}}])))))

(deftest merge-adjacent-tool-results-test
  (testing "single tool result passes through unchanged"
    (is (match?
         [{:role "user" :content [{:type "tool_result" :tool_use_id "c1" :content "ok"}]}]
         (#'m.anthropic/merge-adjacent-tool-results
          [{:role "user" :content [{:type "tool_result" :tool_use_id "c1" :content "ok"}]}]))))
  (testing "adjacent tool_result user messages are merged"
    (is (match?
         [{:role "user"
           :content [{:type "tool_result" :tool_use_id "c1" :content "result1"}
                     {:type "tool_result" :tool_use_id "c2" :content "result2"}]}]
         (#'m.anthropic/merge-adjacent-tool-results
          [{:role "user" :content [{:type "tool_result" :tool_use_id "c1" :content "result1"}]}
           {:role "user" :content [{:type "tool_result" :tool_use_id "c2" :content "result2"}]}]))))
  (testing "non-tool-result user messages are not merged"
    (is (match?
         [{:role "user" :content "hello"}
          {:role "user" :content "world"}]
         (#'m.anthropic/merge-adjacent-tool-results
          [{:role "user" :content "hello"}
           {:role "user" :content "world"}]))))
  (testing "mixed content user messages are not merged with tool results"
    (is (match?
         [{:role "user" :content [{:type "tool_result" :tool_use_id "c1" :content "ok"}]}
          {:role "user" :content [{:type "text" :text "follow up"}]}]
         (#'m.anthropic/merge-adjacent-tool-results
          [{:role "user" :content [{:type "tool_result" :tool_use_id "c1" :content "ok"}]}
           {:role "user" :content [{:type "text" :text "follow up"}]}])))))

(deftest parallel-tool-calls-full-pipeline-test
  (testing "interleaved parallel tool calls normalize to valid Anthropic message structure"
    (let [input [{:role "user" :content "read two files"}
                 {:role "assistant" :content "I'll read both files."}
                 {:role "tool_call" :content {:id "c1" :full-name "eca__read_file" :arguments {:path "/a"}}}
                 {:role "tool_call_output" :content {:id "c1" :output {:contents [{:type :text :text "content-a"}]}}}
                 {:role "tool_call" :content {:id "c2" :full-name "eca__read_file" :arguments {:path "/b"}}}
                 {:role "tool_call_output" :content {:id "c2" :output {:contents [{:type :text :text "content-b"}]}}}]
          result (-> input
                     (#'m.anthropic/group-parallel-tool-calls)
                     (#'m.anthropic/normalize-messages true)
                     (#'m.anthropic/merge-adjacent-assistants)
                     (#'m.anthropic/merge-adjacent-tool-results))]
      (is (match?
           [{:role "user" :content "read two files"}
            {:role "assistant"
             :content [{:type "text" :text "I'll read both files."}
                       {:type "tool_use" :id "c1" :name "eca__read_file" :input {:path "/a"}}
                       {:type "tool_use" :id "c2" :name "eca__read_file" :input {:path "/b"}}]}
            {:role "user"
             :content [{:type "tool_result" :tool_use_id "c1" :content "content-a\n"}
                       {:type "tool_result" :tool_use_id "c2" :content "content-b\n"}]}]
           result)))))

(deftest cache-control-value-test
  (let [cache-control #'m.anthropic/cache-control-value]
    (testing "default 5-min TTL when no cache-retention set"
      (is (= {:type "ephemeral"} (cache-control "https://api.anthropic.com" nil)))
      (is (= {:type "ephemeral"} (cache-control nil nil))))
    (testing "default 5-min TTL for short retention"
      (is (= {:type "ephemeral"} (cache-control "https://api.anthropic.com" "short"))))
    (testing "1-hour TTL for long retention on direct Anthropic API"
      (is (= {:type "ephemeral" :ttl "1h"} (cache-control "https://api.anthropic.com" "long")))
      (is (= {:type "ephemeral" :ttl "1h"} (cache-control "https://api.anthropic.com/v1" "long"))))
    (testing "1-hour TTL when api-url is nil (default direct API)"
      (is (= {:type "ephemeral" :ttl "1h"} (cache-control nil "long"))))
    (testing "falls back to 5-min when using a proxy"
      (is (= {:type "ephemeral"} (cache-control "https://my-proxy.example.com" "long"))))))

(deftest add-cache-to-last-message-test
  (let [default-cache {:type "ephemeral"}]
    (is (match?
         []
         (#'m.anthropic/add-cache-to-last-message [] default-cache)))
    (testing "when message content is a vector"
      (is (match?
           [{:role "user" :content [{:type :text :text "Hey" :cache_control {:type "ephemeral"}}]}]
           (#'m.anthropic/add-cache-to-last-message
            [{:role "user" :content [{:type :text :text "Hey"}]}] default-cache)))
      (is (match?
           [{:role "user" :content [{:type :text :text "Hey"}]}
            {:role "user" :content [{:type :text :text "Ho" :cache_control {:type "ephemeral"}}]}]
           (#'m.anthropic/add-cache-to-last-message
            [{:role "user" :content [{:type :text :text "Hey"}]}
             {:role "user" :content [{:type :text :text "Ho"}]}] default-cache))))
    (testing "when message content is string"
      (is (match?
           [{:role "user" :content [{:type :text :text "Hey" :cache_control {:type "ephemeral"}}]}]
           (#'m.anthropic/add-cache-to-last-message
            [{:role "user" :content "Hey"}] default-cache)))
      (is (match?
           [{:role "user" :content "Hey"}
            {:role "user" :content [{:type :text :text "Ho" :cache_control {:type "ephemeral"}}]}]
           (#'m.anthropic/add-cache-to-last-message
            [{:role "user" :content "Hey"}
             {:role "user" :content "Ho"}] default-cache))))
    (testing "with 1-hour TTL"
      (let [long-cache {:type "ephemeral" :ttl "1h"}]
        (is (match?
             [{:role "user" :content [{:type :text :text "Hey" :cache_control {:type "ephemeral" :ttl "1h"}}]}]
             (#'m.anthropic/add-cache-to-last-message
              [{:role "user" :content [{:type :text :text "Hey"}]}] long-cache)))))))

(deftest add-cache-to-last-tool-test
  (let [default-cache {:type "ephemeral"}
        add-cache (fn [tools] (#'m.anthropic/add-cache-to-last-tool tools default-cache))]
    (testing "empty tools returns empty"
      (is (match? [] (add-cache [])))
      (is (match? nil (add-cache nil))))

    (testing "adds cache_control to the last tool"
      (is (match?
           [{:name "tool1" :description "first"}
            {:name "tool2" :description "second" :cache_control {:type "ephemeral"}}]
           (add-cache [{:name "tool1" :description "first"}
                       {:name "tool2" :description "second"}]))))

    (testing "single tool gets cache_control"
      (is (match?
           [{:name "tool1" :cache_control {:type "ephemeral"}}]
           (add-cache [{:name "tool1"}]))))

    (testing "web_search tool as last gets cache_control"
      (is (match?
           [{:name "tool1"}
            {:type "web_search_20250305" :name "web_search" :cache_control {:type "ephemeral"}}]
           (add-cache [{:name "tool1"}
                       {:type "web_search_20250305" :name "web_search"}]))))))

(deftest ->tools-test
  (let [->tools #(#'m.anthropic/->tools % false)]
    (testing "schema without top-level combinators is sent unchanged"
      (let [schema {:type "object" :properties {:x {:type "string"}} :required ["x"]}]
        (is (= [{:name "srv__plain" :description "Plain." :input_schema schema}]
               (->tools [{:full-name "srv__plain" :description "Plain." :parameters schema}])))))

    (testing "top-level oneOf is flattened keeping root required, with a hint in the description"
      (is (= [{:name "srv__flow"
               :description (str "Flow view.\n\nInput constraint: provide parameters for exactly one of: "
                                 "(at) or (time-start, time-end).")
               :input_schema {:type "object"
                              :properties {:cid {:type "string"}
                                           :at {:type "string"}
                                           :time-start {:type "string"}
                                           :time-end {:type "string"}}
                              :required ["cid"]}}]
             (->tools [{:full-name "srv__flow"
                        :description "Flow view."
                        :parameters {:type "object"
                                     :properties {:cid {:type "string"}
                                                  :at {:type "string"}
                                                  :time-start {:type "string"}
                                                  :time-end {:type "string"}}
                                     :required ["cid"]
                                     :oneOf [{:required ["at"]
                                              :not {:anyOf [{:required ["time-start"]}]}}
                                             {:required ["time-start" "time-end"]}]}}]))))

    (testing "top-level anyOf merges branch properties, root definitions win and branch required is dropped"
      (is (= [{:name "srv__impact"
               :description "Input constraint: provide parameters for at least one of: (route) or (file)."
               :input_schema {:type "object"
                              :properties {:limit {:type "integer"}
                                           :route {:type "string"}
                                           :file {:type "string"}}
                              :additionalProperties false}}]
             (->tools [{:full-name "srv__impact"
                        :parameters {:properties {:limit {:type "integer"}}
                                     :additionalProperties false
                                     :anyOf [{:properties {:route {:type "string"}} :required ["route"]}
                                             {:properties {:file {:type "string"}
                                                           :limit {:type "number"}}
                                              :required ["file"]}]}}]))))

    (testing "top-level allOf keeps required params of all branches, without a hint"
      (is (= [{:name "srv__all"
               :description "All."
               :input_schema {:type "object"
                              :properties {:a {:type "string"}
                                           :b {:type "string"}
                                           :c {:type "string"}}
                              :required ["a" "b" "c"]}}]
             (->tools [{:full-name "srv__all"
                        :description "All."
                        :parameters {:type "object"
                                     :properties {:a {:type "string"}}
                                     :required ["a"]
                                     :allOf [{:properties {:b {:type "string"}} :required ["b"]}
                                             {:properties {:c {:type "string"}} :required ["c" "a"]}]}}]))))))

(deftest normalize-messages-tool-call-output-image-test
  (let [tool-output-with-image
        {:role "tool_call_output"
         :content {:id "call-1"
                   :name "create-image"
                   :output {:contents [{:type :text :text "saved"}
                                       {:type :image
                                        :media-type "image/png"
                                        :base64 "AAAA"}]}}}]
    (testing "image content + supports-image? true emits a single tool_result with mixed text+image blocks"
      (let [out (vec (#'m.anthropic/normalize-messages
                      [tool-output-with-image] true))]
        (is (= 1 (count out))
            "Anthropic carries images in tool_result.content natively, no synthetic user message")
        (is (match? {:role "user"
                     :content [{:type "tool_result"
                                :tool_use_id "call-1"
                                :content [{:type "text"
                                           :text #(string/includes? % "[Image: image/png]")}
                                          {:type "image"
                                           :source {:type "base64"
                                                    :media_type "image/png"
                                                    :data "AAAA"}}]}]}
                    (first out)))))

    (testing "image content + supports-image? false falls back to legacy text-only tool_result"
      (let [out (vec (#'m.anthropic/normalize-messages
                      [tool-output-with-image] false))]
        (is (= 1 (count out)))
        (is (match? {:role "user"
                     :content [{:type "tool_result"
                                :tool_use_id "call-1"
                                :content string?}]}
                    (first out)))))

    (testing "no image content emits the legacy text-only tool_result"
      (let [out (vec (#'m.anthropic/normalize-messages
                      [{:role "tool_call_output"
                        :content {:id "call-2"
                                  :output {:contents [{:type :text :text "ok"}]}}}]
                      true))]
        (is (= 1 (count out)))
        (is (match? {:role "user"
                     :content [{:type "tool_result"
                                :tool_use_id "call-2"
                                :content "ok\n"}]}
                    (first out)))))))

(defn ^:private png-b64
  "Base64 of the start of a `width` x `height` PNG: its signature and IHDR,
   all the size check reads."
  [width height]
  (let [buf (java.nio.ByteBuffer/allocate 33)]
    (.put buf (byte-array (map unchecked-byte [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A])))
    (.putInt buf 13)
    (.put buf (.getBytes "IHDR" "US-ASCII"))
    (.putInt buf (int width))
    (.putInt buf (int height))
    (.put buf (byte-array [8 6 0 0 0]))
    (.putInt buf 0)
    (.encodeToString (java.util.Base64/getEncoder) (.array buf))))

(defn ^:private image-block [width height]
  {:type "image" :source {:type "base64" :media_type "image/png" :data (png-b64 width height)}})

(defn ^:private viewed-images
  "A history of eca__view_image calls, one per [width height] in `sizes`."
  [sizes]
  (vec (mapcat (fn [i [width height]]
                 [{:role "tool_call"
                   :content {:id (str "img-" i) :full-name "eca__view_image" :arguments {"path" (str i ".png")}}}
                  {:role "tool_call_output"
                   :content {:id (str "img-" i)
                             :output {:contents [{:type :text :text (str "Image " i ".png")}
                                                 {:type :image :media-type "image/png" :base64 (png-b64 width height)}]}}}])
               (range)
               sizes)))

(defn ^:private sent-content-blocks
  "The content blocks of a request body's messages, with those inside
   tool_result blocks in their place."
  [body]
  (->> (:messages body)
       (mapcat #(when (sequential? (:content %)) (:content %)))
       (mapcat #(if (= "tool_result" (:type %)) (:content %) [%]))))

(defn ^:private omitted-image-texts [blocks]
  (keep #(when (some-> (:text %) (string/starts-with? "[Image omitted")) (:text %)) blocks))

(deftest omit-oversized-images-test
  (let [omit #'m.anthropic/omit-oversized-images
        tool-results (fn [blocks]
                       {:role "user"
                        :content (vec (map-indexed (fn [i block]
                                                     {:type "tool_result"
                                                      :tool_use_id (str "c" i)
                                                      :content [{:type "text" :text "Image"} block]})
                                                   blocks))})]
    (testing "a request with 20 images is sent as it is, big images included"
      (let [messages [(tool-results (cons (image-block 3312 1508) (repeat 19 (image-block 1072 330))))]]
        (is (identical? messages (omit messages)))))

    (testing "past 20 images, those over 2000 px per side become a text with their size"
      (let [url-image {:type "image" :source {:type "url" :url "https://example.com/big.png"}}
            kept (concat [(image-block 2000 2000) url-image] (repeat 17 (image-block 1072 330)))
            messages [{:role "user" :content [{:type "text" :text "look"} (image-block 10 2001)]}
                      {:role "assistant" :content "ok"}
                      (tool-results (cons (image-block 2001 10) kept))]
            [user assistant results] (omit messages)]
        (is (match? {:role "user"
                     :content [{:type "text" :text "look"}
                               {:type "text"
                                :text (str "[Image omitted: it is 10x2001 px, and requests with more than 20 images "
                                           "only accept images up to 2000 px per side. View a smaller copy if you still need it.]")}]}
                    user))
        (is (= {:role "assistant" :content "ok"} assistant))
        (is (match? {:type "tool_result"
                     :tool_use_id "c0"
                     :content [{:type "text" :text "Image"}
                               {:type "text" :text #"^\[Image omitted: it is 2001x10 px"}]}
                    (first (:content results)))
            "inside tool_result content too")
        (is (= (rest (:content (nth messages 2))) (rest (:content results)))
            "images up to 2000 px, and those whose size is unknown, are sent unchanged")))))

(deftest chat!-omits-oversized-images-test
  (testing "the first request of a turn keeps a history of more than 20 images under the size limit"
    (let [req* (atom nil)]
      (with-client-proxied {}
        (fn handler [req]
          (reset! req* req)
          {:status 200 :body {:content [{:text "ok"}]}})
        (m.anthropic/chat! {:model "claude-test"
                            :api-url "http://localhost:1"
                            :api-key "fake-key"
                            :instructions "test"
                            :supports-image? true
                            :past-messages (viewed-images (cons [3312 1508] (repeat 20 [1072 330])))
                            :user-messages [{:role "user" :content [{:type :text :text "and now?"}]}]}
                           nil))
      (let [blocks (sent-content-blocks (:body @req*))]
        (is (= 20 (count (filter #(= "image" (:type %)) blocks))))
        (is (match? [#"^\[Image omitted: it is 3312x1508 px"] (omitted-image-texts blocks)))))))

(deftest post-tool-request-omits-oversized-images-test
  (testing "the request after a tool call, which resends the whole history, is kept under the size limit too"
    (let [{:keys [requests errors]}
          (post-tool-scenario! {:new-messages (viewed-images (cons [3312 1508] (repeat 20 [1072 330])))
                                :model-capabilities {:image-input? true}
                                :child-response (fn [_ respond] (respond final-events))})
          blocks (sent-content-blocks (json/parse-string (second requests) true))]
      (is (empty? errors))
      (is (= 20 (count (filter #(= "image" (:type %)) blocks))))
      (is (match? [#"^\[Image omitted: it is 3312x1508 px"] (omitted-image-texts blocks))))))

(deftest max-tokens-input-overflow?-test
  (let [overflow? #'m.anthropic/max-tokens-input-overflow?]
    (testing "Z.AI-style overflow: huge input, tiny output vs 32k cap"
      (is (true? (overflow? {:input_tokens 202525 :output_tokens 225} 32000))))
    (testing "tiny output vs a moderately large cap is still treated as overflow"
      (is (true? (overflow? {:input_tokens 50000 :output_tokens 100} 8000))))
    (testing "output near the requested cap is a genuine output cap"
      (is (false? (overflow? {:input_tokens 5000 :output_tokens 31900} 32000)))
      (is (false? (overflow? {:input_tokens 5000 :output_tokens 7000} 8000))))
    (testing "output exactly half of cap is treated as genuine cap (boundary)"
      (is (false? (overflow? {:input_tokens 5000 :output_tokens 16000} 32000))))
    (testing "small requested caps never trigger overflow reclassification"
      (is (false? (overflow? {:input_tokens 1000 :output_tokens 100} 500)))
      (is (false? (overflow? {:input_tokens 1000 :output_tokens 50} 3999))))
    (testing "missing :output_tokens defaults to 0 and trips the heuristic"
      (is (true? (overflow? {} 32000)))
      (is (true? (overflow? {:input_tokens 100000} 32000))))))

(deftest finalize-messages-test
  (let [cache {:type "ephemeral"}
        finalize #'m.anthropic/finalize-messages]
    (testing "mid-system? false behaves like add-cache-to-last-message (no trailing system message)"
      (is (match?
           [{:role "user" :content [{:type :text :text "hi" :cache_control {:type "ephemeral"}}]}]
           (finalize [{:role "user" :content "hi"}] cache false "DYN"))))
    (testing "mid-system? true appends dynamic as a trailing system message, cache stays on the prior turn"
      (is (match?
           [{:role "user" :content [{:type :text :text "hi" :cache_control {:type "ephemeral"}}]}
            {:role "system" :content [{:type "text" :text "DYN"}]}]
           (finalize [{:role "user" :content "hi"}] cache true "DYN"))))
    (testing "the trailing system message carries no cache_control so it stays uncached"
      (is (nil? (-> (finalize [{:role "user" :content "hi"}] cache true "DYN")
                    last :content first :cache_control))))))

(deftest chat!-mid-conversation-system-test
  (let [base-params {:model "claude-opus-4-8"
                     :api-url "http://localhost:1"
                     :api-key "fake-key"
                     :auth-type :auth/key
                     :instructions {:static "STATIC" :dynamic "DYNAMIC"}
                     :user-messages [{:role "user" :content "hello"}]
                     :past-messages []}
        run! (fn [params]
               (let [req* (atom nil)]
                 (with-client-proxied {}
                   (fn handler [req]
                     (reset! req* req)
                     {:status 200 :body {:content [{:text "ok"}]}})
                   (m.anthropic/chat! params nil))
                 (:body @req*)))]
    (testing "flag off keeps dynamic instructions in the cached :system prefix"
      (let [body (run! (assoc base-params :mid-conversation-system? false))]
        (is (some #(= "DYNAMIC" (:text %)) (:system body))
            "dynamic block present in :system")
        (is (not-any? #(= "system" (:role %)) (:messages body))
            "no system-role entry inside the messages array")))
    (testing "flag on moves dynamic out of :system into a trailing system message after the user turn"
      (let [body (run! (assoc base-params :mid-conversation-system? true))]
        (is (some #(= "STATIC" (:text %)) (:system body))
            "static block still in :system")
        (is (not-any? #(= "DYNAMIC" (:text %)) (:system body))
            "dynamic block removed from :system")
        (is (match? {:role "system" :content [{:type "text" :text "DYNAMIC"}]}
                    (last (:messages body)))
            "dynamic appended as the trailing system message")
        (is (= "user" (:role (last (butlast (:messages body)))))
            "trailing system message follows a user turn")))))

(deftest chat!-claude-code-identity-test
  (let [identity-text "You are Claude Code, Anthropic's official CLI for Claude."
        base-params {:model "claude-sonnet-4-6"
                     :api-url "http://localhost:1"
                     :api-key "fake-key"
                     :instructions {:static "STATIC" :dynamic nil}
                     :user-messages [{:role "user" :content "hello"}]
                     :past-messages []}
        system-of (fn [params]
                    (let [req* (atom nil)]
                      (with-client-proxied {}
                        (fn handler [req]
                          (reset! req* req)
                          {:status 200 :body {:content [{:text "ok"}]}})
                        (m.anthropic/chat! params nil))
                      (:system (:body @req*))))]
    (testing "OAuth (subscription) requests start with the Claude Code identity"
      (let [system (system-of (assoc base-params :auth-type :auth/oauth))]
        (is (= identity-text (:text (first system))))
        (is (= "STATIC" (:text (second system))))))
    (testing "API-key requests leave it out"
      (let [system (system-of (assoc base-params :auth-type :auth/token))]
        (is (not-any? #(= identity-text (:text %)) system))
        (is (= "STATIC" (:text (first system))))))))

(deftest chat!-stream-refusal-test
  (let [run-stream! (fn [message-delta-data]
                      (let [messages* (atom [])
                            errors* (atom [])
                            sse (fn [event data]
                                  (str "event: " event "\n"
                                       "data: " (json/generate-string data) "\n\n"))
                            stream-text (str (sse "message_start" {:type "message_start"
                                                                   :message {:usage {:input_tokens 10}}})
                                             (sse "message_delta" message-delta-data)
                                             (sse "message_stop" {:type "message_stop"}))]
                        (with-redefs [http/post (fn [_url opts]
                                                  (is (= :stream (:as opts)))
                                                  {:status 200
                                                   :body (java.io.ByteArrayInputStream.
                                                          (.getBytes ^String stream-text java.nio.charset.StandardCharsets/UTF_8))})]
                          (m.anthropic/chat!
                           {:model "claude-fable-5"
                            :api-url "http://localhost:1"
                            :api-key "fake-key"
                            :auth-type :auth/key
                            :instructions {:static "STATIC" :dynamic nil}
                            :user-messages [{:role "user" :content "hello"}]
                            :past-messages []
                            :cancelled? (constantly false)}
                           {:on-message-received (fn [msg] (swap! messages* conj msg))
                            :on-error (fn [err] (swap! errors* conj err))
                            :on-usage-updated identity}))
                        {:messages @messages*
                         :errors @errors*}))]
    (testing "refusal stop_reason emits :refusal with Anthropic's stop_details"
      (is (match? {:messages [{:type :refusal
                               :category "bio"
                               :explanation "This request was declined because of safety policies."}]
                   :errors empty?}
                  (run-stream! {:type "message_delta"
                                :delta {:stop_reason "refusal"
                                        :stop_details {:type "refusal"
                                                       :category "bio"
                                                       :explanation "This request was declined because of safety policies."}}
                                :usage {:output_tokens 1}}))))
    (testing "refusal without stop_details emits :refusal with nil details"
      (is (match? {:messages [{:type :refusal
                               :category nil
                               :explanation nil}]
                   :errors empty?}
                  (run-stream! {:type "message_delta"
                                :delta {:stop_reason "refusal"}
                                :usage {:output_tokens 1}}))))))

(deftest chat!-stream-usage-test
  (let [sse (fn [event data]
              (str "event: " event "\n"
                   "data: " (json/generate-string data) "\n\n"))
        run-stream! (fn [start-usage delta-usage]
                      (let [usages* (atom [])
                            errors* (atom [])
                            stream-text (str (sse "message_start" {:type "message_start"
                                                                   :message {:usage start-usage}})
                                             (sse "content_block_start" {:type "content_block_start"
                                                                         :index 0
                                                                         :content_block {:type "text" :text ""}})
                                             (sse "content_block_delta" {:type "content_block_delta"
                                                                         :index 0
                                                                         :delta {:type "text_delta" :text "hello!"}})
                                             (sse "content_block_stop" {:type "content_block_stop" :index 0})
                                             (sse "message_delta" {:type "message_delta"
                                                                   :delta {:stop_reason "end_turn"}
                                                                   :usage delta-usage})
                                             (sse "message_stop" {:type "message_stop"}))]
                        (with-redefs [http/post (fn [_url opts]
                                                  (is (= :stream (:as opts)))
                                                  {:status 200
                                                   :body (java.io.ByteArrayInputStream.
                                                          (.getBytes ^String stream-text java.nio.charset.StandardCharsets/UTF_8))})]
                          (m.anthropic/chat!
                           {:model "claude-fable-5"
                            :api-url "http://localhost:1"
                            :api-key "fake-key"
                            :auth-type :auth/key
                            :instructions {:static "STATIC" :dynamic nil}
                            :user-messages [{:role "user" :content "hello"}]
                            :past-messages []
                            :cancelled? (constantly false)}
                           {:on-message-received identity
                            :on-error (fn [err] (swap! errors* conj err))
                            :on-usage-updated (fn [usage] (swap! usages* conj usage))}))
                        {:usages @usages*
                         :errors @errors*}))]
    (testing "input usage comes from message_start when message_delta only reports output"
      (is (match? {:usages [{:input-tokens 10
                             :input-cache-creation-tokens 0
                             :input-cache-read-tokens 0
                             :output-tokens 5}]
                   :errors empty?}
                  (run-stream! {:input_tokens 10}
                               {:output_tokens 5}))))
    (testing "message_start wins over the cumulative message_delta input usage of server tools (#307)"
      (is (match? {:usages [{:input-tokens 10
                             :input-cache-creation-tokens 20
                             :input-cache-read-tokens 30
                             :output-tokens 5}]
                   :errors empty?}
                  (run-stream! {:input_tokens 10 :cache_creation_input_tokens 20 :cache_read_input_tokens 30}
                               {:input_tokens 500 :cache_creation_input_tokens 200 :cache_read_input_tokens 300 :output_tokens 5}))))
    (testing "message_delta input usage is used when message_start reports zeros (Z.AI, #604)"
      (is (match? {:usages [{:input-tokens 52
                             :input-cache-creation-tokens 0
                             :input-cache-read-tokens 768
                             :output-tokens 40}]
                   :errors empty?}
                  (run-stream! {:input_tokens 0 :output_tokens 0}
                               {:input_tokens 52 :cache_creation_input_tokens 0 :cache_read_input_tokens 768 :output_tokens 40}))))))

(deftest chat!-stream-mislabeled-stop-reason-test
  (let [sse (fn [event data]
              (str "event: " event "\n"
                   "data: " (json/generate-string data) "\n\n"))
        tool-use-events [(sse "message_start" {:type "message_start"
                                               :message {:usage {:input_tokens 10}}})
                         (sse "content_block_start" {:type "content_block_start"
                                                     :index 0
                                                     :content_block {:type "tool_use"
                                                                     :id "toolu_1"
                                                                     :name "eca__shell_command"}})
                         (sse "content_block_delta" {:type "content_block_delta"
                                                     :index 0
                                                     :delta {:type "input_json_delta"
                                                             :partial_json "{\"command\":\"ls\"}"}})
                         (sse "content_block_stop" {:type "content_block_stop"
                                                    :index 0})]
        run-stream! (fn [events]
                      (let [messages* (atom [])
                            errors* (atom [])
                            tools-called* (atom [])
                            stream-text (apply str events)]
                        (with-redefs [http/post (fn [_url opts]
                                                  (is (= :stream (:as opts)))
                                                  {:status 200
                                                   :body (java.io.ByteArrayInputStream.
                                                          (.getBytes ^String stream-text java.nio.charset.StandardCharsets/UTF_8))})]
                          (m.anthropic/chat!
                           {:model "claude-fable-5"
                            :api-url "http://localhost:1"
                            :api-key "fake-key"
                            :auth-type :auth/key
                            :instructions {:static "STATIC" :dynamic nil}
                            :user-messages [{:role "user" :content "hello"}]
                            :past-messages []
                            :cancelled? (constantly false)}
                           {:on-message-received (fn [msg] (swap! messages* conj msg))
                            :on-error (fn [err] (swap! errors* conj err))
                            :on-prepare-tool-call identity
                            :on-tools-called (fn [tool-calls]
                                               (swap! tools-called* into tool-calls)
                                               nil)
                            :on-usage-updated identity}))
                        {:messages @messages*
                         :errors @errors*
                         :tools-called @tools-called*}))]
    (testing "end_turn with a pending tool_use block is coerced to tool_use (#576)"
      (is (match? {:tools-called [{:id "toolu_1"
                                   :full-name "eca__shell_command"
                                   :arguments {"command" "ls"}}]
                   :messages empty?
                   :errors empty?}
                  (run-stream! (conj tool-use-events
                                     (sse "message_delta" {:type "message_delta"
                                                           :delta {:stop_reason "end_turn"}
                                                           :usage {:output_tokens 5}})
                                     (sse "message_stop" {:type "message_stop"}))))))
    (testing "OpenAI-ism stop with a pending tool_use block is coerced to tool_use (#576)"
      (is (match? {:tools-called [{:id "toolu_1"
                                   :full-name "eca__shell_command"
                                   :arguments {"command" "ls"}}]
                   :messages empty?
                   :errors empty?}
                  (run-stream! (conj tool-use-events
                                     (sse "message_delta" {:type "message_delta"
                                                           :delta {:stop_reason "stop"}
                                                           :usage {:output_tokens 5}})
                                     (sse "message_stop" {:type "message_stop"}))))))
    (testing "max_tokens with a pending tool_use block is not coerced"
      (is (match? {:tools-called empty?
                   :messages [{:type :limit-reached
                               :tokens {:output_tokens 20000}}]
                   :errors empty?}
                  (run-stream! (conj tool-use-events
                                     (sse "message_delta" {:type "message_delta"
                                                           :delta {:stop_reason "max_tokens"}
                                                           :usage {:output_tokens 20000}})
                                     (sse "message_stop" {:type "message_stop"}))))))
    (testing "genuine end_turn with only text still finishes normally"
      (is (match? {:tools-called empty?
                   :messages [{:type :text :text "hello!"}
                              {:type :finish :finish-reason "end_turn"}]
                   :errors empty?}
                  (run-stream! [(sse "message_start" {:type "message_start"
                                                      :message {:usage {:input_tokens 10}}})
                                (sse "content_block_delta" {:type "content_block_delta"
                                                            :index 0
                                                            :delta {:type "text_delta"
                                                                    :text "hello!"}})
                                (sse "message_delta" {:type "message_delta"
                                                      :delta {:stop_reason "end_turn"}
                                                      :usage {:output_tokens 5}})
                                (sse "message_stop" {:type "message_stop"})]))))))

(defn ^:private stalled-stream
  "Serves `prefix`, then a ping every 50ms until closed: a generation that
   stalled while the provider keeps the connection alive."
  ^java.io.InputStream [^String prefix closed?*]
  (let [ping (.getBytes "event: ping\ndata: {\"type\": \"ping\"}\n\n" java.nio.charset.StandardCharsets/UTF_8)
        chunk* (atom (java.io.ByteArrayInputStream. (.getBytes prefix java.nio.charset.StandardCharsets/UTF_8)))
        current-chunk (fn ^java.io.ByteArrayInputStream []
                        (when @closed?* (throw (java.io.IOException. "closed")))
                        (when (zero? (.available ^java.io.ByteArrayInputStream @chunk*))
                          (Thread/sleep 50)
                          (when @closed?* (throw (java.io.IOException. "closed")))
                          (reset! chunk* (java.io.ByteArrayInputStream. ping)))
                        @chunk*)]
    (proxy [java.io.InputStream] []
      (read
        ([] (.read (current-chunk)))
        ([buffer] (.read (current-chunk) ^bytes buffer 0 (alength ^bytes buffer)))
        ([buffer offset length] (.read (current-chunk) ^bytes buffer (int offset) (int length))))
      (close [] (reset! closed?* true)))))

(deftest chat!-stream-ping-only-stall-test
  (testing "pings don't keep a generation that stalled mid-thinking alive past the idle timeout"
    (let [closed?* (atom false)
          reasons* (atom [])
          errors* (atom [])
          prefix (sse [["message_start" {:type "message_start" :message {:usage {:input_tokens 10}}}]
                       ["content_block_start" {:type "content_block_start" :index 0
                                               :content_block {:type "thinking" :thinking ""}}]
                       ["content_block_delta" {:type "content_block_delta" :index 0
                                               :delta {:type "thinking_delta" :thinking "Let me think"}}]])]
      (with-redefs [http/post (fn [_url _opts]
                                {:status 200 :body (stalled-stream prefix closed?*)})]
        (let [result (future
                       (m.anthropic/chat!
                        {:model "claude-test"
                         :api-url "http://localhost:1"
                         :api-key "fake-key"
                         :auth-type :auth/key
                         :instructions {:static "STATIC" :dynamic nil}
                         :user-messages [{:role "user" :content "hello"}]
                         :past-messages []
                         :stream-idle-timeout-seconds 1
                         :cancelled? (constantly false)}
                        {:on-message-received identity
                         :on-reason #(swap! reasons* conj %)
                         :on-error #(swap! errors* conj %)})
                       :returned)]
          (try
            (is (= :returned (deref result 10000 :still-streaming)))
            (is (match? [{:idle-timeout? true}] @errors*))
            (is (match? [{:status :started} {:status :thinking :text "Let me think"}] @reasons*))
            (finally
              ;; Unblocks the reader if the watchdog never fired.
              (reset! closed?* true)
              (deref result 10000 nil))))))))

(defn ^:private paced-stream
  "Serves `chunks` one after the other, `pause-ms` before each but the
   first: events spread over time, as a model sends them while it thinks.
   Reads fail once closed, as a closed connection's do."
  ^java.io.InputStream [chunks pause-ms]
  (let [closed?* (atom false)
        chunks* (atom (mapv #(java.io.ByteArrayInputStream. (.getBytes ^String % java.nio.charset.StandardCharsets/UTF_8))
                            chunks))
        current-chunk (fn []
                        (loop []
                          (when @closed?* (throw (java.io.IOException. "closed")))
                          (when-let [^java.io.ByteArrayInputStream chunk (first @chunks*)]
                            (if (pos? (.available chunk))
                              chunk
                              (do (swap! chunks* #(vec (rest %)))
                                  (when (seq @chunks*)
                                    (Thread/sleep (long pause-ms)))
                                  (recur))))))]
    (proxy [java.io.InputStream] []
      (read
        ([] (if-let [^java.io.ByteArrayInputStream chunk (current-chunk)]
              (.read chunk)
              -1))
        ([buffer] (if-let [^java.io.ByteArrayInputStream chunk (current-chunk)]
                    (.read chunk ^bytes buffer 0 (alength ^bytes buffer))
                    -1))
        ([buffer offset length] (if-let [^java.io.ByteArrayInputStream chunk (current-chunk)]
                                  (.read chunk ^bytes buffer (int offset) (int length))
                                  -1)))
      (close [] (reset! closed?* true)))))

(deftest chat!-stream-empty-thinking-deltas-test
  (testing "the empty deltas a Claude 5.6 model sends while it thinks, before its summary, keep the stream alive but aren't forwarded"
    (let [reasons* (atom [])
          messages* (atom [])
          errors* (atom [])
          empty-delta (sse [["content_block_delta" {:type "content_block_delta" :index 0
                                                    :delta {:type "thinking_delta" :thinking ""}}]])
          chunks (concat
                  [(sse [["message_start" {:type "message_start" :message {:usage {:input_tokens 10}}}]
                         ["content_block_start" {:type "content_block_start" :index 0
                                                 :content_block {:type "thinking" :thinking ""}}]])]
                  ;; 2s of them, well past the 1s idle timeout
                  (repeat 40 empty-delta)
                  [(sse [["content_block_delta" {:type "content_block_delta" :index 0
                                                 :delta {:type "thinking_delta" :thinking "The summary"}}]
                         ["content_block_delta" {:type "content_block_delta" :index 0
                                                 :delta {:type "signature_delta" :signature "sig-1"}}]
                         ["content_block_stop" {:type "content_block_stop" :index 0}]
                         ["content_block_start" {:type "content_block_start" :index 1
                                                 :content_block {:type "text" :text ""}}]
                         ["content_block_delta" {:type "content_block_delta" :index 1
                                                 :delta {:type "text_delta" :text "Hello"}}]
                         ["content_block_stop" {:type "content_block_stop" :index 1}]
                         ["message_delta" {:type "message_delta"
                                           :delta {:stop_reason "end_turn"}
                                           :usage {:output_tokens 5}}]
                         ["message_stop" {:type "message_stop"}]])])]
      (with-redefs [http/post (fn [_url _opts]
                                {:status 200 :body (paced-stream chunks 50)})]
        (m.anthropic/chat!
         {:model "claude-opus-5-6"
          :api-url "http://localhost:1"
          :api-key "fake-key"
          :auth-type :auth/key
          :instructions {:static "STATIC" :dynamic nil}
          :user-messages [{:role "user" :content "hello"}]
          :past-messages []
          :stream-idle-timeout-seconds 1
          :cancelled? (constantly false)}
         {:on-message-received #(swap! messages* conj %)
          :on-reason #(swap! reasons* conj %)
          :on-error #(swap! errors* conj %)
          :on-usage-updated identity}))
      (is (empty? @errors*))
      (is (match? [{:status :started}
                   {:status :thinking :text "The summary"}
                   {:status :finished :external-id "sig-1"}]
                  @reasons*))
      (is (match? [{:type :text :text "Hello"}
                   {:type :finish :finish-reason "end_turn"}]
                  @messages*)))))

(deftest list-models-builds-no-effort-variants-test
  (testing "other APIs build no effort variants from the same metadata"
    (with-redefs [http/get (fn [_url _opts]
                             {:status 200
                              :body {:data [{:id "claude-x"
                                             :reasoning {:supported_efforts ["low" "high"]}}]}})]
      (is (match?
           {"claude-x" {}}
           (#'m.anthropic/list-models
            nil
            {:provider "my-proxy"
             :api-url "https://api.anthropic.com"
             :auth-type nil
             :api-key "k"}))))))

;; --- Transcription (voice_stream)

(defn ^:private wav-bytes
  "A WAV file: `pcm` after a header saying `sample-rate`, `channels`, `bits`
   and `audio-format`, a LIST chunk first when `list?`, and `data-size` as
   the data chunk's size (0 as a recorder that stopped abruptly)."
  [{:keys [pcm sample-rate channels bits audio-format list? data-size]
    :or {sample-rate 16000 channels 1 bits 16 audio-format 1}}]
  (let [^bytes pcm pcm
        out (ByteArrayOutputStream.)
        le (fn [n size] (let [b (ByteBuffer/allocate size)]
                          (.order b ByteOrder/LITTLE_ENDIAN)
                          (if (= 2 size) (.putShort b (short n)) (.putInt b (int n)))
                          (.array b)))
        write (fn [& parts] (doseq [p parts] (.write out ^bytes (if (string? p) (.getBytes ^String p "US-ASCII") p))))]
    (write "RIFF" (le (+ 36 (alength pcm)) 4) "WAVE")
    (write "fmt " (le 16 4) (le audio-format 2) (le channels 2) (le sample-rate 4)
           (le (* sample-rate channels (quot bits 8)) 4) (le (* channels (quot bits 8)) 2) (le bits 2))
    (when list? (write "LIST" (le 3 4) "abc" (byte-array 1)))
    (write "data" (le (or data-size (alength pcm)) 4) pcm)
    (.toByteArray out)))

(def ^:private pcm (byte-array (map #(unchecked-byte (mod % 256)) (range 16000))))

(defn ^:private transcription-error
  "The error the user sees when `f` fails the transcription, or nil."
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:error-response (ex-data e)))))

(deftest parse-wav-test
  (testing "the format and samples of a WAV file, skipping other chunks"
    (let [wav (#'m.anthropic/parse-wav (wav-bytes {:pcm pcm :list? true}))]
      (is (match? {:format 1 :channels 1 :sample-rate 16000 :bits 16} wav))
      (is (Arrays/equals ^bytes pcm ^bytes (:pcm wav)))))
  (testing "a data chunk whose size wasn't written runs to the end"
    (is (Arrays/equals ^bytes pcm ^bytes (:pcm (#'m.anthropic/parse-wav (wav-bytes {:pcm pcm :data-size 0}))))))
  (testing "not a WAV file"
    (is (nil? (#'m.anthropic/parse-wav (.getBytes "not a wav file at all"))))
    (is (nil? (#'m.anthropic/parse-wav (byte-array 4))))))

(deftest pcm-16k-mono-test
  (is (Arrays/equals ^bytes pcm ^bytes (#'m.anthropic/pcm-16k-mono (wav-bytes {:pcm pcm}))))
  (is (= {:type "error" :message "Anthropic transcribes 16 kHz mono 16-bit recordings only, and this one is 44100 Hz, 2 channel(s), 16-bit."}
         (transcription-error #(#'m.anthropic/pcm-16k-mono (wav-bytes {:pcm pcm :sample-rate 44100 :channels 2})))))
  (is (= "Anthropic transcribes uncompressed (PCM) WAV recordings only."
         (:message (transcription-error #(#'m.anthropic/pcm-16k-mono (wav-bytes {:pcm pcm :audio-format 3 :bits 32}))))))
  (is (= "Anthropic transcribes WAV recordings only, and this one isn't a WAV file."
         (:message (transcription-error #(#'m.anthropic/pcm-16k-mono (.getBytes "OggS...")))))))

(deftest transcript-test
  (let [fold #(reduce #'m.anthropic/transcript-step {:final [] :pending ""} %)]
    (testing "texts replace the utterance in progress, endpoints finish it, empty texts are ignored"
      (let [state (fold [{:type "TranscriptText" :data "hel"}
                         {:type "TranscriptText" :data "hello"}
                         {:type "TranscriptEndpoint"}
                         {:type "TranscriptInterim" :data "world"}
                         {:type "TranscriptText" :data ""}
                         {:type "Unknown" :data "x"}])]
        (is (= "hello world" (#'m.anthropic/transcript-text state)))
        (is (not (:done? state)))))
    (testing "an endpoint after CloseStream is the last one"
      (is (not (:done? (fold [{:type "TranscriptText" :data "hi"} {:type "TranscriptEndpoint"}]))) "not before closing")
      (is (match? {:done? true :final ["hi"]}
                  (reduce #'m.anthropic/transcript-step {:final [] :pending "" :closing? true}
                          [{:type "TranscriptText" :data "hi"} {:type "TranscriptEndpoint"}]))))
    (testing "errors"
      (is (= "Unsupported language" (:error (fold [{:type "TranscriptError" :description "Unsupported language" :error_code "bad_lang"}]))))
      (is (= "bad_lang" (:error (fold [{:type "TranscriptError" :error_code "bad_lang"}]))))
      (is (= "Invalid authorization" (:error (fold [{:type "error" :error {:message "Invalid authorization"}}])))))))

(deftest voice-stream-url-test
  (is (= (str "wss://api.anthropic.com/api/ws/speech_to_text/voice_stream?encoding=linear16&sample_rate=16000&channels=1"
              "&endpointing_ms=300&utterance_end_ms=1000&language=en&use_conversation_engine=true")
         (#'m.anthropic/voice-stream-url "https://api.anthropic.com/" nil)))
  (is (string/starts-with? (#'m.anthropic/voice-stream-url "http://localhost:4000" "pt BR")
                           "ws://localhost:4000/api/ws/speech_to_text/voice_stream?"))
  (is (string/includes? (#'m.anthropic/voice-stream-url nil "pt BR") "&language=pt+BR&")))

(deftest transcription-supported?-test
  (is (true? (#'m.anthropic/transcription-supported? {:auth-type :auth/oauth})))
  (is (false? (#'m.anthropic/transcription-supported? {:auth-type :auth/token}))))

(defn ^:private with-voice-server
  "Runs `(f url received*)` against a local voice_stream: `reply` gets the
   channel and each message (a string or bytes) and answers it; `refuse`, a
   status, refuses the handshake instead."
  [{:keys [reply refuse]} f]
  (let [received* (atom [])
        server (hk/run-server
                (fn [req]
                  (if refuse
                    {:status refuse :body "no"}
                    (do (swap! received* conj {:headers (:headers req) :query (:query-string req) :uri (:uri req)})
                        (hk/as-channel req {:on-receive (fn [ch message]
                                                          (swap! received* conj message)
                                                          (reply ch message))}))))
                {:port 0 :legacy-return-value? false})]
    (try
      (f (str "http://localhost:" (hk/server-port server)) received*)
      (finally (hk/server-stop! server)))))

(defn ^:private voice-transcribe [url mime-type audio]
  (#'m.anthropic/transcribe-audio {:api-key "oauth-tok" :api-url url}
                                  {:audio audio :mime-type mime-type :language "en"}))

(deftest transcribe-audio-test
  (testing "streams the samples between KeepAlive and CloseStream, and gives the utterances"
    (with-voice-server
      {:reply (fn [ch message]
                (when (and (string? message) (string/includes? message "CloseStream"))
                  (hk/send! ch (json/generate-string {:type "TranscriptText" :data "Please refactor"}))
                  (hk/send! ch (json/generate-string {:type "TranscriptEndpoint"}))
                  (hk/send! ch (json/generate-string {:type "TranscriptText" :data "the login handler."}))
                  (hk/send! ch (json/generate-string {:type "TranscriptEndpoint"}))
                  (hk/close ch)))}
      (fn [url received*]
        (is (= {:text "Please refactor the login handler."}
               (voice-transcribe url "audio/wav" (wav-bytes {:pcm pcm}))))
        (let [[handshake & messages] @received*]
          (is (match? {:uri "/api/ws/speech_to_text/voice_stream"
                       :query #"encoding=linear16&sample_rate=16000&channels=1.*&language=en"
                       :headers {"authorization" "Bearer oauth-tok"
                                 "user-agent" #"^claude-cli/.* \(external, cli\)$"
                                 "x-app" "cli"}}
                      handshake))
          (is (= "{\"type\":\"KeepAlive\"}" (first messages)))
          (is (= "{\"type\":\"CloseStream\"}" (last messages)))
          (is (Arrays/equals ^bytes pcm ^bytes (byte-array (mapcat seq (butlast (rest messages)))))
              "the samples, in 100 ms frames")
          (is (every? #(<= (alength ^bytes %) 3200) (butlast (rest messages))))))))
  (testing "the final endpoint still waits for more of the transcript until the socket closes"
    ;; voice_stream may send another utterance after the endpoint that
    ;; follows CloseStream; a slow machine read the transcript before it.
    (with-voice-server
      {:reply (fn [ch message]
                (when (and (string? message) (string/includes? message "CloseStream"))
                  (hk/send! ch (json/generate-string {:type "TranscriptText" :data "Please refactor"}))
                  (hk/send! ch (json/generate-string {:type "TranscriptEndpoint"}))
                  (future
                    (Thread/sleep 200)
                    (hk/send! ch (json/generate-string {:type "TranscriptText" :data "the login handler."}))
                    (hk/send! ch (json/generate-string {:type "TranscriptEndpoint"}))
                    (hk/close ch))))}
      (fn [url _]
        (is (= {:text "Please refactor the login handler."}
               (voice-transcribe url "audio/wav" (wav-bytes {:pcm pcm})))))))
  (testing "the text so far when the server closes without a last endpoint"
    (with-voice-server
      {:reply (fn [ch message]
                (when (and (string? message) (string/includes? message "CloseStream"))
                  (hk/send! ch (json/generate-string {:type "TranscriptText" :data "half a sentence"}))
                  (hk/close ch)))}
      (fn [url _]
        (is (= {:text "half a sentence"} (voice-transcribe url "audio/wav" (wav-bytes {:pcm pcm})))))))
  (testing "errors the user sees"
    (with-voice-server
      {:reply (fn [ch message]
                (when (and (string? message) (string/includes? message "CloseStream"))
                  (hk/send! ch (json/generate-string {:type "TranscriptError" :description "Unsupported language"}))
                  (hk/close ch)))}
      (fn [url _]
        (is (= "Anthropic couldn't transcribe the recording: Unsupported language"
               (:message (transcription-error #(voice-transcribe url "audio/wav" (wav-bytes {:pcm pcm}))))))))
    (with-voice-server
      {:refuse 401}
      (fn [url _]
        (is (= "Anthropic rejected the Claude login (401). Log in again with /login anthropic."
               (:message (transcription-error #(voice-transcribe url "audio/wav" (wav-bytes {:pcm pcm}))))))))
    (is (= "Anthropic transcribes WAV recordings only (16 kHz, mono, 16-bit)."
           (:message (transcription-error #(voice-transcribe "http://localhost:1" "audio/webm" (byte-array 10))))))
    (is (= "Anthropic transcribes 16 kHz mono 16-bit recordings only, and this one is 48000 Hz, 1 channel(s), 16-bit."
           (:message (transcription-error #(voice-transcribe "http://localhost:1" "audio/wav" (wav-bytes {:pcm pcm :sample-rate 48000}))))))))
