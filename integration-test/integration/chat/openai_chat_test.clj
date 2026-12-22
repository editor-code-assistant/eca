(ns integration.chat.openai-chat-test
  "openai-chat responses beyond text and tool calls: the images of models that
   output them, and failures after the 200 status (an error inside the stream,
   a stream that ends before its finish_reason)."
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [integration.eca :as eca]
   [integration.fixture :as fixture]
   [llm-mock.mocks :as llm.mocks]
   [llm-mock.openai-chat :as llm-mock.openai-chat]
   [llm-mock.server :as llm-mock.server]
   [matcher-combinators.core :as mc]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]))

(eca/clean-after-test)

;; no dash: initializationOptions keys, model names included, come back camel-cased
(def ^:private model "my-provider/imagegen")

(defn ^:private start! []
  (eca/start-process!)
  (eca/request! (fixture/initialize-request
                 {:initializationOptions
                  (merge fixture/default-init-options
                         {:defaultModel model
                          :providers {"myProvider"
                                      {:api "openai-chat"
                                       :url (str "http://localhost:" llm-mock.server/port "/openai-chat")
                                       :key "foobar"
                                       :fetchModels false
                                       ;; a gateway model models.dev doesn't know
                                       :models {"imagegen" {:imageInput true
                                                            :imageOutput true}}}}})
                  :capabilities {:codeAssistant {:chat {}}}}))
  (eca/notify! (fixture/initialized-notification)))

(defn ^:private await-content
  "Consumes chat/contentReceived notifications until one matches role and
   content, failing the test after 40 that don't."
  [chat-id role content]
  (loop [remaining 40]
    (if (zero? remaining)
      (is false (str "No contentReceived matched role=" role " content=" content))
      (let [actual (eca/client-awaits-server-notification :chat/contentReceived)]
        (when-not (mc/indicates-match?
                   (mc/match {:chatId chat-id :role role :content content} actual))
          (recur (dec remaining)))))))

(deftest image-output
  (start!)
  (let [chat-id* (atom nil)]
    (testing "the image a model outputs is shown in the chat"
      (llm.mocks/set-case! :image-output-0)
      (let [resp (eca/request! (fixture/chat-prompt-request
                                {:model model
                                 :message "Draw an earth icon"}))
            chat-id (reset! chat-id* (:chatId resp))]
        (await-content chat-id "assistant" {:type "image"
                                            :mediaType "image/png"
                                            :base64 llm-mock.openai-chat/tiny-png-base64})
        (await-content chat-id "system" {:type "progress" :state "finished"})
        (is (match? {:modalities ["text" "image"]}
                    (llm.mocks/get-req-body :image-output-0))
            "the model was asked for images")))

    (testing "the next request shows the model its image again"
      (llm.mocks/set-case! :image-output-1)
      (eca/request! (fixture/chat-prompt-request
                     {:chat-id @chat-id*
                      :model model
                      :message "Make it blue"}))
      (await-content @chat-id* "assistant" {:type "text" :text "Done"})
      (await-content @chat-id* "system" {:type "progress" :state "finished"})
      (is (match? (m/embeds [{:role "user"
                              :content [{:type "image_url"
                                         :image_url {:url (str "data:image/png;base64,"
                                                               llm-mock.openai-chat/tiny-png-base64)}}]}])
                  (llm.mocks/get-raw-messages :image-output-1))))))

(deftest stream-error
  (start!)
  (testing "an error sent inside the stream is shown, instead of a silent finish"
    (llm.mocks/set-case! :stream-error-0)
    (let [resp (eca/request! (fixture/chat-prompt-request
                              {:model model
                               :message "Draw an earth icon"}))
          chat-id (:chatId resp)]
      (await-content chat-id "system" {:type "text"
                                       :text #(string/includes? % "LLM response error (400): Unhandled generated data mime type: image/jpeg")})
      (await-content chat-id "system" {:type "progress" :state "finished"})))
  (testing "so is Google's, sent after the last chunk without data:, instead of asking the model again"
    (llm.mocks/set-case! :stream-error-1)
    (let [resp (eca/request! (fixture/chat-prompt-request
                              {:model model
                               :message "Draw an earth icon"}))
          chat-id (:chatId resp)]
      (await-content chat-id "system" {:type "text"
                                       :text #(string/includes? % "LLM response error (400 INVALID_ARGUMENT): Unhandled generated data mime type: image/jpeg")})
      (await-content chat-id "system" {:type "progress" :state "finished"}))))

(deftest premature-stop
  (start!)
  (testing "a stream that ends before its finish_reason continues the response"
    (llm.mocks/set-case! :premature-stop-0)
    (let [resp (eca/request! (fixture/chat-prompt-request
                              {:model model
                               :message "Draw an earth icon"}))
          chat-id (:chatId resp)]
      (await-content chat-id "system" {:type "progress"
                                       :state "running"
                                       :text #(string/includes? % "continuing (recovery 1/3)")})
      (await-content chat-id "assistant" {:type "text" :text "Done"})
      (await-content chat-id "system" {:type "progress" :state "finished"}))))
