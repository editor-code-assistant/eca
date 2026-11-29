(ns integration.transcription.openai-test
  (:require
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [integration.eca :as eca]
   [integration.fixture :as fixture]
   [llm-mock.openai :as llm-mock.openai]
   [matcher-combinators.test :refer [match?]])
  (:import
   [java.util Base64]))

(eca/clean-after-test)

(defn ^:private await-transcription
  "The `transcription` of the next `config/updated` that has one."
  []
  (loop [notifications 0]
    (let [chat (:chat (eca/client-awaits-server-notification :config/updated))]
      (if (or (contains? chat :transcription) (= 10 notifications))
        (:transcription chat)
        (recur (inc notifications))))))

(def ^:private audio
  "Bytes standing for a recording: the mock only checks they reach it."
  (.getBytes "RIFF....WAVEfmt fake-recording-bytes" "ISO-8859-1"))

(defn ^:private transcribe [params]
  (eca/request! (fixture/audio-transcribe-request
                 (merge {:audio (.encodeToString (Base64/getEncoder) ^bytes audio)
                         :mimeType "audio/wav"}
                        params))))

(deftest transcribe-with-openai
  (eca/start-process!)
  (eca/request! (fixture/initialize-request))
  (eca/notify! (fixture/initialized-notification))
  (llm-mock.openai/clean-transcription-requests!)

  (testing "the client hears the providers that transcribe: OpenAI with its API key, not Anthropic with one"
    (is (= {:providers ["openai"]} (await-transcription))))

  (testing "the OpenAI API key transcribes with gpt-transcribe"
    (is (= {:text "Hello from the mock transcription." :provider "openai" :model "openai/gpt-transcribe"}
           (transcribe {:model "openai/gpt-4.1" :language "en"})))
    (let [{:keys [authorization content-type body]} (first (llm-mock.openai/transcription-requests))]
      (is (= (str "Bearer " (get-in fixture/default-providers ["openai" :key])) authorization)
          "the configured key, as chat requests send it")
      (is (string/starts-with? content-type "multipart/form-data; boundary="))
      (is (string/includes? body "filename=\"audio.wav\""))
      (is (string/includes? body (String. ^bytes audio "ISO-8859-1")))
      (is (re-find #"name=\"model\"[\s\S]*gpt-transcribe" body))
      (is (re-find #"name=\"language\"[\s\S]*en" body))))

  (testing "errors the user sees, as error responses, for providers that can't transcribe"
    (is (match? {:error {:type "error"
                         :message "github-copilot/gpt-4.1 can't transcribe audio: its provider, github-copilot, doesn't support it."}}
                (transcribe {:model "github-copilot/gpt-4.1"})))
    (is (match? {:error {:type "error" :message "Your anthropic login can't transcribe audio."}}
                (transcribe {:model "anthropic/claude-sonnet-4-6"})))
    (is (= 1 (count (llm-mock.openai/transcription-requests))))))

(deftest transcribe-through-a-gateway
  (eca/start-process!)
  ;; A gateway in front of Anthropic, like LiteLLM, that serves OpenAI's
  ;; transcription API too: its config opts into it with a model.
  (eca/request! (fixture/initialize-request
                 {:initializationOptions (assoc-in fixture/default-init-options [:providers "my-gateway"]
                                                   {:api "anthropic"
                                                    :url (str fixture/base-llm-mock-url "/openai")
                                                    :key "gw-key"
                                                    :fetchModels false
                                                    :models {"sonnet-5" {}}
                                                    :transcription {:model "openai/gpt-transcribe"}})
                  :capabilities {:codeAssistant {:chat {}}}}))
  (eca/notify! (fixture/initialized-notification))
  (llm-mock.openai/clean-transcription-requests!)

  (testing "the client hears the gateway transcribes, next to OpenAI with its key"
    (is (= {:providers ["my-gateway" "openai"]} (await-transcription))))

  (testing "a gateway model's recording goes to the gateway's OpenAI-compatible endpoint, with its key and model"
    (is (= {:text "Hello from the mock transcription." :provider "my-gateway" :model "my-gateway/openai/gpt-transcribe"}
           (transcribe {:model "my-gateway/sonnet-5" :language "pt"})))
    (let [{:keys [authorization body]} (first (llm-mock.openai/transcription-requests))]
      (is (= "Bearer gw-key" authorization))
      (is (re-find #"name=\"model\"[\s\S]*openai/gpt-transcribe" body))
      (is (re-find #"name=\"language\"[\s\S]*pt" body))
      (is (string/includes? body (String. ^bytes audio "ISO-8859-1"))))))
