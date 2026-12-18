(ns eca.modules.tools.custom-tools-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [eca.modules.tools.custom-tools :as m.custom-tools]
   [eca.shell :as shell]
   [eca.test-helper :as h]))

;; other tests add modules, e.g. :shell/before-exec handlers
(h/reset-components-before-test)

(deftest parallel-safe-test
  (let [tools (m.custom-tools/definitions {:customTools {"read" {:parallelSafe true} "write" {}}})]
    (is (= [true false] (mapv (comp :parallel-safe? tools) ["read" "write"])))))

(deftest definitions-test
  (testing "when a valid tool is configured"
    (let [mock-custom-tools {"file-search"
                             {:description "Finds files."
                              :command     "find {{directory}} -name {{pattern}}"
                              :schema      {:properties {"directory" {:type "string"}
                                                         "pattern"   {:type "string"}}
                                            :required    ["directory" "pattern"]}}}]
      (testing "and the command executes successfully"
        (with-redefs [shell/start-shell-process!
                      (fn [{:keys [script]}]
                        (is (= "find /tmp -name *.clj" script))
                        (delay {:out "mocked-output" :exit 0}))]
          (let [config {:customTools mock-custom-tools}
                custom-defs (m.custom-tools/definitions config)
                custom-tool-def (get custom-defs "file-search")]
            (is (some? custom-tool-def) "The custom tool should be loaded.")
            (let [result ((:handler custom-tool-def) {"directory" "/tmp" "pattern" "*.clj"} {})]
              (is (= {:contents [{:text "Stdout:\nmocked-output", :type :text}], :error false} result) "The tool should return the mocked shell output.")))))))

  (testing "when multiple tools are configured"
    (let [mock-custom-tools {"git-status"
                             {:description "Gets git status"
                              :command "git status"}
                             "echo-message"
                             {:description "Echoes a message"
                              :command "echo {{message}}"
                              :schema {:properties {"message" {:type "string"}} :required ["message"]}}}]
      (with-redefs [shell/start-shell-process!
                    (fn [{:keys [script]}]
                      (delay (condp = script
                               "git status" {:out "On branch main" :exit 0}
                               "echo Hello World" {:out "Hello World" :exit 0}
                               (do (is false "Unexpected command received by mock start-shell-process!")
                                   {:exit 1}))))]
        (let [config {:customTools mock-custom-tools}
              custom-defs (m.custom-tools/definitions config)
              git-status-handler (get-in custom-defs ["git-status" :handler])
              echo-handler (get-in custom-defs ["echo-message" :handler])]
          (is (some? git-status-handler) "Git status tool should be loaded.")
          (is (some? echo-handler) "Echo message tool should be loaded.")
          (is (= {:contents [{:text "Stdout:\nOn branch main", :type :text}], :error false} (git-status-handler {} {})))
          (is (= {:contents [{:text "Stdout:\nHello World", :type :text}], :error false} (echo-handler {"message" "Hello World"} {})))))))

  (testing "honors toolCall.shellCommand overrides from config"
    (let [mock-custom-tools {"ls" {:description "List files." :command "ls"}}
          captured (atom nil)]
      (with-redefs [shell/start-shell-process!
                    (fn [opts]
                      (reset! captured opts)
                      (delay {:out "" :exit 0}))]
        (let [custom-defs (m.custom-tools/definitions {:customTools mock-custom-tools})
              handler (get-in custom-defs ["ls" :handler])
              ctx {:config {:toolCall {:shellCommand {:path "/custom/sh" :args ["-lc"]}}}
                   :chat-id "chat-123"}]
          (handler {} ctx)
          (is (= "/custom/sh" (:shell-path @captured)))
          (is (= ["-lc"] (:shell-args @captured)))
          (is (= "ls" (:script @captured)))
          (is (= "chat-123" (:chat-id @captured)))))))

  (testing "when the custom tools config is empty or missing"
    (testing "with an empty map"
      (let [config {:customTools {}}
            custom-defs (m.custom-tools/definitions config)]
        (is (empty? custom-defs) "No custom tools should be loaded.")))
    (testing "with the key missing from the config"
      (let [config {}
            custom-defs (m.custom-tools/definitions config)]
        (is (empty? custom-defs) "No custom tools should be loaded.")))))
