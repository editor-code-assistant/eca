(ns eca.modules.remote.push-store-test
  (:require
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.cache :as cache]
   [eca.modules.remote.push :as m.remote.push]
   [eca.modules.remote.push-store :as m.remote.push-store]
   [eca.test-helper :as h])
  (:import
   [java.nio.file Files LinkOption]
   [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(set! *warn-on-reflection* true)

(defmacro with-temp-store
  "Runs body with the push store redirected to a fresh temp dir."
  [& body]
  `(let [dir# (str (Files/createTempDirectory "eca-push-test" (into-array FileAttribute [])))]
     (with-redefs [cache/global-dir (constantly dir#)]
       ~@body)))

(defn- subscription [endpoint]
  {:endpoint endpoint
   :keys {:p256dh "BFakeKey" :auth "fakeauth"}})

(deftest vapid-keys-test
  (with-temp-store
    (testing "created on first use with a sub contact claim"
      (let [{:keys [public-key private-key sub]} (m.remote.push-store/vapid-keys!)]
        (is (string? public-key))
        (is (string? private-key))
        (is (string? sub))
        (testing "stable across calls (persisted, not regenerated)"
          (is (= public-key (:public-key (m.remote.push-store/vapid-keys!))))))))
  (with-temp-store
    (testing "concurrent first uses all get the one keypair created"
      (let [keys (doall (pmap (fn [_] (:public-key (m.remote.push-store/vapid-keys!))) (range 8)))]
        (is (= 1 (count (set keys))))
        (is (= (first keys) (:public-key (m.remote.push-store/vapid-keys!)))))))
  (with-temp-store
    (testing "an unreadable keys file is never replaced: subscriptions depend on it"
      (io/make-parents (m.remote.push-store/vapid-file))
      (spit (m.remote.push-store/vapid-file) "{not json")
      (is (thrown? clojure.lang.ExceptionInfo (m.remote.push-store/vapid-keys!)))
      (is (= "{not json" (slurp (m.remote.push-store/vapid-file))))
      (doseq [content ["{\"sub\": \"x\"}" "" "null" "[]"]]
        (spit (m.remote.push-store/vapid-file) content)
        (is (thrown? clojure.lang.ExceptionInfo (m.remote.push-store/vapid-keys!)) (pr-str content))
        (is (= content (slurp (m.remote.push-store/vapid-file))))))))

(defn- permissions [^java.io.File f]
  (PosixFilePermissions/toString (Files/getPosixFilePermissions (.toPath f) (make-array LinkOption 0))))

;; POSIX permissions; on Windows the test doesn't exist (one without assertions fails)
(when-not h/windows?
  (deftest files-owner-only-test
    (with-temp-store
      (testing "the VAPID keys and the subscriptions are readable by their owner only"
        (m.remote.push-store/vapid-keys!)
        (m.remote.push-store/add-subscription! (subscription "https://push.example/a"))
        (is (= "rw-------" (permissions (m.remote.push-store/vapid-file))))
        (is (= "rw-------" (permissions (m.remote.push-store/subscriptions-file))))
        (is (= "rw-------" (permissions (io/file (m.remote.push-store/push-dir) "store.lock"))))
        (is (= ["store.lock" "subscriptions.json" "vapid-keys.json"]
               (sort (map #(.getName ^java.io.File %) (.listFiles (m.remote.push-store/push-dir)))))
            "no temp file left"))
      (testing "files others can read, e.g. copied in, are restricted when read"
        (Files/setPosixFilePermissions (.toPath (m.remote.push-store/subscriptions-file))
                                       (PosixFilePermissions/fromString "rw-r--r--"))
        (Files/setPosixFilePermissions (.toPath (m.remote.push-store/vapid-file))
                                       (PosixFilePermissions/fromString "rw-rw-rw-"))
        (m.remote.push-store/subscriptions)
        (m.remote.push-store/vapid-keys!)
        (is (= "rw-------" (permissions (m.remote.push-store/vapid-file))))
        (is (= "rw-------" (permissions (m.remote.push-store/subscriptions-file))))))))

(deftest subscriptions-test
  (with-temp-store
    (testing "empty store"
      (is (= [] (m.remote.push-store/subscriptions))))
    (testing "add + default transport normalization"
      (m.remote.push-store/add-subscription! (subscription "https://push.example/a"))
      (is (= [:web-push] (mapv :transport (m.remote.push-store/subscriptions)))))
    (testing "adding same endpoint replaces, not duplicates"
      (m.remote.push-store/add-subscription! (assoc (subscription "https://push.example/a") :transport "apns"))
      (is (= 1 (count (m.remote.push-store/subscriptions))))
      (is (= :apns (:transport (first (m.remote.push-store/subscriptions))))))
    (testing "remove"
      (m.remote.push-store/add-subscription! (subscription "https://push.example/b"))
      (is (true? (m.remote.push-store/remove-subscription! "https://push.example/a")))
      (is (= ["https://push.example/b"] (mapv :endpoint (m.remote.push-store/subscriptions))))
      (testing "removing unknown endpoint returns nil, keeps store"
        (is (nil? (m.remote.push-store/remove-subscription! "https://push.example/zzz")))
        (is (= 1 (count (m.remote.push-store/subscriptions))))))))

(deftest concurrent-subscriptions-test
  (with-temp-store
    (testing "concurrent adds all stay"
      (let [endpoints (mapv #(str "https://push.example/" %) (range 40))]
        (doall (pmap #(m.remote.push-store/add-subscription! (subscription %)) endpoints))
        (is (= (set endpoints) (set (map :endpoint (m.remote.push-store/subscriptions)))))
        (testing "and concurrent removes all go"
          (doall (pmap m.remote.push-store/remove-subscription! (take 20 endpoints)))
          (is (= (set (drop 20 endpoints)) (set (map :endpoint (m.remote.push-store/subscriptions))))))))))

(deftest kind-enabled?-test
  (testing "no prefs receives every kind"
    (let [sub (subscription "https://push.example/a")]
      (is (m.remote.push-store/kind-enabled? sub "finished"))
      (is (m.remote.push-store/kind-enabled? sub "approval"))
      (is (m.remote.push-store/kind-enabled? sub "question"))))
  (testing "explicit kinds receive only those"
    (let [sub (assoc (subscription "https://push.example/a") :prefs {:kinds ["approval" "question"]})]
      (is (m.remote.push-store/kind-enabled? sub "approval"))
      (is (m.remote.push-store/kind-enabled? sub "question"))
      (is (not (m.remote.push-store/kind-enabled? sub "finished")))))
  (testing "explicitly empty kinds receives none"
    (let [sub (assoc (subscription "https://push.example/a") :prefs {:kinds []})]
      (is (not (m.remote.push-store/kind-enabled? sub "finished")))
      (is (not (m.remote.push-store/kind-enabled? sub "approval"))))))

(deftest send-push-dispatch-test
  (with-temp-store
    (testing "web-push transport delegates to m.remote.push/send!"
      (let [sent* (atom nil)]
        (with-redefs [m.remote.push/send! (fn [sub vapid payload opts]
                                            (reset! sent* {:sub sub :vapid vapid :payload payload :opts opts})
                                            {:status 201 :gone? false})]
          (let [result (m.remote.push-store/send-push! (assoc (subscription "https://push.example/a") :transport :web-push)
                                                       {:public-key "pk" :private-key "sk" :sub "mailto:x@y.z"}
                                                       "payload"
                                                       {:urgency "high"})]
            (is (= 201 (:status result)))
            (is (= "payload" (:payload @sent*)))
            (is (= {:urgency "high"} (:opts @sent*)))))))
    (testing "unknown transport is a safe no-op"
      (let [result (m.remote.push-store/send-push! (assoc (subscription "https://push.example/a") :transport :carrier-pigeon)
                                                   {} "payload" nil)]
        (is (nil? (:status result)))
        (is (false? (:gone? result)))))))

(deftest notify-all-test
  (with-temp-store
    (m.remote.push-store/add-subscription! (subscription "https://push.example/alive"))
    (m.remote.push-store/add-subscription! (subscription "https://push.example/gone"))
    (testing "sends to all and prunes gone subscriptions"
      (with-redefs [m.remote.push/send! (fn [{:keys [endpoint]} _vapid _payload _opts]
                                          (if (= "https://push.example/gone" endpoint)
                                            {:status 410 :gone? true}
                                            {:status 201 :gone? false}))]
        (m.remote.push-store/notify-all! "{\"kind\":\"test\"}"))
      (is (= ["https://push.example/alive"] (mapv :endpoint (m.remote.push-store/subscriptions)))))
    (testing "send exceptions do not blow up or prune"
      (with-redefs [m.remote.push/send! (fn [_ _ _ _] (throw (ex-info "boom" {})))]
        (m.remote.push-store/notify-all! "{}"))
      (is (= 1 (count (m.remote.push-store/subscriptions)))))
    (testing "unreadable VAPID keys don't throw either, and send nothing"
      (spit (m.remote.push-store/vapid-file) "{not json")
      (let [sent* (atom 0)]
        (with-redefs [m.remote.push/send! (fn [_ _ _ _] (swap! sent* inc) {:status 201 :gone? false})]
          (is (nil? (m.remote.push-store/notify-all! "{}"))))
        (is (zero? @sent*))))))

(deftest notify-chat-event-test
  (testing "the payload carries what the notification shows, clipped"
    (let [sent* (atom nil)]
      (with-redefs [m.remote.push-store/notify-all! (fn [payload kind opts _host]
                                                      (reset! sent* [(json/parse-string payload true) kind opts]))]
        (m.remote.push-store/notify-chat-event! {:env "test"}
                                                {:chat-id "c1" :kind :approval :title (apply str (repeat 100 "t"))
                                                 :workspace (apply str (repeat 90 "w")) :detail (apply str (repeat 200 "x"))
                                                 :host "exp.example"})
        (let [[payload kind opts] @sent*]
          (is (= "approval" kind))
          (is (= {:urgency "high" :ttl 3600} opts) "urgent, and stale after an hour")
          (is (= {:chatId "c1" :kind "approval" :host "exp.example"}
                 (dissoc payload :detail :title :workspace)))
          (is (= 80 (count (:title payload))))
          (is (= (str (apply str (repeat 79 "w")) "\u2026") (:workspace payload)))
          (is (= 120 (count (:detail payload))))
          (is (string/ends-with? (:detail payload) "\u2026"))))))
  (testing "clips by code point, never splitting a surrogate pair"
    (let [sent* (atom nil)
          emoji "\uD83D\uDE00"]
      (with-redefs [m.remote.push-store/notify-all! (fn [payload _kind _opts _host] (reset! sent* (json/parse-string payload true)))]
        (m.remote.push-store/notify-chat-event! {:env "test"} {:chat-id "c1" :kind :question
                                                               :detail (apply str (repeat 130 emoji))})
        (let [detail (:detail @sent*)]
          (is (= (str (apply str (repeat 119 emoji)) "\u2026") detail))))))
  (testing "a question is urgent too"
    (let [sent* (atom nil)]
      (with-redefs [m.remote.push-store/notify-all! (fn [_payload kind opts _host] (reset! sent* [kind opts]))]
        (m.remote.push-store/notify-chat-event! {:env "test"} {:chat-id "c1" :kind :question})
        (is (= ["question" {:urgency "high" :ttl 3600}] @sent*)))))
  (testing "what isn't known isn't sent; finished isn't urgent"
    (let [sent* (atom nil)]
      (with-redefs [m.remote.push-store/notify-all! (fn [payload _kind opts _host] (reset! sent* [(json/parse-string payload true) opts]))]
        (m.remote.push-store/notify-chat-event! {:env "test"} {:chat-id "c1" :kind :finished})
        (is (= [{:chatId "c1" :kind "finished"} {:urgency "normal"}] @sent*)))))
  (testing "runs off-thread outside tests"
    (with-temp-store
      (let [sent (promise)]
        (with-redefs [m.remote.push-store/notify-all! (fn [_ kind _ _] (deliver sent kind))]
          (m.remote.push-store/notify-chat-event! {:chat-id "c1" :kind :finished})
          (is (= "finished" (deref sent 5000 :timeout))))))))

(deftest notify-all-kind-filtering-test
  (with-temp-store
    (m.remote.push-store/add-subscription! (subscription "https://push.example/all"))
    (m.remote.push-store/add-subscription! (assoc (subscription "https://push.example/approval-only")
                                                  :prefs {:kinds ["approval"]}))
    (m.remote.push-store/add-subscription! (assoc (subscription "https://push.example/muted")
                                                  :prefs {:kinds []}))
    (let [sent* (atom [])
          recipients (fn [kind]
                       (reset! sent* [])
                       (with-redefs [m.remote.push/send! (fn [{:keys [endpoint]} _ _ _]
                                                           (swap! sent* conj endpoint)
                                                           {:status 201 :gone? false})]
                         (m.remote.push-store/notify-all! "{}" kind))
                       @sent*)]
      (testing "only subscriptions wanting the kind are notified"
        (is (= ["https://push.example/all"] (recipients "finished")))
        (is (= ["https://push.example/all" "https://push.example/approval-only"]
               (recipients "approval"))))
      (testing "without a kind, every subscription is notified"
        (reset! sent* [])
        (with-redefs [m.remote.push/send! (fn [{:keys [endpoint]} _ _ _]
                                            (swap! sent* conj endpoint)
                                            {:status 201 :gone? false})]
          (m.remote.push-store/notify-all! "{}"))
        (is (= 3 (count @sent*)))))))

(deftest notify-all-host-test
  (with-temp-store
    (m.remote.push-store/add-subscription! (assoc (subscription "https://push.example/a") :host "a.example:7777"))
    (m.remote.push-store/add-subscription! (assoc (subscription "https://push.example/b") :host "b.example:7778"))
    (m.remote.push-store/add-subscription! (subscription "https://push.example/older"))
    (let [recipients (fn [host]
                       (let [sent* (atom [])]
                         (with-redefs [m.remote.push/send! (fn [{:keys [endpoint]} _ _ _]
                                                             (swap! sent* conj endpoint)
                                                             {:status 201 :gone? false})]
                           (m.remote.push-store/notify-all! "{}" "finished" nil host))
                         @sent*))]
      (testing "each server pushes only to the devices it took, as ECAs on a machine share the store"
        (is (= ["https://push.example/a" "https://push.example/older"] (recipients "a.example:7777")))
        (is (= ["https://push.example/b" "https://push.example/older"] (recipients "b.example:7778"))))
      (testing "a subscription stored before it recorded its host, or no host, reaches every server"
        (is (= ["https://push.example/older"] (recipients "c.example:7779")))
        (is (= 3 (count (recipients nil))))))))

(deftest notify-chat-event-host-test
  (testing "the event's host picks the subscriptions"
    (let [sent* (atom nil)]
      (with-redefs [m.remote.push-store/notify-all! (fn [_payload _kind _opts host] (reset! sent* host))]
        (m.remote.push-store/notify-chat-event! {:env "test"} {:chat-id "c1" :kind :finished :host "a.example:7777"})
        (is (= "a.example:7777" @sent*))))))
