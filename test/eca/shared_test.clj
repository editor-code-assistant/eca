(ns eca.shared-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [are deftest is testing]]
   [eca.shared :as shared]
   [eca.test-helper :as h]
   [matcher-combinators.matchers :as m]
   [matcher-combinators.test :refer [match?]]))

(deftest usage-sumary-test
  (let [db {:chats {"c1" {:usage {:last-input-tokens 10 :last-output-tokens 5
                                  :total-input-tokens 100 :total-output-tokens 50}}}
            :models {"anthropic/claude" {:input-token-cost 0.01 :output-token-cost 0.02
                                         :limit {:context 1000 :output 100}}}
            :provider-quotas {"anthropic" {:updated-at 1 :windows [{:id "5h" :label "5h" :used-percent 42.0}]}}}]
    (testing "API billing shows costs"
      (is (match? {:session-tokens 15 :last-message-cost "0.20" :session-cost "2.00"
                   :quota m/absent :message-output-tps m/absent}
                  (shared/usage-sumary "c1" "anthropic/claude" db))))
    (testing "includes the last response TPS when known"
      (is (match? {:message-output-tps 42}
                  (shared/usage-sumary "c1" "anthropic/claude"
                                       (assoc-in db [:chats "c1" :usage :last-output-tps] 42)))))
    (testing "subscription logins show the provider quota instead of costs"
      (is (match? {:session-tokens 15
                   :limit {:context 1000}
                   :quota {:windows [{:id "5h" :used-percent 42.0}]}
                   :last-message-cost m/absent
                   :session-cost m/absent}
                  (shared/usage-sumary "c1" "anthropic/claude" db {:subscription? true}))))))

(deftest uri->filename-test
  (testing "should decode special characters in file URI"
    (is (= (h/file-path "/path+/encoded characters!")
           (shared/uri->filename (h/file-uri "file:///path%2B/encoded%20characters%21")))))
  (testing "Windows URIs"
    (is (= (when h/windows? "C:\\c.clj")
           (when h/windows? (shared/uri->filename "file:/c:/c.clj"))))
    (is (= (when h/windows? "C:\\Users\\FirstName LastName\\c.clj")
           (when h/windows? (shared/uri->filename "file:/c:/Users/FirstName%20LastName/c.clj"))))
    (is (= (when h/windows? "C:\\c.clj")
           (when h/windows? (shared/uri->filename "file:///c:/c.clj")))))
  (testing "Spaces"
    (is (= (h/file-path "/Users/foo/Library/Some Document/comappleCloudDocs")
           (shared/uri->filename (h/file-uri "file:///Users/foo/Library/Some Document/comappleCloudDocs")))))
  (testing "Raw square brackets"
    (is (= (h/file-path "/path/[workspace")
           (shared/uri->filename (h/file-uri "file:///path/[workspace"))))
    (is (= (h/file-path "/path/workspace]")
           (shared/uri->filename (h/file-uri "file:///path/workspace]")))))
  (testing "Raw non-ASCII"
    (is (= (h/file-path "/home/user/Projets/thèse")
           (shared/uri->filename (h/file-uri "file:///home/user/Projets/thèse"))))
    (is (= (h/file-path "/home/user/Projets/thèse")
           (shared/uri->filename (h/file-uri "file:///home/user/Projets/th%C3%A8se"))))
    (is (= (h/file-path "/path/📁 docs")
           (shared/uri->filename (h/file-uri "file:///path/📁 docs")))))
  (testing "Raw reserved chars"
    (is (= (h/file-path "/path/100%/c#")
           (shared/uri->filename (h/file-uri "file:///path/100%/c#"))))))

(deftest assoc-some-test
  (testing "single association"
    (is (= {:a 1} (shared/assoc-some {} :a 1)))
    (is (= {} (shared/assoc-some {} :a nil))))
  (testing "multiple associations"
    (is (= {:a 1 :b 2}
           (shared/assoc-some {} :a 1 :b 2)))
    (is (= {:a 1}
           (shared/assoc-some {} :a 1 :b nil)))
    (is (= {}
           (shared/assoc-some {} :a nil :b nil))))
  (testing "throws on uneven kvs"
    (is (thrown? IllegalArgumentException
                 (shared/assoc-some {} :a 1 :b)))))

(deftest normalize-path-symlink-test
  (if h/windows?
    (is true "Symlinks are not tested on Windows")
    (let [tmp-dir (fs/create-temp-dir {:prefix "eca-path-test-"})
          real-root (fs/path tmp-dir "real")
          symlink-root (fs/path tmp-dir "link")
          missing-file (fs/path symlink-root "src" "foo.clj")]
      (try
        (fs/create-dirs real-root)
        (java.nio.file.Files/createSymbolicLink (.toPath (fs/file symlink-root))
                                                (.toPath (fs/file real-root))
                                                (make-array java.nio.file.attribute.FileAttribute 0))
        (let [expected (str (fs/path (shared/normalize-path real-root) "src" "foo.clj"))]
          (is (= expected (shared/normalize-path missing-file))))
        (is (true? (shared/path-inside-root? missing-file symlink-root)))
        (fs/create-dirs (fs/parent missing-file))
        (spit (str missing-file) "")
        (let [expected (str (fs/path (shared/normalize-path real-root) "src" "foo.clj"))]
          (is (= expected (shared/normalize-path missing-file))))
        (is (true? (shared/path-inside-root? missing-file symlink-root)))
        (finally
          (fs/delete-tree tmp-dir))))))

(deftest normalize-path-missing-parent-segments-test
  (let [root (h/file-path "/tmp/root")
        escaped (h/file-path "/tmp/root/../outside")]
    (is (= (shared/normalize-path (h/file-path "/tmp/outside"))
           (shared/normalize-path escaped)))
    (is (false? (shared/path-inside-root? escaped root)))))

(deftest safe-selmer-render-fallback-test
  (testing "defaults to raw template fallback for non-rule call sites"
    (is (= "{% if broken %}"
           (shared/safe-selmer-render "{% if broken %}" {} "label"))))

  (testing "supports explicit nil fallback for rule-like callers"
    (is (nil? (shared/safe-selmer-render "{% if broken %}" {} "label" nil)))))

(deftest parse-md-invalid-frontmatter-test
  (testing "throws on unclosed frontmatter"
    (let [result (try
                   (shared/parse-md "---\nagent: code\npaths: src/**/*.clj")
                   :no-error
                   (catch clojure.lang.ExceptionInfo e
                     (ex-message e)))]
      (is (= "Unclosed YAML frontmatter" result))))

  (testing "throws when frontmatter is not a mapping"
    (let [result (try
                   (shared/parse-md "---\n- one\n- two\n---\nBody")
                   :no-error
                   (catch clojure.lang.ExceptionInfo e
                     (ex-message e)))]
      (is (= "YAML frontmatter must be a mapping" result)))))

(deftest named-arg-names-test
  (testing "returns ordered distinct names"
    (is (= ["city" "units"]
           (shared/named-arg-names "Weather for {{city}} in {{units}}, again {{city}}"))))
  (testing "ignores surrounding spaces and selmer filters"
    (is (= ["city"]
           (shared/named-arg-names "{{ city | upper }}"))))
  (testing "empty when no named placeholders"
    (is (= [] (shared/named-arg-names "no names here")))
    (is (= [] (shared/named-arg-names nil)))
    (is (= [] (shared/named-arg-names "")))))

(deftest extract-args-from-content-named-test
  (testing "detects named placeholders as required args"
    (is (= [{:name "city" :required true}
            {:name "units" :required true}]
           (shared/extract-args-from-content "Report {{city}} in {{units}}"))))
  (testing "named placeholders are distinct and keep first-seen order"
    (is (= [{:name "city" :required true}]
           (shared/extract-args-from-content "{{city}} and {{city}}"))))
  (testing "throws when mixing positional and named placeholders"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Cannot mix"
                          (shared/extract-args-from-content "Use $1 and {{city}}")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"Cannot mix"
                          (shared/extract-args-from-content "Use $ARGS and {{city}}"))))
  (testing "positional and no-arg behavior unchanged"
    (is (= [{:name "arg1" :required true}]
           (shared/extract-args-from-content "Hello $ARG1")))
    (is (= [] (shared/extract-args-from-content "no placeholders")))))

(deftest tokens->cost-test
  (let [model-capabilities {:input-token-cost 0.01
                            :output-token-cost 0.02
                            :input-cache-creation-token-cost 0.005
                            :input-cache-read-token-cost 0.001}]
    (testing "basic input/output cost"
      (is (= "0.70" (shared/tokens->cost 30 nil nil 20 model-capabilities))))
    (testing "with cache creation tokens"
      (is (= "0.75" (shared/tokens->cost 30 10 nil 20 model-capabilities))))
    (testing "with cache read tokens"
      (is (= "0.73" (shared/tokens->cost 30 nil 30 20 model-capabilities))))
    (testing "with both cache creation and read tokens"
      (is (= "0.78" (shared/tokens->cost 30 10 30 20 model-capabilities))))
    (testing "costs below one cent keep 2 significant digits instead of showing 0.00"
      (let [cheap {:input-token-cost 0.000001 :output-token-cost 0.000002}]
        (are [expected input-tokens output-tokens]
             (= expected (shared/tokens->cost input-tokens nil nil output-tokens cheap))
          "0.0012" 1000 100
          "0.00002" 10 5
          "0.005" 5000 0
          "0.01" 9990 0
          "0.02" 20000 0
          "1.23" 1234567 0
          "0.00" 0 0)))
    (testing "returns nil when model is missing from db"
      (is (nil? (shared/tokens->cost 30 nil nil 20 {}))))
    (testing "returns nil when mandatory costs are missing"
      (is (nil? (shared/tokens->cost 30 nil nil 20 {:input-token-cost 0.01}))))))

(deftest tokens-per-second-test
  (is (= 50 (shared/tokens-per-second 100 2000)))
  (is (= 3 (shared/tokens-per-second 10 3000)))
  (is (= 3 (shared/tokens-per-second 10 4000)) "rounds 2.5 up")
  (is (nil? (shared/tokens-per-second 0 1000)))
  (is (nil? (shared/tokens-per-second 10 0)))
  (is (nil? (shared/tokens-per-second nil 1000))))

(deftest usage-msg->usage-test
  (let [db* (atom {:chats {"c1" {:usage {}}}})
        chat-ctx {:chat-id "c1" :db* db*}]
    (shared/usage-msg->usage {:input-tokens 10 :output-tokens 20 :message-output-tps 42}
                             "anthropic/claude"
                             chat-ctx)
    (is (= 42 (get-in @db* [:chats "c1" :usage :last-output-tps])))
    (shared/usage-msg->usage {:input-tokens 10 :output-tokens 20}
                             "anthropic/claude"
                             chat-ctx)
    (is (nil? (get-in @db* [:chats "c1" :usage :last-output-tps])))))

(deftest cache-usage-after-model-switch-test
  (let [db* (atom {})
        ctx {:chat-id "c1" :db* db*}
        report (fn [model cache]
                 (:session-tokens (shared/usage-msg->usage (merge {:input-tokens 200 :output-tokens 20} cache)
                                                           model ctx)))]
    (testing "cache totals stay absent until reported"
      (is (= 220 (report "ollama/local" {})))
      (is (empty? (select-keys (get-in @db* [:chats "c1" :usage])
                               [:total-input-cache-read-tokens :total-input-cache-creation-tokens]))))
    (is (= 8320 (report "anthropic/claude" {:input-cache-read-tokens 8000 :input-cache-creation-tokens 100})))
    (testing "a provider reporting only reads does not inherit the previous write"
      (is (= 260 (report "openai/gpt" {:input-cache-read-tokens 40}))))
    (testing "a provider reporting neither counter gets just its own input and output"
      (is (= 220 (report "ollama/local" {}))))
    (testing "switching models keeps the cumulative cache usage"
      (is (match? {:total-input-cache-read-tokens 8040 :total-input-cache-creation-tokens 100}
                  (get-in @db* [:chats "c1" :usage]))))))

(deftest add-turn-usage-test
  (testing "the first request reporting usage adds to the turn, cache reads and writes counting as input"
    (is (= {:started-at 1000 :model "openai/gpt-5.2" :input-tokens 35 :output-tokens 20 :cost 0.5}
           (shared/add-turn-usage {:started-at 1000 :model "openai/gpt-5.2"}
                                  {:input-tokens 10 :input-cache-creation-tokens 5
                                   :input-cache-read-tokens 20 :output-tokens 20}
                                  0.5)))
    (is (= {:input-tokens 10 :output-tokens 20 :cost 0.5}
           (shared/add-turn-usage nil {:input-tokens 10 :output-tokens 20} 0.5))))
  (testing "the next requests add up"
    (is (= {:input-tokens 45 :output-tokens 25 :cost 0.75}
           (shared/add-turn-usage {:input-tokens 35 :output-tokens 20 :cost 0.5}
                                  {:input-tokens 10 :output-tokens 5}
                                  0.25))))
  (testing "a request of unknown cost makes the cost of the turn unknown, for good"
    (let [unpriced (shared/add-turn-usage {:input-tokens 35 :output-tokens 20 :cost 0.5}
                                          {:input-tokens 10 :output-tokens 5}
                                          nil)]
      (is (= {:input-tokens 45 :output-tokens 25 :unpriced? true} unpriced))
      (is (= {:input-tokens 46 :output-tokens 26 :unpriced? true}
             (shared/add-turn-usage unpriced {:input-tokens 1 :output-tokens 1} 0.25)))))
  (testing "a response whose speed was measured adds its output tokens and time to those of the turn's speed"
    (let [measured (shared/add-turn-usage {:input-tokens 35 :output-tokens 20}
                                          {:input-tokens 10 :output-tokens 900
                                           :message-output-tps 90 :message-output-time-ms 10000}
                                          0)]
      (is (= {:input-tokens 45 :output-tokens 920 :cost 0
              :measured-output-tokens 900 :measured-output-ms 10000}
             measured))
      (is (match? {:output-tokens 950 :measured-output-tokens 930 :measured-output-ms 11000}
                  (shared/add-turn-usage measured
                                         {:input-tokens 1 :output-tokens 30 :message-output-time-ms 1000}
                                         0)))
      (is (match? {:output-tokens 925 :measured-output-tokens 900 :measured-output-ms 10000}
                  (shared/add-turn-usage measured {:input-tokens 1 :output-tokens 5} 0))
          "an unmeasured one, e.g. non-streamed, counts for its tokens only"))))

(deftest turn-usage->record-test
  (testing "the turn's model, how long it took, its tokens and its cost, formatted like the usage content's"
    (is (= {:model "openai/gpt-5.2" :total-time-ms 2500 :input-tokens 45 :output-tokens 25 :cost "0.75"}
           (shared/turn-usage->record {:started-at 1000 :model "openai/gpt-5.2"
                                       :input-tokens 45 :output-tokens 25 :cost 0.75}
                                      3500)))
    (is (= "0.0012" (:cost (shared/turn-usage->record {:input-tokens 45 :output-tokens 25 :cost 0.00123} 0)))))
  (testing "no cost when unknown, nor time without the turn's start, nor speed without a measured response"
    (is (= {:model "openai/gpt-5.2" :input-tokens 45 :output-tokens 25}
           (shared/turn-usage->record {:model "openai/gpt-5.2" :input-tokens 45 :output-tokens 25 :unpriced? true}
                                      3500))))
  (testing "the speed is of the measured responses, each weighing as long as it took"
    ;; a tool call of 30 tokens in 1s (30 tok/s), an answer of 900 tokens in
    ;; 10s (90 tok/s) and a burst of 40 tokens in 0.2s (200 tok/s): 970 tokens
    ;; in 11.2s, where the average of their speeds would tell 107
    (is (= 87 (:output-tps (shared/turn-usage->record {:input-tokens 45 :output-tokens 1000
                                                       :measured-output-tokens 970 :measured-output-ms 11200}
                                                      0))))
    (is (= {:model "openai/gpt-5.2" :total-time-ms 15000 :input-tokens 45 :output-tokens 1000 :output-tps 87}
           (shared/turn-usage->record {:started-at 0 :model "openai/gpt-5.2" :input-tokens 45 :output-tokens 1000
                                       :measured-output-tokens 970 :measured-output-ms 11200 :unpriced? true}
                                      15000))))
  (testing "nothing when no request of the turn reported usage"
    (is (nil? (shared/turn-usage->record {:started-at 1000 :model "openai/gpt-5.2"} 3500)))
    (is (nil? (shared/turn-usage->record nil 3500)))))

(deftest deep-merge-test
  (testing "second map as nil returns first map"
    (is (match?
         {:a 1}
         (shared/deep-merge {:a 1}
                            nil))))
  (testing "basic merge"
    (is (match?
         {:a 1
          :b 4
          :c 3
          :d 1}
         (shared/deep-merge {:a 1}
                            {:b 2}
                            {:c 3}
                            {:b 4 :d 1}))))
  (testing "deep merging"
    (is (match?
         {:a 1
          :b {:c {:d 3
                  :e 4}}}
         (shared/deep-merge {:a 1
                             :b {:c {:d 3}}}
                            {:b {:c {:e 4}}}))))
  (testing "deep merging maps with other keys"
    (is (match?
         {:a 1
          :b {:c {:e 3
                  :f 4}
              :d 2}}
         (shared/deep-merge {:a 1
                             :b {:c {:e 3}
                                 :d 2}}
                            {:b {:c {:f 4}}}))))
  (testing "overrides when leaf values are not maps"
    (is (= {:a 2}
           (shared/deep-merge {:a {:b 1}}
                              {:a 2})))
    (is (= {:a {:b 1}}
           (shared/deep-merge {:a 2}
                              {:a {:b 1}}))))
  (testing "Dissoc nil values"
    (is (match?
         {:a 1
          :b {:c {:e 3
                  :f 4}}}
         (shared/deep-merge {:a 1
                             :b {:c {:e 3}
                                 :d 2}}
                            {:b {:c {:f 4}
                                 :d nil}})))))

(deftest future*-test
  (testing "on test env we run on same thread"
    (is (= 1
           (shared/future* {:env "test"}
             1))))
  (testing "on prod env we run a normal future"
    (is (= 1
           @(shared/future* {:env "prod"}
              1)))))

(deftest map->camel-cased-map-test
  (testing "keyword keys are camel-cased at every level"
    (is (= {:pureConfig true :toolCall {:readFile {:maxLines 1}}}
           (shared/map->camel-cased-map {:pure-config true :tool-call {:read-file {:max-lines 1}}}))))
  (testing "qualified keywords, like module ids, and strings stay"
    (is (= {:modules {:acme/hello-world {:enabled true}} "some-key" 1}
           (shared/map->camel-cased-map {:modules {:acme/hello-world {:enabled true}} "some-key" 1})))))

(deftest obfuscate-test
  (testing "nil and empty inputs"
    (is (nil? (shared/obfuscate nil)))
    (is (= "" (shared/obfuscate ""))))

  (testing "length <= 4 is fully obfuscated"
    (is (= "*" (shared/obfuscate "a")))
    (is (= "**" (shared/obfuscate "ab")))
    (is (= "****" (shared/obfuscate "abcd"))))

  (testing "default preserve-num=3 with various lengths"
      ;; length 5: middle forced to at least 5 stars, preserve shrinks to floor(len/2)
    (is (= "ab*****de" (shared/obfuscate "abcde")))
      ;; length 6: prefix 3, 5 stars, suffix 3 => 11 chars
    (is (= "abc*****def" (shared/obfuscate "abcdef")))
      ;; length 7: prefix 3, 5 stars, suffix 3 => 11 chars
    (is (= "abc*****efg" (shared/obfuscate "abcdefg")))
      ;; length 10: prefix 3, 5 stars, suffix 3 => 11 chars
    (is (= "abc*****hij" (shared/obfuscate "abcdefghij"))))

  (testing "respect (bounded) preserve-num"
      ;; preserve-num smaller than half the length
    (is (= "a*****f" (shared/obfuscate "abcdef" :preserve-num 1)))
      ;; preserve-num larger than half the length is capped
    (is (= "abc*****def" (shared/obfuscate "abcdef" :preserve-num 10))))

  (testing "caps stars at 10 for long strings"
    (let [long-str (apply str (repeat 100 "x"))]
      (is (= "xxx**********xxx" (shared/obfuscate long-str))))
    (let [jwt-like (str "eyJ" (apply str (repeat 500 "a")) "cw")]
      (is (= "eyJ**********acw" (shared/obfuscate jwt-like)))
      (is (= 16 (count (shared/obfuscate jwt-like)))))))

(deftest normalize-model-name-test
  (testing "normalizes to lowercase kebab-case"
    (is (= "gemini-2.5-pro" (shared/normalize-model-name "Gemini-2.5-Pro"))))
  (testing "collapses extra spaces and trims"
    (is (= "gpt-5.2" (shared/normalize-model-name "GPT-5.2"))))
  (testing "keeps slash segments for keyword namespaced values"
    (is (= "aa/bb" (shared/normalize-model-name :aa/bb))))
  (testing "returns nil for nil input"
    (is (nil? (shared/normalize-model-name nil))))
  (testing "returns nil for non-string non-keyword input"
    (is (nil? (shared/normalize-model-name 42)))))

(deftest normalize-code-result-test
  (testing "triple backticks with language label"
    (is (= "(+ 1 2)\n(foo)"
           (shared/normalize-code-result "```clojure\n(+ 1 2)\n(foo)\n```"))))

  (testing "triple backticks without language label"
    (is (= "(+ 1 2)\n(foo)"
           (shared/normalize-code-result "```\n(+ 1 2)\n(foo)\n```"))))

  (testing "single backticks wrapping the whole content (even multiline)"
    (is (= "(+ 1 2)\n(foo)"
           (shared/normalize-code-result "`(+ 1 2)\n(foo)`"))))

  (testing "no fences: return as-is"
    (is (= "(inc x)"
           (shared/normalize-code-result "(inc x)"))))

  (testing "preserve leading spaces when no fences"
    (is (= "    (println \"indented\")"
           (shared/normalize-code-result "    (println \"indented\")")))))

(deftest normalize-api-url-test
  (testing "trims and removes trailing slash"
    (is (= "https://api.example.com/v1"
           (shared/normalize-api-url "  https://api.example.com/v1/  "))))
  (testing "returns nil when nil"
    (is (nil? (shared/normalize-api-url nil)))))

(deftest join-api-url-test
  (testing "joins base and path with single slash"
    (is (= "https://api.example.com/chat/completions"
           (shared/join-api-url "https://api.example.com/" "/chat/completions"))))
  (testing "works when path is missing leading slash"
    (is (= "https://api.example.com/chat/completions"
           (shared/join-api-url "https://api.example.com" "chat/completions"))))
  (testing "returns normalized base when extra-path is nil or blank"
    (is (= "https://api.example.com"
           (shared/join-api-url "https://api.example.com/" nil)))
    (is (= "https://api.example.com"
           (shared/join-api-url "https://api.example.com/" "   "))))
  (testing "returns nil when base is blank"
    (is (nil? (shared/join-api-url "   " "/chat/completions")))))

(deftest messages-after-last-compact-marker-test
  (testing "returns all messages when no compact_marker exists"
    (let [messages [{:role "user" :content [{:type :text :text "hello"}]}
                    {:role "assistant" :content [{:type :text :text "hi"}]}]]
      (is (= messages (shared/messages-after-last-compact-marker messages)))))

  (testing "returns messages after the last compact_marker"
    (let [messages [{:role "user" :content [{:type :text :text "old msg"}]}
                    {:role "compact_marker" :content {:auto? false}}
                    {:role "user" :content [{:type :text :text "summary"}]}
                    {:role "assistant" :content [{:type :text :text "response"}]}]]
      (is (= [{:role "user" :content [{:type :text :text "summary"}]}
              {:role "assistant" :content [{:type :text :text "response"}]}]
             (shared/messages-after-last-compact-marker messages)))))

  (testing "handles multiple compact_markers, returns after last one"
    (let [messages [{:role "user" :content [{:type :text :text "old"}]}
                    {:role "compact_marker" :content {:auto? false}}
                    {:role "user" :content [{:type :text :text "summary 1"}]}
                    {:role "compact_marker" :content {:auto? true}}
                    {:role "user" :content [{:type :text :text "summary 2"}]}
                    {:role "assistant" :content [{:type :text :text "latest"}]}]]
      (is (= [{:role "user" :content [{:type :text :text "summary 2"}]}
              {:role "assistant" :content [{:type :text :text "latest"}]}]
             (shared/messages-after-last-compact-marker messages)))))

  (testing "returns empty when compact_marker is last message"
    (let [messages [{:role "user" :content [{:type :text :text "old"}]}
                    {:role "compact_marker" :content {:auto? false}}]]
      (is (= [] (shared/messages-after-last-compact-marker messages)))))

  (testing "handles empty messages"
    (is (= [] (shared/messages-after-last-compact-marker [])))))

(deftest not-blank-test
  ;; blank/non-string values are absent; real strings pass through
  (are [in expected] (= expected (shared/not-blank in))
    "" nil
    "   " nil
    nil nil
    42 nil
    "hello" "hello"))

(deftest estimate-tokens-test
  (are [in expected] (= expected (shared/estimate-tokens in))
    nil 0
    "" 0
    "abcd" 1
    "abcdefgh" 2))

(deftest context-breakdown-active-history-test
  (let [current {:role "user" :content "Continue after compaction"}
        history [{:role "user" :content "Old request"}
                 {:role "compact_marker"}
                 {:role "tool_call_output" :content {:output "Old tool result"}}
                 {:role "compact_marker"}
                 current]
        expected (shared/estimate-tokens (pr-str (:content current)))]
    (is (match? {:used-tokens expected :categories [{:name "Conversation" :tokens expected}]}
                (shared/context-breakdown {:messages history})))))

(deftest context-breakdown-image-test
  (let [image {:type :image :media-type "image/png"}
        large (assoc image :base64 (apply str (repeat 1024 "YWJj")))
        breakdown (fn [attachment result total]
                    (shared/context-breakdown
                     {:messages [{:role "user" :content [{:type :text :text "Inspect this"} attachment]}
                                 {:role "tool_call_output" :content {:output {:contents [{:type :text :text "Result"} result]}}}]
                      :session-tokens total}))]
    (testing "image bytes do not inflate text estimates or distort the provider's total across categories"
      (doseq [total [nil 800]]
        (let [expected (breakdown image image total)]
          (is (= #{"Conversation" "Tool calls"} (set (map :name (:categories expected)))))
          (is (= expected (breakdown large image total)))
          (is (= expected (breakdown image large total))))))))

(deftest context-breakdown-test
  (testing "categories present and free = limit - used (estimate-based)"
    (let [{:keys [categories used-tokens free-tokens context-limit free-color free-emoji]}
          (shared/context-breakdown
           {:system-prompt (apply str (repeat 400 "x"))
            :tools [{:name "do-thing"
                     :description (apply str (repeat 200 "y"))
                     :parameters {:type "object"}
                     :summary-fn (constantly "noop")}]
            :messages [{:role "user" :content [{:type :text :text "hello"}]}
                       {:role "tool_call_output" :content {:foo "bar"}}]
            :context-limit 1000})]
      (is (= 1000 context-limit))
      (is (= #{"System prompt" "Tool definitions" "Tool calls" "Conversation"}
             (set (map :name categories))))
      (is (= (reduce + 0 (map :tokens categories)) used-tokens))
      (is (= (- 1000 used-tokens) free-tokens))
      ;; every category carries a canonical color + emoji, plus free swatches
      (is (every? (comp string? :color) categories))
      (is (every? (comp string? :emoji) categories))
      (is (= "#5c6370" free-color))
      (is (= "⬜" free-emoji))))
  (testing "splits system prompt and messages into fine-grained categories"
    (let [system-prompt (str "base agent prompt line\n"
                             "## Rules\n<rules description=\"r\">\n<rule name=\"a\">some rule body</rule>\n</rules>\n"
                             "## Skills\n<skills description=\"s\">\n<skill name=\"b\" description=\"some skill\"/>\n</skills>\n"
                             "## Context\n<contexts description=\"c\">\n"
                             "<agents-file description=\"d\" path=\"/AGENTS.md\">\nAGENTS.md memory content here\n</agents-file>\n"
                             "</contexts>")
          {:keys [categories]}
          (shared/context-breakdown
           {:system-prompt system-prompt
            :tools [{:name "t" :description "dddddddddddddddddddd" :parameters {}}]
            :messages [{:role "user" :content "hello there friend"}
                       {:role "reason" :content "thinking deeply about the task"}
                       {:role "tool_call" :content {:name "x" :arguments "yyyy"}}
                       {:role "tool_call_output" :content {:output "zzzzzzzz"}}]})
          names (set (map :name categories))]
      (is (contains? names "System prompt"))
      (is (contains? names "Rules"))
      (is (contains? names "Skills"))
      (is (contains? names "AGENTS.md"))
      (is (contains? names "Tool definitions"))
      (is (contains? names "Tool calls"))
      (is (contains? names "Conversation"))
      ;; reasoning folds into Conversation; tool results into Tool calls
      (is (not (contains? names "Reasoning")))
      (is (not (contains? names "Tool results")))))
  (testing "@ contexts and the sections after the skills count as System prompt, not Skills (#689)"
    (let [skills-block "<skills description=\"s\">\n<skill name=\"b\" description=\"some skill\"/>\n</skills>\n"
          agents-block "<agents-file description=\"d\" path=\"/AGENTS.md\">\nmemory\n</agents-file>\n"
          system-prompt (str "base agent prompt line\n"
                             "## Skills\n\n" skills-block "\n"
                             "## Environment Context\n\nOS: Linux\n\n"
                             "## Context\n\n<contexts description=\"c\">\n"
                             "<file path=\"/big.txt\">" (apply str (repeat 4000 "x")) "</file>\n\n"
                             agents-block "</contexts>\n\n"
                             "## MCP Server Instructions\n\nUse the server.")
          tokens (->> (shared/context-breakdown {:system-prompt system-prompt})
                      :categories
                      (into {} (map (juxt :name :tokens))))]
      (is (= {"System prompt" (quot (- (count system-prompt) (count skills-block) (count agents-block)) 4)
              "Skills" (quot (count skills-block) 4)
              "AGENTS.md" (quot (count agents-block) 4)}
             tokens))))
  (testing "tags without attributes or without a closing line stay in System prompt"
    (let [{:keys [categories]} (shared/context-breakdown
                                {:system-prompt (str "<rules>Be concise.</rules>\n"
                                                     "<skills>\n<skill name=\"b\"/>\n</skills>\n"
                                                     "<skills description=\"never closed\">\n"
                                                     (apply str (repeat 400 "x")))})]
      (is (= ["System prompt"] (mapv :name categories)))))
  (testing "inline elements don't open blocks and tags nested in a block are its content"
    (let [agents-block (str "<agents-file description=\"d\" path=\"/AGENTS.md\">\n"
                            "<rules description=\"an example\">\n"
                            "</rules>\n"
                            "</agents-file>\n")
          system-prompt (str (apply str (repeat 1000 "<skills level=\"3\">Java</skills>\n"))
                             agents-block)
          tokens (->> (shared/context-breakdown {:system-prompt system-prompt})
                      :categories
                      (into {} (map (juxt :name :tokens))))]
      (is (= {"System prompt" (quot (- (count system-prompt) (count agents-block)) 4)
              "AGENTS.md" (quot (count agents-block) 4)}
             tokens))))
  (testing "provider session-tokens is authoritative and scales the breakdown"
    (let [{:keys [used-tokens free-tokens]}
          (shared/context-breakdown
           {:system-prompt (apply str (repeat 400 "x"))
            :context-limit 1000
            :session-tokens 500})]
      (is (= 500 used-tokens))
      (is (= 500 free-tokens))))
  (testing "omits free-tokens and context-limit when window is unknown"
    (let [{:keys [free-tokens context-limit]}
          (shared/context-breakdown {:system-prompt "abcd"})]
      (is (nil? free-tokens))
      (is (nil? context-limit))))
  (testing "drops empty categories"
    (let [{:keys [categories]} (shared/context-breakdown {:system-prompt "abcd"})]
      (is (= ["System prompt"] (mapv :name categories)))))
  (testing "excludes private module context :data while still counting visible module text"
    (let [visible-block {:type :text :text "<additionalContext>\n<memory-index>hello</memory-index>\n</additionalContext>"}
          big-notes (into {} (map (fn [i] [(str "/home/user/memory/note-" i ".md")
                                           {:hash (apply str (repeat 64 "a")) :name (str "Note " i) :label "global"}]))
                          (range 50))
          plain (shared/context-breakdown
                 {:messages [{:role "user" :content [{:type :text :text "hi"} visible-block]}]})
          with-bookkeeping (shared/context-breakdown
                            {:messages [{:role "user" :content [{:type :text :text "hi"}
                                                                (assoc visible-block :module :eca/memory :data {:notes big-notes})]}]})
          without-visible (shared/context-breakdown
                           {:messages [{:role "user" :content [{:type :text :text "hi"}]}]})]
      (is (= plain with-bookkeeping)
          "private :module/:data does not inflate estimates")
      (is (> (:used-tokens plain) (:used-tokens without-visible))
          "visible module text still counts toward Conversation"))))
