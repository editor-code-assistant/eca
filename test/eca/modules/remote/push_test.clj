(ns eca.modules.remote.push-test
  "Validates the Web Push crypto against the published RFC 8291 Appendix A
   test vector plus roundtrips for the non-deterministic paths."
  (:require
   [cheshire.core :as json]
   [clojure.string :as string]
   [clojure.test :refer [deftest is testing]]
   [eca.modules.remote.push :as m.remote.push]
   [hato.client :as http])
  (:import
   [java.security KeyPair Signature]
   [java.util Arrays Base64]
   [javax.crypto Cipher Mac]
   [javax.crypto.spec GCMParameterSpec SecretKeySpec]))

(set! *warn-on-reflection* true)

(defn- b64url-decode ^bytes [^String s]
  (.decode (Base64/getUrlDecoder) s))

(defn- b64url-encode ^String [^bytes bs]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))

;;;; RFC 8291 Appendix A inputs

(def ^:private ^String rfc8291-plaintext "When I grow up, I want to be a watermelon")
(def ^:private rfc8291-as-public "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8")
(def ^:private rfc8291-as-private "yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw")
(def ^:private rfc8291-ua-public "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4")
(def ^:private rfc8291-auth "BTBZMqHH6r4Tts7J_aSIgg")
(def ^:private rfc8291-salt "DGv6ra1nlYgDCS1FRnbzlw")
(def ^:private rfc8291-expected-body
  (str "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml"
       "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT"
       "pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"))

(deftest rfc8291-appendix-a-test-vector-test
  (testing "encrypt reproduces the RFC 8291 Appendix A output byte-for-byte"
    (let [as-keypair (KeyPair. (m.remote.push/bytes->public-key (b64url-decode rfc8291-as-public))
                               (m.remote.push/bytes->private-key (b64url-decode rfc8291-as-private)))
          body (m.remote.push/encrypt rfc8291-ua-public
                                      rfc8291-auth
                                      (.getBytes rfc8291-plaintext "UTF-8")
                                      {:salt (b64url-decode rfc8291-salt)
                                       :as-keypair as-keypair})]
      (is (= 144 (alength body)))
      (is (= rfc8291-expected-body (b64url-encode body))))))

;;;; Decrypt roundtrip (exercises the random-salt/ephemeral-key path)

(defn- hmac-sha256 ^bytes [^bytes key ^bytes data]
  (-> (doto (Mac/getInstance "HmacSHA256")
        (.init (SecretKeySpec. key "HmacSHA256")))
      (.doFinal data)))

(defn- hkdf ^bytes [^bytes salt ^bytes ikm ^bytes info ^long length]
  (let [prk (hmac-sha256 salt ikm)
        block (hmac-sha256 prk (byte-array (concat info [(byte 1)])))]
    (Arrays/copyOf block length)))

(defn- ua-decrypt
  "Browser-side RFC 8291 decryption, reimplemented from the spec."
  ^String [^KeyPair ua-keypair ^bytes auth-secret ^bytes body]
  (let [salt (Arrays/copyOfRange body 0 16)
        as-public-bytes (Arrays/copyOfRange body 21 86)
        ciphertext (Arrays/copyOfRange body 86 (alength body))
        as-public (m.remote.push/bytes->public-key as-public-bytes)
        ecdh-secret (-> (doto (javax.crypto.KeyAgreement/getInstance "ECDH")
                          (.init (.getPrivate ua-keypair))
                          (.doPhase as-public true))
                        (.generateSecret))
        ua-public-bytes (m.remote.push/public-key->bytes (.getPublic ua-keypair))
        key-info (byte-array (concat (.getBytes "WebPush: info" "US-ASCII") [(byte 0)]
                                     ua-public-bytes as-public-bytes))
        ikm (hkdf auth-secret ecdh-secret key-info 32)
        cek (hkdf salt ikm (byte-array (concat (.getBytes "Content-Encoding: aes128gcm" "US-ASCII") [(byte 0)])) 16)
        nonce (hkdf salt ikm (byte-array (concat (.getBytes "Content-Encoding: nonce" "US-ASCII") [(byte 0)])) 12)
        cipher (doto (Cipher/getInstance "AES/GCM/NoPadding")
                 (.init Cipher/DECRYPT_MODE
                        (SecretKeySpec. cek "AES")
                        (GCMParameterSpec. 128 nonce)))
        record (.doFinal cipher ciphertext)]
    ;; strip the 0x02 last-record padding delimiter
    (is (= 2 (aget record (dec (alength record)))))
    (String. ^bytes (Arrays/copyOfRange record 0 (dec (alength record))) "UTF-8")))

(deftest encrypt-decrypt-roundtrip-test
  (testing "a payload encrypted with fresh ephemeral keys decrypts on the UA side"
    (let [ua-keypair (m.remote.push/gen-p256-keypair)
          auth-secret (byte-array (range 16))
          plaintext "{\"chatId\":\"abc-123\",\"kind\":\"approval\"}"
          body (m.remote.push/encrypt (b64url-encode (m.remote.push/public-key->bytes (.getPublic ua-keypair)))
                                      (b64url-encode auth-secret)
                                      (.getBytes plaintext "UTF-8"))]
      (is (= plaintext (ua-decrypt ua-keypair auth-secret body))))))

(deftest encrypt-size-limit-test
  (let [ua-public (b64url-encode (m.remote.push/public-key->bytes (.getPublic (m.remote.push/gen-p256-keypair))))
        auth (b64url-encode (byte-array 16))]
    (testing "the longest plaintext makes a 4096-byte body, as push services must accept"
      (is (= 4096 (alength (m.remote.push/encrypt ua-public auth (byte-array m.remote.push/max-plaintext-bytes))))))
    (testing "a longer one is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"too large"
                            (m.remote.push/encrypt ua-public auth (byte-array (inc m.remote.push/max-plaintext-bytes))))))))

(deftest subscription-keys-valid?-test
  (let [p256dh (b64url-encode (m.remote.push/public-key->bytes (.getPublic (m.remote.push/gen-p256-keypair))))
        auth (b64url-encode (byte-array 16))]
    (is (m.remote.push/subscription-keys-valid? p256dh auth))
    (testing "rejects what a browser subscription doesn't hold"
      (is (not (m.remote.push/subscription-keys-valid? nil auth)))
      (is (not (m.remote.push/subscription-keys-valid? p256dh nil)))
      (is (not (m.remote.push/subscription-keys-valid? "not base64!" auth)))
      (is (not (m.remote.push/subscription-keys-valid? (b64url-encode (byte-array 65)) auth))
          "a point not starting 0x04")
      (is (not (m.remote.push/subscription-keys-valid? (b64url-encode (byte-array 33 [(byte 4)])) auth)))
      (is (not (m.remote.push/subscription-keys-valid?
                (b64url-encode (doto (byte-array 65) (aset-byte 0 4) (aset-byte 64 1)))
                auth))
          "a point off the curve")
      (is (not (m.remote.push/subscription-keys-valid? p256dh (b64url-encode (byte-array 8))))))))

;;;; Key serialization

(deftest vapid-key-roundtrip-test
  (testing "generated keys survive encode → decode → re-encode"
    (let [{:keys [public-key private-key]} (m.remote.push/gen-vapid-keys)]
      (is (= 65 (alength (b64url-decode public-key))))
      (is (= 32 (alength (b64url-decode private-key))))
      (is (= public-key
             (b64url-encode (m.remote.push/public-key->bytes (m.remote.push/bytes->public-key (b64url-decode public-key))))))
      (is (= private-key
             (b64url-encode (m.remote.push/private-key->bytes (m.remote.push/bytes->private-key (b64url-decode private-key))))))))
  (testing "the RFC 8291 sender keypair roundtrips through our codecs"
    (is (= rfc8291-as-public
           (b64url-encode (m.remote.push/public-key->bytes (m.remote.push/bytes->public-key (b64url-decode rfc8291-as-public))))))
    (is (= rfc8291-as-private
           (b64url-encode (m.remote.push/private-key->bytes (m.remote.push/bytes->private-key (b64url-decode rfc8291-as-private))))))))

;;;; VAPID JWT

(deftest vapid-jwt-structure-and-signature-test
  (let [{:keys [public-key private-key]} (m.remote.push/gen-vapid-keys)
        aud "https://fcm.googleapis.com"
        sub "mailto:eca@example.com"
        exp 1700000000
        jwt (m.remote.push/sign-vapid-jwt {:aud aud :sub sub :exp exp}
                                          (m.remote.push/bytes->private-key (b64url-decode private-key)))
        [header-b64 claims-b64 sig-b64 :as parts] (string/split jwt #"\.")]
    (testing "three base64url segments"
      (is (= 3 (count parts)))
      (is (not (string/includes? jwt "="))))
    (testing "header and claims decode to the expected JSON"
      (is (= {:typ "JWT" :alg "ES256"}
             (json/parse-string (String. (b64url-decode header-b64) "UTF-8") true)))
      (is (= {:aud aud :exp exp :sub sub}
             (json/parse-string (String. (b64url-decode claims-b64) "UTF-8") true))))
    (testing "raw 64-byte (P1363) ES256 signature verifies with the public key"
      (let [sig (b64url-decode sig-b64)]
        (is (= 64 (alength sig)))
        (is (-> (doto (Signature/getInstance "SHA256withECDSAinP1363Format")
                  (.initVerify (m.remote.push/bytes->public-key (b64url-decode public-key)))
                  (.update (.getBytes (str header-b64 "." claims-b64) "US-ASCII")))
                (.verify sig)))))))

(deftest jwt-default-expiry-test
  (testing "omitting :exp produces a near-future expiry within the 24h VAPID cap"
    (let [{:keys [private-key]} (m.remote.push/gen-vapid-keys)
          jwt (m.remote.push/sign-vapid-jwt {:aud "https://updates.push.services.mozilla.com"
                                             :sub "mailto:eca@example.com"}
                                            (m.remote.push/bytes->private-key (b64url-decode private-key)))
          claims (json/parse-string (String. (b64url-decode (second (string/split jwt #"\."))) "UTF-8") true)
          now (quot (System/currentTimeMillis) 1000)]
      (is (< now (:exp claims) (+ now (* 60 60 24)))))))

;;;; endpoint-origin

(deftest endpoint-origin-test
  (is (= "https://fcm.googleapis.com"
         (m.remote.push/endpoint-origin "https://fcm.googleapis.com/fcm/send/abc:def")))
  (is (= "https://updates.push.services.mozilla.com"
         (m.remote.push/endpoint-origin "https://updates.push.services.mozilla.com/wpush/v2/xyz")))
  (is (= "https://example.com:8443"
         (m.remote.push/endpoint-origin "https://example.com:8443/push/123"))))

;;;; send!

(defn- test-subscription []
  {:endpoint "https://push.example:8443/send/abc"
   :keys {:p256dh (b64url-encode (m.remote.push/public-key->bytes (.getPublic (m.remote.push/gen-p256-keypair))))
          :auth (b64url-encode (byte-array 16))}})

(deftest send-test
  (let [vapid (assoc (m.remote.push/gen-vapid-keys) :sub "mailto:eca@example.com")
        posts* (atom [])
        send (fn [status & [opts]]
               (reset! posts* [])
               (with-redefs [http/post (fn [url req]
                                         (swap! posts* conj [url req])
                                         {:status status})]
                 (m.remote.push/send! (test-subscription) vapid "{}" opts)))]
    (testing "POSTs the encrypted payload with the VAPID and aes128gcm headers"
      (is (= {:status 201 :gone? false} (send 201)))
      (let [[[url {:keys [headers body]}]] @posts*
            [_ jwt k] (re-matches #"vapid t=([^,]+), k=(.+)" (get headers "Authorization"))
            claims (json/parse-string (String. (b64url-decode (second (string/split jwt #"\."))) "UTF-8") true)]
        (is (= "https://push.example:8443/send/abc" url))
        (is (= (:public-key vapid) k))
        (is (= {:aud "https://push.example:8443" :sub "mailto:eca@example.com"} (dissoc claims :exp)))
        (is (= "aes128gcm" (get headers "Content-Encoding")))
        (is (= (str (* 60 60 24)) (get headers "TTL")) "a day by default")
        (is (nil? (get headers "Urgency")))
        (is (= (+ 86 2 1 16) (alength ^bytes body)))))
    (testing "takes the TTL and urgency"
      (send 201 {:ttl 3600 :urgency "high"})
      (let [[[_ {:keys [headers]}]] @posts*]
        (is (= "3600" (get headers "TTL")))
        (is (= "high" (get headers "Urgency")))))
    (testing "404 and 410 mean the subscription is gone"
      (is (= {:status 404 :gone? true} (send 404)))
      (is (= {:status 410 :gone? true} (send 410)))
      (is (= {:status 429 :gone? false} (send 429))))
    (testing "a network failure isn't thrown"
      (with-redefs [http/post (fn [_ _] (throw (java.io.IOException. "unreachable")))]
        (is (= {:status nil :gone? false :error "unreachable"}
               (m.remote.push/send! (test-subscription) vapid "{}")))))))
