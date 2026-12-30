(ns eca.modules.llm-providers.login-test
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.config :as config]
   [eca.modules :as modules]
   [eca.modules.llm-providers.login :as login]
   [eca.modules.providers.anthropic :as m.anthropic]
   [eca.modules.providers.copilot :as m.copilot]
   [eca.test-helper :as h]
   [hato.client :as http]
   [matcher-combinators.test :refer [match?]]))

(deftest test-login-step
  ;; the providers /login offers come from the active provider modules
  (with-redefs [modules/built-in-modules (constantly (h/built-in-modules-with :eca/google :eca/copilot))]
    (let [msg-log (atom [])
          send-msg! (fn [msg] (swap! msg-log conj msg))

          db* (atom {:auth {"google" {}
                            "github-copilot" {}}
                     :chats {1 {}}})]

      (testing "user just typed /login for the first time"
        (login/login-step {:provider nil
                           :step :login/start
                           :chat-id 0
                           :input ""
                           :db* db*
                           :send-msg! send-msg!})

        (testing "should ask to choose a provider"
          (is (= "Inform the provider:\n\n- github-copilot\n- google\n\n\nFor other providers, configure manually in your ECA config."
                 (last @msg-log)))))

      (testing "user is confused"
        (login/login-step {:provider nil
                           :step :login/start
                           :chat-id 0
                           :input "/login github"
                           :db* db*
                           :send-msg! send-msg!})

        (testing "should ask to choose a provider and provide instructions"
          (is (= "Inform the provider:\n\n- github-copilot\n- google\n\n\nFor other providers, configure manually in your ECA config."
                 (last @msg-log)))

          (testing "state didn't change"
            (is (= {:auth {"github-copilot" {}
                           "google" {}}
                    :chats {1 {}}}
                   @db*)))))

      (testing "valid input is provided"
        (let [poll-args* (atom nil)]
          (with-redefs-fn {#'http/post (constantly {:body {:user_code "1234"
                                                           :decide_code "5678"
                                                           :verification_uri "https://mock.github.com/login/device"}})
                           #'m.copilot/poll-device-authorization! (fn [& args]
                                                                    (reset! poll-args* args)
                                                                    nil)}
            #(login/login-step {:provider nil
                                :step :login/start
                                :chat-id 0
                                :input "github-copilot"
                                :db* db*
                                :send-msg! send-msg!}))

          (testing "should proceed to the next step with clickable link and start background polling"
            (is (= (str "First, make sure you have Copilot enabled in your GitHub account: [https://github.com/settings/copilot/features](https://github.com/settings/copilot/features)\n"
                        "\n"
                        "Then, open your browser at [https://mock.github.com/login/device](https://mock.github.com/login/device) and authenticate using the code:\n"
                        "\n"
                        "`1234`\n"
                        "\n"
                        "ECA will complete the login automatically after you authorize, type 'cancel' anytime to abort.")
                   (last @msg-log)))
            (is (some? @poll-args*)
                "background device authorization polling should be started")

            (testing "state is update to reflect in-progress login"
              (is (match? {:auth {"github-copilot" {;; skipping :device-code attr
                                                    :step :login/waiting-user-confirmation}
                                  "google" {}}
                           :chats {0 {:login-provider "github-copilot"}
                                   1 {}}}

                          @db*)))))))))

(deftest login-step-warns-about-configured-key-test
  (testing "selecting a provider during /login warns when a configured key overrides login auth"
    (let [msg-log (atom [])
          send-msg! (fn [msg] (swap! msg-log conj msg))
          db* (atom {:auth {"github-copilot" {}}
                     :chats {0 {}}})]
      (with-redefs-fn {#'http/post (constantly {:body {:user_code "1234"
                                                       :decide_code "5678"
                                                       :verification_uri "https://mock.github.com/login/device"}})
                       #'m.copilot/poll-device-authorization! (fn [& _] nil)}
        #(login/login-step {:provider nil
                            :step :login/start
                            :chat-id 0
                            :input "github-copilot"
                            :config {:providers {"github-copilot" {:key "ghp_test"}}}
                            :db* db*
                            :send-msg! send-msg!}))
      (is (some #(re-find #"take precedence over login auth" %) @msg-log)
          "a precedence warning should be among the sent messages"))))

(def ^:private inheriting-config
  {:providers {"anthropic" {:api "anthropic"}
               "anthropic-work" {:api "anthropic" :inherit "anthropic"}
               "nubank-anthropic" {:api "anthropic"}}})

(deftest login-step-inherited-provider-test
  (let [msg-log (atom [])
        db* (atom {:auth {"anthropic" {}
                          "github-copilot" {}}
                   :chats {0 {}}})
        ctx {:chat-id 0
             :db* db*
             :config inheriting-config
             :send-msg! #(swap! msg-log conj %)}]
    (testing "/login offers providers inheriting a login-capable provider"
      (login/login-step (assoc ctx :step :login/start :input ""))
      (is (string/includes? (last @msg-log) "- anthropic-work\n"))
      (is (not (string/includes? (last @msg-log) "nubank-anthropic"))))

    (testing "logging in runs the parent's steps but keeps auth under the inheriting provider"
      (login/login-step (assoc ctx :step :login/start :input "anthropic-work"))
      (is (= "anthropic-work" (get-in @db* [:chats 0 :login-provider])))
      (is (= {:step :login/waiting-login-method} (get-in @db* [:auth "anthropic-work"])))
      (login/login-step (assoc ctx :provider "anthropic-work" :step :login/waiting-login-method :input "manual"))
      (is (= {:step :login/waiting-api-key :mode :manual} (get-in @db* [:auth "anthropic-work"])))
      (is (= {} (get-in @db* [:auth "anthropic"]))))

    (testing "a manual API key is saved to the inheriting provider config"
      (let [saved* (atom nil)]
        (with-redefs [config/update-global-config! #(reset! saved* %)
                      login/login-done! (fn [& _] nil)]
          (login/login-step (assoc ctx :provider "anthropic-work" :step :login/waiting-api-key :input "sk-work")))
        (is (= {:providers {"anthropic-work" {:key "sk-work"}}} @saved*))))

    (testing "token renewal uses the parent's refresh and updates only the inheriting provider"
      (swap! db* assoc-in [:auth "anthropic-work"] {:type :auth/oauth :refresh-token "work-refresh" :expires-at 1000})
      (with-redefs-fn {#'m.anthropic/oauth-refresh (fn [refresh-token]
                                                     {:refresh-token (str refresh-token "-rotated")
                                                      :access-token "work-access"
                                                      :expires-at 9999999999})
                       #'login/login-done! (fn [& _] nil)}
        #(login/login-step (assoc ctx :provider "anthropic-work" :step :login/renew-token)))
      (is (match? {:refresh-token "work-refresh-rotated"
                   :api-key "work-access"
                   :expires-at 9999999999}
                  (get-in @db* [:auth "anthropic-work"])))
      (is (= {} (get-in @db* [:auth "anthropic"]))))))

(defn ^:private stub-messenger
  "Messenger stub recording chat contents in `contents*` and answering
   ask-question requests from the `answers*` queue, recording them in `asked*`."
  [contents* asked* answers*]
  (h/stub-messenger
   {:chat-content-received #(swap! contents* conj %)
    :ask-question (fn [params]
                    (swap! asked* conj params)
                    (let [answer (first @answers*)]
                      (swap! answers* rest)
                      (doto (promise) (deliver answer))))}))

(deftest handle-step-asks-question-when-supported-test
  (testing "provider and login method are asked via chat/askQuestion instead of text menus"
    (let [contents* (atom [])
          asked* (atom [])
          answers* (atom [{:answer "anthropic"} {:answer "manual"}])
          db* (atom {:client-capabilities {:code-assistant {:chat-capabilities {:ask-question true}}}
                     :auth {"anthropic" {}
                            "github-copilot" {}}
                     :chats {"c1" {:status :login}}})]
      ;; the providers /login offers come from the active provider modules
      (with-redefs [modules/built-in-modules (constantly (h/built-in-modules-with :eca/anthropic :eca/copilot))]
        (login/handle-step {:message "" :chat-id "c1"}
                           db*
                           (stub-messenger contents* asked* answers*)
                           {:env "test"}
                           nil))
      (is (= ["Select the provider to login (other providers can be configured manually in your ECA config):"
              "Select the Anthropic login method:"]
             (mapv :question @asked*)))
      (is (= [["anthropic" "github-copilot"]
              ["max" "console" "manual"]]
             (mapv #(mapv :label (:options %)) @asked*)))
      (is (every? #(false? (:allowFreeform %)) @asked*))
      (is (not-any? #(= "user" (:role %)) @contents*)
          "`/login` without a provider echoes no empty user text")
      (is (= "anthropic" (get-in @db* [:chats "c1" :login-provider])))
      (is (= :login/waiting-api-key (get-in @db* [:auth "anthropic" :step])))
      (is (some #(= "Paste your Anthropic API Key" (get-in % [:content :text])) @contents*)))))

(deftest handle-step-ask-question-cancelled-test
  (testing "cancelling the question cancels the login"
    (let [contents* (atom [])
          asked* (atom [])
          answers* (atom [{:cancelled true}])
          db* (atom {:client-capabilities {:code-assistant {:chat-capabilities {:ask-question true}}}
                     :auth {"anthropic" {}}
                     :chats {"c1" {:status :login}}})]
      (login/handle-step {:message "" :chat-id "c1"}
                         db*
                         (stub-messenger contents* asked* answers*)
                         {:env "test"}
                         nil)
      (is (= 1 (count @asked*)))
      (is (= :idle (get-in @db* [:chats "c1" :status])))
      (is (nil? (get-in @db* [:chats "c1" :login-provider])))
      (is (some #(= "Login cancelled" (get-in % [:content :text])) @contents*)))))

(deftest handle-step-does-not-echo-secrets-test
  (testing "API key input is masked in the chat echo and not repeated in errors"
    (let [contents* (atom [])
          db* (atom {:auth {"anthropic" {:step :login/waiting-api-key :mode :manual}}
                     :chats {"c1" {:status :login :login-provider "anthropic"}}})]
      (login/handle-step {:message "my-secret-key" :chat-id "c1"}
                         db*
                         (stub-messenger contents* (atom []) (atom []))
                         {:env "test"}
                         nil)
      (is (some #(and (= "user" (:role %))
                      (= "*****" (get-in % [:content :text])))
                @contents*))
      (is (not-any? #(string/includes? (str (get-in % [:content :text])) "my-secret-key")
                    @contents*))
      (is (some #(= "Invalid API key, it should start with 'sk-'" (get-in % [:content :text])) @contents*)))))

(defn- ask-login!
  "Runs a whole `/login` in chat, one message per input, capturing the saved
   config and the messages sent."
  [inputs]
  (let [msg-log (atom [])
        saved* (atom [])
        done* (atom 0)
        db* (atom {:auth {} :chats {0 {}}})]
    (with-redefs [config/update-global-config! #(swap! saved* conj %)
                  config/get-env (constantly nil) ; no "<PROVIDER>_API_KEY" warnings
                  login/login-done! (fn [& _] (swap! done* inc))]
      (doseq [input inputs]
        (login/handle-step {:message input :chat-id 0}
                           db*
                           (h/stub-messenger {:chat-content-received #(swap! msg-log conj %)})
                           {:env "test"}
                           nil)))
    {:texts (->> @msg-log
                 (filter #(= :text (get-in % [:content :type])))
                 (mapv #(get-in % [:content :text])))
     :saved @saved*
     :done @done*
     :db @db*}))

(deftest ask-login-test
  (testing "a provider declaring :login {:ask [:api-key :models]} asks for each, then saves its entry"
    (let [{:keys [texts saved done db]} (ask-login! ["deepseek" "sk-secret" "deepseek-chat, deepseek-reasoner"])]
      (is (= ["deepseek"
              "Paste your API Key"
              "*****"
              "Inform one or more models (separated by `,`):"
              "deepseek-chat, deepseek-reasoner"
              (str "API key and models saved to " (.getCanonicalPath (config/global-config-file)))]
             texts))
      (is (= [{:providers {"deepseek" {:api "openai-chat"
                                       :url "https://api.deepseek.com"
                                       :key "sk-secret"
                                       :models {"deepseek-chat" {} "deepseek-reasoner" {}}}}}]
             saved))
      (is (= 1 done))
      (is (= {:step :login/done :type :auth/token} (get-in db [:auth "deepseek"])))))
  (testing "a URL field: Azure saves the URL it asked for"
    (let [{:keys [texts saved]} (ask-login! ["azure" "key" "https://acme.openai.azure.com" "gpt-5"])]
      (is (= "Inform the API URL (e.g. https://your-resource-name.openai.azure.com):" (nth texts 3)))
      (is (= [{:providers {"azure" {:api "openai-responses"
                                    :completionUrlRelativePath "/openai/responses?api-version=2025-04-01-preview"
                                    :key "key"
                                    :url "https://acme.openai.azure.com"
                                    :models {"gpt-5" {}}}}}]
             saved))
      (is (string/starts-with? (last texts) "API key, url and models saved to "))))
  (testing "a provider whose entry is a default saves only the answers"
    (let [{:keys [texts saved]} (ask-login! ["google" "AIza-key"])]
      (is (= [{:providers {"google" {:key "AIza-key"}}}] saved))
      (is (string/starts-with? (last texts) "API key saved to "))))
  (testing "a blank answer is asked again"
    (let [{:keys [texts saved db]} (ask-login! ["google" " "])]
      (is (= "Invalid API key, it should not be blank" (last texts)))
      (is (= [] saved))
      (is (= :login/waiting-api-key (get-in db [:auth "google" :step])))))
  (testing "no key for local providers"
    (let [{:keys [texts saved]} (ask-login! ["lmstudio" "qwen3"])]
      (is (= "Inform one or more models (separated by `,`):" (nth texts 1)))
      (is (= [{:providers {"lmstudio" {:api "openai-chat"
                                       :url "http://localhost:1234"
                                       :completionUrlRelativePath "/v1/chat/completions"
                                       :httpClient {:version "http-1.1"}
                                       :models {"qwen3" {}}}}}]
             saved))
      (is (string/starts-with? (last texts) "Models saved to "))))
  (testing "Bedrock, with its own field labels, can log in from chat too"
    (let [{:keys [texts saved]} (ask-login! ["bedrock" "token" "https://bedrock-runtime.us-east-1.amazonaws.com"
                                             "anthropic.claude-sonnet-4-6"])]
      (is (= "Paste your API Key (AWS_BEARER_TOKEN_BEDROCK)" (nth texts 1)))
      (is (= [{:providers {"bedrock" {:api "bedrock"
                                      :key "token"
                                      :url "https://bedrock-runtime.us-east-1.amazonaws.com"
                                      :models {"anthropic.claude-sonnet-4-6" {}}}}}]
             saved)))))

(deftest login-providers-from-modules-test
  (testing "/login offers the providers the active modules declare a login for"
    (let [{:keys [texts]} (ask-login! [""])]
      (is (= (str "Inform the provider:\n\n"
                  "- anthropic\n- azure\n- bedrock\n- deepseek\n- github-copilot\n- google\n- litellm\n"
                  "- lmstudio\n- mistral\n- moonshot\n- openai\n- openrouter\n- z-ai\n\n\n"
                  "For other providers, configure manually in your ECA config.")
             (last texts)))))
  (testing "a disabled provider module isn't offered"
    (with-redefs [modules/built-in-modules (constantly (h/built-in-modules-with :eca/anthropic :eca/deepseek))]
      (let [{:keys [texts]} (ask-login! [""])]
        (is (= "Inform the provider:\n\n- anthropic\n- deepseek\n\n\nFor other providers, configure manually in your ECA config."
               (last texts)))))))

(deftest preserve-previous-auth-test
  (let [existing {:type :auth/oauth :api-key "old-token" :step :login/done}
        messenger (h/stub-messenger {})]
    (testing "picking a provider keeps existing credentials as :previous-auth, even across restarts"
      (let [db* (atom {:auth {"anthropic" existing} :chats {"c1" {}}})]
        (with-redefs [login/run-login-step! (fn [_])]
          (login/login-step {:step :login/start :input "anthropic" :chat-id "c1" :db* db* :send-msg! (fn [_])})
          (is (= {:step :login/start :previous-auth existing} (get-in @db* [:auth "anthropic"])))

          ;; Restarting /login while already at :login/start keeps the original credentials
          (login/login-step {:step :login/start :input "anthropic" :chat-id "c1" :db* db* :send-msg! (fn [_])})
          (is (= {:step :login/start :previous-auth existing} (get-in @db* [:auth "anthropic"])))

          ;; Restarting /login while a provider stored :previous-auth in step metadata keeps it too
          (swap! db* assoc-in [:auth "anthropic"] (with-meta {:step :login/waiting-browser} {:previous-auth existing}))
          (login/login-step {:step :login/start :input "anthropic" :chat-id "c1" :db* db* :send-msg! (fn [_])})
          (is (= {:step :login/start :previous-auth existing} (get-in @db* [:auth "anthropic"]))))))

    (testing "cancelling /login restores previous credentials instead of wiping them"
      (doseq [pending [{:step :login/start :previous-auth existing}
                       (with-meta {:step :login/waiting-browser} {:previous-auth existing})]]
        (let [db* (atom {:auth {"anthropic" pending}
                         :chats {"c1" {:status :login :login-provider "anthropic"}}})]
          (login/handle-step {:message "cancel" :chat-id "c1"} db* messenger {:env "test"} nil)
          (is (= existing (get-in @db* [:auth "anthropic"])))
          (is (= :idle (get-in @db* [:chats "c1" :status])))))

      (let [db* (atom {:auth {"anthropic" {:step :login/start}}
                       :chats {"c1" {:status :login :login-provider "anthropic"}}})]
        (login/handle-step {:message "cancel" :chat-id "c1"} db* messenger {:env "test"} nil)
        (is (= {} (get-in @db* [:auth "anthropic"])))))

    (testing "a failed /login step can restore :previous-auth"
      (let [db* (atom {:auth {"anthropic" existing} :chats {"c1" {:status :login}}})]
        (with-redefs [login/run-login-step! (fn [{:keys [db* provider]}]
                                              (swap! db* update-in [:auth provider] :previous-auth))]
          (login/handle-step {:message "anthropic" :chat-id "c1"} db* messenger {:env "test"} nil)
          (is (= existing (get-in @db* [:auth "anthropic"]))))))))
