(ns eca.modules.remote.push
  "Web Push sender: VAPID auth (RFC 8292) + payload encryption (RFC 8291).
   Pure JDK crypto (java.security / javax.crypto) so the GraalVM native
   build needs no new dependencies or reachability metadata."
  (:require
   [cheshire.core :as json]
   [eca.client-http :as client]
   [eca.logger :as logger]
   [hato.client :as http])
  (:import
   [java.math BigInteger]
   [java.net URI]
   [java.security AlgorithmParameters KeyPair KeyFactory KeyPairGenerator SecureRandom Signature]
   [java.security.interfaces ECPrivateKey ECPublicKey]
   [java.security.spec ECGenParameterSpec ECParameterSpec ECPoint ECPrivateKeySpec ECPublicKeySpec]
   [java.time Instant]
   [java.util Base64]
   [javax.crypto Cipher KeyAgreement Mac]
   [javax.crypto.spec GCMParameterSpec SecretKeySpec]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[REMOTE-PUSH]")

(def ^:private send-timeout-ms 10000)

(def ^:private default-ttl-seconds
  "How long the push service should retain an undelivered message."
  (* 60 60 24))

(def ^:private vapid-jwt-expiry-seconds
  "VAPID JWT lifetime; push services reject anything over 24h."
  (* 60 60 12))

;;;; base64url

(defn ^:private b64url-encode ^String [^bytes bs]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))

(defn ^:private b64url-decode ^bytes [^String s]
  (.decode (Base64/getUrlDecoder) s))

;;;; byte plumbing

(defn ^:private concat-bytes ^bytes [& arrays]
  (let [total (reduce + (map #(alength ^bytes %) arrays))
        out (byte-array total)]
    (loop [offset 0
           [^bytes a & more] arrays]
      (if a
        (do (System/arraycopy a 0 out offset (alength a))
            (recur (+ offset (alength a)) more))
        out))))

(defn ^:private big-int->bytes
  "Big-endian, fixed-size, unsigned representation of `n`."
  ^bytes [^BigInteger n ^long size]
  (let [bs (.toByteArray n)
        len (alength bs)
        out (byte-array size)]
    (if (>= len size)
      (System/arraycopy bs (- len size) out 0 size) ; strip leading sign byte
      (System/arraycopy bs 0 out (- size len) len))
    out))

;;;; EC P-256 keys

(def ^:private ^ECParameterSpec p256-spec
  (let [params (doto (AlgorithmParameters/getInstance "EC")
                 (.init (ECGenParameterSpec. "secp256r1")))]
    (.getParameterSpec params ECParameterSpec)))

(defn gen-p256-keypair
  "Generates an EC P-256 keypair (VAPID identity or message-ephemeral)."
  ^KeyPair []
  (-> (doto (KeyPairGenerator/getInstance "EC")
        (.initialize (ECGenParameterSpec. "secp256r1") (SecureRandom.)))
      (.generateKeyPair)))

(defn public-key->bytes
  "Uncompressed X9.62 point: 0x04 || X (32) || Y (32)."
  ^bytes [^ECPublicKey public-key]
  (let [point (.getW public-key)]
    (concat-bytes (byte-array [(byte 4)])
                  (big-int->bytes (.getAffineX point) 32)
                  (big-int->bytes (.getAffineY point) 32))))

(defn bytes->public-key
  "Parses a 65-byte uncompressed X9.62 point into an ECPublicKey."
  ^ECPublicKey [^bytes bs]
  (when-not (and (= 65 (alength bs)) (= 4 (aget bs 0)))
    (throw (ex-info "Invalid uncompressed EC P-256 public key" {:length (alength bs)})))
  (let [x (BigInteger. 1 ^bytes (java.util.Arrays/copyOfRange bs 1 33))
        y (BigInteger. 1 ^bytes (java.util.Arrays/copyOfRange bs 33 65))]
    (-> (KeyFactory/getInstance "EC")
        (.generatePublic (ECPublicKeySpec. (ECPoint. x y) p256-spec)))))

(defn private-key->bytes
  "Raw 32-byte big-endian scalar (the conventional Web Push private key form)."
  ^bytes [^ECPrivateKey private-key]
  (big-int->bytes (.getS private-key) 32))

(defn bytes->private-key
  "Parses a raw 32-byte scalar into an ECPrivateKey."
  ^ECPrivateKey [^bytes bs]
  (-> (KeyFactory/getInstance "EC")
      (.generatePrivate (ECPrivateKeySpec. (BigInteger. 1 bs) p256-spec))))

(defn gen-vapid-keys
  "Generates a VAPID keypair serialized for storage/subscription use:
   {:public-key <b64url 65-byte point>, :private-key <b64url 32-byte scalar>}.
   The public key is what the browser receives as `applicationServerKey`.
   Must stay stable across restarts or existing subscriptions break."
  []
  (let [kp (gen-p256-keypair)]
    {:public-key (b64url-encode (public-key->bytes (.getPublic kp)))
     :private-key (b64url-encode (private-key->bytes (.getPrivate kp)))}))

;;;; HKDF (RFC 5869, HMAC-SHA256; single-block expand, as all lengths here are ≤ 32)

(defn ^:private hmac-sha256 ^bytes [^bytes key ^bytes data]
  (-> (doto (Mac/getInstance "HmacSHA256")
        (.init (SecretKeySpec. key "HmacSHA256")))
      (.doFinal data)))

(defn ^:private hkdf
  "HKDF-Extract(salt, ikm) then HKDF-Expand(prk, info, length)."
  ^bytes [^bytes salt ^bytes ikm ^bytes info ^long length]
  (let [prk (hmac-sha256 salt ikm)
        block (hmac-sha256 prk (concat-bytes info (byte-array [(byte 1)])))]
    (java.util.Arrays/copyOf block length)))

;;;; RFC 8291 payload encryption

(def ^:private record-size 4096)

(def max-plaintext-bytes
  "Longest plaintext `encrypt` takes. RFC 8291 section 4: push services need
   accept no body over 4096 bytes, and the body is the 86-byte header, the
   plaintext, its 1-byte padding delimiter and the 16-byte AES-GCM tag, so
   4096 - 86 - 1 - 16. It also fits the single 4096-byte record we send."
  3993)

(defn ^:private ecdh-shared-secret ^bytes [^ECPrivateKey private-key ^ECPublicKey public-key]
  (-> (doto (KeyAgreement/getInstance "ECDH")
        (.init private-key)
        (.doPhase public-key true))
      (.generateSecret)))

(defn ^:private ascii ^bytes [^String s]
  (.getBytes s "US-ASCII"))

(defn subscription-keys-valid?
  "Whether `p256dh` and `auth` (base64url strings) are what a browser
   subscription holds: an uncompressed point on P-256 (65 bytes, starting
   0x04) and a 16-byte auth secret. The point goes through the key agreement
   `encrypt` runs, so one it would reject (e.g. off the curve) is invalid
   here rather than failing every send."
  [p256dh auth]
  (boolean
   (and (string? p256dh)
        (string? auth)
        (try
          (let [point (b64url-decode p256dh)
                secret (b64url-decode auth)]
            (and (= 16 (alength secret))
                 (ecdh-shared-secret (.getPrivate (gen-p256-keypair)) (bytes->public-key point))))
          (catch Exception _ false)))))

(defn encrypt
  "Encrypts `plaintext` (bytes) per RFC 8291 `aes128gcm` for a subscription.

   `ua-public-b64` / `auth-b64` are the browser subscription's `p256dh` and
   `auth` values (base64url). Returns the full encrypted body (header ‖
   ciphertext) ready to POST. Throws when `plaintext` is longer than
   `max-plaintext-bytes`, as the body would not fit one push message.

   `opts` may inject `:salt` (16 bytes) and `:as-keypair` (^KeyPair) for
   deterministic output, as the RFC 8291 Appendix A test vector needs."
  (^bytes [ua-public-b64 auth-b64 ^bytes plaintext]
   (encrypt ua-public-b64 auth-b64 plaintext nil))
  (^bytes [ua-public-b64 auth-b64 ^bytes plaintext {:keys [^bytes salt ^KeyPair as-keypair]}]
   (when (> (alength plaintext) (long max-plaintext-bytes))
     (throw (ex-info "Push payload too large for one push message"
                     {:length (alength plaintext) :max max-plaintext-bytes})))
   (let [ua-public-bytes (b64url-decode ua-public-b64)
         ua-public (bytes->public-key ua-public-bytes)
         auth-secret (b64url-decode auth-b64)
         ^KeyPair as-keypair (or as-keypair (gen-p256-keypair))
         as-public-bytes (public-key->bytes (.getPublic as-keypair))
         salt (or salt (let [bs (byte-array 16)]
                         (.nextBytes (SecureRandom.) bs)
                         bs))
         ecdh-secret (ecdh-shared-secret (.getPrivate as-keypair) ua-public)
         key-info (concat-bytes (ascii "WebPush: info") (byte-array 1)
                                ua-public-bytes as-public-bytes)
         ikm (hkdf auth-secret ecdh-secret key-info 32)
         cek (hkdf salt ikm (concat-bytes (ascii "Content-Encoding: aes128gcm") (byte-array 1)) 16)
         nonce (hkdf salt ikm (concat-bytes (ascii "Content-Encoding: nonce") (byte-array 1)) 12)
         ;; single (last) record: plaintext ‖ 0x02 padding delimiter
         record (concat-bytes plaintext (byte-array [(byte 2)]))
         cipher (doto (Cipher/getInstance "AES/GCM/NoPadding")
                  (.init Cipher/ENCRYPT_MODE
                         (SecretKeySpec. cek "AES")
                         (GCMParameterSpec. 128 nonce)))
         ciphertext (.doFinal cipher record)
         ;; RFC 8188 header: salt (16) ‖ rs (4, big-endian) ‖ idlen (1) ‖ keyid (as_public, 65)
         header (concat-bytes salt
                              (-> (java.nio.ByteBuffer/allocate 4) (.putInt record-size) (.array))
                              (byte-array [(byte 65)])
                              as-public-bytes)]
     (concat-bytes header ciphertext))))

;;;; VAPID (RFC 8292)

(defn endpoint-origin
  "Origin (scheme://host[:port]) of a push endpoint URL: the VAPID `aud`."
  ^String [^String endpoint]
  (let [uri (URI. endpoint)
        port (.getPort uri)]
    (str (.getScheme uri) "://" (.getHost uri)
         (when (pos? port) (str ":" port)))))

(defn sign-vapid-jwt
  "Signs a VAPID ES256 JWT with the given EC P-256 private key.
   `aud` is the push service origin, `sub` a mailto:/https: contact URI."
  ^String [{:keys [aud sub exp]} ^ECPrivateKey private-key]
  (let [exp (or exp (+ (.getEpochSecond (Instant/now)) vapid-jwt-expiry-seconds))
        header (b64url-encode (.getBytes (json/generate-string {:typ "JWT" :alg "ES256"}) "UTF-8"))
        claims (b64url-encode (.getBytes (json/generate-string {:aud aud :exp exp :sub sub}) "UTF-8"))
        signing-input (str header "." claims)
        ;; P1363 format = raw R ‖ S (64 bytes), exactly what JWT ES256 wants
        ;; (plain "SHA256withECDSA" would emit DER).
        signature (-> (doto (Signature/getInstance "SHA256withECDSAinP1363Format")
                        (.initSign private-key)
                        (.update (.getBytes signing-input "US-ASCII")))
                      (.sign))]
    (str signing-input "." (b64url-encode signature))))

;;;; Sending

(defn send!
  "Encrypts `payload` (string) and POSTs it to a push subscription.

   `subscription` is the browser's PushSubscription JSON:
     {:endpoint <url> :keys {:p256dh <b64url> :auth <b64url>}}
   `vapid` holds the stable server identity:
     {:public-key <b64url> :private-key <b64url> :sub <mailto:/https: URI>}
   `opts`: :ttl (seconds), :urgency (\"very-low\"|\"low\"|\"normal\"|\"high\").

   Returns {:status <int> :gone? <bool>}; `:gone?` means the subscription is
   expired/invalid (HTTP 404/410) and should be pruned. Network failures
   return {:status nil :gone? false :error <msg>}. Throws when the payload
   is too large (see `encrypt`)."
  ([subscription vapid payload]
   (send! subscription vapid payload nil))
  ([{:keys [endpoint] {:keys [p256dh auth]} :keys} vapid ^String payload
    {:keys [ttl urgency]}]
   (let [body (encrypt p256dh auth (.getBytes payload "UTF-8"))
         jwt (sign-vapid-jwt {:aud (endpoint-origin endpoint)
                              :sub (:sub vapid)}
                             (bytes->private-key (b64url-decode (:private-key vapid))))
         headers (cond-> {"Authorization" (str "vapid t=" jwt ", k=" (:public-key vapid))
                          "Content-Encoding" "aes128gcm"
                          "Content-Type" "application/octet-stream"
                          "TTL" (str (or ttl default-ttl-seconds))}
                   urgency (assoc "Urgency" urgency))]
     (try
       (let [{:keys [status]} (http/post endpoint
                                         {:headers headers
                                          :body body
                                          :throw-exceptions? false
                                          :http-client (client/merge-with-global-http-client {})
                                          :timeout send-timeout-ms})]
         (when-not (<= 200 (long status) 299)
           (logger/debug logger-tag "Push rejected with status" status "for" (endpoint-origin endpoint)))
         {:status status
          :gone? (contains? #{404 410} status)})
       (catch Exception e
         (logger/warn logger-tag "Push send failed -" (.getMessage e))
         {:status nil :gone? false :error (.getMessage e)})))))
