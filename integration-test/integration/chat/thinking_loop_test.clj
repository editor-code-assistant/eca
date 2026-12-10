(ns integration.chat.thinking-loop-test
  "The thinking loop guard end to end, over a real HTTP stream: ECA closes the
   stream of a model stuck repeating itself in its thinking, then asks it to
   continue in a new request."
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [integration.eca :as eca]
   [integration.fixture :as fixture]
   [llm-mock.mocks :as llm.mocks]
   [llm-mock.openai-chat :as llm-mock.openai-chat]
   [matcher-combinators.core :as mc]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]))

(eca/clean-after-test)

;; The google provider streams through the openai-chat mock, with
;; <thought> tags around its thinking.
(def ^:private model "google/gemini-2.5-pro")

(def ^:private first-loop-notice
  "\n\nModel got stuck in a thinking loop. Discarded its thinking and asked it to continue.\n\n")

(def ^:private nudge-text
  "Your previous response got stuck in a loop while thinking and was discarded. Avoid repeating yourself and continue.")

;; The guard needs ~8000 repeated chars, about 80 chunks, and closes the
;; stream right then; the mock only notices on its next send, and the
;; detection, the HTTP close and thread scheduling add some slack. A bound
;; far above that but far below the 3000 chunks (~6 s) a stream ECA never
;; closed sends keeps the check meaningful without being flaky.
(def ^:private max-chunks-after-close 1000)

(defn ^:private matches?
  [matcher actual]
  (mc/indicates-match? (mc/match matcher actual)))

(defn ^:private drain-content-events-until
  "Consumes `chat/contentReceived` notifications until `done?` holds for one;
   returns them all."
  [done?]
  (loop [collected []]
    (let [event (eca/client-awaits-server-notification :chat/contentReceived)
          collected (conj collected event)]
      (cond
        (done? event) collected
        (>= (count collected) 2000)
        (throw (ex-info "No terminal event" {:last-event event}))
        :else (recur collected)))))

(defn ^:private turn-finished? [chat-id]
  (fn [e]
    (and (= chat-id (:chatId e))
         (= "system" (:role e))
         (matches? {:type "progress" :state "finished"} (:content e)))))

(defn ^:private chat-text
  "The assistant text streamed to `chat-id`, joined across chunks."
  [chat-id events]
  (->> events
       (filter #(and (= chat-id (:chatId %))
                     (= "assistant" (:role %))
                     (= "text" (-> % :content :type))))
       (map #(-> % :content :text))
       (apply str)))

(defn ^:private system-text? [chat-id text]
  (fn [e]
    (and (= chat-id (:chatId e))
         (= "system" (:role e))
         (= {:type "text" :text text} (:content e)))))

(defn ^:private await-streams!
  "The chunk counts of the looping streams, once `n` of them ended."
  [n]
  (loop [waited 0]
    (let [streams (llm-mock.openai-chat/thinking-loop-streams)]
      (if (or (>= (count streams) n) (> waited 20000))
        streams
        (do (Thread/sleep 50)
            (recur (+ waited 50)))))))

(defn ^:private start! [mock-case]
  (eca/start-process!)
  (eca/request! (fixture/initialize-request))
  (eca/notify! (fixture/initialized-notification))
  (llm-mock.openai-chat/set-thinking-tag! "thought")
  (llm-mock.openai-chat/reset-thinking-loop!)
  (llm.mocks/set-case! mock-case))

(deftest thinking-loop-once-test
  (start! :thinking-loop-once)
  (let [chat-id (:chatId (eca/request! (fixture/chat-prompt-request
                                        {:model model :message "Fix the parser"})))
        events (drain-content-events-until (turn-finished? chat-id))
        requests (llm-mock.openai-chat/thinking-loop-requests)]
    (testing "the user is told about the loop"
      (is (some (system-text? chat-id first-loop-notice) events)))

    (testing "the turn ends with the answer to the nudge, without error"
      (is (= "Recovered after the loop." (chat-text chat-id events)))
      (is (match? {:content {:type "progress" :state "finished" :error m/absent}}
                  (last events))))

    (testing "the model is asked to continue in a second request, without the looped thinking"
      (is (= 2 (count requests)))
      (let [sent-text (pr-str (second requests))]
        (is (string/includes? sent-text nudge-text))
        (is (not (string/includes? sent-text (string/trim llm-mock.openai-chat/thinking-loop-block))))))

    (testing "ECA closed the looping stream"
      (let [[sent] (await-streams! 1)]
        (is (< sent max-chunks-after-close))))))

(deftest subagent-thinking-loop-test
  (start! :subagent-thinking-loop-0)
  (let [parent-chat-id (:chatId (eca/request! (fixture/chat-prompt-request
                                               {:model model :message "What can you find?"})))
        events (drain-content-events-until (turn-finished? parent-chat-id))
        subagent-chat-id (->> events
                              (keep :chatId)
                              (filter #(string/starts-with? % "subagent-"))
                              first)]
    (is (string? subagent-chat-id))

    (testing "the subagent loops once and is nudged"
      (is (some (system-text? subagent-chat-id first-loop-notice) events))
      (is (= "Subagent recovered" (chat-text subagent-chat-id events)))
      (is (= 4 (count (llm-mock.openai-chat/thinking-loop-requests)))
          "parent, subagent (looped), subagent (nudged), parent after the tool"))

    (testing "the parent gets the subagent's text as the spawn tool result"
      (is (some (fn [e]
                  (and (= parent-chat-id (:chatId e))
                       (matches? {:type "toolCalled"
                                  :name "spawn_agent"
                                  :error false
                                  :outputs (m/embeds [{:type "text" :text #"Subagent recovered"}])}
                                 (:content e))))
                events)))

    (testing "the parent's turn finishes normally"
      (is (= "Final answer" (chat-text parent-chat-id events)))
      (is (match? {:content {:type "progress" :state "finished" :error m/absent}}
                  (last events))))

    (testing "ECA closed the subagent's looping stream"
      (let [[sent] (await-streams! 1)]
        (is (< sent max-chunks-after-close))))))
