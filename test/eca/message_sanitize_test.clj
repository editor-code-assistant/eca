(ns eca.message-sanitize-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [eca.message-sanitize :as message-sanitize]))

(def ^:private module-context
  {:type :text :text "<additionalContext>\nNotes.\n</additionalContext>" :module :acme/notes :data {:v 1}})

(def ^:private hook-context
  {:type :text :text "<additionalContext>\nA hook's.\n</additionalContext>"})

(defn- tool-output [& contents]
  {:role "tool_call_output" :content {:id "t1" :output {:error false :contents (vec contents)}}})

(deftest strip-internal-message-fields-test
  (testing "a module's context keeps its text for the model, without :module and :data"
    (is (= {:role "user" :content [{:type :text :text "hi"} (dissoc module-context :module :data) hook-context]}
           (message-sanitize/strip-internal-message-fields
            {:role "user" :content [{:type :text :text "hi"} module-context hook-context]
             :created-at 1 :content-id "c1"}))))
  (testing "also in a tool call's output"
    (is (= (tool-output {:type :text :text "ok"} (dissoc module-context :module :data))
           (message-sanitize/strip-internal-message-fields (tool-output {:type :text :text "ok"} module-context)))))
  (testing "a string content stays as it is"
    (is (= {:role "user" :content "hi"}
           (message-sanitize/strip-internal-message-fields {:role "user" :content "hi" :created-at 1}))))
  (testing "the record of the turn a message ends stays out of what providers get"
    (is (= {:role "assistant" :content [{:type :text :text "Done"}]}
           (message-sanitize/strip-internal-message-fields
            {:role "assistant" :content [{:type :text :text "Done"}] :created-at 1
             :turn-usage {:model "openai/gpt-5.2" :total-time-ms 900 :input-tokens 10 :output-tokens 5}})))))

(deftest without-image-payloads-test
  (testing "text estimates keep image metadata and unrelated data"
    (doseq [type [:image "image"]]
      (let [image {:type type :path "screenshot.png"}]
        (is (= (tool-output module-context image)
               (message-sanitize/without-image-payloads
                (tool-output module-context (assoc image :base64 "YWJj" :data "YWJj")))))))))

(deftest without-module-contexts-test
  (testing "the contexts modules added go, a hook's stays"
    (is (= {:role "user" :content [{:type :text :text "hi"} hook-context]}
           (message-sanitize/without-module-contexts
            {:role "user" :content [{:type :text :text "hi"} module-context hook-context]}))))
  (testing "also in a tool call's output"
    (is (= (tool-output {:type :text :text "ok"})
           (message-sanitize/without-module-contexts (tool-output {:type :text :text "ok"} module-context)))))
  (testing "a string content stays as it is"
    (is (= {:role "user" :content "hi"} (message-sanitize/without-module-contexts {:role "user" :content "hi"})))))

(deftest drop-dangling-tool-calls-test
  (let [user-msg {:role "user" :content [{:type :text :text "hey"}]}
        tool-call {:role "tool_call" :content {:id "t1"}}
        tool-output {:role "tool_call_output" :content {:id "t1"}}
        dangling-tool-call {:role "tool_call" :content {:id "t2"}}
        server-use {:role "server_tool_use" :content {:id "s1"}}
        server-result {:role "server_tool_result" :content {:tool-use-id "s1"}}
        dangling-server-use {:role "server_tool_use" :content {:id "s2"}}]
    (testing "keeps paired tool calls and other messages"
      (is (= [user-msg tool-call tool-output server-use server-result]
             (message-sanitize/drop-dangling-tool-calls
              [user-msg tool-call tool-output server-use server-result]))))
    (testing "drops unpaired tool calls"
      (is (= [user-msg tool-call tool-output]
             (message-sanitize/drop-dangling-tool-calls
              [user-msg tool-call tool-output dangling-tool-call dangling-server-use]))))))
