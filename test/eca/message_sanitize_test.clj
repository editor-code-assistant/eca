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

(deftest invalid-tool-name?-test
  (doseq [tool-name ["eca__read_file" "mcp-server__do-it" (apply str (repeat 64 "a"))]]
    (is (not (message-sanitize/invalid-tool-name? tool-name)) tool-name))
  (doseq [tool-name [nil "" "view_image:\"/a.png\"} - not a valid tool call." "eca__read file" (apply str (repeat 65 "a"))]]
    (is (message-sanitize/invalid-tool-name? tool-name) (pr-str tool-name))))

(deftest sanitize-outbound-messages-tool-name-test
  (let [call (fn [role tool-name]
               {:role role :content {:id "t1" :full-name tool-name :arguments {"path" "/a.png"}}})
        broken "view_image:\"/a.png\"} - not a valid tool call. \"}eca__view_image__"]
    (testing "a saved call no provider takes gets a name they do, with its result"
      (is (= [(call "tool_call" "invalid_tool_call") (call "tool_call_output" "invalid_tool_call")]
             (message-sanitize/sanitize-outbound-messages
              [(call "tool_call" broken) (call "tool_call_output" broken)]))))
    (testing "names some provider may take stay, as the call may be of a real tool"
      (doseq [tool-name ["eca__read_file" "my.server__do:it" (str "server__" (apply str (repeat 80 "a")))]]
        (is (= [(call "tool_call" tool-name)]
               (message-sanitize/sanitize-outbound-messages [(call "tool_call" tool-name)])))))
    (testing "other messages stay"
      (is (= [{:role "user" :content "hi"}]
             (message-sanitize/sanitize-outbound-messages [{:role "user" :content "hi" :created-at 1}]))))))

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
