(ns eca.llm-util-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.config :as config]
   [eca.llm-util :as llm-util]
   [eca.logger :as logger]
   [eca.secrets :as secrets]
   [matcher-combinators.test :refer [match?]])
  (:import
   [java.io ByteArrayInputStream EOFException IOException]
   [java.net ConnectException SocketException SocketTimeoutException UnknownHostException]
   [javax.net.ssl SSLException SSLHandshakeException]))

(deftest llm-debug-logging-test
  (let [renders* (atom 0)
        payload (reify Object (toString [_] (swap! renders* inc) "test-payload"))
        log! (fn []
               (llm-util/log-request "test" "rid" "https://example.com/api?key=private-query" payload
                                     {"authorization" "private-token" "X-Custom-Key" "private-key"})
               (llm-util/log-response "test" "rid" "delta" payload))]
    (with-redefs [logger/debug-enabled? (constantly false)]
      (log!)
      (is (zero? @renders*)))
    (let [logs* (atom [])]
      (with-redefs [logger/debug-enabled? (constantly true)
                    logger/debug (fn [_ msg] (swap! logs* conj msg))]
        (log!))
      (is (= 2 (count @logs*)))
      (is (every? #(string/includes? % "test-payload") @logs*))
      (is (string/includes? (first @logs*) "X-Custom-Key"))
      (is (not (string/includes? (str @logs*) "private-"))))))

(deftest event-data-seq-test
  (testing "when there is a event line and another data line"
    (with-open [r (io/reader (ByteArrayInputStream. (.getBytes (str "event: foo.bar\n"
                                                                    "data: {\"type\": \"foo.bar\"}\n"
                                                                    "\n"
                                                                    "event: foo.baz\n"
                                                                    "data: {\"type\": \"foo.baz\"}"))))]
      (is (match?
           [["foo.bar" {:type "foo.bar"}]
            ["foo.baz" {:type "foo.baz"}]]
           (llm-util/event-data-seq r)))))
  (testing "when there is no event line, only a data line"
    (with-open [r (io/reader (ByteArrayInputStream. (.getBytes (str "data: {\"type\": \"foo.bar\"}\n"
                                                                    "\n"
                                                                    "data: {\"type\": \"foo.baz\"}"))))]
      (is (match?
           [["foo.bar" {:type "foo.bar"}]
            ["foo.baz" {:type "foo.baz"}]]
           (llm-util/event-data-seq r)))))
  (testing "when there is no event line, only a data line with the content directly in each line"
    (with-open [r (io/reader (ByteArrayInputStream. (.getBytes (str "{\"bar\": \"baz\"}\n"
                                                                    "{\"bar\": \"foo\"}"))))]
      (is (match?
           [["data" {:bar "baz"}]
            ["data" {:bar "foo"}]]
           (llm-util/event-data-seq r)))))
  (testing "Ignore [DONE] when exists"
    (with-open [r (io/reader (ByteArrayInputStream. (.getBytes (str "data: {\"type\": \"foo.bar\"}\n"
                                                                    "\n"
                                                                    "data: {\"type\": \"foo.baz\"}\n"
                                                                    "\n"
                                                                    "data: [DONE]\n"))))]
      (is (match?
           [["foo.bar" {:type "foo.bar"}]
            ["foo.baz" {:type "foo.baz"}]]
           (llm-util/event-data-seq r)))))
  (testing "when no extra space after data:"
    (with-open [r (io/reader (ByteArrayInputStream. (.getBytes (str "data:{\"type\": \"foo.bar\"}\n"
                                                                    "\n"
                                                                    "data:{\"type\": \"foo.baz\"}\n"
                                                                    "\n"
                                                                    "data:[DONE]\n"))))]
      (is (match?
           [["foo.bar" {:type "foo.bar"}]
            ["foo.baz" {:type "foo.baz"}]]
           (llm-util/event-data-seq r)))))
  (testing "when no extra space after event: (moonshot/kimi format)"
    (with-open [r (io/reader (ByteArrayInputStream. (.getBytes (str "event:content_block_start\n"
                                                                    "data:{\"type\":\"content_block_start\",\"index\":0}\n"
                                                                    "\n"
                                                                    "event:content_block_delta\n"
                                                                    "data:{\"type\":\"content_block_delta\",\"index\":0}\n"
                                                                    "\n"
                                                                    "event:message_delta\n"
                                                                    "data:{\"type\":\"message_delta\"}"))))]
      (is (match?
           [["content_block_start" {:type "content_block_start" :index 0}]
            ["content_block_delta" {:type "content_block_delta" :index 0}]
            ["message_delta" {:type "message_delta"}]]
           (llm-util/event-data-seq r)))))
  (testing "a JSON array over several lines without data:, as Google ends a stream that failed"
    (let [event "data: {\"type\": \"foo.bar\"}\n\n"
          error-array (str "[{\n"
                           "  \"error\": {\n"
                           "    \"code\": 504,\n"
                           "    \"message\": \"Deadline expired [1] before {operation} could complete.\",\n"
                           "    \"status\": \"DEADLINE_EXCEEDED\"\n"
                           "  }\n"
                           "}\n"
                           "]")
          events (fn [^String s]
                   (with-open [r (java.io.BufferedReader. (java.io.StringReader. s))]
                     (vec (llm-util/event-data-seq r))))
          expected [["foo.bar" {:type "foo.bar"}]
                    ["data" [{:error {:code 504
                                      :message "Deadline expired [1] before {operation} could complete."
                                      :status "DEADLINE_EXCEEDED"}}]]]]
      (is (= expected (events (str event error-array))))
      (testing "events after it are still read"
        (is (= (conj expected ["foo.baz" {:type "foo.baz"}])
               (events (str event error-array "\n\ndata: {\"type\": \"foo.baz\"}\n\n")))))
      (testing "one cut before its end gives no event"
        (is (= [["foo.bar" {:type "foo.bar"}]]
               (events (str event "[{\n  \"error\": {\n    \"code\": 504,\n"))))))))

(deftest event-data-seq-stop-on-done-test
  (let [sse (str "data: {\"type\":\"before\"}\n\n"
                 "data: [DONE]\n\n"
                 "data: {\"type\":\"after\"}\n\n")]
    (testing "default behavior still skips DONE and reads subsequent events"
      (with-open [r (java.io.BufferedReader. (java.io.StringReader. sse))]
        (is (= [["before" {:type "before"}] ["after" {:type "after"}]]
               (vec (llm-util/event-data-seq r))))))
    (testing "opt-in stops at DONE"
      (with-open [r (java.io.BufferedReader. (java.io.StringReader. sse))]
        (is (= [["before" {:type "before"}]]
               (vec (llm-util/event-data-seq r :stop-on-done? true))))))))

(deftest parse-tool-call-arguments-test
  (testing "valid JSON gives only the parsed arguments"
    (is (= {:arguments {"path" "/tmp/a" "lines" [1 2]}}
           (llm-util/parse-tool-call-arguments "{\"path\":\"/tmp/a\",\"lines\":[1,2]}"))))
  (testing "no text gives no arguments, as sent for a tool without parameters"
    (is (= {:arguments nil} (llm-util/parse-tool-call-arguments "")))
    (is (= {:arguments nil} (llm-util/parse-tool-call-arguments nil))))
  (testing "invalid JSON never throws: empty arguments and an error for the LLM"
    (let [text "{\"summary\":\"Done so far</summary>"
          {:keys [arguments arguments-error]} (llm-util/parse-tool-call-arguments text)]
      (is (= {} arguments))
      (is (string/starts-with? arguments-error "Unexpected end-of-input"))
      (is (string/ends-with? arguments-error (str "The arguments ended with: " text)))
      (is (not (string/includes? arguments-error "\n"))
          "only the first line of the parser message, without its source location")))
  (testing "text after the JSON is an error, not dropped"
    (doseq [text ["{\"path\":\"/a\"} - invalid. Let me call it properly."
                  "{\"path\":\"/a\"}{\"path\":\"/b\"}"
                  "{} {\"path\":\"/a\"}"
                  "{\"path\":\"/a\"}}"]]
      (is (match? {:arguments {} :arguments-error string?}
                  (llm-util/parse-tool-call-arguments text))
          text)))
  (testing "blank space around the JSON is fine"
    (is (= {:arguments {"path" "/a"}} (llm-util/parse-tool-call-arguments " {\"path\":\"/a\"}\n")))
    (is (= {:arguments nil} (llm-util/parse-tool-call-arguments " \n"))))
  (testing "only the end of long arguments is returned"
    (let [text (str "{\"content\":\"" (apply str (repeat 500 "a")) " the end")
          {:keys [arguments-error]} (llm-util/parse-tool-call-arguments text)]
      (is (string/ends-with? arguments-error
                             (str "The arguments ended with: ..." (subs text (- (count text) 200))))))))

;; 301x7 images from ImageMagick, e.g. `magick -size 301x7 xc:red -strip png:- | base64 -w0`.
(def ^:private images-301x7
  {"PNG" "iVBORw0KGgoAAAANSUhEUgAAAS0AAAAHAQMAAABnbYlJAAAAA1BMVEX/AAAZ4gk3AAAADUlEQVQY02NgGAUoAAABEQAB7vUvWgAAAABJRU5ErkJggg=="
   "JPEG with a comment segment before its frame header"
   "/9j/4AAQSkZJRgABAQAAAQABAAD//gAhc2VnbWVudCBiZWZvcmUgdGhlIGZyYW1lIGhlYWRlcv/bAEMAEAsMDgwKEA4NDhIREBMYKBoYFhYYMSMlHSg6Mz08OTM4N0BIXE5ARFdFNzhQbVFXX2JnaGc+TXF5cGR4XGVnY//bAEMBERISGBUYLxoaL2NCOEJjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY//AABEIAAcBLQMBIgACEQEDEQH/xAAVAAEBAAAAAAAAAAAAAAAAAAAABf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAWAQEBAQAAAAAAAAAAAAAAAAAABQb/xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oADAMBAAIRAxEAPwCKAlt4AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/9k="
   "progressive JPEG"
   "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABALDA4MChAODQ4SERATGCgaGBYWGDEjJR0oOjM9PDkzODdASFxOQERXRTc4UG1RV19iZ2hnPk1xeXBkeFxlZ2P/2wBDARESEhgVGC8aGi9jQjhCY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2P/wgARCAAHAS0DASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAT/xAAWAQEBAQAAAAAAAAAAAAAAAAAABAX/2gAMAwEAAhADEAAAAYhLvAAAAAAAAAAAAAAAAAAf/8QAFBABAAAAAAAAAAAAAAAAAAAAUP/aAAgBAQABBQIb/8QAFBEBAAAAAAAAAAAAAAAAAAAAQP/aAAgBAwEBPwEf/8QAFBEBAAAAAAAAAAAAAAAAAAAAQP/aAAgBAgEBPwEf/8QAFBABAAAAAAAAAAAAAAAAAAAAUP/aAAgBAQAGPwIb/8QAFBABAAAAAAAAAAAAAAAAAAAAUP/aAAgBAQABPyEb/9oADAMBAAIAAwAAABAAAAAAAAAAAAAAAAAAAD//xAAUEQEAAAAAAAAAAAAAAAAAAABA/9oACAEDAQE/EB//xAAUEQEAAAAAAAAAAAAAAAAAAABA/9oACAECAQE/EB//xAAUEAEAAAAAAAAAAAAAAAAAAABQ/9oACAEBAAE/EBv/2Q=="
   "GIF" "R0lGODlhLQEHAPAAAP8AAAAAACH5BAAAAAAALAAAAAAtAQcAAAIuhI+py+0Po5y02ouz3rz7D4biSJbmiabqyrbuC8fyTNf2jef6zvf+DwwKh8RPAQA7"
   "lossy WebP (VP8)"
   "UklGRlgAAABXRUJQVlA4IEwAAAAQBACdASotAQcAPtFor1KoJiQioagBABoJaQDSJoAADbPekgQIECA+AAD+6zb/9CbHtRX//Qk/+Js/4mz4NscDMh8syHyzIfLMh0gA"
   "lossless WebP (VP8L)" "UklGRiIAAABXRUJQVlA4TBUAAAAvLIEBAAcQ/Y/+B4CE8H+9GNH/FAEA"
   "extended WebP (VP8X)"
   "UklGRoIAAABXRUJQVlA4WAoAAAAQAAAALAEABgAAQUxQSBAAAAABB1DAiAgACeH/ejGi/ykCVlA4IEwAAAAQBACdASotAQcAPtFor1KoJiQioagBABoJaQDSJoAADbPekgQIECA+AAD+6zb/9CbHtRX//Qk/+Js/4mz4NscDMh8syHyzIfLMh0gA"})

(deftest base64-image-size-test
  (testing "reads width and height from the header of each supported format"
    (doseq [[label b64] images-301x7]
      (is (= [301 7] (llm-util/base64-image-size b64)) label)))
  (testing "base64 with line breaks, as MIME encoders write it"
    (let [jpeg (get images-301x7 "JPEG with a comment segment before its frame header")]
      (is (= [301 7] (llm-util/base64-image-size
                      (string/join "\r\n" (map string/join (partition-all 76 jpeg))))))))
  (testing "nil when there is no size to read"
    (is (nil? (llm-util/base64-image-size nil)))
    (is (nil? (llm-util/base64-image-size "")))
    (is (nil? (llm-util/base64-image-size "AAAA")))
    (is (nil? (llm-util/base64-image-size "not base64!")))
    (is (nil? (llm-util/base64-image-size (subs (get images-301x7 "PNG") 0 12)))
        "a PNG cut before its header")
    (is (nil? (llm-util/base64-image-size (subs (get images-301x7 "progressive JPEG") 0 40)))
        "a JPEG cut before its frame header")))

(deftest provider-api-key-with-key-rc-test
  (testing "provider-api-key uses keyRc when configured"
    (let [temp-file (java.io.File/createTempFile "netrc-test" ".netrc")
          temp-path (.getPath temp-file)]
      (try
        ;; Create a test netrc file
        (spit temp-path "machine api.openai.com\nlogin apikey\npassword sk-test-from-netrc\n")

        ;; Mock credential-file-paths to return our test file
        (with-redefs [secrets/credential-file-paths (constantly [temp-path])
                      config/get-env (constantly nil)]
          (let [config {:providers
                        {"openai" {:url "https://api.openai.com"
                                   :keyRc "api.openai.com"}}}
                result (llm-util/provider-api-key "openai" nil config)]
            (is (= [:auth/token "sk-test-from-netrc"] result))))
        (finally
          (.delete temp-file)))))
  (testing "provider-api-key uses :netrcFile in config when configured"
    (let [temp-file (java.io.File/createTempFile "netrc-test" ".netrc")
          temp-path (.getPath temp-file)]
      (try
        ;; Create a test netrc file
        (spit temp-path "machine api.openai.com\nlogin apikey\npassword sk-test-from-custom-netrc\n")

        (with-redefs [config/get-env (constantly nil)]
          (let [config {:providers
                        {"openai" {:url "https://api.openai.com"
                                   :keyRc "api.openai.com"}}
                        :netrcFile temp-path}
                result (llm-util/provider-api-key "openai" nil config)]
            (is (= [:auth/token "sk-test-from-custom-netrc"] result))))
        (finally
          (.delete temp-file))))))

(deftest provider-api-key-priority-order-test
  (testing "provider-api-key respects priority order: key > keyRc > keyEnv"
    (let [temp-file (java.io.File/createTempFile "netrc-test" ".netrc")
          temp-path (.getPath temp-file)]
      (try
        ;; Create a test netrc file
        (spit temp-path "machine api.openai.com\nlogin apikey\npassword sk-test-from-netrc\n")

        (with-redefs [secrets/credential-file-paths (constantly [temp-path])
                      config/get-env (constantly nil)]
          ;; Test 1: explicit key takes precedence over keyRc
          (let [config {:providers
                        {"openai" {:key "sk-explicit-key"
                                   :keyRc "api.openai.com"}}}
                result (llm-util/provider-api-key "openai" nil config)]
            (is (= [:auth/token "sk-explicit-key"] result)))

          ;; Test 2: oauth token takes precedence over keyRc
          (let [config {:providers
                        {"openai" {:keyRc "api.openai.com"}}}
                provider-auth {:api-key "sk-oauth-token"}
                result (llm-util/provider-api-key "openai" provider-auth config)]
            (is (= [:auth/oauth "sk-oauth-token"] result)))

          ;; Test 3: keyRc is used when key and oauth are not available
          (let [config {:providers
                        {"openai" {:keyRc "api.openai.com"}}}
                result (llm-util/provider-api-key "openai" nil config)]
            (is (= [:auth/token "sk-test-from-netrc"] result))))
        (finally
          (.delete temp-file))))))

(deftest provider-api-key-with-login-prefix-test
  (testing "provider-api-key works with login prefix in keyRc"
    (let [temp-file (java.io.File/createTempFile "netrc-test" ".netrc")
          temp-path (.getPath temp-file)]
      (try
        ;; Create a test netrc file with multiple entries
        (spit temp-path (str "machine api.anthropic.com\nlogin work\npassword sk-ant-work-key\n\n"
                             "machine api.anthropic.com\nlogin personal\npassword sk-ant-personal-key\n"))

        (with-redefs [secrets/credential-file-paths (constantly [temp-path])]
          ;; Test with specific login
          (let [config {:providers
                        {"anthropic" {:keyRc "work@api.anthropic.com"}}}
                result (llm-util/provider-api-key "anthropic" nil config)]
            (is (= [:auth/token "sk-ant-work-key"] result)))

          ;; Test with different login
          (let [config {:providers
                        {"anthropic" {:keyRc "personal@api.anthropic.com"}}}
                result (llm-util/provider-api-key "anthropic" nil config)]
            (is (= [:auth/token "sk-ant-personal-key"] result))))
        (finally
          (.delete temp-file))))))

(deftest provider-api-key-missing-credential-test
  (testing "provider-api-key returns nil when credential not found"
    (with-redefs [config/get-env (constantly nil)]
      (let [config {:providers
                    {"openai" {:keyRc "api.openai.com"}}
                    :netrcFile "/nonexistent/file"}
            result (llm-util/provider-api-key "openai" nil config)]
        (is (nil? result))))))

(deftest provider-api-url-test
  (testing "normalizes provider url from config"
    (with-redefs [config/get-env (constantly nil)]
      (is (= "https://api.example.com/v1"
             (llm-util/provider-api-url
              "openai"
              {:providers {"openai" {:url "  https://api.example.com/v1/  "}}})))))

  (testing "normalizes provider url from env"
    (with-redefs [config/get-env (fn [k] (when (= k "OPENAI_API_URL") " https://api.example.com/v1/ "))]
      (is (= "https://api.example.com/v1"
             (llm-util/provider-api-url "openai" {:providers {"openai" {}}})))))

  (testing "returns nil for blank url"
    (with-redefs [config/get-env (constantly nil)]
      (is (nil? (llm-util/provider-api-url "openai" {:providers {"openai" {:url "   "}}}))))))

(deftest classify-connection-exception-test
  (testing "PKIX path building failed -> :tls-untrusted with actionable hint"
    (let [e (SSLHandshakeException. "PKIX path building failed: unable to find valid certification path to requested target")
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :tls-untrusted kind))
      (is (re-find #"TLS certificate not trusted" message))
      (is (re-find #"network\.caCertFile" message))
      (is (re-find #"SSL_CERT_FILE" message))
      (is (re-find #"docs/config/network\.md" message))))

  (testing "PKIX detected even when wrapped in a non-SSL outer exception"
    (let [root (Exception. "PKIX path building failed: unable to find valid certification path to requested target")
          wrapped (RuntimeException. "wrapper" root)
          {:keys [kind message]} (llm-util/classify-connection-exception wrapped)]
      (is (= :tls-untrusted kind))
      (is (re-find #"network\.caCertFile" message))))

  (testing "Generic SSLException (no PKIX) -> :tls-other"
    (let [e (SSLException. "handshake_failure")
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :tls-other kind))
      (is (re-find #"TLS error" message))
      (is (re-find #"docs/config/network\.md" message))))

  (testing "TLS bad_record_mac alert -> :connection-closed"
    (let [e (SSLException. "(bad_record_mac) Received fatal alert: bad_record_mac")
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :connection-closed kind))
      (is (re-find #"Connection closed unexpectedly" message))))

  (testing "TLS bad_record_mac alert is detected in a wrapped cause"
    (let [root (SSLException. "Received fatal alert: bad_record_mac")
          wrapped (IOException. "request failed" root)
          {:keys [kind]} (llm-util/classify-connection-exception wrapped)]
      (is (= :connection-closed kind))))

  (testing "Other TLS alerts remain :tls-other"
    (let [e (SSLException. "Received fatal alert: handshake_failure")
          {:keys [kind]} (llm-util/classify-connection-exception e)]
      (is (= :tls-other kind))))

  (testing "UnknownHostException -> :dns"
    (let [e (UnknownHostException. "no-such-host.example")
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :dns kind))
      (is (re-find #"DNS resolution failed" message))))

  (testing "ConnectException (e.g. Connection refused) -> :connect-refused"
    (let [e (ConnectException. "Connection refused")
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :connect-refused kind))
      (is (re-find #"Could not connect" message))
      (is (re-find #"HTTP_PROXY" message))))

  (testing "HTTP connect timeouts name the setting even with a nested ConnectException"
    (let [e (doto (java.net.http.HttpConnectTimeoutException. "HTTP connect timed out")
              (.initCause (ConnectException. "HTTP connect timed out")))
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :timeout kind))
      (is (string/includes? message "connectTimeoutSeconds"))))

  (testing "Read timeouts do not suggest changing the connection timeout"
    (let [e (SocketTimeoutException. "Read timed out")
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :timeout kind))
      (is (re-find #"Connection timed out" message))
      (is (not (string/includes? message "connectTimeoutSeconds")))))

  (testing "IOException 'closed' caused by EOFException (proxy dropping stream, #547) -> :connection-closed"
    (let [e (IOException. "closed" (EOFException. "EOF reached while reading"))
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :connection-closed kind))
      (is (re-find #"Connection closed unexpectedly" message))
      (is (re-find #"proxy" message))))

  (testing "SocketException Connection reset -> :connection-closed"
    (let [e (SocketException. "Connection reset")
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :connection-closed kind))
      (is (re-find #"Connection closed unexpectedly" message))))

  (testing "SSLException wrapping a connection reset -> :connection-closed (not :tls-other)"
    (let [e (SSLException. "Connection reset" (SocketException. "Connection reset"))
          {:keys [kind]} (llm-util/classify-connection-exception e)]
      (is (= :connection-closed kind))))

  (testing "Unknown exception falls back to legacy 'Connection error:' format"
    (let [e (Exception. "boom")
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :unknown kind))
      (is (= "Connection error: boom" message))))

  (testing "Exception with nil message uses class name as fallback"
    (let [e (Exception.)
          {:keys [kind message]} (llm-util/classify-connection-exception e)]
      (is (= :unknown kind))
      (is (re-find #"Connection error: java\.lang\.Exception" message)))))

(deftest connection-error-message-test
  (testing "returns the :message from classify-connection-exception"
    (is (re-find #"TLS certificate not trusted"
                 (llm-util/connection-error-message
                  (SSLHandshakeException. "PKIX path building failed: ...")))))
  (testing "is non-nil for any exception"
    (is (string? (llm-util/connection-error-message (Exception. "x"))))
    (is (string? (llm-util/connection-error-message (Exception.))))))

(deftest subscription?-test
  (let [db {:auth {"anthropic" {:type :auth/oauth :mode :max :api-key "oauth-token"}
                   "openai" {:type :auth/token :api-key "sk-key"}
                   "github-copilot" {:api-key "copilot-token"}}}]
    (is (true? (llm-util/subscription? "anthropic" db {})))
    (is (false? (llm-util/subscription? "openai" db {})))
    (is (true? (llm-util/subscription? "github-copilot" db {})))
    (is (false? (llm-util/subscription? nil db {})))
    (testing "a configured API key takes precedence over the login"
      (is (false? (llm-util/subscription? "anthropic" db {:providers {"anthropic" {:key "sk-ant"}}}))))))
