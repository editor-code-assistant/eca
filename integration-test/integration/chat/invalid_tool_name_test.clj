(ns integration.chat.invalid-tool-name-test
  "A tool call with a name that can't be one, end to end over a real HTTP
   stream: ECA closes the stream at the name, then asks the model to call
   again in a new request."
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [integration.eca :as eca]
   [integration.fixture :as fixture]
   [llm-mock.mocks :as llm.mocks]
   [llm-mock.openai-chat :as llm-mock.openai-chat]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]))

(eca/clean-after-test)

;; The stream is closed at its first chunk; the mock only notices on a later
;; send. Far above that slack, far below the 3000 chunks (~6 s) of a stream
;; ECA never closed.
(def ^:private max-chunks-after-close 1000)

(defn ^:private events-until-finished [chat-id]
  (loop [events []]
    (let [{:keys [content] :as event} (eca/client-awaits-server-notification :chat/contentReceived)
          events (conj events event)]
      (cond
        (and (= chat-id (:chatId event))
             (= ["progress" "finished"] [(:type content) (:state content)])) events
        (>= (count events) 2000) (throw (ex-info "No terminal event" {:last-event event}))
        :else (recur events)))))

(defn ^:private await-stream-end! []
  (loop [waited 0]
    (or (first (llm-mock.openai-chat/invalid-tool-name-streams))
        (when (< waited 20000)
          (Thread/sleep 50)
          (recur (+ waited 50))))))

(deftest invalid-tool-name-test
  (eca/start-process!)
  (eca/request! (fixture/initialize-request))
  (eca/notify! (fixture/initialized-notification))
  (llm-mock.openai-chat/reset-invalid-tool-name!)
  (llm.mocks/set-case! :invalid-tool-name-0)
  (let [chat-id (:chatId (eca/request! (fixture/chat-prompt-request
                                        {:model "google/gemini-2.5-pro" :message "Read the file"})))
        events (events-until-finished chat-id)
        requests (llm-mock.openai-chat/invalid-tool-name-requests)]
    (testing "the user is told, and the turn ends with the next answer, without error"
      (is (some #(string/includes? (str (-> % :content :text)) "Model wrote a tool call with an invalid name.") events))
      (is (= "Recovered after the broken call."
             (->> events
                  (filter #(and (= "assistant" (:role %)) (= "text" (-> % :content :type))))
                  (map #(-> % :content :text))
                  (apply str))))
      (is (match? {:content {:type "progress" :state "finished" :error m/absent}}
                  (last events))))

    (testing "the next request asks for the call again, and holds no tool call"
      (is (= 2 (count requests)))
      (is (string/includes? (pr-str (last (second requests))) "called a tool with an invalid name"))
      (is (not-any? :tool_calls (second requests))))

    (testing "ECA closed the broken stream"
      (is (match? #(< % max-chunks-after-close) (await-stream-end!))))))
