(ns eca.client-http-test
  (:require [clojure.test :refer [deftest is testing]]
            [eca.client-http :as client]
            [eca.client-test-helpers :refer [multipart-parts with-proxy *proxy-host* *proxy-port*]]
            [eca.config :as config]
            [eca.logger :as logger]
            [hato.client :as hato]
            [hato.middleware :as middleware]
            [matcher-combinators.test :refer [match?]])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.io IOException]
           [java.net InetSocketAddress Proxy ProxySelector URI]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent CompletableFuture]
           [java.util.zip GZIPOutputStream]))

(set! *warn-on-reflection* true)

(def ^:private tls-via-plaintext-proxy-error
  "How the JDK reports a TLS handshake reaching the plaintext test proxy: an
  unrecognized SSL message or, e.g. on macOS with JDK 25, a reset connection."
  #"Unrecognized SSL message, plaintext connection\?|Remote host terminated the handshake")

(deftest hato-client-make-test
  (testing "proxy http setup"
    (with-proxy {}
      (fn [_req]
        {:status 200
         :body "hello"})

      (let [client (client/hato-client-make {:eca.client-http/proxy-http {:host *proxy-host*
                                                                          :port *proxy-port*}})
            response (hato/post
                      "http://localhost:99/now"
                      {:http-client client})]
        (is (= {:uri "http://localhost:99/now",
                :status 200,
                :body "hello",
                :version :http-1.1
                :request {:user-info nil,
                          :http-client {},
                          :headers {"accept-encoding" "gzip, deflate"},
                          :server-port 99,
                          :url "http://localhost:99/now",
                          :uri "/now",
                          :server-name "localhost",
                          :query-string nil,
                          :scheme :http,
                          :request-method :post}}
               (-> response
                   (select-keys  [:uri :status :body :version :request])
                   (update-in [:request :http-client] dissoc :proxy)
                   (update-in [:request] dissoc :http-request)))))))

  (testing "Handles both HTTP and HTTPS proxies and selects based on URI scheme"
    (let [reqs* (atom [])]
      (with-proxy {}
        (fn [req]
          (swap! reqs* conj req)
          {:status 200 :body (:uri req)})

        (let [client (client/hato-client-make {:eca.client-http/proxy-http {:host *proxy-host* :port *proxy-port*}
                                               :eca.client-http/proxy-https {:host *proxy-host* :port *proxy-port*}})]
          ;; HTTP request
          (let [http-resp (hato/post "http://localhost:99/http" {:http-client client})]
            (is (= 200 (:status http-resp)))
            (is (= "/http" (:body http-resp))))

          ;; HTTPS request
          (is (thrown-with-msg? ;; expected as we only testing rerouting through proxy
               Exception
               tls-via-plaintext-proxy-error (hato/post "https://localhost/https" {:http-client client})))
          (let [req2 (second @reqs*)]
            (is (= {:method "CONNECT" :uri "localhost:443"} (select-keys  req2 [:method :uri]))))))))

  (testing "Includes an authenticator when proxy username and password are provided"
    (with-proxy {:user "u" :pass "p"}
      (fn [req] {:status 200 :body (:uri req)})
      (let [client (client/hato-client-make {:eca.client-http/proxy-http {:host *proxy-host* :port *proxy-port* :username "u" :password "p"}})
            response (hato/post "http://localhost:99/auth" {:http-client client})]
        (is (= 200 (:status response)))
        (is (= "/auth" (:body response))))))

  (testing "Includes an authenticator when proxy username and password are provided (HTTPS)"
    (let [req* (atom nil)]
      (with-proxy {:user "us" :pass "ps"}
        (fn [req]
          (reset! req* req)
          {:status 200 :body (:uri req)})
        (let [client (client/hato-client-make {:eca.client-http/proxy-https {:host *proxy-host* :port *proxy-port* :username "us" :password "ps"}})]
          (is (thrown-with-msg?
               Exception
               tls-via-plaintext-proxy-error (hato/post "https://localhost/auth" {:http-client client})))
          (is (= {:method "CONNECT" :uri "localhost:443"} (select-keys @req* [:method :uri])) @req*)))))

  (testing "Rejects requests when proxy username and password are incorrect"
    (with-proxy {:user "correct-user" :pass "correct-pass"}
      (fn [req]
        {:status 200 :body (:uri req)})
      (let [client (client/hato-client-make
                    {:eca.client-http/proxy-http
                     {:host *proxy-host*
                      :port *proxy-port*
                      :username "wrong-user"
                      :password "wrong-pass"}})]
        (is (thrown-with-msg? ;; expected as we only testing rerouting through proxy
             IOException
             #"too many authentication attempts"
             (hato/post "http://localhost:99/fail-auth" {:http-client client}))))))

  (testing "Rejects requests when proxy username and password are incorrect (HTTPS)"
    (let [req* (atom nil)]
      (with-proxy {:user "correct-user" :pass "correct-pass"}
        (fn [req]
          (reset! req* req)
          {:status 200 :body (:uri req)})
        (let [client (client/hato-client-make
                      {:eca.client-http/proxy-https
                       {:host *proxy-host*
                        :port *proxy-port*
                        :username "wrong-user"
                        :password "wrong-pass"}})]
          ;; it throws a very intrinsic exception when proxy authentication fails using https BASIC authentication:
          ;;   Caused by: java.lang.NullPointerException: Cannot invoke "jdk.internal.net.http.ExchangeImpl.cancel(java.io.IOException)" because "exch.exchImpl" is null ...
          (is (thrown? ;; expected as we only testing rerouting through proxy
               Exception
               (hato/post "https://localhost/fail-auth" {:http-client client})))
          (is (nil? @req*))))))

  (testing "uses shared proxy credentials when both HTTP and HTTPS credentials match"
    (let [reqs* (atom [])]
      (with-proxy {:user "u" :pass "p"}
        (fn [req]
          (swap! reqs* conj req)
          {:status 200 :body (:uri req)})

        (let [client (client/hato-client-make
                      {:eca.client-http/proxy-http
                       {:host *proxy-host* :port *proxy-port* :username "u" :password "p"}
                       :eca.client-http/proxy-https
                       {:host *proxy-host* :port *proxy-port* :username "u" :password "p"}})]

          ;; HTTP request uses proxy + creds
          (let [resp (hato/post "http://localhost:99/http" {:http-client client})]
            (is (= 200 (:status resp)))
            (is (= "/http" (:body resp))))

          ;; HTTPS request routes via CONNECT using same creds
          (is (thrown-with-msg?
               Exception
               tls-via-plaintext-proxy-error
               (hato/post "https://localhost/https" {:http-client client})))

          (is (= {:method "CONNECT" :uri "localhost:443"}
                 (select-keys (second @reqs*) [:method :uri])))))))

  (testing "rejects mismatched proxy credentials without disclosing either password"
    (let [logs* (atom [])
          opts {:eca.client-http/proxy-http {:host "localhost" :port 8080 :username "u1" :password "private-http"}
                :eca.client-http/proxy-https {:host "localhost" :port 8080 :username "u2" :password "private-https"}}]
      (with-redefs [logger/debug (fn [& args] (swap! logs* conj args))]
        (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be identical" (client/hato-client-make opts)))]
          (is (not (re-find #"private-" (pr-str e))))
          (is (not (re-find #"private-" (str @logs*)))))))))

(deftest hato-client-global-setup-tests
  (testing "Hato uses a system proxy through *hato-http-client*"
    (with-proxy {}
      (fn [req]
        {:status 200
         :body (str "proxied:" (:uri req))})

      ;; Override get-env to simulate HTTP/HTTPS proxy variables
      (with-redefs [config/get-env (fn [env]
                                     (case env
                                       "http_proxy"  (str "http://" *proxy-host* ":" *proxy-port*)
                                       nil))]
        (try
          (client/hato-client-global-setup! {:timeout 1000})

          ;; Make a request using the global client
          (let [resp (hato/get "http://localhost:99/test" {:http-client client/*hato-http-client*})]
            (is (= 200 (:status resp)))
            (is (= "proxied:/test" (:body resp))))

          (finally
            (alter-var-root #'client/*hato-http-client* (constantly nil)))))))

  (testing "Hato uses an HTTPS system proxy through *hato-http-client*"
    (let [req* (atom nil)]
      (with-proxy {}
        (fn [req]
          (reset! req* req)
          {:status 200
           :body (:uri req)})

        (with-redefs [config/get-env (fn [env]
                                       (case env
                                         "https_proxy" (str "http://" *proxy-host* ":" *proxy-port*)
                                         nil))]
          (try
            (client/hato-client-global-setup! {:timeout 1000})

            (is (thrown-with-msg? ;; expected as we only testing rerouting through proxy
                 Exception
                 tls-via-plaintext-proxy-error (hato/get "https://localhost/test" {:http-client client/*hato-http-client*})))
            (is (= {:method "CONNECT" :uri "localhost:443"} (select-keys @req* [:method :uri])))

            (finally
              (alter-var-root #'client/*hato-http-client* (constantly nil)))))))))

(deftest multipart-request-test
  (testing "encodes the parts into bytes, with their content type"
    (let [request (client/multipart-request
                   {:headers {"Authorization" "Bearer k"}
                    :multipart [{:name "file" :content (.getBytes "fake-audio") :file-name "audio.wav" :content-type "audio/wav"}
                                {:name "model" :content "gpt-transcribe"}]
                    :as :string})]
      (is (match? {:headers {"Authorization" "Bearer k"
                             "content-type" #"^multipart/form-data; boundary=\w+$"}
                   :body bytes?
                   :as :string}
                  request))
      (is (not (contains? request :multipart)))
      (is (= [{:name "file" :file-name "audio.wav" :content-type "audio/wav" :content "fake-audio"}
              {:name "model" :content-type "text/plain; charset=UTF-8" :content "gpt-transcribe"}]
             (multipart-parts request)))))

  (testing "a request without parts stays as it is"
    (is (= {:headers {"a" "b"} :body "x"} (client/multipart-request {:headers {"a" "b"} :body "x"}))))

  (testing "the parts arrive whole when the client sends them again, with an authenticating proxy's credentials"
    (let [req* (atom nil)]
      (with-proxy {:user "u" :pass "p"}
        (fn [req]
          (reset! req* req)
          {:status 200 :body "ok"})
        (let [client (client/hato-client-make {:eca.client-http/proxy-http {:host *proxy-host* :port *proxy-port*
                                                                            :username "u" :password "p"}})
              request (client/multipart-request
                       {:http-client client
                        :multipart [{:name "file" :content (.getBytes "fake-audio") :file-name "audio.wav" :content-type "audio/wav"}
                                    {:name "model" :content "gpt-transcribe"}]})
              response (hato/post "http://localhost:99/upload" request)]
          (is (= 200 (:status response)))
          (is (= "/upload" (:uri @req*)))
          (is (= (String. ^bytes (:body request) StandardCharsets/UTF_8) (:body @req*))))))))

(deftest stale-connection-retry-property-test
  (let [prop "jdk.httpclient.enableAllMethodRetry"
        original (System/getProperty prop)]
    (try
      (testing "global setup enables JDK all-method retry when unset"
        (System/clearProperty prop)
        (client/hato-client-global-setup! {})
        (is (= "true" (System/getProperty prop))))

      (testing "respects a value already set by the user"
        (System/setProperty prop "false")
        (client/hato-client-global-setup! {})
        (is (= "false" (System/getProperty prop))))
      (finally
        (if original
          (System/setProperty prop original)
          (System/clearProperty prop))
        (alter-var-root #'client/*hato-http-client* (constantly nil))))))
#_(hato-client-global-setup-tests)

(defn- loopback-server
  "Start a loopback HTTP endpoint that records requests and identifies its route."
  ^HttpServer [route requests]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (with-open [^HttpExchange exchange exchange]
                          (swap! requests conj [route (str (.getRequestURI exchange))])
                          (let [body (.getBytes ^String route java.nio.charset.StandardCharsets/UTF_8)]
                            (.sendResponseHeaders exchange 200 (alength body))
                            (.write (.getResponseBody exchange) body))))))
    (.start server)
    server))

(deftest stream-headers-before-gzip-body-test
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        headers (promise)
        release (promise)]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (with-open [^HttpExchange exchange exchange]
                          (.set (.getResponseHeaders exchange) "Content-Encoding" "gzip")
                          (.sendResponseHeaders exchange 200 0)
                          (.flush (.getResponseBody exchange))
                          (deliver headers true)
                          (deref release 10000 nil)
                          (with-open [out (GZIPOutputStream. (.getResponseBody exchange))]
                            (.write out (.getBytes "ok" StandardCharsets/UTF_8)))))))
    (.start server)
    (try
      (let [url (str "http://127.0.0.1:" (.getPort (.getAddress server)))
            opts {:as :stream :middleware (client/stream-middleware nil 1)}
            result (future (with-open [^java.io.InputStream body (:body (hato/post url opts))]
                             (slurp body)))]
        (is (true? (deref headers 5000 false)))
        (is (= :waiting (deref result 1600 :waiting)) "gzip data may arrive after the header deadline")
        (deliver release true)
        (is (= "ok" (deref result 5000 :timeout))))
      (finally
        (deliver release true)
        (.stop server 0)))))

(deftest stop-during-gzip-header-test
  ;; A completed HTTP future can run Hato's response callback on the caller itself.
  (let [reading (promise)
        closed (promise)
        body (proxy [java.io.InputStream] []
               (read [] (deliver reading true) (deref closed 10000 nil) -1)
               (close [] (deliver closed true)))
        response {:status 200 :headers {"content-encoding" "gzip"} :body body}]
    (with-redefs [hato/request* (fn [_ respond _]
                                 (CompletableFuture/completedFuture (respond response)))]
      (try
        (let [result (future
                       (try
                         (hato/post "http://localhost/" {:as :stream
                                                        :middleware (client/stream-middleware #(realized? reading) 0)})
                         (catch Exception e (ex-data e))))]
          (is (true? (deref reading 3000 false)))
          (is (= {:silent? true} (deref result 2000 :blocked)))
          (is (realized? closed)))
        (finally
          (deliver closed true))))))

(deftest stop-racing-response-test
  (let [stopped? (atom true)
        closed? (atom false)
        body (proxy [java.io.InputStream] [] (close [] (reset! closed? true)))
        post! #(hato/post "http://localhost/" {:as :stream
                                              :middleware (client/stream-middleware (fn [] @stopped?) 0)})]
    (with-redefs [hato/request* (fn [_ respond _]
                                 (reset! stopped? true)
                                 (CompletableFuture/completedFuture (respond {:status 200 :body body})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cancelled" (post!)))
      (is (false? @closed?) "an already stopped prompt sends no request")
      (reset! stopped? false)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cancelled" (post!)))
      (is @closed? "Stop closes a response that has already won the race with cancellation"))
    (testing "Stop also closes the decoder, not just its input"
      (reset! stopped? false)
      (reset! closed? false)
      (with-redefs [hato/request* (fn [_ respond _]
                                   (CompletableFuture/completedFuture
                                    (respond {:status 200 :headers {"content-encoding" "gzip"}
                                              :body (java.io.ByteArrayInputStream. (byte-array 0))})))
                    middleware/gunzip (fn [_] (reset! stopped? true) body)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cancelled" (post!)))
        (is @closed?)))))

(deftest no-proxy-loopback-test
  (let [requests (atom [])
        destination (loopback-server "destination" requests)
        proxy-server (loopback-server "proxy" requests)
        destination-url (str "http://127.0.0.1:" (.getPort (.getAddress destination)) "/route")
        proxy-url (str "http://127.0.0.1:" (.getPort (.getAddress proxy-server)))
        original client/*hato-http-client*]
    (try
      (doseq [[label env route host]
              [["absent" {} "proxy"]
               ["nonmatching" {"no_proxy" "other.example"} "proxy"]
               ["matching hostname" {"no_proxy" "LOCALHOST"} "destination" "localhost"]
               ["matching IP" {"no_proxy" "127.0.0.1"} "destination"]
               ["uppercase fallback" {"NO_PROXY" "127.0.0.1"} "destination"]
               ["lowercase wins" {"no_proxy" "other.example" "NO_PROXY" "127.0.0.1"} "proxy"]
               ["lowercase matching wins" {"no_proxy" "127.0.0.1" "NO_PROXY" "other.example"} "destination"]
               ["empty lowercase wins" {"no_proxy" "" "NO_PROXY" "*"} "proxy"]
               ["trim entries" {"no_proxy" " , other.example, 127.0.0.1 , "} "destination"]
               ["wildcard" {"no_proxy" "*"} "destination"]
               ["port qualifier unsupported" {"no_proxy" (str "127.0.0.1:" (.getPort (.getAddress destination)))} "proxy"]
               ["CIDR unsupported" {"no_proxy" "127.0.0.0/8"} "proxy"]]]
        (testing label
          (reset! requests [])
          (with-redefs [config/get-env (merge {"http_proxy" proxy-url} env)]
            (client/hato-client-global-setup! {:connect-timeout 2000})
            (let [url (if host
                        (str "http://" host ":" (.getPort (.getAddress destination)) "/route")
                        destination-url)
                  response (hato/get url {:http-client client/*hato-http-client* :timeout 2000})]
              (is (= 200 (:status response)))
              (is (= route (:body response)))
              (is (= [[route (if (= route "proxy") url "/route")]] @requests))))))
      (finally
        (alter-var-root #'client/*hato-http-client* (constantly original))
        (.stop proxy-server 0)
        (.stop destination 0)))))

(deftest no-proxy-host-matching-test
  ;; These select a route without resolving the synthetic hostnames or using TLS.
  (doseq [scheme ["http" "https"]
          [no-proxy host direct?]
          [["internal.example" "internal.example" true]
           ["internal.example" "api.internal.example" true]
           [".internal.example" "internal.example" true]
           [".internal.example" "api.internal.example" true]
           ["INTERNAL.EXAMPLE" "API.INTERNAL.EXAMPLE" true]
           ["internal.example" "notinternal.example" false]
           ["internal.example" "internal.example.evil.test" false]
           ["internal.example:8443" "internal.example" false]
           ["*.internal.example" "api.internal.example" false]
           ["*" "any.example" true]
           ["other.example,*" "any.example" false]
           ["" "internal.example" false]
           ["0.0.1" "127.0.0.1" false]
           ["::1" "[::1]" true]]]
    (testing (str scheme " " no-proxy " -> " host)
      (let [original client/*hato-http-client*]
        (try
          (with-redefs [config/get-env {"http_proxy" "http://127.0.0.1:8888"
                                        "https_proxy" "http://127.0.0.1:8888"
                                        "no_proxy" no-proxy}]
            (client/hato-client-global-setup! {})
            (let [selector ^ProxySelector (:proxy client/*hato-http-client*)
                  proxies (.select selector (URI. (str scheme "://" host ":8443/path")))]
              (is (= direct? (= [Proxy/NO_PROXY] proxies)))))
          (finally
            (alter-var-root #'client/*hato-http-client* (constantly original))))))))
