(ns eca.modules.remote.messenger-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [eca.messenger :as messenger]
   [eca.modules.remote.messenger :as m.remote.messenger]
   [eca.modules.remote.push-store :as m.remote.push-store]
   [eca.modules.remote.sse :as m.remote.sse]
   [eca.test-helper :as h]))

(h/reset-components-before-test)

(deftest broadcast-messenger-delegates-and-broadcasts-test
  (let [inner (h/messenger)
        sse-connections* (m.remote.sse/create-connections)
        broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)
        os (java.io.ByteArrayOutputStream.)
        _client (m.remote.sse/add-client! sse-connections* os)]

    (testing "chat-content-received delegates to inner and broadcasts camelCase"
      (let [data {:chat-id "c1" :role :assistant :content {:type :text :text "hi"}}]
        (messenger/chat-content-received broadcast-messenger data)
        (Thread/sleep 100)
        (is (seq (:chat-content-received (h/messages))))
        (let [output (.toString os "UTF-8")]
          (is (.contains output "chat:content-received"))
          (is (.contains output "\"chatId\"") "SSE broadcast should use camelCase keys")
          (is (not (.contains output "\"chat-id\"")) "SSE broadcast should not use kebab-case keys"))))

    (testing "chat-status-changed delegates and broadcasts camelCase"
      (let [params {:chat-id "c1" :status :running}]
        (messenger/chat-status-changed broadcast-messenger params)
        (Thread/sleep 100)
        (is (seq (:chat-status-changed (h/messages))))
        (let [output (.toString os "UTF-8")]
          (is (.contains output "chat:status-changed"))
          (is (.contains output "\"chatId\"")))))

    (testing "chat-deleted delegates and broadcasts camelCase"
      (let [params {:chat-id "c1"}]
        (messenger/chat-deleted broadcast-messenger params)
        (Thread/sleep 100)
        (is (seq (:chat-deleted (h/messages))))
        (let [output (.toString os "UTF-8")]
          (is (.contains output "chat:deleted"))
          (is (.contains output "\"chatId\"")))))

    (testing "editor-diagnostics delegates to inner only (no broadcast)"
      (let [os2 (java.io.ByteArrayOutputStream.)
            _client2 (m.remote.sse/add-client! sse-connections* os2)]
        (messenger/editor-diagnostics broadcast-messenger nil)
        (Thread/sleep 100)
        (is (not (.contains (.toString os2 "UTF-8") "editor")))))

    (testing "notify! delegates to inner; SSE clients get only jobs/updated, as jobs:updated"
      (let [os3 (java.io.ByteArrayOutputStream.)
            _client3 (m.remote.sse/add-client! sse-connections* os3)
            data {:rewrite-id "r1" :content {:type :text :text "rewritten"}}]
        (messenger/notify! broadcast-messenger "rewrite/contentReceived" data)
        (Thread/sleep 100)
        (is (seq (get-in (h/messages) [:notifications "rewrite/contentReceived"])))
        (is (not (.contains (.toString os3 "UTF-8") "rewrite")))
        (messenger/notify! broadcast-messenger "jobs/updated" {:jobs [{:id "job-1" :chat-id "c1"}]})
        (Thread/sleep 100)
        (is (seq (get-in (h/messages) [:notifications "jobs/updated"])))
        (let [output (.toString os3 "UTF-8")]
          (is (.contains output "jobs:updated"))
          (is (.contains output "\"chatId\"")))))

    (m.remote.sse/close-all! sse-connections*)))

(deftest incremental-notifications-replay-for-sse-test
  (let [user-msg (fn [i] {:role "user" :content [{:type :text :text (str "q" i)}]
                          :content-id (str "m" i)})
        inner (h/messenger)
        sent (fn [k] (get @(:messages* inner) k))
        sse-connections* (m.remote.sse/create-connections)
        broadcast-messenger (m.remote.messenger/make-broadcast-messenger
                             inner sse-connections* (h/db*))
        sse-output (fn [f]
                     (let [os (java.io.ByteArrayOutputStream.)
                           client (m.remote.sse/add-client! sse-connections* os)]
                       (f)
                       (Thread/sleep 100)
                       (m.remote.sse/remove-client! sse-connections* client)
                       (.toString os "UTF-8")))]
    (swap! (h/db*) assoc-in [:chats "c1"]
           {:id "c1" :messages [(user-msg 0) (user-msg 1) (user-msg 2)]})

    (testing "chat-truncated reaches the editor, SSE clients get a clear and replay"
      (reset! (:messages* inner) {})
      (let [output (sse-output #(messenger/chat-truncated
                                 broadcast-messenger {:chat-id "c1" :content-id "m3"}))]
        (is (= [{:chat-id "c1" :content-id "m3"}] (sent :chat-truncated)))
        (is (not (.contains output "chat:truncated")))
        (is (.contains output "chat:cleared"))
        (is (every? #(.contains output %) ["q0" "q1" "q2"]))))

    (testing "a positioned flag reaches the editor, SSE clients get a clear and replay"
      (reset! (:messages* inner) {})
      (let [data {:chat-id "c1" :role :system
                  :content {:type :flag :text "here" :contentId "f1" :afterContentId "m0"}}
            output (sse-output #(messenger/chat-content-received broadcast-messenger data))]
        (is (= [data] (sent :chat-content-received)))
        (is (not (.contains output "afterContentId")))
        (is (.contains output "chat:cleared"))
        (is (every? #(.contains output %) ["q0" "q1" "q2"]))))

    (testing "a paged chat-opened sends SSE clients the messages older than the page"
      (reset! (:messages* inner) {})
      (let [params {:chat-id "c1" :title "Fork" :history {:total 3 :returned 1}}
            output (sse-output #(messenger/chat-opened broadcast-messenger params))]
        (is (= [params] (sent :chat-opened)))
        (is (.contains output "chat:opened"))
        (is (not (.contains output "history")))
        (is (every? #(.contains output %) ["q0" "q1"]))
        (is (not (.contains output "q2")) "the page itself streams afterwards")))

    (m.remote.sse/close-all! sse-connections*)))

(deftest ask-question-broadcasts-and-resolves-via-answer-test
  (testing "ask-question registers a promise, broadcasts SSE, and answer-question! resolves it"
    (let [inner (h/messenger)
          ;; Editor doesn't answer; isolates the SSE path (inner is also asked).
          _ (reset! (:ask-question-response* inner) :block)
          sse-connections* (m.remote.sse/create-connections)
          broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)
          os (java.io.ByteArrayOutputStream.)
          _client (m.remote.sse/add-client! sse-connections* os)
          p (messenger/ask-question broadcast-messenger {:chat-id "c1" :question "Why?"})]
      (Thread/sleep 100)
      (is (not (realized? p)) "promise should not be realized before answer")
      (let [output (.toString os "UTF-8")]
        (is (.contains output "chat:ask-question") "SSE event name should be chat:ask-question")
        (is (.contains output "\"chatId\":\"c1\"") "payload should be camel-cased")
        (is (.contains output "\"requestId\"") "payload should include a generated requestId"))
      (let [pending @(:pending-questions* broadcast-messenger)
            [request-id _] (first pending)]
        (is (= 1 (count pending)) "exactly one pending question should be registered")
        (is (string? request-id))
        (is (= true (m.remote.messenger/answer-question! broadcast-messenger request-id "because" false)))
        (is (realized? p) "promise should be realized after answer-question!")
        (is (= {:answer "because" :cancelled false} @p))
        (is (empty? @(:pending-questions* broadcast-messenger))
            "registry should be cleared after delivery"))
      (m.remote.sse/close-all! sse-connections*))))

(deftest ask-question-uses-caller-supplied-request-id-test
  (testing "caller-supplied :request-id is used as the SSE requestId and pending-questions* key"
    (let [inner (h/messenger)
          _ (reset! (:ask-question-response* inner) :block)
          sse-connections* (m.remote.sse/create-connections)
          broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)
          os (java.io.ByteArrayOutputStream.)
          _client (m.remote.sse/add-client! sse-connections* os)
          supplied-id "fixed-id-for-test"
          p (messenger/ask-question broadcast-messenger {:chat-id "c1" :question "Q?" :request-id supplied-id})]
      (Thread/sleep 100)
      (let [output (.toString os "UTF-8")
            pending @(:pending-questions* broadcast-messenger)]
        (is (contains? pending supplied-id) "pending-questions* should be keyed by the supplied id")
        (is (.contains output (str "\"requestId\":\"" supplied-id "\""))
            "SSE payload should carry the supplied requestId")
        (is (not (.contains output "\"request-id\"")) ":request-id should not appear in the SSE wire payload"))
      (is (true? (m.remote.messenger/answer-question! broadcast-messenger supplied-id "ok" false)))
      (is (= {:answer "ok" :cancelled false} @p))
      (m.remote.sse/close-all! sse-connections*))))

(deftest ask-question-editor-answer-with-no-sse-clients-test
  (testing "an editor answer also resolves a question without SSE clients"
    (let [inner (h/messenger)
          sse-connections* (m.remote.sse/create-connections)
          broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)]
      (reset! (:ask-question-response* inner) {:answer "from-inner" :cancelled false})
      (let [result (messenger/ask-question broadcast-messenger {:chat-id "c1" :question "Why?"})]
        (is (= {:answer "from-inner" :cancelled false} @result))
        (is (empty? @(:pending-questions* broadcast-messenger))
            "editor resolution should remove the pending registration")))))

(deftest answer-question-returns-nil-for-unknown-id-test
  (testing "answer-question! returns nil when the request-id is unknown"
    (let [inner (h/messenger)
          sse-connections* (m.remote.sse/create-connections)
          broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)]
      (is (nil? (m.remote.messenger/answer-question! broadcast-messenger "nonexistent" "x" false))))))

(deftest question-remains-remotely-answerable-without-subscribers-test
  (let [editor-result (java.util.concurrent.CompletableFuture.)
        inner (h/stub-messenger {:ask-question (constantly editor-result)})
        connections (m.remote.sse/create-connections)
        m (m.remote.messenger/make-broadcast-messenger inner connections)
        result (messenger/ask-question m {:request-id "offline"})]
    (try
      (is (contains? @(:pending-questions* m) "offline"))
      (is (true? (m.remote.messenger/answer-question! m "offline" "remote" false)))
      (is (= {:answer "remote" :cancelled false} (deref result 1000 :timeout)))
      (is (future-cancelled? editor-result))
      (is (nil? (m.remote.messenger/answer-question! m "offline" "late" false)))
      (finally (.cancel editor-result true)))))

(deftest remote-answer-during-editor-attachment-test
  (let [editor-result (java.util.concurrent.CompletableFuture.)
        m* (atom nil)
        inner (h/stub-messenger
               {:ask-question (fn [_]
                                (is (true? (m.remote.messenger/answer-question! @m* "early" "remote" false)))
                                editor-result)})
        m (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections))
        broadcasts* (atom [])]
    (reset! m* m)
    (with-redefs [m.remote.sse/broadcast! (fn [& args] (swap! broadcasts* conj args))]
      (let [result (messenger/ask-question m {:request-id "early"})]
        (try
          (is (= {:answer "remote" :cancelled false} (deref result 1000 :timeout)))
          (is (empty? @broadcasts*) "an early HTTP claim must suppress the ask event")
          (is (future-cancelled? editor-result))
          (is (empty? @(:pending-questions* m)))
          (finally
            (m.remote.messenger/answer-question! m "early" nil true)
            (.cancel editor-result true)))))))

(deftest editor-completes-before-watcher-attachment-test
  (doseq [fails? [false true]]
    (let [editor-result (reify clojure.lang.IDeref
                          (deref [_]
                            (if fails?
                              (throw (ex-info "editor failed" {}))
                              {:answer "editor" :cancelled false})))
          inner (h/stub-messenger {:ask-question (constantly editor-result)})
          m (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections))
          watcher (java.util.concurrent.CompletableFuture.)
          broadcasts* (atom [])]
      ;; Force the watcher to finish before future-call returns its handle.
      (with-redefs [m.remote.sse/broadcast! (fn [& args] (swap! broadcasts* conj args))
                    clojure.core/future-call (fn [f] (f) watcher)]
        (try
          (let [result (messenger/ask-question m {:request-id "immediate"})]
            (if fails?
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"editor failed"
                                    (deref result 1000 :timeout)))
              (is (= {:answer "editor" :cancelled false} (deref result 1000 :timeout))))
            (is (empty? @(:pending-questions* m)))
            (is (empty? @broadcasts*)
                (str "immediate editor " (if fails? "error" "success") " must suppress the ask event"))
            (is (nil? (m.remote.messenger/answer-question! m "immediate" "late" false)))
            (is (future-cancelled? watcher)))
          (finally
            (m.remote.messenger/answer-question! m "immediate" nil true)
            (.cancel watcher true)))))))

(deftest editor-dispatch-error-completes-question-test
  (let [inner (h/stub-messenger {:ask-question (fn [_] (throw (ex-info "dispatch failed" {})))})
        m (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections))
        broadcasts* (atom [])]
    (with-redefs [m.remote.sse/broadcast! (fn [& args] (swap! broadcasts* conj args))]
      (let [result (messenger/ask-question m {:request-id "error"})]
        (is (realized? result))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dispatch failed" @result))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dispatch failed"
                              (deref result 0 :timeout))))
      (is (empty? @broadcasts*) "a synchronous dispatch throw must suppress the ask event")
      (is (empty? @(:pending-questions* m))))))

(deftest pending-question-invokes-broadcast-test
  (let [editor-result (java.util.concurrent.CompletableFuture.)
        inner (h/stub-messenger {:ask-question (constantly editor-result)})
        connections (m.remote.sse/create-connections)
        m (m.remote.messenger/make-broadcast-messenger inner connections)
        broadcasts* (atom [])]
    (with-redefs [m.remote.sse/broadcast! (fn [& args] (swap! broadcasts* conj args))]
      (try
        (let [result (messenger/ask-question m {:request-id "pending" :chat-id "c1" :question "Why?"})]
          (is (not (realized? result)))
          (let [registered (get-in @(:pending-questions* m) ["pending" :promise])]
            (is (not (realized? registered)))
            (doseq [timeout-value [nil :timeout (Object.) (ex-info "timeout value" {})]]
              (is (identical? timeout-value (deref result 0 timeout-value))))
            (is (= [[connections "chat:ask-question"
                     {:requestId "pending" :chatId "c1" :question "Why?"}]]
                   @broadcasts*))
            (is (true? (m.remote.messenger/answer-question! m "pending" nil true)))
            (is (realized? result))
            (is (= {:answer nil :cancelled true} @registered @result (deref result 0 :timeout)))))
        (finally
          (m.remote.messenger/answer-question! m "pending" nil true)
          (.cancel editor-result true))))))

(deftest asynchronous-editor-error-or-cancellation-test
  (doseq [response [(ex-info "editor failed asynchronously" {}) {:cancelled true}]]
    (let [release (promise)
          editor-result (reify clojure.lang.IDeref
                          (deref [_]
                            @release
                            (if (instance? Exception response)
                              (throw response)
                              response)))
          inner (h/stub-messenger {:ask-question (constantly editor-result)})
          m (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections))
          result (messenger/ask-question m {:request-id "async"})
          watcher (get-in @(:pending-questions* m) ["async" :watcher])]
      (try
        (is (not (realized? result)))
        (deliver release true)
        (is (true? (deref watcher 1000 :timeout)))
        (is (realized? result))
        (if (instance? Exception response)
          (do
            (is (identical? response (try @result (catch Exception e e))))
            (is (identical? response (try (deref result 0 :timeout) (catch Exception e e)))))
          (is (= response @result (deref result 0 :timeout))))
        (is (empty? @(:pending-questions* m)))
        (finally
          (deliver release true)
          (m.remote.messenger/answer-question! m "async" nil true)
          (future-cancel watcher))))))

(deftest remote-answer-survives-losing-editor-dispatch-error-test
  (let [m* (atom nil)
        inner (h/stub-messenger
               {:ask-question (fn [_]
                                (is (true? (m.remote.messenger/answer-question! @m* "dispatch-race" "remote" false)))
                                (throw (ex-info "late dispatch failure" {})))})
        m (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections))]
    (reset! m* m)
    (let [result (messenger/ask-question m {:request-id "dispatch-race"})]
      (is (= {:answer "remote" :cancelled false} (deref result 1000 :timeout)))
      (is (empty? @(:pending-questions* m))))))

(deftest question-resolution-is-first-claim-wins-test
  (doseq [[editor-first? fails?] [[true false] [false false] [false true]]]
    (let [editor-result (promise)
          inner (h/stub-messenger
                 {:ask-question (fn [_]
                                  (reify clojure.lang.IDeref
                                    (deref [_]
                                      (let [response @editor-result]
                                        (if fails?
                                          (throw (ex-info "losing editor failure" {}))
                                          response)))))})
          m (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections))
          result (messenger/ask-question m {:request-id "race"})
          watcher (get-in @(:pending-questions* m) ["race" :watcher])
          claimed (promise)
          publish (promise)]
      ;; Pause the atomic winner after removal, before it can deliver.
      (add-watch (:pending-questions* m) ::claim
                 (fn [_ _ old new]
                   (when (and (contains? old "race") (not (contains? new "race")))
                     (deliver claimed true)
                     @publish)))
      (let [remote-result (when-not editor-first?
                            (future (m.remote.messenger/answer-question! m "race" "remote" false)))]
        (try
          (when editor-first? (deliver editor-result {:answer "editor" :cancelled false}))
          (is (= true (deref claimed 1000 :timeout)))
          (if editor-first?
            (is (nil? (m.remote.messenger/answer-question! m "race" "remote" false)))
            (do
              (deliver editor-result {:answer "editor" :cancelled false})
              (is (nil? (deref watcher 1000 :timeout)))))
          (is (not (realized? result)) "the losing transport must not deliver")
          (deliver publish true)
          (is (= {:answer (if editor-first? "editor" "remote") :cancelled false}
                 (deref result 1000 :timeout)))
          (when remote-result (is (true? (deref remote-result 1000 :timeout))))
          (is (empty? @(:pending-questions* m)))
          (finally
            (deliver publish true)
            (remove-watch (:pending-questions* m) ::claim)
            (future-cancel watcher)
            (when remote-result (future-cancel remote-result))))))))

(deftest watcher-attachment-waits-for-winning-publication-test
  (let [inner (h/stub-messenger
               {:ask-question (fn [_] (doto (promise) (deliver {:answer "editor" :cancelled false})))})
        m (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections))
        claimed (promise)
        attaching (promise)
        publish (promise)
        watcher* (atom nil)
        start-future clojure.core/future-call]
    (add-watch (:pending-questions* m) ::publication
               (fn [_ _ old new]
                 (cond
                   (and (contains? old "publication") (empty? new))
                   (do (deliver claimed true) @publish)

                   (and (empty? old) (empty? new))
                   (deliver attaching true))))
    (let [caller (start-future
                  (fn []
                    (with-redefs [clojure.core/future-call
                                  (fn [f]
                                    (let [watcher (start-future f)]
                                      (reset! watcher* watcher)
                                      @claimed
                                      watcher))]
                      (messenger/ask-question m {:request-id "publication"}))))]
      (try
        (is (= true (deref attaching 1000 :timeout)))
        (is (not (future-cancelled? @watcher*)))
        (deliver publish true)
        (let [result (deref caller 1000 nil)]
          (is (some? result))
          (when result
            (is (= {:answer "editor" :cancelled false} (deref result 1000 :timeout)))))
        (is (empty? @(:pending-questions* m)))
        (finally
          (deliver publish true)
          (deliver claimed true)
          (remove-watch (:pending-questions* m) ::publication)
          (future-cancel caller)
          (when-let [watcher @watcher*] (future-cancel watcher)))))))

(deftest cancellation-error-does-not-prevent-watcher-cleanup-test
  (let [editor-result (proxy [java.util.concurrent.CompletableFuture] []
                        (cancel [_] (throw (ex-info "cancel failed" {}))))
        inner (h/stub-messenger {:ask-question (constantly editor-result)})
        m (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections))
        result (messenger/ask-question m {:request-id "cancel-error"})
        watcher (get-in @(:pending-questions* m) ["cancel-error" :watcher])]
    (try
      (is (true? (m.remote.messenger/answer-question! m "cancel-error" "remote" false)))
      (is (= {:answer "remote" :cancelled false} (deref result 1000 :timeout)))
      (is (future-cancelled? watcher))
      (is (empty? @(:pending-questions* m)))
      (finally
        (.complete editor-result {:cancelled true})
        (future-cancel watcher)))))

;;; ask-question dual-dispatch: with both an SSE client and the editor (inner)
;;; connected, the question reaches both and the first answer wins.

(deftest ask-question-reaches-editor-and-sse-when-both-connected-test
  (testing "with an SSE client connected, inner (editor) still receives chat/askQuestion"
    (let [inner-params* (atom nil)
          inner (h/stub-messenger
                 {:ask-question (fn [params]
                                  (reset! inner-params* params)
                                  (promise))})
          sse-connections* (m.remote.sse/create-connections)
          broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)
          os (java.io.ByteArrayOutputStream.)
          _client (m.remote.sse/add-client! sse-connections* os)]
      (messenger/ask-question broadcast-messenger
                              {:chat-id "c1" :question "Why?" :request-id "req-1"})
      (Thread/sleep 100)
      (is (some? @inner-params*)
          "editor must receive the question even when an SSE client is connected")
      (is (.contains (.toString os "UTF-8") "chat:ask-question")
          "SSE clients must also receive the question"))))

(deftest ask-question-sse-answer-wins-test
  (testing "an SSE answer resolves the call when both transports are connected"
    (let [inner (h/stub-messenger
                 ;; editor never answers
                 {:ask-question (fn [_params] (promise))})
          sse-connections* (m.remote.sse/create-connections)
          broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)
          os (java.io.ByteArrayOutputStream.)
          _client (m.remote.sse/add-client! sse-connections* os)
          result (messenger/ask-question broadcast-messenger
                                         {:chat-id "c1" :question "Q?" :request-id "req-1"})
          watcher (:watcher (get @(:pending-questions* broadcast-messenger) "req-1"))]
      (Thread/sleep 50)
      (is (= :pending (deref result 1 :pending))
          "result should block until someone answers")
      (m.remote.messenger/answer-question! broadcast-messenger "req-1" "via-sse" false)
      (is (= {:answer "via-sse" :cancelled false} (deref result 1000 :timeout)))
      ;; The editor watcher must be cancelled so it doesn't park forever on an
      ;; editor that may never answer.
      (is (future-cancelled? watcher)))))

(deftest ask-question-sse-answer-retracts-editor-request-test
  (testing "an SSE answer cancels the editor's outstanding request (→ $/cancelRequest)"
    ;; A CompletableFuture models the jsonrpc PendingRequest: future-cancellable,
    ;; and cancelling it is what fires $/cancelRequest in the real ServerMessenger.
    (let [inner-result (java.util.concurrent.CompletableFuture.)
          inner (h/stub-messenger {:ask-question (constantly inner-result)})
          sse-connections* (m.remote.sse/create-connections)
          broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)
          os (java.io.ByteArrayOutputStream.)
          _client (m.remote.sse/add-client! sse-connections* os)
          result (messenger/ask-question broadcast-messenger
                                         {:chat-id "c1" :question "Q?" :request-id "req-1"})]
      (Thread/sleep 50)
      (m.remote.messenger/answer-question! broadcast-messenger "req-1" "via-sse" false)
      (is (= {:answer "via-sse" :cancelled false} (deref result 1000 :timeout)))
      (is (future-cancelled? inner-result)
          "the editor's pending request must be cancelled so the server retracts it"))))

(deftest ask-question-future-cancel-resolves-question-test
  (testing "future-cancel resolves the question as cancelled, cancels the editor request and follows the Future contract"
    (let [inner-result (java.util.concurrent.CompletableFuture.)
          inner (h/stub-messenger {:ask-question (constantly inner-result)})
          broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections))
          result (messenger/ask-question broadcast-messenger {:chat-id "c1" :question "Q?" :request-id "req-1"})]
      (is (not (future-done? result)))
      (is (true? (future-cancel result)))
      (is (future-done? result))
      (is (future-cancelled? result))
      (is (= {:answer nil :cancelled true} (deref result 0 :pending)))
      (is (future-cancelled? inner-result))
      (is (nil? (m.remote.messenger/answer-question! broadcast-messenger "req-1" "late" false))
          "a late remote answer finds no pending question"))))

(deftest ask-question-editor-answer-wins-test
  (testing "an editor answer resolves the call and cleans up the SSE pending entry"
    (let [inner-promise (promise)
          inner (h/stub-messenger {:ask-question (constantly inner-promise)})
          sse-connections* (m.remote.sse/create-connections)
          broadcast-messenger (m.remote.messenger/make-broadcast-messenger inner sse-connections*)
          os (java.io.ByteArrayOutputStream.)
          _client (m.remote.sse/add-client! sse-connections* os)
          result (messenger/ask-question broadcast-messenger
                                         {:chat-id "c1" :question "Q?" :request-id "req-1"})]
      (Thread/sleep 50)
      (deliver inner-promise {:answer "via-editor" :cancelled false})
      (is (= {:answer "via-editor" :cancelled false} (deref result 1000 :timeout))
          "editor's answer must resolve the call")
      (Thread/sleep 50)
      (is (empty? @(:pending-questions* broadcast-messenger))
          "answering via the editor must clear the SSE pending entry so a late /answer is a no-op"))))

;;; Push notifications

(defmacro with-captured-pushes
  "Runs body with the events m.remote.push-store/notify-chat-event! gets
   captured into `pushes*`."
  [pushes* & body]
  `(with-redefs [m.remote.push-store/notify-chat-event! (fn [event#]
                                                          (swap! ~pushes* conj event#)
                                                          nil)]
     ~@body))

(defn- push-db []
  (atom {:remote-host "exp.example"
         :workspace-folders [{:name "ws" :uri "file:///ws"}]
         :chats {"c1" {:id "c1" :title " Fix the build "}
                 "c2" {:id "c2"}
                 "inline" {:id "inline" :kind :inline}
                 "orphan" {:id "orphan" :subagent true :parent-chat-id "gone"}
                 "sub" {:id "sub" :subagent true :parent-chat-id "c1"}}}))

(defn- push-messenger [db*]
  (m.remote.messenger/make-broadcast-messenger (h/messenger) (m.remote.sse/create-connections) db*))

(defn- tool-call-run [chat-id id manual & {:as more}]
  (merge {:chat-id chat-id :role :assistant
          :content (merge {:type :toolCallRun :id id :name "eca__shell_command" :manual-approval manual} more)}
         (when (= "sub" chat-id) {:parent-chat-id "c1"})))

(deftest push-on-finished-test
  (let [pushes* (atom [])
        m (push-messenger (push-db))]
    (with-captured-pushes pushes*
      (testing "a chat going idle from running pushes finished, with what the notification shows"
        (messenger/chat-status-changed m {:chat-id "c1" :status :running})
        (messenger/chat-status-changed m {:chat-id "c1" :status :idle})
        (is (= [{:chat-id "c1" :kind :finished :title "Fix the build" :workspace "ws" :host "exp.example"}]
               @pushes*)))
      (testing "going idle when it wasn't busy (e.g. after a login) doesn't push"
        (reset! pushes* [])
        (messenger/chat-status-changed m {:chat-id "c1" :status :idle})
        (is (= [] @pushes*)))
      (testing "a stopped chat finishes too"
        (messenger/chat-status-changed m {:chat-id "c1" :status :stopping})
        (messenger/chat-status-changed m {:chat-id "c1" :status :idle})
        (is (= [:finished] (mapv :kind @pushes*))))
      (testing "a subagent finishing is its parent's business: no push"
        (reset! pushes* [])
        (messenger/chat-status-changed m {:chat-id "sub" :status :running})
        (messenger/chat-status-changed m {:chat-id "sub" :status :idle})
        (is (= [] @pushes*)))
      (testing "an inline chat's answer shows in the editor: no push"
        (messenger/chat-status-changed m {:chat-id "inline" :status :running})
        (messenger/chat-status-changed m {:chat-id "inline" :status :idle})
        (is (= [] @pushes*)))
      (testing "idle chats are forgotten, so the state stays bounded"
        (doseq [i (range 50)]
          (messenger/chat-status-changed m {:chat-id (str "sub-" i) :status :running})
          (messenger/chat-status-changed m {:chat-id (str "sub-" i) :status :idle}))
        (is (empty? (:statuses @(:push-state* m))))
        (reset! pushes* []))
      (testing "a deleted chat's status is forgotten"
        (messenger/chat-status-changed m {:chat-id "c2" :status :running})
        (messenger/chat-deleted m {:chat-id "c2"})
        (is (not (contains? (:statuses @(:push-state* m)) "c2")))
        (messenger/chat-status-changed m {:chat-id "c2" :status :idle})
        (is (= [] @pushes*))))))

(deftest push-on-approval-needed-test
  (let [pushes* (atom [])
        m (push-messenger (push-db))]
    (with-captured-pushes pushes*
      (testing "a tool call starting to wait on approval pushes, with its summary"
        (messenger/chat-content-received m (tool-call-run "c1" "t1" true :summary "Run the tests"))
        (is (= [{:chat-id "c1" :kind :approval :title "Fix the build" :workspace "ws"
                 :detail "Run the tests" :host "exp.example"}]
               @pushes*)))
      (testing "another one while the chat already waits doesn't push again"
        (messenger/chat-content-received m (tool-call-run "c1" "t2" true))
        (is (= 1 (count @pushes*))))
      (testing "auto-approved tool calls and other content don't push, even in a chat nothing waits in"
        (messenger/chat-content-received m (tool-call-run "c2" "t3" false))
        (messenger/chat-content-received m {:chat-id "c2" :role :assistant :content {:type :text :text "hello"}})
        (is (= 1 (count @pushes*)))
        (is (empty? (get-in @(:push-state* m) [:waiting "c2"]))))
      (testing "once nothing waits, the next approval pushes again, named by its tool without a summary"
        (messenger/chat-content-received m {:chat-id "c1" :role :assistant :content {:type :toolCallRunning :id "t1"}})
        (messenger/chat-content-received m {:chat-id "c1" :role :assistant :content {:type :toolCallRejected :id "t2"}})
        (messenger/chat-content-received m (tool-call-run "c1" "t4" true))
        (is (= ["eca__shell_command"] (mapv :detail (rest @pushes*)))))
      (testing "a called tool stops waiting too"
        (messenger/chat-content-received m {:chat-id "c1" :role :assistant :content {:type :toolCalled :id "t4"}})
        (messenger/chat-content-received m (tool-call-run "c1" "t5" true))
        (is (= 3 (count @pushes*))))
      (testing "a deleted chat's waiting calls are forgotten"
        (messenger/chat-deleted m {:chat-id "c1"})
        (is (not (contains? (:waiting @(:push-state* m)) "c1"))))
      (testing "a subagent's tool call waits on behalf of its parent chat"
        (reset! pushes* [])
        (messenger/chat-status-changed m {:chat-id "c1" :status :running})
        (messenger/chat-status-changed m {:chat-id "c1" :status :idle})
        (reset! pushes* [])
        (messenger/chat-content-received m (tool-call-run "sub" "s1" true))
        (is (= [["c1" :approval]] (mapv (juxt :chat-id :kind) @pushes*)))))))

(deftest push-on-ask-question-test
  (let [pushes* (atom [])
        m (push-messenger (push-db))]
    (with-captured-pushes pushes*
      (testing "a question pushes even with no SSE clients connected, for the chat that asks it"
        ;; As ask_user sends them: the protocol's names.
        (messenger/ask-question m {:chatId "sub" :question "Which branch?" :request-id "r1"})
        (is (= [{:chat-id "c1" :kind :question :title "Fix the build" :workspace "ws"
                 :detail "Which branch?" :host "exp.example"}]
               @pushes*))))))

(deftest push-inline-chats-test
  (let [pushes* (atom [])
        m (push-messenger (push-db))]
    (with-captured-pushes pushes*
      (testing "an inline chat never pushes: approvals and questions are answered in the editor"
        (messenger/chat-content-received m (tool-call-run "inline" "t1" true))
        (messenger/ask-question m {:chatId "inline" :question "Which branch?" :request-id "r1"})
        (is (= [] @pushes*))))))

(deftest push-owner-fallback-test
  (let [pushes* (atom [])
        m (push-messenger (push-db))]
    (with-captured-pushes pushes*
      (testing "a chat db doesn't have yet is its event's parent's"
        (messenger/chat-content-received m {:chat-id "ghost" :parent-chat-id "c1" :role :assistant
                                            :content {:type :toolCallRun :id "g1" :name "x" :manual-approval true}})
        (is (= ["c1"] (mapv :chat-id @pushes*))))
      (testing "a subagent whose parent db lacks is that parent's"
        (reset! pushes* [])
        (messenger/ask-question m {:chatId "orphan" :question "Which branch?" :request-id "r2"})
        (messenger/chat-content-received m {:chat-id "orphan" :parent-chat-id "gone" :role :assistant
                                            :content {:type :toolCallRun :id "o1" :name "x" :manual-approval true}})
        (is (= [["gone" :question] ["gone" :approval]] (mapv (juxt :chat-id :kind) @pushes*)))))))

(deftest push-only-with-remote-server-test
  (let [pushes* (atom [])]
    (with-captured-pushes pushes*
      (testing "with the eca/remote server off (no :remote-host), nothing pushes"
        (let [m (push-messenger (doto (push-db) (swap! dissoc :remote-host)))]
          (messenger/chat-status-changed m {:chat-id "c1" :status :running})
          (messenger/chat-status-changed m {:chat-id "c1" :status :idle})
          (messenger/chat-content-received m (tool-call-run "c1" "t1" true))
          (messenger/ask-question m {:chatId "c1" :question "Which branch?" :request-id "r1"})
          (is (= [] @pushes*))))
      (testing "without the session's db, no remote server is known: nothing pushes"
        (let [m (m.remote.messenger/make-broadcast-messenger (h/messenger) (m.remote.sse/create-connections))]
          (messenger/chat-status-changed m {:chat-id "c1" :status :running})
          (messenger/chat-status-changed m {:chat-id "c1" :status :idle})
          (is (= [] @pushes*)))))))

(deftest push-failure-test
  (testing "a failing push never breaks the chat event it hooks"
    (let [inner (h/messenger)
          m (m.remote.messenger/make-broadcast-messenger inner (m.remote.sse/create-connections) (push-db))]
      (with-redefs [m.remote.push-store/notify-chat-event! (fn [_] (throw (ex-info "boom" {})))]
        (messenger/chat-status-changed m {:chat-id "c1" :status :running})
        (messenger/chat-status-changed m {:chat-id "c1" :status :idle})
        (messenger/chat-content-received m (tool-call-run "c1" "t1" true)))
      (is (= 2 (count (:chat-status-changed (h/messages)))))
      (is (= 1 (count (:chat-content-received (h/messages))))))))
