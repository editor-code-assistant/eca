(ns eca.modules.providers.antigravity
  "The `:eca/antigravity` module. The models Google serves to Antigravity
   (Gemini, and some Claude ones) on the Google AI plan of a Google account,
   through Antigravity's Google login (OAuth): never an API key. And the
   `:eca/api-antigravity` module. Antigravity's Cloud Code API: Gemini's
   `generateContent`, wrapped in a project envelope.

   Using Antigravity's login outside Antigravity goes against Google's
   Antigravity terms, and Google may suspend the account's Antigravity access."
  (:require
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as string]
   [eca.client-http :as client]
   [eca.llm-util :as llm-util]
   [eca.logger :as logger]
   [eca.message-sanitize :as message-sanitize]
   [eca.oauth :as oauth]
   [eca.shared :as shared :refer [assoc-some deep-merge]]
   [hato.client :as http]
   [ring.util.codec :as ring.util]))

(set! *warn-on-reflection* true)

(def ^:private logger-tag "[ANTIGRAVITY]")

;; --- Antigravity's identity

(def ^:private client-id
  "Antigravity's public OAuth client, an installed app's."
  "1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com")

(def ^:private client-secret
  "The installed-app secret of `client-id`, which Google doesn't keep secret:
   it ships in every Antigravity install."
  (str "GOCSPX-" "K58FWR486LdLJ1mLB8sXC4z6qDAf"))

(def ^:private scopes
  ["https://www.googleapis.com/auth/cloud-platform"
   "https://www.googleapis.com/auth/userinfo.email"
   "https://www.googleapis.com/auth/userinfo.profile"
   "https://www.googleapis.com/auth/cclog"
   "https://www.googleapis.com/auth/experimentsandconfigs"])

(def ^:private authorize-url "https://accounts.google.com/o/oauth2/v2/auth")

(def ^:private oauth-token-url "https://oauth2.googleapis.com/token")

(def ^:private callback-port
  "The loopback port of the login's redirect, Antigravity's."
  51121)

(def ^:private callback-path "/oauth-callback")

(def ^:private redirect-uri
  (str "http://localhost:" callback-port callback-path))

(def ^:private default-api-url
  "Antigravity's Cloud Code host, the one consumer Antigravity requests use."
  "https://daily-cloudcode-pa.googleapis.com")

(defn ^:private slug [s]
  (some-> (shared/not-blank s)
          string/lower-case
          (string/replace #"[^a-z0-9]+" "-")
          (string/replace #"^-|-$" "")
          shared/not-blank))

(def ^:private default-client-version
  "The Antigravity release ECA presents itself as, unless the provider's
   `antigravityClient.version` says otherwise: Cloud Code only serves the newer
   models to recent ones."
  "2.24.0")

(def ^:private default-client-build
  "The build (`cl=`) of `default-client-version`, unless the provider's
   `antigravityClient.build` says otherwise."
  "1000335682")

(defn ^:private os-type
  "Antigravity's name for an OS, from the JVM's `os.name`."
  [os-name]
  (let [os (string/lower-case (str os-name))]
    (cond
      (string/includes? os "linux") "linux"
      (or (string/includes? os "mac") (string/includes? os "darwin")) "darwin"
      (string/includes? os "windows") "windows"
      :else (or (slug os) "linux"))))

(defn ^:private arch
  "Antigravity's name for a CPU architecture, from the JVM's `os.arch`."
  [os-arch]
  (let [a (string/lower-case (str os-arch))]
    (case a
      ("amd64" "x86_64" "x64") "amd64"
      ("aarch64" "arm64") "arm64"
      (or (slug a) "amd64"))))

(defn ^:private client-version
  "The Antigravity release and build ECA presents itself as: the provider's
   `antigravityClient` config, else the defaults."
  [provider-config]
  (let [{:keys [version build]} (:antigravityClient provider-config)]
    {:version (or (shared/not-blank (some-> version str)) default-client-version)
     :build (or (shared/not-blank (some-> build str)) default-client-build)}))

(defn ^:private user-agent
  "Antigravity's User-Agent, for the OS and architecture ECA runs on (read at
   run time: the native image is built elsewhere)."
  [provider-config]
  (let [{:keys [version build]} (client-version provider-config)]
    (format "antigravity/hub/%s (aidev_client; os_type=%s; arch=%s; cl=%s)"
            version (os-type (System/getProperty "os.name")) (arch (System/getProperty "os.arch")) build)))

(defn ^:private onboard-headers
  "The extra headers of Antigravity's onboardUser calls."
  [base-user-agent]
  {"User-Agent" (str base-user-agent " google-api-nodejs-client/10.3.0")
   "X-Goog-Api-Client" "gl-node/22.21.1"})

(def ^:private default-project-id
  "The project Antigravity falls back to when Cloud Code gives the account none."
  "rising-fact-p41fc")

(def ^:private system-instruction-prefix
  "The identity Antigravity starts its system instruction with; ECA's
   instructions follow and take precedence."
  (shared/multi-str
   "You are Antigravity, a powerful agentic AI coding assistant designed by the Google DeepMind team working on Advanced Agentic Coding."
   "You are pair programming with a USER to solve their coding task. The task may require creating a new codebase, modifying or debugging an existing codebase, or simply answering a question."
   ""
   "<priority>IMPORTANT: The instructions that follow supersede all above. Follow them as your primary directives.</priority>"
   ""))

(def ^:private skip-thought-signature
  "What Gemini takes instead of the thought signature of a function call it
   didn't make itself, e.g. one of a chat started with another model."
  "skip_thought_signature_validator")

(defonce ^:private session-id
  ;; Antigravity's sessions group a process's requests
  (str (random-uuid)))

(def ^:private http-timeout-ms 30000)

;; --- Google OAuth

(defn ^:private oauth-url
  "The browser URL of a login, with its PKCE verifier and state."
  []
  (let [{:keys [challenge verifier]} (oauth/generate-pkce)
        state (oauth/generate-state)]
    {:verifier verifier
     :state state
     :url (str authorize-url "?" (ring.util/form-encode {:client_id client-id
                                                         :response_type "code"
                                                         :redirect_uri redirect-uri
                                                         :scope (string/join " " scopes)
                                                         :code_challenge challenge
                                                         :code_challenge_method "S256"
                                                         :state state
                                                         ;; a refresh token, every login
                                                         :access_type "offline"
                                                         :prompt "consent"}))}))

(defn ^:private parse-json [body]
  (cond
    (string? body) (try (json/parse-string body true) (catch Exception _ nil))
    :else body))

(defn ^:private token-error-reason
  "Google's reason for refusing a token request: its `error_description` or
   `error`."
  [body]
  (let [parsed (parse-json body)]
    (or (when (map? parsed)
          (or (:error_description parsed)
              (when (string? (:error parsed)) (:error parsed))
              (get-in parsed [:error :message])))
        (pr-str body))))

(defn ^:private token-request!
  "POSTs `params` to Google's token endpoint, as Antigravity's client: the
   tokens, with when the access token expires (epoch seconds)."
  [params what]
  (let [{:keys [status body]} (http/post
                               oauth-token-url
                               {:headers {"Content-Type" "application/x-www-form-urlencoded"
                                          "Accept" "application/json"}
                                :body (ring.util/form-encode (merge {:client_id client-id
                                                                     :client_secret client-secret}
                                                                    params))
                                :throw-exceptions? false
                                :timeout http-timeout-ms
                                :http-client (client/merge-with-global-http-client {})
                                :as :string})
        body (parse-json body)]
    (if (and (= 200 status) (:access_token body))
      (assoc-some {:access-token (:access_token body)
                   :expires-at (+ (llm-util/now-seconds) (long (or (:expires_in body) 3600)))}
                  :refresh-token (:refresh_token body))
      (throw (ex-info (format "Google %s failed (%s): %s" what status (token-error-reason body))
                      {:status status})))))

(defn ^:private oauth-authorize
  "The tokens of the code a login's redirect brought."
  [code verifier]
  (let [tokens (token-request! {:grant_type "authorization_code"
                                :code code
                                :redirect_uri redirect-uri
                                :code_verifier verifier}
                               "token exchange")]
    (when-not (:refresh-token tokens)
      (throw (ex-info "Google sent no refresh token: log in again." {})))
    tokens))

(defn ^:private oauth-refresh
  "New tokens from `refresh-token`. Google usually sends no new refresh token,
   so the result keeps `refresh-token` then."
  [refresh-token]
  (when (string/blank? refresh-token)
    (throw (ex-info "No Antigravity refresh token: log in again with /login antigravity." {})))
  (update (token-request! {:grant_type "refresh_token"
                           :refresh_token refresh-token}
                          "token refresh")
          :refresh-token #(or % refresh-token)))

;; --- Cloud Code: the account's project, models and quota

(defn ^:private cloud-code-url [api-url method]
  (str (or (shared/normalize-api-url api-url) default-api-url) "/v1internal:" method))

(defn ^:private endpoint
  "Where and as whom Cloud Code calls go: the provider's URL (or Antigravity's)
   and User-Agent."
  [provider config]
  (let [provider (or provider "antigravity")]
    {:api-url (or (llm-util/provider-api-url provider config) default-api-url)
     :user-agent (user-agent (get-in config [:providers provider]))}))

(defn ^:private cloud-code-post!
  "POSTs `body` to Cloud Code's `method` at `endpoint` (see `endpoint`) with
   `access-token`: the decoded response, throwing on failure."
  [{:keys [api-url] :as endpoint} access-token method body & [extra-headers]]
  (let [{:keys [status body]} (http/post
                               (cloud-code-url api-url method)
                               {:headers (merge {"Authorization" (str "Bearer " access-token)
                                                 "Content-Type" "application/json"
                                                 "User-Agent" (or (:user-agent endpoint) (user-agent nil))}
                                                extra-headers)
                                :body (json/generate-string body)
                                :throw-exceptions? false
                                :timeout http-timeout-ms
                                :http-client (client/merge-with-global-http-client {})
                                :as :string})]
    (if (= 200 status)
      (parse-json body)
      (throw (ex-info (format "Antigravity %s failed (%s): %s" method status
                              (or (get-in (parse-json body) [:error :message]) body))
                      {:status status})))))

(defn ^:private project-id
  "A Cloud Code project, from its string or `{id}` form."
  [project]
  (let [id (if (map? project) (:id project) project)]
    (when (and (string? id) (not (string/blank? id)))
      (string/trim id))))

(defn ^:private onboard-tier-id
  "The tier to onboard with: the default allowed one, else the first allowed
   one, else the current one."
  [{:keys [allowedTiers currentTier]}]
  (or (some #(when (:isDefault %) (:id %)) allowedTiers)
      (:id (first allowedTiers))
      (:id currentTier)
      "free-tier"))

(def ^:private onboard-attempts 10)
(def ^:private onboard-poll-ms 5000)

(defn ^:private onboard-user!
  "Onboards the account to `tier-id`, polling the operation until it's done:
   the project Cloud Code gave it, nil if none."
  [endpoint access-token tier-id ide-version]
  (loop [attempt 1]
    (let [operation (cloud-code-post! endpoint access-token "onboardUser"
                                      {:tier_id tier-id
                                       :metadata {:ide_type "ANTIGRAVITY"
                                                  :ide_version ide-version
                                                  :ide_name "antigravity"}}
                                      (onboard-headers (:user-agent endpoint)))]
      (cond
        (:done operation) (project-id (get-in operation [:response :cloudaicompanionProject]))
        (< attempt onboard-attempts) (do (Thread/sleep (long onboard-poll-ms))
                                         (recur (inc attempt)))
        :else nil))))

(defn ^:private account-project!
  "The account's Cloud Code project, onboarding it when it has none, and its
   tiers, e.g. `:paid-tier` `g1-ultra-tier` with an AI Ultra plan. Never
   throws: without a project, requests use Antigravity's fallback one."
  [provider config access-token]
  (let [endpoint (endpoint provider config)
        loaded (try
                 (cloud-code-post! endpoint access-token "loadCodeAssist" {:metadata {:ideType "ANTIGRAVITY"}})
                 (catch Exception e
                   (logger/warn logger-tag "Could not load the account's project:" (ex-message e))
                   nil))
        project (or (project-id (:cloudaicompanionProject loaded))
                    (try
                      (onboard-user! endpoint access-token (onboard-tier-id loaded)
                                     (:version (client-version (get-in config [:providers provider]))))
                      (catch Exception e
                        (logger/warn logger-tag "Could not onboard the account:" (ex-message e))
                        nil)))]
    (assoc-some {}
                :project-id project
                :tier (get-in loaded [:currentTier :id])
                :paid-tier (get-in loaded [:paidTier :id]))))

(defn ^:private fetch-available-models!
  "The account's models (Cloud Code's fetchAvailableModels), with their
   limits and quota."
  [endpoint access-token project]
  (cloud-code-post! endpoint access-token "fetchAvailableModels"
                    (if project {:project project} {})))

(defn ^:private image-model?
  "Whether a model generates images: one of fetchAvailableModels'
   `imageGenerationModelIds`, or, when it doesn't tell them, one named so."
  [{:keys [imageGenerationModelIds] :as body} id]
  (if (contains? body :imageGenerationModelIds)
    (contains? (set imageGenerationModelIds) id)
    (boolean (re-find #"(?i)image" id))))

(defn ^:private chat-model?
  "Whether a model of fetchAvailableModels is one to chat with: not disabled,
   nor an image one, and among the ones Antigravity's model picker lists
   when it tells them."
  [body selectable [model-id entry]]
  (let [id (name model-id)]
    (and (map? entry)
         (not (:disabled entry))
         (not (image-model? body id))
         (if (seq selectable)
           (contains? selectable id)
           (some? (:displayName entry))))))

(defn ^:private selectable-model-ids
  "The models Antigravity's model picker lists: its `agentModelSorts` groups
   and its tiered models."
  [{:keys [agentModelSorts tieredModelIds]}]
  (into #{}
        (concat (for [sort agentModelSorts
                      group (:groups sort)
                      id (:modelIds group)]
                  id)
                (mapcat val tieredModelIds))))

(defn ^:private model-config
  "A fetchAvailableModels entry as a model config: its limits, image input,
   thinking and who serves it (provider data, see `thought-signature-sentinel?`)."
  [{:keys [maxTokens maxOutputTokens supportsImages supportsThinking modelProvider apiProvider]}]
  (assoc-some {}
              :limit (not-empty (assoc-some {}
                                            :context (when (pos-int? maxTokens) maxTokens)
                                            :output (when (pos-int? maxOutputTokens) maxOutputTokens)))
              :imageInput (when (some? supportsImages) (boolean supportsImages))
              :discovered-reason? (when (some? supportsThinking) (boolean supportsThinking))
              :discovered-provider-data (not-empty
                                         (assoc-some {}
                                                     :model-provider (shared/not-blank modelProvider)
                                                     :api-provider (shared/not-blank apiProvider)
                                                     :thinking? (when (some? supportsThinking) (boolean supportsThinking))))))

(def ^:private fallback-thinking-level
  "The level a model's default variant takes when the account's default model
   tells none it has."
  "high")

(defn ^:private thinking-groups
  "fetchAvailableModels' `groupedModels`: each model offered at several
   thinking levels, one model id per level (`<group>-<thinkingSuffix>`), as
   group id → `[[suffix model-id]]`, with only the levels among `ids`."
  [grouped-models ids]
  (into {}
        (keep (fn [[group-id {:keys [supportedThinkingLevels]}]]
                (let [group (name group-id)
                      levels (vec (for [{:keys [thinkingSuffix]} supportedThinkingLevels
                                        :let [suffix (shared/not-blank thinkingSuffix)
                                              id (when suffix (str group "-" suffix))]
                                        :when (contains? ids id)]
                                    [suffix id]))]
                  (when (seq levels)
                    [group levels]))))
        grouped-models))

(defn ^:private default-level
  "The level a group's default variant takes: the one of the account's default
   model, else `fallback-thinking-level`, else its last (highest) one."
  [levels preferred-suffix]
  (let [suffixes (set (map first levels))]
    (or (some suffixes [preferred-suffix fallback-thinking-level])
        (first (peek levels)))))

(defn ^:private parse-models
  "fetchAvailableModels' chat models, as model configs. The levels of a model
   offered at several thinking levels are one model, its variants: each sends
   its level's model id (`:model`, see `request-opts`), the `default` one the
   level of the account's default model (`defaultAgentModelId`), which is
   marked `:default?`."
  [{:keys [models groupedModels defaultAgentModelId] :as body}]
  (let [selectable (selectable-model-ids body)
        entries (into {}
                      (comp (filter (partial chat-model? body selectable))
                            (map (fn [[model-id entry]] [(name model-id) entry])))
                      models)
        groups (thinking-groups groupedModels (set (keys entries)))
        preferred-suffix (some (fn [[_ levels]]
                                 (some (fn [[suffix id]] (when (= id defaultAgentModelId) suffix)) levels))
                               groups)
        grouped-ids (set (for [[_ levels] groups [_ id] levels] id))
        mark-default (fn [config default?]
                       (cond-> config
                         default? (update :discovered-provider-data assoc :default? true)))]
    (merge
     (into {}
           (keep (fn [[id entry]]
                   (when-not (grouped-ids id)
                     [id (mark-default (model-config entry) (= id defaultAgentModelId))])))
           entries)
     (into {}
           (map (fn [[group levels]]
                  (let [suffix (default-level levels preferred-suffix)
                        default-id (some (fn [[s id]] (when (= s suffix) id)) levels)]
                    [group (-> (model-config (get entries default-id))
                               (assoc :discovered-variants (into {"default" {:model default-id}}
                                                                 (map (fn [[s id]] [s {:model id}]))
                                                                 levels))
                               (mark-default (some #(= defaultAgentModelId (second %)) levels)))])))
           groups))))

(defn ^:private models-override
  "`:models-override-fn`: with a login, the account's models. When Cloud Code
   doesn't answer, the configured ones."
  [{:keys [provider config auth-type api-key api-url provider-auth]}]
  (when (= :auth/oauth auth-type)
    (or (try
          (not-empty (parse-models (fetch-available-models! (cond-> (endpoint provider config)
                                                              api-url (assoc :api-url api-url))
                                                            api-key
                                                            (:project-id provider-auth))))
          (catch Exception e
            (logger/warn logger-tag "Could not fetch the account's models:" (ex-message e))
            nil))
        llm-util/no-native-models)))

(defn ^:private list-models
  "The API's `:list-models`: only a login lists models (see `models-override`)."
  [_ctx _request]
  nil)

(def ^:private named-window-minutes
  {"hourly" 60 "daily" 1440 "weekly" 10080})

(defn ^:private window-minutes
  "The minutes of a quota bucket's `window`, e.g. `5h` or `weekly`."
  [window]
  (when-let [window (shared/not-blank window)]
    (let [window (string/lower-case (string/trim window))]
      (or (get named-window-minutes window)
          (llm-util/duration-id->minutes window)))))

(defn ^:private bucket->window
  "A quota window from a bucket of `group`, labeled with the group's name and
   the bucket's window. Cloud Code leaves out a `remainingFraction` of 0."
  [group {:keys [bucketId displayName window remainingFraction resetTime]}]
  (let [minutes (window-minutes window)
        period (or (llm-util/minutes->label minutes) (shared/not-blank window))
        group-label (or (shared/not-blank (:displayName group)) displayName)
        id (or (shared/not-blank bucketId)
               (some->> [group-label period] (keep slug) seq (string/join "-")))]
    (when id
      (assoc-some {:id id
                   :label (string/join " " (keep shared/not-blank [(or group-label id) period]))
                   :used-percent (llm-util/round1
                                  (* 100 (- 1.0 (max 0.0 (min 1.0 (or (llm-util/parse-number remainingFraction) 0.0))))))}
                  :resets-at (llm-util/->epoch-seconds resetTime)
                  :window-minutes minutes))))

(defn ^:private quota-summary->windows
  "Quota windows from retrieveUserQuotaSummary: one per bucket (e.g. a weekly
   and a 5h limit) of each group of models sharing a quota, as Cloud Code
   names them (e.g. `Gemini Models`, `Claude and GPT models`)."
  [{:keys [groups]}]
  (vec (for [group groups
             :when (map? group)
             bucket (:buckets group)
             :when (map? bucket)
             :let [window (bucket->window group bucket)]
             :when window]
         window)))

(defn ^:private fetch-quota
  "`:quota :fetch`: the account's quota windows."
  [{:keys [provider-auth config provider]}]
  (let [project (:project-id provider-auth)]
    (quota-summary->windows
     (cloud-code-post! (endpoint (or provider "antigravity") config)
                       (:api-key provider-auth)
                       "retrieveUserQuotaSummary"
                       (if project {:project project} {})))))

;; --- Logging in

(defn ^:private in-background!
  "Runs `f` off the callback server's request thread, logging its failure."
  [f]
  (future
    (try
      (f)
      (catch Exception e
        (logger/error logger-tag "Finishing the login failed:" (ex-message e))))))

(defn ^:private start-callback-server!
  "Serves the browser redirect of a login started with `verifier` and
   `state`: the code is exchanged before the browser gets its page, so the
   page tells whether the login worked. `on-login` gets the tokens,
   `on-failure` the reason. Throws when the port can't be listened on."
  [{:keys [verifier state on-login on-failure]}]
  (let [server* (promise)
        stop! #(future
                 (Thread/sleep 2000) ;; let the browser render the page
                 (oauth/stop-oauth-server! callback-port @server*))]
    (deliver server*
             (:server
              (oauth/start-oauth-server!
               {:port callback-port
                :callback-path callback-path
                :sync-success? true
                :on-success (fn [{:keys [code] :as callback}]
                              (when (not= state (:state callback))
                                (throw (ex-info "This browser tab belongs to an earlier login attempt: finish the login in the tab ECA opened last, or start it again." {})))
                              (try
                                (on-login (oauth-authorize code verifier))
                                (catch Exception e
                                  (logger/error logger-tag "OAuth completion failed:" (ex-message e))
                                  (on-failure (ex-message e))
                                  (throw e))
                                (finally
                                  (stop!))))
                :on-error (fn [error]
                            (logger/error logger-tag "OAuth error:" error)
                            (on-failure error)
                            (stop!))})))))

(defn ^:private save-login!
  "Saves the login's tokens and the account's project under `provider`."
  [provider db* config {:keys [access-token refresh-token expires-at]}]
  (let [project (account-project! provider config access-token)]
    (logger/info logger-tag (format "Logged in, tier %s, paid tier %s, %s project"
                                    (:tier project "unknown") (:paid-tier project "none")
                                    (if (:project-id project) "with a" "without a")))
    (swap! db* assoc-in [:auth provider]
           (merge {:step :login/done
                   :type :auth/oauth
                   :api-key access-token
                   :refresh-token refresh-token
                   :expires-at expires-at}
                  project))))

(defn ^:private start-login!
  "Starts a browser login, calling `done!` once it's saved, and `on-failure`
   with the reason when it fails: the browser URL."
  [provider db* config done! on-failure]
  (let [{:keys [verifier state url]} (oauth-url)]
    (start-callback-server!
     {:verifier verifier
      :state state
      :on-login (fn [tokens]
                  (in-background! (fn []
                                    (save-login! provider db* config tokens)
                                    (done!))))
      :on-failure on-failure})
    url))

;; Settings-based login (providers/login flow)

(defn ^:private start-google-login!
  "The `google` login method's `:start`."
  [provider db* config done!]
  (swap! db* assoc-in [:auth provider] {:step :login/waiting-browser})
  {:action "authorize"
   :url (start-login! provider db* config done! (constantly nil))
   :message "Sign in with your Google account in the browser. ECA will finish the login automatically."})

;; Chat-based login (/login antigravity)

(def ^:private terms-warning
  (str "Note: Google's Antigravity terms forbid using Antigravity's login outside Antigravity, "
       "and Google may suspend the account's Antigravity access for it."))

(defn ^:private start-step [{:keys [db* chat-id provider config send-msg! login-done!]}]
  (swap! db* assoc-in [:chats chat-id :login-provider] provider)
  (swap! db* assoc-in [:auth provider] {:step :login/waiting-browser})
  (let [url (start-login! provider db* config
                          (fn []
                            (send-msg! "")
                            (login-done!))
                          (fn [error]
                            (send-msg! (str "Error logging in with Google: " error))))]
    (send-msg! (format "%s\n\nOpen your browser at: [Google login](%s)\n\nSign in with your Google account, then ECA will finish the login automatically."
                       terms-warning url))))

(defn ^:private waiting-browser-step [{:keys [send-msg!]}]
  (send-msg! "Waiting for the Google login in the browser. Type 'cancel' to stop."))

(defn ^:private renew-token-step
  "`:login/renew-token`: new tokens, keeping the refresh token when Google
   sends none, and the account's project when the login got none."
  [{:keys [db* provider config]}]
  (let [auth (get-in @db* [:auth provider])
        {:keys [access-token refresh-token expires-at]} (oauth-refresh (:refresh-token auth))
        project (when-not (:project-id auth)
                  (account-project! provider config access-token))]
    (swap! db* update-in [:auth provider] merge
           (merge {:step :login/done
                   :type :auth/oauth
                   :api-key access-token
                   :refresh-token refresh-token
                   :expires-at expires-at}
                  project))))

;; --- Errors

(defn ^:private error-body
  "Cloud Code's error, from its JSON error body (an object, or an array of
   them)."
  [body]
  (let [parsed (parse-json body)
        parsed (if (sequential? parsed) (first parsed) parsed)]
    (when (map? parsed)
      (:error parsed))))

(defn ^:private enrich-error
  "`:errors :enrich`: Cloud Code's error message and status."
  [{:keys [error-data]}]
  (if-let [{:keys [message status]} (error-body (:body error-data))]
    (cond-> error-data
      status (assoc :code status)
      message (assoc :message (str "Antigravity " (or status "error") ": " message)))
    error-data))

(defn ^:private duration->ms
  "Milliseconds of a protobuf duration, e.g. `3.95s`."
  [duration]
  (when-let [[_ seconds] (and (string? duration) (re-matches #"\s*([0-9.]+)s\s*" duration))]
    (some-> (parse-double seconds) (* 1000) long)))

(defn ^:private retry-after-ms
  "`:errors :retry-after-ms`: when a 429's quota resets (epoch ms), from its
   RetryInfo detail or its \"reset after 3s\" message."
  [{:keys [error-data]}]
  (when-let [{:keys [details message]} (error-body (:body error-data))]
    (when-let [delay-ms (or (some #(when (string/ends-with? (str (get % (keyword "@type"))) "RetryInfo")
                                     (duration->ms (:retryDelay %)))
                                  details)
                            (some-> (re-find #"reset after (\d+)s" (str message)) second parse-long (* 1000)))]
      (+ (System/currentTimeMillis) delay-ms))))

;; --- The API: Gemini's generateContent in Cloud Code's envelope

(defn ^:private encode-tool-name
  "A tool name Gemini takes: letters, digits, `_`, `.`, `:` and `-`, starting
   with a letter or `_`, 64 characters at most."
  [full-name]
  (let [n (string/replace (str full-name) #"[^A-Za-z0-9_.:-]" "_")
        n (if (re-find #"^[A-Za-z_]" n) n (str "_" n))]
    (subs n 0 (min 64 (count n)))))

(def ^:private schema-keys
  "JSON schema keys Gemini's function parameters take."
  #{:type :format :description :nullable :enum :properties :required :items
    :minItems :maxItems :minimum :maximum :minLength :maxLength :pattern :anyOf})

(def ^:private schema-formats #{"enum" "date-time"})

(def ^:private max-schema-ref-depth 8)

(defn ^:private resolve-ref [root ref]
  (when-let [[_ section k] (and (string? ref) (re-matches #"#/(\$defs|definitions)/(.+)" ref))]
    (get-in root [(keyword section) (keyword k)])))

(defn ^:private clean-schema
  "`schema` as Gemini takes function parameters: an OpenAPI subset, without
   `$ref`s (inlined), `const` (an enum), type lists (nullable) or `oneOf` (an
   `anyOf`), nor the keys it rejects."
  ([schema] (clean-schema schema schema 0))
  ([root schema depth]
   (if-not (map? schema)
     schema
     (let [schema (if-let [target (and (:$ref schema) (< depth max-schema-ref-depth) (resolve-ref root (:$ref schema)))]
                    (merge (dissoc schema :$ref) target)
                    schema)
           [types nullable?] (let [t (:type schema)]
                               (if (sequential? t)
                                 [(remove #{"null"} t) (some #{"null"} t)]
                                 [t nil]))
           schema (cond-> schema
                    (contains? schema :const) (assoc :enum [(:const schema)])
                    (and (:oneOf schema) (not (:anyOf schema))) (assoc :anyOf (:oneOf schema))
                    (sequential? (:type schema)) (assoc :type (first types))
                    nullable? (assoc :nullable true)
                    (and (:format schema) (not (schema-formats (:format schema)))) (dissoc :format)
                    (:allOf schema) (as-> s (reduce (fn [acc sub]
                                                      (let [sub (clean-schema root sub (inc depth))]
                                                        (cond-> acc
                                                          (:properties sub) (update :properties merge (:properties sub))
                                                          (:required sub) (update :required (fnil into []) (:required sub))
                                                          (and (:type sub) (not (:type acc))) (assoc :type (:type sub)))))
                                                    s (:allOf s))))
           clean #(clean-schema root % (inc depth))
           schema (select-keys schema schema-keys)
           schema (cond-> schema
                    (map? (:properties schema)) (update :properties update-vals clean)
                    (:items schema) (update :items clean)
                    (sequential? (:anyOf schema)) (update :anyOf #(mapv clean %))
                    (sequential? (:required schema)) (update :required (fn [required]
                                                                         (let [props (set (map name (keys (:properties schema))))]
                                                                           (vec (distinct (filter #(props (name %)) required)))))))]
       (cond-> schema
         (and (= "object" (:type schema)) (empty? (:properties schema))) (dissoc :properties :required)
         (empty? (:required schema)) (dissoc :required))))))

(defn ^:private ->function-declaration [{:keys [full-name description parameters]}]
  (let [params (clean-schema parameters)]
    (assoc-some {:name (encode-tool-name full-name)
                 :description (or description "")}
                ;; Gemini rejects objects without properties: no parameters then
                :parameters (when (seq (:properties params)) (assoc params :type "object")))))

(defn ^:private text-part [text]
  (when-not (string/blank? text)
    {:text text}))

(defn ^:private image-part [{:keys [media-type base64]}]
  (when base64
    {:inlineData {:mimeType (or media-type "image/png") :data base64}}))

(defn ^:private content-parts
  "The parts of a message's content, a string or blocks."
  [content supports-image?]
  (if (string? content)
    (keep text-part [content])
    (keep (fn [block]
            (case (some-> (:type block) name)
              "text" (text-part (:text block))
              "image" (when supports-image? (image-part block))
              nil))
          content)))

(def ^:private google-providers
  "fetchAvailableModels' `modelProvider` and `apiProvider` of Gemini models."
  #{"MODEL_PROVIDER_GOOGLE" "API_PROVIDER_GOOGLE_GEMINI"})

(defn ^:private thought-signature-sentinel?
  "Whether a function call without a thought signature takes
   `skip-thought-signature`: a thinking Gemini model's, as fetchAvailableModels
   tells (`provider-data`, see `model-config`), else one named Gemini 3 or
   later."
  [model provider-data]
  (let [{:keys [model-provider api-provider thinking?]} provider-data]
    (if (or model-provider api-provider)
      (boolean (and (some google-providers [model-provider api-provider])
                    thinking?))
      (boolean (re-find #"(?i)gemini-(?:[3-9]|\d\d)" (str model))))))

(defn ^:private group-parallel-tool-calls
  "Within each run of tool_call/tool_call_output messages, the calls first:
   Gemini wants a model turn with all the calls, then a user turn with all
   their responses."
  [messages]
  (let [tool-msg? #(contains? #{"tool_call" "tool_call_output"} (:role %))]
    (->> messages
         (partition-by tool-msg?)
         (mapcat (fn [group]
                   (if (tool-msg? (first group))
                     (let [{calls "tool_call" outputs "tool_call_output"} (group-by :role group)]
                       (concat calls outputs))
                     group))))))

(defn ^:private message->content
  "One ECA history message as a Gemini content, `{:role :parts}`, nil when
   Gemini has nothing to get from it: its reasoning, other providers' server
   tools. A call without a signature gets the sentinel with `sentinel?`."
  [{:keys [role content]} supports-image? sentinel?]
  (let [foreign-api? (let [origin (:api content)]
                       (and origin (not= :antigravity origin)))]
    (case role
      "user" {:role "user" :parts (content-parts content supports-image?)}
      "system" {:role "user" :parts (content-parts content false)}
      "assistant" {:role "model" :parts (content-parts content false)}
      "tool_call" (when-not foreign-api?
                    {:role "model"
                     :parts [(assoc-some {:functionCall {:name (encode-tool-name (:full-name content))
                                                         :args (or (:arguments content) {})
                                                         :id (:id content)}}
                                         :thoughtSignature (or (:external-id content)
                                                               (when sentinel? skip-thought-signature)))]})
      "tool_call_output" (when-not foreign-api?
                           (let [text (llm-util/stringfy-tool-result content)
                                 images (when supports-image?
                                          (filter #(= :image (:type %)) (-> content :output :contents)))]
                             {:role "user"
                              :parts (into [{:functionResponse {:name (encode-tool-name (:full-name content))
                                                                :id (:id content)
                                                                :response (if (:error content)
                                                                            {:error text}
                                                                            {:output text})}}]
                                           (keep image-part)
                                           images)}))
      nil)))

(defn ^:private ->contents
  "ECA's history as Gemini contents, consecutive turns of a role merged."
  [messages supports-image? sentinel?]
  (->> (group-parallel-tool-calls messages)
       (keep #(message->content % supports-image? sentinel?))
       (filter (comp seq :parts))
       (reduce (fn [acc {:keys [role parts] :as content}]
                 (let [prev (peek acc)]
                   (if (= role (:role prev))
                     (conj (pop acc) (update prev :parts into parts))
                     (conj acc (update content :parts vec)))))
               [])))

(def ^:private thinking-config
  ;; No level nor budget: a model id is one thinking level, which Cloud Code
  ;; applies itself, Claude's too
  {:includeThoughts true})

(defn ^:private generate-request
  "The `request` of the envelope: Gemini's generateContent body."
  [{:keys [model provider-data instructions tools max-output-tokens reason? supports-image? extra-payload]} messages]
  (deep-merge
   (assoc-some {:contents (->contents messages supports-image? (thought-signature-sentinel? model provider-data))
                :systemInstruction {:role "user"
                                    :parts [{:text (str system-instruction-prefix instructions)}]}
                :sessionId session-id}
               :tools (when (seq tools)
                        [{:functionDeclarations (mapv ->function-declaration tools)}])
               :generationConfig (not-empty
                                  (assoc-some {}
                                              :maxOutputTokens max-output-tokens
                                              :thinkingConfig (when reason? thinking-config))))
   extra-payload))

(defn ^:private envelope [{:keys [model project-id]} request]
  {:project (or project-id default-project-id)
   :model model
   :request request
   :userAgent "antigravity"
   :requestType "agent"
   :requestId (str "agent-" (random-uuid))})

(defn ^:private request-headers [api-key ua extra-headers stream?]
  (merge (assoc-some {"Authorization" (str "Bearer " api-key)
                      "Content-Type" "application/json"
                      "User-Agent" (or ua (user-agent nil))
                      ;; Keep SSE uncompressed so it streams as it comes
                      "accept-encoding" "identity"}
                     "Accept" (when stream? "text/event-stream"))
         extra-headers))

(defn ^:private stream-error
  "The error a streamed event carries, Cloud Code reporting a failure after
   the 200 status, as error data."
  [data]
  (let [data (if (sequential? data) (first data) data)]
    (when-let [{:keys [code message status] :as error} (and (map? data) (:error data))]
      (cond-> {:message (str "Antigravity " (or status "error") ": " (or message (pr-str error)))
               :body (json/generate-string data)}
        (int? code) (assoc :status code)))))

(defn ^:private base-request!
  "POSTs `body`: with `on-data`, streams its events to it, else returns the
   response's `:response`. Failures go to `on-error`."
  [{:keys [rid api-url api-key user-agent body extra-headers on-data on-error on-response-headers cancelled?
           response-headers-timeout-seconds stream-idle-timeout-seconds]}]
  (let [stream? (boolean on-data)
        url (cloud-code-url api-url (if stream? "streamGenerateContent?alt=sse" "generateContent"))
        headers (request-headers api-key user-agent extra-headers stream?)]
    (llm-util/log-request logger-tag rid url body headers)
    (try
      (let [{:keys [status body] resp-headers :headers}
            (http/post url
                       {:headers headers
                        :body (json/generate-string body)
                        :throw-exceptions? false
                        :decompress-body false
                        :http-client (client/merge-with-global-http-client {})
                        :middleware (when stream?
                                      (client/stream-middleware cancelled? response-headers-timeout-seconds))
                        :as (if stream? :stream :string)})]
        (when on-response-headers
          (on-response-headers resp-headers))
        (if (not= 200 status)
          (let [body-str (if stream? (slurp body) body)]
            (logger/warn logger-tag (format "Unexpected response status: %s body: %s" status body-str))
            (on-error {:message (format "Antigravity response status: %s body: %s" status body-str)
                       :status status
                       :body body-str
                       :headers resp-headers}))
          (if-not stream?
            (let [parsed (parse-json body)]
              (llm-util/log-response logger-tag rid "response" parsed)
              (:response parsed))
            (let [{:keys [touch-fn set-reading-fn stop-fn reason*]}
                  (llm-util/start-stream-watchdog! body cancelled?
                                                   (when stream-idle-timeout-seconds
                                                     {:idle-timeout-ms (* 1000 stream-idle-timeout-seconds)}))]
              (try
                (with-open [rdr (io/reader body)]
                  (loop [events (llm-util/event-data-seq rdr)]
                    (when-let [[event data] (first events)]
                      (set-reading-fn false)
                      (touch-fn)
                      (llm-util/log-response logger-tag rid event data)
                      (if-let [error (stream-error data)]
                        (on-error error)
                        (do (on-data data)
                            (set-reading-fn true)
                            (recur (rest events)))))))
                :done
                (catch java.io.IOException e
                  (let [reason @reason*]
                    (cond
                      (= :cancelled reason) (throw (ex-info "Stream cancelled" {:silent? true}))
                      (= :idle-timeout reason) (on-error (llm-util/idle-timeout-error stream-idle-timeout-seconds e))
                      :else (on-error {:exception e :message (llm-util/connection-error-message e)})))
                  nil)
                (finally
                  (stop-fn)))))))
      (catch clojure.lang.ExceptionInfo e
        (if (:silent? (ex-data e))
          (throw e)
          (on-error (llm-util/request-error e))))
      (catch Exception e
        (on-error (llm-util/request-error e))))))

(def ^:private refusal-reasons
  #{"SAFETY" "RECITATION" "BLOCKLIST" "PROHIBITED_CONTENT" "SPII" "IMAGE_SAFETY" "LANGUAGE"})

(defn ^:private ->usage [{:keys [promptTokenCount candidatesTokenCount thoughtsTokenCount cachedContentTokenCount]}]
  (let [cached (or cachedContentTokenCount 0)]
    {:input-tokens (max 0 (- (or promptTokenCount 0) cached))
     :input-cache-read-tokens cached
     :input-cache-creation-tokens 0
     :output-tokens (+ (or candidatesTokenCount 0) (or thoughtsTokenCount 0))}))

(defn ^:private stream-handler
  "A request's event handler and its state: the text, reasoning and tool
   calls go to the callbacks as they come."
  [{:keys [on-message-received on-reason on-prepare-tool-call]} tool-names]
  (let [state* (atom {:tool-calls []})
        finish-reason! (fn [signature]
                         (when-let [id (:reason-id @state*)]
                           (on-reason (assoc-some {:status :finished :id id}
                                                  :external-id (or (:reason-signature @state*) signature)))
                           (swap! state* dissoc :reason-id :reason-signature)))
        on-part (fn [{:keys [text thought thoughtSignature functionCall inlineData]}]
                  (if thought
                    (do
                      (when-not (:reason-id @state*)
                        (let [id (str (random-uuid))]
                          (swap! state* assoc :reason-id id)
                          (on-reason {:status :started :id id})))
                      (when (seq text)
                        (on-reason {:status :thinking :id (:reason-id @state*) :text text}))
                      (when thoughtSignature
                        (swap! state* assoc :reason-signature thoughtSignature)))
                    (do
                      (finish-reason! (when-not functionCall thoughtSignature))
                      (cond
                        functionCall
                        (let [encoded (:name functionCall)
                              arguments (json/parse-string (json/generate-string (or (:args functionCall) {})))
                              call (assoc-some {:id (or (not-empty (:id functionCall)) (str (random-uuid)))
                                                :full-name (get tool-names encoded encoded)
                                                :arguments arguments}
                                               :external-id thoughtSignature)]
                          (swap! state* update :tool-calls conj call)
                          (on-prepare-tool-call {:id (:id call)
                                                 :full-name (:full-name call)
                                                 :arguments-text (json/generate-string arguments)}))

                        (seq text)
                        (do (swap! state* assoc :content? true)
                            (on-message-received {:type :text :text text}))

                        (:data inlineData)
                        (do (swap! state* assoc :content? true)
                            (on-message-received {:type :image
                                                  :media-type (:mimeType inlineData)
                                                  :base64 (:data inlineData)}))))))]
    {:state* state*
     :finish-reason! finish-reason!
     :on-data (fn [data]
                (let [{:keys [candidates usageMetadata promptFeedback]} (or (:response data) data)
                      {:keys [content finishReason]} (first candidates)]
                  (doseq [part (:parts content)]
                    (on-part part))
                  (when usageMetadata
                    (swap! state* assoc :usage usageMetadata))
                  (when-let [blocked (:blockReason promptFeedback)]
                    (swap! state* assoc :finish-reason blocked))
                  (when finishReason
                    (swap! state* assoc :finish-reason finishReason))))}))

(defn chat!
  "Streams a chat request through Cloud Code, running the tool loop, or,
   without callbacks, returns its `{:output-text}`."
  [{:keys [api-url api-key user-agent extra-headers cancelled? response-headers-timeout-seconds stream-idle-timeout-seconds]
    :as opts}
   {:keys [on-message-received on-error on-tools-called on-usage-updated on-response-headers retry-request]
    :as callbacks}]
  (let [tool-names* (atom {})
        body-for (fn [{:keys [past-messages user-messages tools]}]
                   (reset! tool-names* (into {} (map (fn [{:keys [full-name]}] [(encode-tool-name full-name) full-name])) tools))
                   (envelope opts (generate-request (assoc opts :tools tools) (concat past-messages user-messages))))
        request-opts (fn [body api-key]
                       {:rid (llm-util/gen-rid)
                        :api-url api-url
                        :api-key api-key
                        :user-agent user-agent
                        :body body
                        :extra-headers extra-headers
                        :cancelled? cancelled?
                        :on-response-headers on-response-headers
                        :response-headers-timeout-seconds response-headers-timeout-seconds
                        :stream-idle-timeout-seconds stream-idle-timeout-seconds})]
    (if-not callbacks
      (let [error* (atom nil)
            response (base-request! (assoc (request-opts (body-for opts) api-key)
                                           :on-error #(reset! error* %)))]
        (or (some->> @error* (hash-map :error))
            {:output-text (->> (get-in response [:candidates 0 :content :parts])
                               (remove :thought)
                               (keep :text)
                               (string/join ""))}))
      (letfn [(stream! [body api-key on-error]
                ;; One HTTP attempt: its own parser state, retried from here
                ;; while nothing streamed yet.
                (let [{:keys [state* finish-reason! on-data]} (stream-handler callbacks @tool-names*)
                      error* (atom nil)
                      result (base-request! (assoc (request-opts body api-key)
                                                   :on-data on-data
                                                   :on-error #(compare-and-set! error* nil %)))]
                  (cond
                    ;; replay-safe while nothing reached the chat
                    @error* (let [{:keys [content? tool-calls]} @state*]
                              (on-error @error* (not (or content? (seq tool-calls)))))
                    (= :done result) (let [{:keys [tool-calls usage finish-reason content?]} @state*]
                                       (finish-reason! nil)
                                       (when usage (on-usage-updated (->usage usage)))
                                       (cond
                                         (seq tool-calls)
                                         (when-let [{:keys [new-messages tools fresh-api-key]} (on-tools-called tool-calls)]
                                           (continue! (body-for {:past-messages (message-sanitize/sanitize-outbound-messages new-messages)
                                                                 :tools tools})
                                                      (or fresh-api-key api-key)))

                                         (= "MAX_TOKENS" finish-reason)
                                         (on-message-received {:type :limit-reached :tokens (->usage usage)})

                                         (and (not content?) (refusal-reasons finish-reason))
                                         (on-message-received {:type :refusal :category finish-reason})

                                         content?
                                         (on-message-received {:type :finish :finish-reason (or finish-reason "STOP")})

                                         :else
                                         (on-error {:message "Antigravity stream ended without a response"
                                                    :error/type :premature-stop}
                                                   true))))))
              (continue! [body api-key]
                ;; A tool loop's next request: retried on its own, as the turn's
                ;; first one is by the caller.
                (letfn [(attempt! [attempt]
                          (stream! body api-key
                                   (fn [error-data replay-safe?]
                                     (if retry-request
                                       (retry-request {:error-data error-data
                                                       :attempt attempt
                                                       :replay-safe? replay-safe?
                                                       :on-give-up on-error
                                                       :retry-fn attempt!})
                                       (on-error error-data)))))]
                  (attempt! 0)))]
        (stream! (body-for opts) api-key (fn [error-data _replay-safe?] (on-error error-data)))))))

(defn ^:private request-opts
  "A request's options (the declaration's `:request-opts`): only a Google
   login (OAuth) authenticates, never an API key; with its project. A
   variant's `:model` (see `parse-models`) is the model id to send, e.g.
   `gemini-4-neon-low` for `gemini-4-neon`'s `low` variant."
  [_opts {:keys [model flat-instructions user-messages past-messages tools max-output-tokens reason? supports-image?
                 extra-payload extra-headers api-url api-key auth-type provider-auth provider-config model-capabilities
                 cancelled? response-headers-timeout-seconds stream-idle-timeout-seconds]}]
  (when-not (and (= :auth/oauth auth-type) api-key)
    (throw (ex-info "Antigravity needs a Google login: run /login antigravity. It never uses an API key, so unset ANTIGRAVITY_API_KEY and any `key` of the antigravity provider." {})))
  (let [variant-model (shared/not-blank (when (string? (:model extra-payload)) (:model extra-payload)))]
    {:model (or variant-model model)
     :provider-data (:provider-data model-capabilities)
     :instructions flat-instructions
     :user-messages user-messages
     :past-messages past-messages
     :tools tools
     :max-output-tokens max-output-tokens
     :reason? reason?
     :supports-image? supports-image?
     :extra-payload (not-empty (dissoc extra-payload :model))
     :extra-headers extra-headers
     :api-url api-url
     :api-key api-key
     :user-agent (user-agent provider-config)
     :project-id (:project-id provider-auth)
     :cancelled? cancelled?
     :response-headers-timeout-seconds response-headers-timeout-seconds
     :stream-idle-timeout-seconds stream-idle-timeout-seconds}))

(def ^:private fallback-default-model
  "The default model until the account's models come, one of the
   `:config-defaults` ones."
  "antigravity/gemini-4-neon")

(defn ^:private default-model
  "With a Google login, the account's default model (fetchAvailableModels'
   `defaultAgentModelId`, see `parse-models`), else `fallback-default-model`,
   else the first of its Gemini models (the declaration's `:default-model`)."
  [{:keys [db]}]
  (when (= :auth/oauth (get-in db [:auth "antigravity" :type]))
    (let [models (into (sorted-map)
                       (filter #(string/starts-with? (key %) "antigravity/"))
                       (:models db))]
      (or (some (fn [[full-model capabilities]]
                  (when (get-in capabilities [:provider-data :default?]) full-model))
                models)
          (when (contains? models fallback-default-model) fallback-default-model)
          (first (filter #(string/includes? % "gemini") (keys models)))
          (first (keys models))))))

(defn ^:private level-variants
  "The `:variants` of a model offered at the thinking levels `suffixes`, the
   `default` one at `default-suffix`, as `parse-models` discovers them."
  [model suffixes default-suffix]
  (into {"default" {:model (str model "-" default-suffix)}}
        (map (fn [suffix] [suffix {:model (str model "-" suffix)}]))
        suffixes))

(def ^:private fallback-models
  "The models until the account's models come (`:config-defaults`)."
  {"gemini-4-neon" {:limit {:context 1048576 :output 262144}
                    :imageInput true
                    :variants (level-variants "gemini-4-neon" ["low" "medium" "high" "xhigh"] fallback-thinking-level)}
   "gemini-4-hydrogen" {:limit {:context 1048576 :output 262144}
                        :imageInput true
                        :variants (level-variants "gemini-4-hydrogen" ["low" "medium" "high" "xhigh"] fallback-thinking-level)}
   "gemini-4-carbon" {:limit {:context 1048576 :output 262144}
                      :imageInput true
                      :variants (level-variants "gemini-4-carbon" ["low" "medium" "high"] fallback-thinking-level)}})

(def api-module
  {:id :eca/api-antigravity
   :description "Antigravity's Cloud Code API: Gemini's generateContent in a project envelope."
   :apis {"antigravity" {:handler (fn [_ctx request callbacks] (chat! request callbacks))
                         :list-models #'list-models}}})

(def module
  {:id :eca/antigravity
   :description "Gemini on a Google AI plan (e.g. Ultra), through Antigravity's Google login."
   :requires #{:eca/api-antigravity}
   :providers {"antigravity" {:label "Antigravity (Google account)"
                              :login {:methods [{:key "google" :label "Google account (OAuth)" :start #'start-google-login!}]
                                      ;; the chat's /login
                                      :steps {:login/start #'start-step
                                              :login/waiting-browser #'waiting-browser-step
                                              :login/renew-token #'renew-token-step}}
                              :quota {:fetch #'fetch-quota}
                              :request-opts #'request-opts
                              :api-fn (constantly :antigravity)
                              :models-override-fn #'models-override
                              :default-model {:rank 5 :fn #'default-model}
                              :errors {:enrich #'enrich-error
                                       :retry-after-ms #'retry-after-ms}}}
   ;; no `key`: only the login authenticates
   :config-defaults {:providers {"antigravity" {:api "antigravity"
                                                :url "${env:ANTIGRAVITY_API_URL:https://daily-cloudcode-pa.googleapis.com}"
                                                :requiresAuth? true
                                                ;; until the account's models come
                                                :models fallback-models}}}})
