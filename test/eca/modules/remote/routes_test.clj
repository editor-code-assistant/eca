(ns eca.modules.remote.routes-test
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.cache :as cache]
   [eca.config :as config]
   [eca.modules.remote.routes :as m.remote.routes]
   [eca.modules.transcription :as m.transcription]
   [eca.server :as server]
   [eca.test-helper :as h]
   [matcher-combinators.test :refer [match?]]))

(h/reset-components-before-test)

(defn- app [& [opts]]
  (let [c (h/components)]
    (m.remote.routes/create-handler (assoc c
                                           :config (config/all @(:db* c))
                                           :call-method (partial #'server/call-method c))
                                    (merge {:token "tok" :sse-connections* (atom #{})}
                                           opts))))

(defn- request [method uri & [body]]
  (cond-> {:request-method method :uri uri :headers {"authorization" "Bearer tok"}}
    body (assoc :body (java.io.ByteArrayInputStream. (.getBytes ^String (json/generate-string body) "UTF-8")))))

(deftest root-route-test
  (doseq [[kind private?] [["a non-private host, like a Tailscale IP" false]
                           ["a private LAN host" true]]]
    (testing (str "GET / needs no token and never reveals the password, for " kind)
      (swap! (h/db*) assoc :remote-private-host? private?)
      (let [handler (app {:token "s3cr3t-pass"})
            response (handler {:request-method :get :uri "/" :headers {}})]
        (is (= 302 (:status response)))
        (is (= "https://eca.dev/config/remote" (get-in response [:headers "Location"])))
        (is (not (string/includes? (pr-str response) "s3cr3t-pass")))
        (testing "while the API still needs it"
          (is (= 401 (:status (handler {:request-method :get :uri "/api/v1/session" :headers {}})))))))))

(deftest web-client-routes-test
  (swap! (h/db*) assoc-in [:chats "c1"] {:id "c1"
                                         :status :running
                                         :messages [{:role "user" :content [{:type :text :text "hi"}] :content-id "u1"}]})
  (let [handler (app)
        status (fn [& args] (:status (handler (apply request args))))]
    (testing "the routes web.eca.dev calls reach their handlers"
      (is (= 204 (status :post "/api/v1/chats/c1/steer" {:message "x"})))
      (is (= 204 (status :delete "/api/v1/chats/c1/steer")))
      (is (= 204 (status :post "/api/v1/chats/c1/flag" {:contentId "u1" :text "f"})))
      (is (= 204 (status :delete "/api/v1/chats/c1/flag/f1")))
      (is (= 200 (status :post "/api/v1/chats/c1/fork" {:contentId "u1"})))
      (is (= 200 (status :get "/api/v1/jobs")))
      (is (= 200 (status :get "/api/v1/jobs/job-1/output")))
      (is (= 200 (status :post "/api/v1/jobs/job-1/kill"))))
    (testing "other methods on those paths are unknown routes"
      (is (= 404 (status :get "/api/v1/chats/c1/steer")))
      (is (= 404 (status :post "/api/v1/chats/c1/flag/f1")))
      (is (= 404 (status :get "/api/v1/jobs/job-1/kill"))))
    (testing "they need the token"
      (is (= 401 (:status (handler (dissoc (request :get "/api/v1/jobs") :headers))))))))

(deftest transcribe-route-test
  (let [handler (app)
        transcribe (fn [body & [headers]]
                     (let [response (handler (cond-> (request :post "/api/v1/transcribe" body)
                                               headers (assoc :headers headers)))]
                       [(:status response) (some-> (:body response) (json/parse-string true))]))]
    (testing "POST /api/v1/transcribe answers the recording's text"
      (with-redefs [m.transcription/transcribe (constantly {:text "hi" :provider "openai"})]
        (is (match? [200 {:text "hi" :provider "openai"}]
                    (transcribe {:audio "UklGRg==" :mimeType "audio/wav" :chatId "c1"})))))
    (testing "a module error is a 422 with its message"
      (is (match? [422 {:error {:code "transcription_failed" :message string?}}]
                  (transcribe {:audio "UklGRg==" :mimeType "video/x-nope"}))))
    (testing "other methods are unknown routes"
      (is (= 404 (:status (handler (request :get "/api/v1/transcribe"))))))
    (testing "it needs the token"
      (is (= 401 (first (transcribe {:audio "UklGRg==" :mimeType "audio/wav"} {})))))
    (testing "with eca/transcription off, 404 method_not_found"
      (reset! config/initialization-config* {:pureConfig true :modules {:eca/transcription {:enabled false}}})
      (config/clear-cache!)
      (is (match? [404 {:error {:code "method_not_found"}}]
                  (transcribe {:audio "UklGRg==" :mimeType "audio/wav"}))))))

(deftest push-routes-test
  (let [dir (str (java.nio.file.Files/createTempDirectory "eca-push-test" (make-array java.nio.file.attribute.FileAttribute 0)))
        handler (app)
        status (fn [& args] (:status (handler (apply request args))))]
    (with-redefs [cache/global-dir (constantly dir)]
      (testing "the push routes reach their handlers"
        (is (= 200 (status :get "/api/v1/push/vapid-public-key")))
        (is (= 200 (status :get "/api/v1/push/config")))
        (is (= 400 (status :post "/api/v1/push/subscribe" {:endpoint "https://push.example/a"}))
            "the subscribe handler validates the subscription")
        (is (= 204 (status :delete "/api/v1/push/subscribe" {:endpoint "https://push.example/a"}))))
      (testing "other methods on those paths are unknown routes"
        (is (= 404 (status :post "/api/v1/push/vapid-public-key")))
        (is (= 404 (status :delete "/api/v1/push/config")))
        (is (= 404 (status :get "/api/v1/push/subscribe"))))
      (testing "they need the token"
        (is (= 401 (:status (handler (dissoc (request :get "/api/v1/push/vapid-public-key") :headers)))))
        (is (= 401 (:status (handler (dissoc (request :post "/api/v1/push/subscribe" {}) :headers)))))))))
