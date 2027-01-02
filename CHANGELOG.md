# Changelog

## Unreleased

- Path rules reach the model once, with its first tool call for a matching file, also via the shell or MCP. `fetch_rule`, `enforce` and the event `:file/before-access` are gone.
- Bedrock: apply the approval rules to a call's arguments also with `"stream": false`: a `deny` of e.g. `rm` was skipped and reads outside the workspace didn't ask.
- Don't show `Generating` again when a prompt is stopped while saving chat history.
- Move files without loading them into memory for rollback. Stop the turn if a tool worker crashes before recording a result.
- Keep showing tool progress while parallel calls are running instead of switching to `Generating` as soon as one finishes.
- Check the approval rules again when a `preToolCall` hook changes a call's arguments with `updatedInput`: the changed call skipped the `ask` and `deny` rules.
- Run `preToolCall` hooks at the call's turn: they ran before the earlier calls of the response, so e.g. a check of an edit didn't see the edit before it.
- "Approve and remember" of a shell loop or `if` remembers the commands it runs: after one loop, any other ran without asking, whatever its commands.
- `plan` and `explorer`: deny `find -delete` and `rm` on a later line, ask for `find -exec` and multi-line commands, and don't deny e.g. `grep touch src`.
- Ask for shell commands with a redirection on its own, like `ls; > file`, which empties the file: once `ls` was remembered, they ran without asking.
- Keep using a config file's last valid version while it's invalid, e.g. half-written: its `deny` rules stopped working. Show the error with several workspace folders too.
- Run each shell command alone, in the order the model wrote the calls: an image or file it creates was often opened before it was ready.
- Anthropic: run the web searches Claude calls with other tools; they stayed shown as running. Continue a response paused after many searches; the turn ended without an answer.
- Remove a failed compaction from the chat history also when the model searched the web during it: its prompt and reply were sent again with every message.
- Bedrock: in a chat switched from another provider, don't send that provider's web searches after a local tool, as Bedrock has no such messages.
- When compacting a chat, ask the model to note which skills and other references are still needed and why.

## 0.184.2

- Releases are now immutable, attested and only published with all their binaries. Check a download with `gh attestation verify <file> -R editor-code-assistant/eca`. #770
- MCP OAuth: request the scopes the MCP server asks for, not its authorization server's, which broke most GitHub tools. Log out of the server and connect again to get them. #767
- MCP: `scopes` in `mcpServers` sets the OAuth scopes to request, e.g. for fewer permissions or ones the server doesn't announce. #767

## 0.184.1

- Show built-in tool calls that wait for earlier ones with their usual label, without `Waiting:`, and file changes with the file name, e.g. `Editing foo.clj`.
- Show `/config` in a code block: as markdown, it lost characters like the `*` of regexes, and hung Emacs. editor-code-assistant/eca-emacs#357
- Stop sending an output token limit to `openai-chat` models that output images: Gemini's don't support one, and Nano Banana 3 failed with a 400. #690
- Google: show the error of a response that fails midway. ECA missed it, took the stream for a cut one and kept asking the model to continue. #690

## 0.184.0

- OpenAI Responses: separate the parts of a reasoning summary with a blank line instead of one line break.
- Keep a response's text, thoughts, images and web searches in the chat history in the order the model wrote them.
- GitHub Copilot Responses: keep the model's reasoning in the chat history; it was dropped as Copilot ends it under another id than it starts it with.
- Trim blank lines at the start and end of chat texts, notices and reasoning, live and on replay; clients add the gaps between blocks.
- Show built-in tool calls that wait for earlier ones as waiting, with their real label, e.g. `Waiting: Git commit: fix typo` instead of `Preparing git operation`.

## 0.183.0

- Accept immediate tool approval replies, ignore late ones without saving permissions, and stop showing provider searches and image generation as running after Stop.
- Git and file edits now run in the order the model requested. Only adjacent parallel-safe calls run together. MCP servers and custom tools can opt in with `parallelSafe: true`.
- Return a shell command's output and exit code when the shell exits, even if a background process keeps stdout or stderr open.
- Stop now cancels streaming LLM requests even before response headers arrive. Limit this wait with `responseHeadersTimeoutSeconds` (default 900, `0` disables it).
- Remove raw OpenAI web search citation markers (`citeturn0search1`) from answers and chat history.
- Add Claude Opus 5.6 and Sonnet 5.6 support, with hosted web search, and skip the empty thinking deltas they stream while they think.

## 0.182.0

- `write_file` now labels overwrites as `Overwriting` and shows a diff against the existing file instead of marking every line as new.
- Show the images models output on `openai-chat` providers, e.g. Gemini image models through OpenRouter; `imageOutput` declares models models.dev doesn't know. #690
- Fix `openai-chat` responses that fail after starting (an error in the stream, or a stream cut before its finish_reason) ending silently: show the error or continue. #690

## 0.181.0

- Honor `reasoningHistory` in `openai-chat`, preserve non-string `httpClient` options and correct the `httpClient` schema.
- Auto-compaction no longer stops after three compactions per turn by default. Set `autoCompactMaxPerTurn` globally or per agent to limit it.
- Move cache, chat query and inline completion timings to DEBUG. Omit tool arguments from INFO and stop logging MCP token responses.
- `chat/list` also tells each chat's `agent`, `userMessageCount` and `flags`, so resume pickers can show them.
- Fix chat listings (`chat/list`, resume pickers) showing an untitled chat for each new chat whose agent or model was changed before its first prompt. The ones older versions recorded are removed by the chat cleanup at startup.

## 0.180.0

- The revised compaction prompt focuses on user requests and unfinished work, and ECA reminds agents to check the task list when tasks remain open and the tool is available.
- Add `openai/gpt-6.3-astra`; bump Codex to 0.177.1 so ChatGPT logins can use it.
- Fix inaccurate context usage after compaction, when switching models, and in conversations with images.
- Generate chat titles from text only to avoid resending images; a prompt without text gets its title later.

## 0.179.0
- A model stuck repeating itself in its thinking is cut off: ECA discards that thinking and asks the model to continue; a second loop in the same turn stops it.
- Tell the user when a response is cut off by the model's output or context limit (openai-chat).

## 0.178.0

- Compaction copes with models that skip `compact_chat`: one retry after a reply without it or with a blank summary; failed or broken-off attempts are dropped from history.
- Compaction prompt: weak models skip `compact_chat` far less; `/compact` without input no longer adds an empty instruction.
- Modules: a `:chat/compact` `{:request ..}` may give a `:retry-prompt`; a chat it compacted with `/compact` can compact again (it stayed marked as compacting).
- Add Web Push notifications to the remote API: web clients subscribe a device (`/api/v1/push/*`), and while the remote server runs ECA pushes end-to-end encrypted notifications when a chat finishes, a tool call waits on approval or the agent asks a question. `remote.push.kinds` sets the kinds a device gets unless it chooses.

## 0.177.1

- Security: the remote `GET /` no longer reveals the password on non-LAN hosts (e.g. Tailscale), letting anyone reaching it run commands; generated passwords are now 12 chars.
- Clarify how the Git tool should avoid index lock conflicts and when to chain commands with `&&`.
- `tool/serverUpdated` no longer sends a stopped MCP server with the tools, prompts and resources of its last run, which clients listed as still available.
- Docs: Landing page redesign.
- Docs: Support light/dark mode.

## 0.177.0

- Add voice dictation to the remote web API: `POST /api/v1/transcribe`, as `audio/transcribe`, and the session state's `transcription.providers` for clients connecting later.
- Fix Anthropic dictation sometimes dropping the last words when its transcript ended with more than one utterance.

## 0.176.0

- Add voice dictation for editors, the `eca/transcription` module: `audio/transcribe` turns a recording into text with the provider of the chat's model, using the login or key you already have, and `config/updated`'s `chat.transcription.providers` tells clients the providers that can, so they offer it only in the chats whose model is one of theirs. OpenAI transcribes with a ChatGPT login (the backend Codex uses) or an API key (`gpt-transcribe`), Anthropic with a Claude Max login (Claude Code's speech-to-text), and any other provider, e.g. a gateway like LiteLLM in front of Anthropic, through its OpenAI-compatible endpoint once `providers.<name>.transcription.model` names a model. `transcription.language` and `transcription.model` tune it. Providers declare how they transcribe with `:transcription`.
- Add the `:config/before-notify` module event: modules may add fields to `config/updated` before clients get it. The one after a login or logout goes through the session's diff too, so it only has what changed.

## 0.175.1

- Add `outputTps` to `turnUsage`, how fast the turn's model generated: the output tokens of its responses over the time they took, so clients can show the speed of the whole turn instead of the last response's (`messageOutputTps`). Each response weighs as long as it took, so short ones like tool calls barely sway it. Subagents' responses don't count, as their model may differ.

## 0.175.0

- Add a `turnUsage` content ending each turn, kept with the chat for reopened chats: its model, time, output and input tokens (subagents included) and cost when known.
- Update default models to `anthropic/claude-sonnet-5-5` (from `claude-sonnet-4-6`) and `openai/gpt-6.2-sol` (from `gpt-5.2`), both now listed by default.
- Enable hosted web search for Claude Sonnet 5.5, Haiku 5.5, Fable 5.2 and Mythos 5.2, which Anthropic lists as supporting the `web_search_20250305` tool ECA sends. #677

## 0.174.0

- Support rolling a chat back to a flag via `chat/rollback`: the flag is kept and only what came after it removed; `chat/truncated` then tells it in `afterContentId`.
- Fix approve & remember not applying to parallel tool calls already asking or pending in the same response or a subagent.
- Fix Anthropic chats failing on every turn once they hold more than 20 images and one is over 2000 px: those images are sent as a note with their size.

## 0.173.2

- Fix the ChatGPT (OpenAI `pro`) login failing when retried: each attempt gets its own callback server, and the browser page tells whether the login actually worked.
- Report an OAuth callback port that can't be listened on (taken, or reserved by Windows) as a clear error, not an internal one; on Windows, listen on loopback only.
- Fix MCP OAuth on Windows opening the authorization URL cut at its first `&`.

## 0.173.1

- `baseConfigs` entries can be a file in a git repo, `{"git", "path", "ref"}`, fetched with the machine's git credentials (e.g. SSH keys), so no token is needed.

## 0.173.0

- Add `baseConfigs`: shared configs fetched from HTTPS URLs and merged right above defaults so users override them; cached as last-known-good, refreshed hourly.
- Clarify that subagents cannot see the parent chat and need relevant context in the `spawn_agent` task.
- Fix the remote server (web.eca.dev) logging a stack trace on every request and dropping the connection after each response.
- Serve the remote routes web.eca.dev calls for steering, flags, forks, background jobs and "Accept and remember", which answered 404.
- Fix a reopened chat showing its rejected tool calls as successful calls without their summary.

## 0.172.0

- Encourage models to combine nearby edits instead of splitting them unnecessarily.
- Bump the Codex compatibility version to 0.170.0 for ChatGPT subscription requests and model discovery.
- Add `gpt-6.2-astra` and `gpt-6.2-sol` support: built-in variants `low` to `max` (no `none`), Codex Lite/context fallbacks, web search and image generation.
- Add modular ECA: its features are now modules, which you can list, enable or disable, and extend with your own modules. #699
  - `/modules` lists them and enables or disables one for the session; `modules.<id>.enabled` does it in the config.
  - Write your own in Clojure, run with SCI, loaded from `~/.config/eca/modules/`, `.eca/modules/`, plugins or the config.
  - A module adds tools, tool servers, commands, protocol methods, prompt sections, skills, contexts, providers, LLM APIs and event handlers, and calls ECA through `eca.api`.
  - Optional modules, off by default: `eca/repl` (`--repl`), `eca/remote` and `eca/otel`; `remote.enabled` and `otlp` still enable these two.
  - New `eca-manage` skill, to change ECA itself, from its config to modules, following the docs at eca.dev.
- Add `toolCall.approval.insideWorkspace`: folders outside the workspace that file and shell tools treat as inside it, so your approval rules decide for them.
- Remove the `repoMap` context and `/repo-map-show`, deprecated since 0.59.0: `eca__directory_tree` replaces them.
- Fix a compaction blocked by a preCompact hook in the middle of a turn sending the user's message to the model again.
- Fix `initialize` failing when `initializationOptions` has a key with a slash, e.g. a module id in `modules`.
- Add AWS Bedrock to `/login` and to the providers list; it only had a login form.
- Fix `/login azure` saving no URL, and the Azure login form saving the Chat Completions API instead of the Responses API.
- Tell the code agent to run independent tool calls in parallel and dependent or potentially conflicting calls sequentially.

## 0.171.1

- Add `eca_version` to every hook's stdin payload, so hooks and plugins can adapt to the running ECA version. #697
- Fix tool calls with invalid JSON arguments ending the turn silently or as a connection error: the LLM now gets the error as the call's result and can retry.
- Fix `toolCallRejected` sending `reason` `user` for most rejections, and kebab-case for the rest: it now follows the protocol, with new `hookStopped` and `invalidArguments`.

## 0.171.0

- Send the chat id as `_meta.sessionId` on MCP `tools/call` requests, so MCP servers can keep per-chat state. #696
- Fix trust toggled while a subagent runs not applying to it, e.g. turning trust off left the subagent auto-accepting tool calls. #504
- Improve the `task` tool: plain integer `id` so servers rejecting type unions (e.g. Apple `fm serve`) work, and rules no longer make models redo work after a missed `start`. #693

## 0.170.6

- Remove the `task` tool's reminder to re-check the whole request when the last task is done; tasks are already verified on `complete`.
- Simplify the `code` agent's request-checking instructions: no literal reading of loose instructions, no final sweep, no handling of hypothetical edge cases.

## 0.170.5

- Fix releases since 0.170.2 shipping no binaries: build macOS arm64 on `macos-15` as GitHub retired `macos-14`, and target macOS 14+ for both macOS binaries. #691

## 0.170.4

- Make the `code` agent implement stated behavior literally and check each requirement, including failure paths, before finishing, instead of stopping once existing tests pass.
- Remind the model to check the request requirement by requirement when it completes the last task of the `task` tool.
- Tell models that `shell_command` background jobs stop when ECA exits, so a service meant to keep running is started detached instead.

## 0.170.3

- Fix models calling the `git` tool with a bare subcommand like `status`: its `command` parameter now asks for the full `git`/`gh` command line, and the error says so.
- Fix provider errors like 504 or OpenRouter's 520 ending the turn instead of being retried: any 5xx is now retried, as the OpenAI and Anthropic SDKs do.
- Fix costs below one cent showing as `0.00` in usage and `/costs`: they now keep 2 significant digits (e.g. `0.0012`), larger costs still show cents.

## 0.170.2

- Support the `ECA_MODELS_DEV_URL` env var to fetch the models.dev catalog from a mirror instead.
- Fix `prompts.tools` overrides of `spawn_agent` and `fetch_rule` dropping their available agents and path-scoped rules lists; they're now appended after the override. #671
- Fix Ollama models stopping after announcing a tool call in long chats: send past tool calls as `tool_calls` and merge each response into a single assistant message. #672
- Fix `network` and `connectTimeoutSeconds` settings in `extraConfigs` files being ignored: absolute and `~` paths are now read at startup. #688
- Fix the context usage breakdown counting `@` contexts, AGENTS.md and later system prompt sections as Skills; they now count as System prompt and AGENTS.md. #689
- Fix context-area files and repoMap freezing after the first turn: send them in the user message, in full once, then a one-line notice on change, nothing once removed. #683
- Fix Ollama dropping all user message blocks after the first one, like `@` contexts, context-area files and cursor.

## 0.170.1

- Serialize concurrent edits to the same file and preserve the latest pre-edit content for rollback. #621
- Fix auto-compaction running only once per turn: long (e.g. steered) turns now compact again when the context refills, up to `autoCompactMaxPerTurn` (default 3).
- Fix `chat/rollback` with a null `contentId` truncating history at the first message without one and reverting later file changes; invalid targets now return an error. #669

## 0.170.0

- Fix compaction reusing an old summary when the model returns text without calling `compact_chat`; report failure instead. #629
- Preserve hosted web search and image generation in Codex parallel requests without changing Lite routing. #628
- Fix auto-approved tool calls waiting on an earlier call's manual approval; they now start right away while approvals are still asked one at a time.
- Fix calls to the same MCP server running one at a time across all chats; only stdio writes are serialized now.
- Support MCP progress notifications: each progress report resets the tool-call timeout, and timed-out calls are cancelled on the server.
- Forward MCP tool progress to clients: `toolCallRunning` is re-sent with a `progress` field (`progress`, `total`, `message`), at most once per second per call.

## 0.169.1

- Add `eca-cli` as an official client in docs and landing page.
- Fix landing page hero clipping the editor tabs and demo on tablet and small laptop widths.
- Enable built-in web search for OpenAI GPT-6.1 Sol, GPT-6 Sol, and GPT-6 Luna.
- Fix no models discovered for providers whose models.dev API URL has placeholders, like Cloudflare Workers AI's account id. #662
- Fix Anthropic API-key requests failing with "credit balance is too low": send the "You are Claude Code" system block only with OAuth logins. #666
- Docs: Persistent Documentation sidenav
- Fix Mistral reasoning models failing after the first answer: send past reasoning back as `thinking` chunks, not `reasoning_content`. #674
- Fix missing chat titles and inline completions with Mistral reasoning models, like Mistral Large 4, which reply with thinking + text chunks.
- Fix Mistral rejecting a chat that switched from a Gemini model: do not send Gemini thought signatures to Mistral.

## 0.169.0

- The `finished` progress of a turn that failed (provider or network error, context overflow…) carries an `error` with its message and type, so clients can tell it from a successful turn (e.g. a headless run's exit code).
- A chat renamed with `chat/update` while its title is being generated keeps the new title.
- Official support for `eca-cli` as an official client.
- Docs: Fix landing page hero clipping the editor tabs and demo on tablet and small laptop widths.
- Docs: Add logo wall and improvements in home page. #676

## 0.168.0

- Discover global skills from `~/.agents/skills` and keep one skill per name, with workspace skills overriding global ones.
- Fix compaction, auto-continue and subagent LLM calls in long prompts sending a `${cmd:...}` provider key resolved at prompt start, failing with 401 once the token expires. #634
- Stop re-syncing models, provider catalogs and quotas whenever a `${cmd:...}` provider key prints a new token; only setting or clearing a key re-syncs them.
- Fix Anthropic chats hanging forever when the model stalls mid-response but the API keeps sending pings: pings no longer reset `streamIdleTimeoutSeconds`, so recovery kicks in.

## 0.167.0

- Show output tokens per second (TPS) in the chat usage payload for streamed model responses.
- Fix ChatGPT subscription quota showing an empty `secondary` window with no value for plans without a 5h limit.
- General improvements to docs webpage. #663

## 0.166.0

- Fix resuming a chat restoring the default agent instead of the chat's own agent when it was picked before the first message. #657
- Fix the "dropped N history entries from a previous provider" note repeating on every prompt after a model swap; it now shows once per swap. #660
- Fix install script exiting silently when `unzip` is missing; report missing tools and download errors clearly, and keep the existing binary on failure. #655
- Fix context-overflow auto-recovery not triggering for llama.cpp's `llama-server`, whose "exceeds the available context size" error went unrecognized.
- Speed up rollback, flags and forks on long chats via the `incrementalUpdates` capability: `chat/truncated`, positioned flags, and paged `/fork`, `/btw` and `chat/fork`.
- `grep` no longer reports no matches as a failed tool call; backend errors still fail with the backend message.

## 0.165.1

- Add `toolCall.askUser.trustModeTimeoutSeconds`: in trust mode, an unanswered `ask_user` question times out and the LLM continues with its best judgment.
- Fix OpenAI-compatible chat splitting text around a duplicate thinking block, or dropping a few characters, when one stream chunk carries both reasoning and text.


## 0.165.0

- Fix "Waiting for tool call approval" progress being replaced by "Generating" when another tool call finishes while one still waits for approval. eca-emacs#334
- Retry or auto-continue Anthropic streams that fail mid-response with an `api_error`, `overloaded_error` or `timeout_error` SSE event, instead of ending the prompt.
- Refill the `maxAutoContinues` recovery budget once a response completes and its tools run, so long turns aren't stopped by failures spread across many steps.
- Show consecutive thinking blocks as a single block in chat, live and on resume, without changing the history sent to providers. #643
- Show subscription quota (Claude Pro/Max, ChatGPT, GitHub Copilot) with reset times instead of costs in chat usage and provider status, plus a `/quota` command. #641

## 0.164.0

- Fix "Waiting for tool call approval" progress being replaced by "Generating" when another tool call finishes while one still waits for approval. eca-emacs#334
- Scope "approve & remember" approvals to the chat and its subagents instead of all chats, add `/approvals` and `/forget-approvals` commands to list and forget them. #639

## 0.163.1

- Stop the `shell_command` prompt from asking for a description of the command, as the tool has no such param and calls with it now fail.
- Allow `spawn_agent` to continue a subagent conversation with optional `chat_id`, keeping its history and (unless overridden) model; each run gets fresh step/time budgets. #614

## 0.163.0

- Add subagent `timeoutSeconds`; on timeout or max steps the subagent gets a final no-tools turn to report findings, and a parent stop keeps its partial output. #625
- Fix tool-call continuations sending the provider `key` resolved at prompt start, so a `${cmd:...}` key that prints a short-lived token no longer expires mid-prompt; continuations read the key from the current config. #634
- Support multiple accounts of the same provider (e.g. work and personal subscriptions) via provider `inherit`, like `"anthropic-work": {"inherit": "anthropic"}`. #617
- Fix ECA processes overwriting each other's refreshed provider logins in the global cache.

## 0.162.0

- Reject unknown tool args (e.g. `offset` for `read_file`) with an `INVALID_ARGS` error listing supported params; MCP tools only when `additionalProperties: false`.
- Fix user messages being lost when a prompt fails, is stopped or superseded before the LLM responds; the next prompt and `/resume` now include them. eca-intellij#27
- MCP OAuth: use ECA's Client ID Metadata Document (CIMD) instead of Dynamic Client Registration when the server supports it; bump plumcp to 0.3.0 (MCP spec 2025-11-25). #613
- Update compaction system prompt template for compactions with more quality. #599
- Raise default `streamIdleTimeoutSeconds` to 300 and allow it per provider (also Bedrock), so large tool calls don't time out; on timeout, recovery asks to split large file writes.
- Fix Anthropic requests failing with 400 when an MCP tool schema has top-level `oneOf`/`anyOf`/`allOf`; flatten it and describe the constraint in the tool description.

## 0.161.3

- List the new OpenAI `gpt-6.1-sol` model for ChatGPT OAuth accounts by bumping the Codex client version the backend gates on.
- Fix tool calls staying in progress forever when the LLM response streaming them fails or is auto-recovered; they are now rejected with reason `interrupted`.

## 0.161.2

- List the new OpenAI `gpt-6-sol`/`gpt-6-luna` models for ChatGPT OAuth accounts by bumping the Codex client version the backend gates on.
- Fix `/agent`, `/model` and remote UI agent changes being reverted by the editor's next prompt; `/resume` now also restores the chat agent. eca-emacs#327
- Retry transient `openai-chat` post-tool failures (e.g. 502) before new output without rerunning tools, so sub-agents survive flaky gateways. #620

## 0.161.1

- Add Claude Opus 5.5 support.

## 0.161.0

- Pin plugin sources to verified commits, add explicit `/plugin-update`, and preserve marketplace identity when installing plugins.
- Retry transient Anthropic post-tool failures before new output without rerunning tools; show recovery counts and explain exhausted or disabled recovery.
- Expand `@file` references in custom-command and parameterized-skill arguments into file content before sending the prompt. #163
- Fix steered native commands (e.g. `/sync-system-prompt`) being sent to the LLM as text while the chat runs: run them at the next turn boundary or refuse chat-changing ones. #610
- Return `globalConfigPath` in the `initialize` response so clients open the config file the server actually reads.

## 0.160.3

- Fix built-in GPT-5.x/GPT-6 variants on `openai-chat` providers (e.g. LiteLLM/Azure gateways) sending the Responses `reasoning` object (`Unknown parameter: 'reasoning'`); they now send `reasoning_effort`. #609

## 0.160.2

- Retry one transient GitHub Copilot token-renewal gateway/service failure. #551
- Build native binaries with GraalVM for JDK 25: fixes the idle server burning one CPU core per HTTPS connection closed by a gateway mid-stream. #608

## 0.160.1

- Fix answering pending questions from the remote UI without SSE subscribers; the first editor or HTTP answer wins.
- Fix GitHub Copilot `gpt-5.6-*`/`gpt-6-*` models sent to Chat Completions (`unsupported_api_for_model`) when the `/models` catalog is unavailable: gpt >= 5.3 route to Responses by name.
- Keep the catalog API and reasoning variants of hidden GitHub Copilot models (e.g. `disabled` policy) that are listed explicitly under the provider `models` config.

## 0.160.0

- Fix context usage counting only output tokens on anthropic-compatible providers that report input usage in `message_delta` (e.g. Z.AI). #604
- Accept unescaped square brackets, non-ASCII and other reserved chars in workspace file URI paths. #594 #605
- Fix inflated costs for OpenAI-compatible providers (e.g. Synthetic); count usage once per request before completion and retain received usage on stream errors.
- Tool prompts: push, git config, shell search/read and sub-agents run on explicit request; rule headings are tool-scoped.
- Recover Anthropic streaming responses interrupted by transient TLS `bad_record_mac` failures.
- BREAKING: `plugins.install` now appends across config layers. Set `plugins.installMode` to `replace` beside the list to exclude inherited plugins as before.
- Add `mcpToolSearch` config to keep MCP tool schemas out of context until the LLM loads them with the new `eca__search_tools` tool.
- Fix `/compact` steered while the chat is running: compact with its instructions at the next turn boundary and resume the task, instead of sending it to the LLM as text. #600
- Hide GitHub Copilot models the account can't use (`model_picker_enabled: false` or a `disabled` policy) instead of listing the whole catalog, and don't fall back to models.dev when none is usable. #601
- Pick the GitHub Copilot default model from the account's catalog (`versatile`, then `powerful`, then `lightweight` category) instead of hardcoding `gpt-5.5`, which some plans don't include.
- Fix remote MCP servers whose SSE events omit the space after `event:` (e.g. Z.AI) hanging on initialize; bump plumcp to 0.2.3. #586

## 0.159.0

- Fix `spawn_agent` details to include the agent's configured `variant`; it was only sent when the LLM passed the `variant` argument explicitly.
- Add `gpt-6-astra` support: built-in variants `low`, `medium`, `high`, `xhigh`, `max` (no `none`), Codex Lite/context fallbacks, web search and image generation.
- Fix `directory_tree` hiding gitignored files but not their directories (e.g. `.git`, `target`); listing an ignored dir directly now shows its contents.
- Honor `no_proxy`/`NO_PROXY` when routing HTTP and HTTPS requests through environment-configured proxies. #583
- Stop retrying provider 429 errors that report exhausted usage or billing quota. #405
- Add `/agent` to switch a chat's primary agent without resetting its established model or variant. #428
- Add `autoCompactTokensLeft` to auto-compact when a fixed number of context tokens remain instead of a percentage. #582
- Add `view_image` tool so the agent can load png/jpg/gif/webp files from disk into context as images for models with image input.

## 0.158.1

- Echo user prompt and show a "Loading config" progress before resolving config, so slow `${cmd:...}` keys no longer delay the chat UI.
- Fix config cache thrashing on unrelated db changes, which re-ran `${cmd:...}` commands on every request and poll; cache successful `${cmd:...}` results for 5 minutes.

## 0.158.0

- Build fallback variants from `/v1/models` advertised reasoning efforts (OpenRouter, Synthetic) when no built-in or user variants exist.
- Add `/chats` command listing chats from all workspaces grouped by workspace path, with optional title filter. Workspace roots are persisted in the chats index or hash-recovered.
- Add Claude Fable 5.1 and Mythos 5.1 support.

## 0.157.3

- Add built-in effort variants for Claude models on `openai-chat` providers like OpenRouter, using the `verbosity` param which maps to Anthropic's `output_config.effort`.

## 0.157.2

- Set `ECA_AGENT=1` and `ECA_CHAT_ID` env vars on commands spawned by shell, git, custom tools and hooks so external tooling can detect ECA-spawned commands.

## 0.157.1

- Improve subagent failure result: rate-limit reset time, parsed Anthropic error code, and retry guidance so the parent agent can re-spawn or switch model.

## 0.157.0

- Add `chat/inlinePrompt` protocol method: inline editor prompts backed by regular chats, optionally forking an existing chat without replay. New `chatInline` config for model/agent/variant defaults.
- Return the new `chatId` in the `chat/fork` response and tag inline chats with `kind` in `chat/list`.

## 0.156.0

- Add `/btw` command to ask a side question in a forked chat, keeping the current chat history clean. Runs immediately even while the chat is running (steered /btw is not queued).
- Add `/delete-chat` command to permanently delete the current chat or a chat-id from the `/resume` list, asking confirmation first.

## 0.155.2

- Discover model context limit from llama.cpp/llama-swap `/models` `meta.n_ctx`/`n_ctx_train`, enabling usage limit and auto-compaction for local providers. #577
- Restore parallel function-call batching for ChatGPT OAuth models that advertise Responses Lite and parallel tool-call support. #572
- Increase chatRetentionDays from 14 -> 30.

## 0.155.1

- Fix Anthropic streaming dropping tool calls when providers report `end_turn`/`stop` stop_reason with pending `tool_use` blocks. #576

## 0.155.0

- Add `editor_definition` and `editor_references` tools backed by the editor's language server, behind new client capabilities and `toolCall.editorNav.enabled` config. #351

## 0.154.2

- Retry LLM requests on network failures (VPN/wifi drops: DNS, refused or timed-out connects) with "Network issues" progress, instead of failing or hanging.
- Add `connectTimeoutSeconds` config (default 15) so requests fail fast instead of hanging when the network black-holes connections.

## 0.154.1

- Skip redundant MCP `tool/serverUpdated` notification after prompts/resources listing when the server has none.
- Chat retention (`chatRetentionDays`) now considers when the chat was last updated instead of when it was created, keeping old but still active chats.

## 0.154.0

- Improve `/login` UX: markdown links, provider/method selection via `chat/askQuestion` when supported by client, GitHub Copilot login completes automatically, secrets not echoed.
- Mark MCP servers as `running` right after tools listing, fetching prompts/resources afterwards so slow/unresponsive list requests don't delay server startup.
- Ask user consent and enable the GitHub Copilot per-model policy when a request fails with model_not_supported, instead of surfacing the raw 400 error.

## 0.153.1

- Apply `mcpTimeoutSeconds` to MCP tools/prompts/resources listing, avoiding servers stuck in `starting` state when a list request never gets a response.

## 0.153.0

- Store chats in per-chat cache files with a lazy-loaded index instead of one whole-workspace blob, fixing CPU spikes and slow startup as history grows; legacy caches migrate automatically. #557
- Hooks `db_cache_path` now points at the workspace cache dir instead of `db.transit.json`; `read-chat --db-cache-path` accepts the dir or a legacy file. #557
- Keep `compact_chat` in the tool schema across normal and compact requests, preserving prompt-cache prefixes while rejecting calls outside active compaction.

- Provide token metrics for ollama provider. #567.

## 0.152.0

- Share chat history across git worktrees of the same repo, and merge workspace cache writes from concurrent servers instead of overwriting. #558
- Cache models.dev catalog on disk and fall back to it when the fetch fails, avoiding model capabilities silently degrading (e.g. no image input) on transient network failures.
- Fix ChatGPT OAuth routing and Responses Lite payloads for GPT-5.6 models. #563
- Retry overloaded OpenAI post-tool requests without rerunning completed tools. #563

## 0.151.1

- Fix git tool heredoc failures for messages with apostrophes on old shells (e.g. macOS bash 3.2); git tool now honors `toolCall.shellCommand` path/args config. #562

## 0.151.0

- Return exhausted provider errors and partial output from sub-agents instead of reporting successful empty results.
- Add provider `retry` config for retry counts, backoff, and chat recovery; no-output retries replay the original request.
- Fail fast with the resolved path when a hook action `file` doesn't exist; document that relative hook file paths resolve against the first workspace root.
- Fix OpenAI Responses SSE errors, incomplete responses, and premature stream closes so chats retry or finish instead of staying active.
- Return task status to LLM when changing. #556

## 0.150.1

- Add Claude Opus 5 support.

## 0.150.0

- Abort in-flight LLM streaming requests promptly on prompt stop for OpenAI, GitHub Copilot, Google, Ollama and custom OpenAI-compatible providers (previously only Anthropic/Bedrock), including while waiting for the first token. #554

- Don't reset a chat's model when changing the agent of an already started chat; the agent's `defaultModel` now only applies to chats without an established model. editor-code-assistant/eca-emacs#282
- Fix plugin-provided agents missing from the editor's agent list when model sync finishes before plugin resolution (common with providers using `fetchModels: false`): re-emit the chat config after plugins resolve.
- Surface Anthropic `refusal` stop reason (e.g. Fable safety classifiers) as a clear chat message with Anthropic's category/explanation instead of silently ending the prompt.
- Improve `@`/`#` completion performance: enumerate files via `git ls-files` instead of walking the whole tree, cache dir candidates and avoid re-computing sort keys.

## 0.149.1

- Add `text` chat context type: inline client-supplied text (e.g. editor buffers, terminal output) with a `label` and `content`, delivered with the user message like images. Allows clients to send content that has no filesystem path.

## 0.149.0

- Resolve plugin `dependencies` transitively: marketplace entries and `.eca-plugin/plugin.json` can declare plugins auto-loaded with the install. #552

## 0.148.2

- Recover when the provider rejects an image in the request (e.g. xAI's 512px minimum on MCP tool images): retry without images instead of failing every subsequent prompt.

## 0.148.1

- Fix OpenRouter models failing every prompt with a context-window error: ignore catalog output limits >= context window and use limits from the provider's `/models` endpoint.
- Extend `deepseek-v4` thinking variants (`none`, `high`, `max`) to also match `deepseek-v4-flash` models.
- Fix duplicate errors when a dead connection fails several stacked requests at once, which broke the auto-continue recovery and leaked state into the next prompt. #547

## 0.148.0

- Improve resilience to connections dropped by proxies/networks: retry stale pooled connections, classify the error clearly, auto-continue up to 3 times per prompt. #547
- Fix streaming tool calls dropped when provider sends empty-string `id` in subsequent chunks (e.g. DashScope/Qwen Cloud).
- Truncate oversized failed tool output, preserving full logs on disk instead of overflowing the model context.
- Honor model output limits in OpenAI-compatible Chat Completions and Ollama requests while preserving `extraPayload` overrides.
- Respect `maxSteps` in Markdown agent definitions.
- Support `variant` in Markdown agent frontmatter.

## 0.147.3

- Fix remote server silently falling back to HTTP when the TLS private key is in SEC1 EC format; validate keys before caching and log HTTP fallback. #521

## 0.147.2

- Add agent `spawnableBy` configuration to restrict subagent discovery and spawning to specific primary agents.
- Support MCP server names and regexes in `disabledTools` entries and add `disabledTools` to agent markdown frontmatter. #534
- Log at debug level which approval rule caused a tool call allow/ask/deny and document how tool permissions work. #536

## 0.147.1

- Retry transient OpenAI Responses `response.failed` server errors before output, preserving structured error and request IDs.
- Fix prompt cache invalidation warning after clearing the chat and changing model. #530
- Fix missing line break after "Prompt stopped" message when followed by another system message.
- Scope restored model, variant, and trust selections to the opened, resumed, or imported chat instead of changing other chats and session defaults.
- Return an atomic model, agent, variant, variants, and trust selection snapshot from `chat/open`.
- Fix ChatGPT/Codex OAuth rate-limit retries using the response reset instead of quota snapshot headers; cap waits at 60 seconds by default.

## 0.147.0

- Granular shell/git approve & remember by command + subcommand (e.g. `git checkout`) instead of whole tool; details carry breakdown, approval keys and remembered state. #153

## 0.146.2

- Fix 400 on GitHub Copilot Claude adaptive-thinking models (e.g. Opus 4.8) when no variant is selected, by defaulting to adaptive thinking. #528

## 0.146.1

- Wait for rate-limit reset from response headers (Anthropic, OpenAI-compatible) on 429, showing reset time in chat; optional provider config `rateLimitMaxWaitSeconds` caps the wait.

## 0.146.0

- Discover GitHub Copilot model APIs and reasoning variants from its authenticated `/models` endpoint.
- New `chat.autoSyncSystemPrompt` config (default `false`): existing chats keep their system prompt and LLM prompt cache stable, changes apply to new chats. New `/sync-system-prompt` command to apply them to the current chat. Skills changes never auto-sync.

## 0.145.1

- Notify in chat when instructions change mid-chat (prompt, contexts, rules, skills, tools), invalidating the prompt cache.

## 0.145.0

- Add built-in variants for `gpt-5.6` models (`gpt-5.6-luna`, `gpt-5.6-terra`, `gpt-5.6-sol`): `none`, `low`, `medium`, `high`, `xhigh`, `max`.
- Support provider-level `extraHeaders`, sent on completion and models list requests. #517
- Improve `/init` prompt, `AGENTS.md`, and development docs.
- Improve `chat/queryContext`/`chat/queryFiles`: rank results (basename matches first) keeping a stable order, include directories matching the query, list directory contents for workspace-relative queries like `src/foo/`, and refresh the workspace file index every few seconds so new files show up in completion.

## 0.144.0

- Add built-in variants for `glm-5.2` (case-insensitive): `none`, `medium`, `high`.
- New `/export` and `/import` commands to transfer a chat between machines as a structured, resumable file preserving model, variant, usage and chat-id. #28
- Add Claude Sonnet 5 support.

## 0.143.1

- MCP: detect a broken/logged-out session (expired/revoked token, expired session) and re-initialize instead of hanging the tool call until timeout; relies on plumcp 0.2.2 correlating HTTP error responses to the originating request.
- MCP OAuth: proactively refresh an expired token before a tool call instead of waiting for the server to reject it.
- Bugfix: remote HTTP endpoints (`/chats`, `/session`, `/chats/:id`) now use the chat map key as the authoritative id instead of the record's `:id` field.

## 0.143.0

- Remote server fetches the `*.local.eca.dev` HTTPS cert from `tls.eca.dev` at runtime and caches it (override via `remote.tls`) instead of bundling it, so cert renewals need no ECA release.

## 0.142.3

- Auto-clear completed task lists: when a new prompt is sent and all tasks are done, the list is automatically cleared.
- Bugfix: renew the bundled `*.local.eca.dev` TLS certificate (remote server HTTPS); the previous one had expired.

## 0.142.2

- `/context` now shows where auto-compaction triggers: a `🔲` marker on the threshold cell of the grid plus an `Auto-compaction at N%` line.
- Include `autoCompactPercentage` in the `usage` chat content so clients can mark the auto-compaction threshold on their context-usage bar.
- Bugfix: `kill-job!` commits `:killed` before destroying the process, fixing a race where the exit monitor overwrote it with `:failed` (exit 143). (#510)
- Bugfix: enabling trust mode while a subagent is running now applies to it; subagents (including nested) inherit the parent chat's trust. (#504)

## 0.142.1

- Bugfix: `postRequest` hook no longer fires for subagent chats; subagents use `subagentPostRequest` only, preventing duplicate hook notifications. (#505)
- Bugfix: clearer rejected tool-call result wording so models no longer assume a rejected edit was applied; it now states the call did not run and changed nothing. (#507)
- Bugfix: `ask_user` normalizes the `options` argument so a malformed value (e.g. a stringified options an LLM sometimes emits) no longer reaches clients as broken choices. Accepts string/object arrays, recovers a JSON-encoded string, and drops unusable input.

## 0.142.0

- Add `/context` command showing context-window usage with a fixed 10x10 proportional emoji grid to the left of a two-section legend: Instructions (system prompt, rules, skills, AGENTS.md, tool definitions) and Chat (tool calls, conversation), plus free space. Each category has a canonical distinct color/emoji swatch.
- Include `contextBreakdown` in the `usage` chat content so clients can render a live context-usage bar. Each category carries a canonical `color` and `emoji` (plus `freeColor`/`freeEmoji` for the unused portion) so all clients render the same colors/legend.

## 0.141.1

- OpenAI OAuth (ChatGPT/Codex) models now report Codex context windows instead of inflated direct-API limits (e.g. gpt-5.5 272k, not 1.05M).
- Agent `defaultModel` (and explicit model ids) resolve alias-first: a bare model id is matched against the currently selected provider's models before being treated as a full id, enabling provider-relative subagent models. (#501)

## 141.0

- Add message pagination over a shared cursor core: new JSON-RPC `chat/history` method and optional `limit`/`before`/`after` window params on `chat/open`, plus opt-in pagination on remote HTTP `GET /api/v1/chats/:id`. Opaque cursors with a `lastCompaction` sentinel; meta exposes before/after/compaction cursors.
- Support declaring image input for custom models via a per-model `imageInput` config flag; openai-chat now round-trips tool-result images. (#503)
- Bedrock: honor Anthropic thinking variants (effort + adaptive thinking) for Claude models, fixing Claude 4.7+ failing with `thinking.type.enabled` not supported. (#502)
- Reworked system-prompt handling: fix stale static cache, quote-safe context attributes, dedicated workspace-roots/MCP sections, content-named context headings (`## Context`/`## MCP Resources`), and a read-only, reorganized `/prompt-show`.

## 0.140.1

- MCP: recover remote servers with stale connections (e.g. after suspend): tool-call timeouts now probe and re-initialize; add `mcpKeepAliveSeconds` pings; 404 triggers re-init.
- Update `github-copilot` default model to `gpt-5.5`.
- Add advisory `chatStatusChanged` hook reporting aggregate chat status (running/idle/stopping, awaiting-user-input, pending/running tool calls).

## 0.140.0

- Add `preCompact`, `postCompact` and `subagentStart` hooks; subagents no longer trigger `chatStart`.
- Add `/hooks` command with optional `description` field in hook config.
- Tool hooks (`preToolCall`/`postToolCall`) now include `tool_call_id` in input data.
- Expand hook contracts: `response` not `prompt`, plain-text `tool_response`, `continue:false` everywhere, `followUp`, `replacedOutput`, standalone `systemMessage`, exact-string matchers.
- Fix `postToolCall continue:false` leaking across turns, `chatStart` `additionalContext` dropped, and `preRequest` exit-2 naming the blocking hook.
- Add Claude Fable 5 and Mythos 5 support.

## 0.139.2

- MCP OAuth: add `authScope` (`global` default / `workspace` / custom bucket) to namespace stored tokens, so signing into different accounts per project no longer clobbers a shared server's token.
- OpenAI: inline completion no longer fails with a `NullPointerException` on provider/auth errors (e.g. OAuth login); the underlying error is surfaced instead. (#495)
- Surface a clear error when a prompt exceeds the model's context window instead of silently finishing; skip auto-compaction when there's no conversation to compact. (#491)
- Resolve home via `$HOME`/`$USERPROFILE` when `user.home` is invalid (e.g. native image, email-style username), fixing broken cache paths and login persistence. (#490)

## 0.139.1

- Model fetch: skip providers without configured credentials, include the response body in 4xx/5xx logs, and quiet down per-provider logging.
- Model fetch: renew near-expiry OAuth tokens before syncing catalogs, fixing spurious `token expired` 401s (e.g. GitHub Copilot) on startup and config reloads.
- GitHub Copilot: present the expected VS Code editor identity (`Editor-Version`/`Editor-Plugin-Version`/`Copilot-Integration-Id`) on model-catalog and chat requests, fixing `400 ... Editor-Version header for IDE auth`.

## 0.139.0

- Remote mode: `ask_user` now reaches both the editor and connected SSE/web clients simultaneously, with the first answer from either winning, instead of only the web client when one is connected.
- Remote REST API: `GET /api/v1/chats/:id` `pendingToolCalls` now includes `ask_user` tool calls while waiting for an answer, with a `requestId` field for `POST /api/v1/answer`.
- Add OpenAI Responses API for GitHub Copilot models that require it (gpt-5.5, gpt-5.4-mini).
- MCP OAuth: persist and reuse the dynamically-registered client on token refresh, so servers with non-idempotent DCR (e.g. RunLayer) refresh instead of forcing a browser re-login, and recover from expired-token tool errors automatically.
- Deliver cursor context per-turn in the user message instead of the system prompt, and only re-send it when the position changes, so a moving cursor no longer invalidates the cached system prefix (avoiding llama.cpp full prompt re-processing). (#464)
- Remote endpoint now lists resumed and forked chats immediately, without waiting for the first prompt.
- Fix resumed chats being permanently missing from the remote `GET /session` and `GET /chats` endpoints.

## 0.138.1

- Allow overriding a model's context/output token limits and pricing per model in config (`limit`/`cost`), enabling the usage display and auto-compaction for local/custom models. (#46)

## 0.138.0

- Git tool: commit/PR attribution now includes the active model (and variant when set), e.g. `Generated with ECA (anthropic/opus-4.8 - high)`.
- `/login` warns when a configured/env API key (e.g. `OPENAI_API_KEY`) takes precedence over login auth, plus docs make the precedence explicit. (#485)
- Custom commands support optional YAML frontmatter `description` and named `{{name}}` arguments (with per-arg description/required). (#484)
- Add `extraConfigs` config: list of file paths (relative to workspace root or absolute) deep merged last, overriding all other config sources. (#486)

## 0.137.0

- Remote REST API: `GET /api/v1/chats/:id` now exposes the chat's effective `model`, `variant` and `agent` (per-chat override, falling back to the resolved session default).
- Anthropic: serialize empty thinking blocks as `""` instead of nil, fixing a 400 on multi-turn chats with extended thinking. (#481)
- Add AWS Bedrock provider using the native `Converse`/`ConverseStream` APIs with bearer-token auth, supporting models not available on Bedrock's OpenAI-compatible endpoint (e.g. Claude inference profiles). #254

## 0.136.4

- Add `/debug-chat [filepath]` command dumping an obfuscated snapshot of the current chat (message structure + model/variant/tool/status metadata) to a file for debugging stuck chats.
- Add `remote.bindHost` config to force the remote server's listening interface (e.g. a Tailscale IP), binding only there with no localhost fallback.
- Anthropic: send `anthropic-version` when fetching `/v1/models`, fixing a 400 that forced the static models.dev fallback instead of the live model list.

## 0.136.3

- Anthropic: request uncompressed SSE (`accept-encoding: identity` + `:decompress-body false`) so streamed responses arrive token-by-token instead of all at once.
- Remote REST API now surfaces tool calls awaiting approval: `GET /api/v1/chats/:id` returns `pendingToolCalls` and session/list-chats entries include `pendingApprovalCount`.
- Fix openai-chat providers (e.g. Mistral) showing raw reasoning content blocks as chat text when a reasoning variant is enabled; thinking now routes to the reasoning UI. (#477)

## 0.136.2

- Add `chat.defaultTrust` config to start new chats in trust mode (auto-accepting tool calls) across all editors.
- Prompt now renders context as labeled `## Static Contexts` and `## Dynamic Contexts` sections, with Environment Context no longer wedged between them.
- System prompt's Environment Context section now includes OS, default shell, username and home directory.

## 0.136.1

- New `eca read-chat` CLI command for streaming raw chat DB cache records as JSONL.
- Fix chats randomly disappearing from `/resume` after restart: key the workspace chat cache on the order-independent workspace hash and merge caches fragmented across differently-named dirs. (eca-intellij #20)

## 0.136.0

- Anthropic Opus 4.8: send volatile (dynamic) instructions as a mid-conversation system message so the cached conversation history isn't invalidated each turn.

## 0.135.4

- `bg_job` now shows the job name (from `shell_command`'s `background` arg) in `list`, `read_output` and `kill` outputs, e.g. `Background job "dev-server" (job-1) killed.`.
- Add Claude Opus 4.8 support.

## 0.135.3

- Fix plugin primary agents being dropped from the selector when model sync finishes after plugin resolution.
- Fix `nix run` failing because the completion auth-renew test wrote to the read-only sandbox HOME. #467
- Fix `streamIdleTimeoutSeconds` and `cacheRetention` being ignored for custom providers using the Anthropic API. #470
- Fix `/compact` getting stuck when Anthropic-compatible providers signal context overflow via stop_reason `max_tokens` (e.g. Z.AI). #471

## 0.135.2

- Bugfix: occasional `NoSuchFileException` when persisting the DB cache; each save now uses a unique temp file and concurrent writers to the same file are serialized in-process.

## 0.135.1

- Fix `invalid_grant` errors when multiple ECA processes race to refresh the same OAuth token. #462

## 0.135.0

- Persist chats more durably: save after every assistant segment / tool output / error / rollback, and write the cache via atomic tmp+rename so long chats no longer get lost on crash or restart.
- Allow swapping between Anthropic and non-Anthropic models mid-chat: history entries from the previous provider that the new api would reject are dropped, with a chat-visible notice. #209
- Agents' `mode` field now accepts a list (e.g. `["primary", "subagent"]`) in addition to a single string; when `mode` is absent, agents are usable as both primary and subagent.

## 0.134.6

- Markdown agents now accept `tools:` as a flat YAML list (Claude convention), normalized to `byDefault: ask` + `allow`. Previously such agents were silently dropped.

## 0.134.5

- Markdown agents now honor the YAML `name:` field and strip all filename extensions for the agent id (e.g. `foo.agent.md` → `foo`), matching Claude/OpenCode plugin conventions.

## 0.134.4

- Bugfix: `chat/list` was returning `:id nil` for chats persisted before the per-chat `:id` field was added to the DB schema. The projection now derives `:id` from the chat map key, so legacy rows show up with a usable id and become resumable via `chat/open`.

## 0.134.3

- Live-reload config files: edits to global/local/custom config now reconcile MCP servers (add/remove/restart) and refresh tool lists in the UI without restart.
- Replace custom stderr-print logger with Logback/SLF4J: timestamps, log levels, chat-id MDC context, third-party noise suppression (root at WARN, `eca` at INFO), and proper cross-thread context propagation in `future*`. #253

## 0.134.2

- Bugfix: OpenAI Responses tool calls now opt out of strict schema normalization so optional tool parameters remain optional.
- Bugfix: MCP tool calls now route to the selected server when multiple servers expose the same tool name.
- Use a JSON-RPC `ping` (instead of `initialize`) for the OAuth auth-discovery probe, so the probe POST is never counted as a real handshake by servers or tests that track requests by method name.
- Guard subagent activity labels against overly long model-generated text.

## 0.134.1

- Support optional `clientName` config field for MCP servers to override the OAuth Dynamic Client Registration `client_name` (useful for servers that allowlist clients by name, e.g. Figma).

## 0.134.0

- Support including `AGENTS.md` files from parent directories of each workspace folder via new `includeParentAgentsFiles` config flag (disabled by default), ordered outermost parent first.
- Fix MCP OAuth auto-discovery for servers that only return a 401 + `www-authenticate` challenge when probed with a valid JSON-RPC initialize request (e.g. Figma).
- Mark MCP servers as failed when the initialize handshake returns no result, instead of silently appearing as running.

## 0.133.6

- Bugfix: `network.caCertFile` (and `clientCert`/`clientKey`/`clientKeyPassphrase`) set via `config.json` were silently ignored due to a key-case mismatch between config normalization and the network reader; only the env-var fallbacks worked. #457

## 0.133.5

- Improve CPU usage while streaming tool-call arguments by reusing the prompt's tool list.
- Improve connection error messages from LLM providers. #457

## 0.133.4

- Bugfix: stop the infinite "Cannot run program 'kill'" liveness-probe log loop for sandboxed environments.

## 0.133.3

- Add unit and integration tests covering parent↔subagent end-to-end communication so regressions like the v0.133.1 spawn-agent breakage are caught automatically.
- Improve `editor_diagnostics` tool summary to show the target filename (e.g. `Checking diagnostics: foo.clj`) or `Checking all diagnostics` when no path is provided.
- Bugfix: preserve the chat's selected variant when changing model or agent on an existing chat (regression from per-chat scoping in v0.133.1).
- Native ECA tools now auto-resolve bare tool names like `write_file` to their canonical `eca__...` form, avoiding repeated failed retries when an LLM omits the native server prefix.
- Support Claude console subscription auth: dispatch `x-api-key` or `Authorization: Bearer` header based on configurable auth type.

## 0.133.2

- Fix subagent spawning being rejected by reserved server-managed chat ids.
- Fix OpenAI OAuth requests dropping built-in web search and image generation tools, and avoid replaying web search history artifacts on follow-up turns.

## 0.133.1

- Support client-generated chat ids: clients may now create the `chatId` themselves and send it on the first `chat/prompt`. eca-emacs#231.
- Per-chat scoping of model/agent changes: `chat/selectedModelChanged` and `chat/selectedAgentChanged` now accept an optional `chatId`.  eca-emacs#231.

## 0.133.0

- Add `chat/promptSteerRemove` notification for discarding a pending steer message before it is consumed at the next LLM turn boundary. Idempotent: silent no-op when no steer is pending.

## 0.132.1

- Support `ask_user` agent questions for remote REST/SSE clients (e.g. `eca-web`): the remote server now declares the `askQuestion` capability, broadcasts `chat:ask-question` over SSE with a generated `requestId`, and accepts answers via the new `POST /api/v1/answer` endpoint. Falls back to the JSON-RPC inner messenger when no SSE clients are connected, preserving editor behavior.

## 0.132.0

- `variantsByModel` entries now support an optional `:api` filter (string or vector) to restrict variant matching by provider API type.
- Custom commands and skills now expose `:arguments` metadata inferred from their content. Previously they always reported empty arguments.
- Native `skill-create`, `plugin-install`, and `plugin-uninstall` commands now declare `:required true` on their arguments in the command listing.
- Fix documentation link in `--help` output.
- Add built-in variants for `deepseek-v4-pro` (`none`, `high`, `max`).
- Improve skill tool description to resolve file paths and scripts mentioned in skill content against the skill's base directory.
- Add built-in `eca-info` skill that exposes the running ECA's information for debugging ECA itself.

## 0.131.1

- MCP tools that return image content blocks (e.g. an MCP image-generation/edit server) now render those images in the chat UI as `ChatImageContent` and replay them back to the LLM as image inputs on follow-up turns when the model supports vision. Implemented for `openai-responses` (synthetic user-role `input_image` after the `function_call_output`) and `anthropic` (mixed text + image blocks inside `tool_result.content`). `openai-chat` and `ollama` continue to receive a text placeholder until a parallel pattern is implemented there.
- Bugfix: MCP tools without a `description` (which the MCP spec marks optional) no longer break Anthropic chat requests with `tools.<n>.custom.description: Input should be a valid string`. Missing/empty descriptions now fall back to the tool's `title`, then to a synthesized `MCP tool: <name>` string at the MCP boundary so all providers receive a non-null string.
- Hook `matcher` now supports object form keyed by tool selectors with per-tool `argsMatchers`; legacy string regex matchers remain supported.

## 0.131.0

- Add `${plugin:root}` dynamic interpolation for plugin-provided config, hooks, commands, and rules.
- Support OpenAI built-in `image_generation` tool via the Responses API for capable models (`openai/gpt-5.x`, `openai/gpt-4.1`). Generated images are streamed back as a new `image` chat content carrying `mediaType` + base64. Available on every provider whose api is `openai-responses` (`openai`, `github-copilot` responses-api models, `litellm`, custom providers).
- Support image edits via the same `image_generation` tool: assistant-generated images now persist to chat history so subsequent turns can iterate ("now make it blue, smaller, with a red border"), resumed chats replay previously generated images, and clients can attach source images either by file path (existing `FileContext`) or via a new inline base64 `ImageContext` request type for clients without filesystem access.
- Fix inline completion crash when renewing auth tokens before completion requests. #437
- Bugfix: avoid `Divide by zero` crash in chat auto-compact when models.dev reports `0` for a model's context/output limits (e.g. `openai/chatgpt-image-latest`); such limits are now normalized to `nil` and `auto-compact?` skips models without a known positive context window.
- Bugfix: image edit follow-up turns no longer fail on the OpenAI Responses API when prior generations are replayed; generated images are now persisted under a dedicated `image_generation_call` history role and replayed as a user-role `input_image` data URL across providers.
- Bugfix: path-scoped rule enforcement now treats a fetched rule as loaded for the current chat, so matching files do not require fetching the same rule again.

- Support regex patterns in markdown agent tool entries (e.g. `eca__shell_command(npm run .*)`) for fine-grained tool approval, currently limited to `eca__shell_command`.

## 0.130.1

- Add configurable skill paths and recursive directory loading for configured rules, commands, and skills; local skills are also discovered from `.agents/skills`. #423
- Bugfix: `/prompt-show` now renders the system instructions as plain text instead of a raw `{:static :dynamic}` map.
- Fix MCP OAuth success/error page never rendering in the browser by sending the local-callback HTML response before invoking caller-supplied `on-success`/`on-error` hooks; previously the MCP callback synchronously stopped the Jetty server inside `on-success`, racing the response flush.

## 0.130.0

- Improve rules with frontmatter filters, condition variables, path-scoped loading, enforcement support, and clearer documentation. #222
- `preToolCall` hooks now receive `approval: "ask"` for the native `ask_user` tool so notification hooks (e.g. matching `.approval == "ask"`) also fire when the chat is blocked waiting for a user answer, regardless of trust mode.
- New `${cmd:some command}` dynamic string backend that resolves to the trimmed stdout of a shell command, useful for password managers like `pass` or `op`. On macOS the user's interactive shell `$PATH` is queried once so GUI-launched ECA picks up Homebrew, `mise`/`asdf` shims, etc. #430

## 0.129.2

- Add support for gpt-5.5 variants
- Restore trust mode on chat resume: `chat/open` and the `/resume` slash command now emit `config/updated` with `selectTrust` reflecting the resumed chat's persisted trust toggle, so the client indicator stays in sync with the server's auto-approval behavior. #426

## 0.129.1

- Fix token usage not being reported in the UI for Google/Gemini (and other strict OpenAI-compat providers) by opting into `stream_options.include_usage` on streaming chat completion requests. #414

## 0.129.0

- Restore the model used at chat creation when resuming a chat: `chat/open` and the `/resume` slash command now emit `config/updated` to realign the client's selected model to the persisted chat's `:model`, and the next `chat/prompt` prefers that stored model over the agent/global default (stale models still fall through gracefully). #417
- Fix `rewrite` hanging on large files by windowing the inlined file context around the selection instead of sending the whole file; configurable via `rewrite.fullFileMaxLines` (default 2000). #418
- Prefix plugin-sourced commands and skills with their plugin name (`/<plugin-name>:<name>`) to avoid collisions across plugins. When the plugin name and the command/skill name are equal the prefix is dropped. #420
- Fix empty `.sha256` for macOS aarch64 release artifact by using `shasum -a 256` (portable across macOS runners) and enabling `pipefail` so silent pipe failures don't hide.
- Fix install page `eca-desktop` download buttons navigating to the wrong artifact (e.g. Linux/x86_64 AppImage leading to `eca-mac-arm64.dmg`) caused by hidden OS/arch panels still intercepting clicks on top of the visible panel; hidden primary tab and OS panels now use `display: none` so their nested `:checked` rules can't re-activate and leak clicks.
- Fix custom tools hanging on Windows by running them through the same platform-aware shell used by `shell_command`, respecting `toolCall.shellCommand`. #421

## 0.128.2

- Sign and notarize macOS native binaries in release CI.
- Disable `ask_user` tool for subagents since they run non-interactively. #416
- Fix low-quality chat titles on 3rd-message retitle (e.g. literal "Understand" on Opus) by flattening the conversation into a single user message so the title model can't mirror prior planning-mode section headers, adding negative rules/examples to the title prompt, and hardening `sanitize-title` to skip a bare leading markdown header when more content follows.

## 0.128.1

- Fix stale system prompt being reused after switching agent mid-chat by scoping the chat-level prompt cache and the OpenAI Responses `prompt_cache_key` per active agent. #411
- Improve chat title quality on 3rd-message retitle by filtering tool calls, tool results, reasoning and flag entries from the history passed to the title LLM, and by respecting the last compact marker.
- Add the `/model` command allowing the user to change the model directly from the chat.

## 0.128.0

- Add `eca-desktop` as an official client in docs and landing page.
- New `chat/list` JSON-RPC request returning a summary list of persisted chats for the current workspace (id, title, status, createdAt, updatedAt, model, messageCount). Supports optional `limit` and `sortBy` params. Lets clients populate a chat sidebar on startup without requiring the user to resume each chat manually.
- New `chat/open` JSON-RPC request that replays a persisted chat to the client by emitting `chat/cleared` (messages), `chat/opened` and the full sequence of `chat/contentReceived` notifications without mutating server state. Intended to be paired with `chat/list` to render a chat the user has not opened in the current client session.
- New `mcp/addServer` and `mcp/removeServer` JSON-RPC requests for managing MCP server definitions at runtime. The server persists entries to the owning config file (project `.eca/config.json` or global), preserving comments and formatting via rewrite-json, and broadcasts a new `tool/serverRemoved` notification on successful removal. Mirrored over REST via `POST /api/v1/mcp` and `DELETE /api/v1/mcp/:name`.
- Extend `mcp/updateServer` to accept `env` and `headers` params, and migrate its persistence off the cheshire round-trip that stripped comments from the user's config.

## 0.127.1

- Auto allow ask_user tool by default.
- Fix chat titles becoming empty when conversation history contains thinking blocks (Anthropic).
- Add Claude Opus 4.7 support with adaptive thinking, `xhigh` effort level, and summarized thinking display.

## 0.127.0

- Support `ask_user` tool allowing LLM to ask the user questions with optional selectable options. #338
- Remove redundant system message when background jobs finish or are killed.
- Fix Anthropic chat titles being empty or garbled on 3rd message retitle by passing conversation history as past-messages.

## 0.126.0

- Chat titles now re-generate at the 3rd user message using full conversation context for more accurate titles.
- Sanitize chat titles to remove newlines, control characters, and markdown header prefixes.
- Trust mode can now be toggled via `chat/update` and applies immediately to the next tool call without requiring a new prompt.

## 0.125.0

- Refresh auth token before each LLM API call, preventing stale tokens during long-running tool calls.
- Add background shell command support via `background` parameter on `shell_command` tool and new `bg_job` tool for managing long-running processes. #77
- Add `disabled` field to MCP server notifications, allowing clients to distinguish between stopped and config-disabled servers. #403

## 0.124.5

- Fix Github Enterprise models fetch. #402

## 0.124.4

- Fix github-copilot retry loops in chats.
- Fix Github Enterprise to use the proper url during prompts. #402

## 0.124.3

- Fix `/resume` broken for OpenAI chats: handle nil reasoning text during replay, preserve prompt-id after chat replacement, and clear UI before replaying messages. #400
- Add GitHub Enterprise support for Copilot authentication via `auth.url` and `auth.clientId` provider config. #402
- Add `chat/update` notification for renaming chats. Chat titles are now persisted to the database and broadcast to all connected clients including remote web interface.

## 0.124.2

- Fix OpenAI Responses API tool calls not executing when streaming response returns empty output, and fix spurious retries caused by stale tool-call state with Copilot encrypted IDs. #398
- Fix auth refresh propagation during streaming and `spawn_agent` tool calls, preventing mid-session failures.

## 0.124.1

- Add `cacheRetention` provider config for Anthropic to support 1-hour prompt cache TTL. Set to `"long"` for sessions with pauses longer than 5 minutes.

## 0.124.0

- Add `chatRetentionDays` config to control chat and cache cleanup retention period, default changed from 7 to 14 days. Set to 0 to disable cleanup. #393
- Preserve full chat history across compactions using tombstone markers instead of replacing messages. #394
- Add message flags — named checkpoints for resuming and forking chats. #395
- Fix OpenAI models getting stuck at toolCallPrepare when streaming response returns empty output in response.completed. #398

## 0.123.3

- Fix exceptions on openai responses models when creating tasks.
- Fix potential infinite auto-compact loop when context overflow persists after compaction. #391
- Improve Anthropic prompt caching: split system prompt into static/dynamic blocks, add cache markers to the tools array, and memoize static instructions per chat.

## 0.123.2

- Wait for pending MCP tool list refresh before reading tools after tool execution, fixing race where dynamically loaded tools were not immediately available.

## 0.123.1

- Fix OAuth HTTPS server crash in native image by building SSLContext in-memory instead of relying on ring-jetty's keystore path reflection.

## 0.123.0

- Bump plumcp to 0.2.0-beta6.
- Fix MCP server start/stop blocking the protocol thread, causing ECA to become unresponsive.
- Dispatch request and notification handlers off the protocol thread to prevent blocking.
- Fix false positves rejection on plan agent.
- Add `chat/promptSteer` notification for injecting user messages into a running prompt at the next LLM turn boundary. [#386](https://github.com/editor-code-assistant/eca/issues/386)

## 0.122.1

- Fix `/resume` getting stuck when resumed chat had stale compaction flags.
- Add `clientSecret` and `oauthPort` support for MCP servers requiring confidential OAuth with HTTPS pre-registered redirect URIs (e.g. Slack MCP).

## 0.122.0

- Improve summary of filesystem and shell functions making cleaner.
- Fix `move_file` not working for renaming.
- Support parameterized skills via slash commands with `$ARGS`/`$ARGUMENTS`/`$1`/`$2` substitution, e.g. `/review-pr URL`. #384

## 0.121.1

- Fix remote connection for tailscale + docs.

## 0.121.0

- Add `providers/list`, `providers/login`, `providers/loginInput`, `providers/logout` requests and `providers/updated` notification for settings-based provider/model management.
- Add LiteLLM, LM Studio, Mistral, and Moonshot as built-in providers with login support.
- Fix Z-AI provider config using wrong API type and URL.
- Improve explorer subagent prompt, remove role based approach.
- Remove model/variant list from spawn_agent tool description so it doesn't use models when it is not asked to. #369
- Add `streamIdleTimeoutSeconds` config option to make the LLM stream idle timeout configurable (default: 120s).

## 0.120.1

- Update the compact prompt to read the active eca__task list after compacting.
- Fix MCP OAuth discovery failing for servers whose authorization_server URL has a trailing slash (e.g. Miro) due to malformed well-known endpoint URL.

## 0.120.0

- Add `mcp/disableServer` and `mcp/enableServer` notifications to toggle MCP servers from the client, persisting the `disabled` flag in config.json.

## 0.119.0

- Add `/fork` command to clone current chat into a new chat with the same history and settings, and `chat/opened` server notification.
- Fix `/resume` leaving the chat stuck after replaying messages because the resumed chat's `:prompt-finished?` flag blocked finalization.

## 0.118.1

- Fix ECA stop timing out.
- Add `$/progress` server notification for initialization progress reporting (models sync, plugins, MCP servers, remote server, cleanup).

## 0.118.0

- Show the selected `variant` in `spawn_agent` subagent details and harden restrictions regarding the use of the optional model in sub-agent. #369
- Fix MCP OAuth browser not opening on Windows by using `cmd /c start` instead of `java.awt.Desktop`, which is unavailable in the native image.
- Improve server shutdown speed for remote MCP servers.
- Extract git/gh instructions from `shell_command` into a dedicated `git` tool with a condensed prompt, reducing per-turn token overhead.
- Fix crash when `@` signs in prompts (e.g. email addresses) are misinterpreted as context mentions. #379

## 0.117.1

- Fix remote server on Windows stealing TLS traffic from Tailscale/WireGuard when using the same port, by binding to specific interfaces instead of `0.0.0.0` when tunnel adapters are detected.
- Fix plugin-defined hooks not firing for `chatStart` and `sessionStart` due to plugins resolving after hooks fired. #374
- Fix workspace cache resume when worktrees are dynamically added mid-session by using the initial workspace set for the cache key. #372
- Lots of improvements to stop prompt behavior:
  - Fix exception when stopping while a subagent chat run.
  - Fix duplicate "Prompt stopped" message when stopping with a running subagent.
  - Fix delayed newline appearing after stopping a prompt by suppressing belated status notifications.
  - Reduce stream watchdog poll interval for faster stop responsiveness.

## 0.117.0

- Fix `/compact` triggering empty-response retries and rejected tool errors after the compact tool finishes.
- Start remote server as https using built-in cert/private key. Fixes mixed content issues.
- Fix stopping a prompt during `web_search` leaving chat in unrecoverable state. #375

## 0.116.6

- Bump plumcp to 0.2.0-beta5.
- Fix auto-continue clobbering new prompt status and losing the stop button.
- Add configurable shell for `shell_command` tool via `toolCall.shellCommand.path` and `toolCall.shellCommand.args`. #370
- Fix providers disappearing from `/login` after saving an API key. eca-emacs#196
- Fix `remote.enabled` in project-local `.eca/config.json` being ignored when a global config also exists.

## 0.116.5

- Add `/remote` command to display connection URL, password and setup guide. Password is no longer shown in logs or welcome message.
- Improve server port binding for remote.

## 0.116.4

- Fix remote server failing to bind when other services (e.g. Tailscale) hold the same ports on different network interfaces, by falling back to `127.0.0.1` when `0.0.0.0` is unavailable.

## 0.116.3

- Fix remote server failing to bind when other services (e.g. Tailscale) hold the same ports on different network interfaces, by falling back to `127.0.0.1` when `0.0.0.0` is unavailable.

## 0.116.2

- Fix stopping a prompt corruping other cases of chat.

## 0.116.1

- Fix stopping a prompt corrupting chat history with empty content blocks, causing subsequent API errors.

## 0.116.0

- Auto-retry Anthropic streams that end prematurely with empty responses, and auto-continue when response is truncated (e.g. unclosed code blocks).
- Fix resume crash when conversation contained server-side tool use (e.g. web search).
- Add remote web control server for browser-based chat observation and control via `web.eca.dev`. #333

## 0.115.5

- Fix chat getting stuck when LLM streaming connection hangs or is cancelled.

## 0.115.4

- Fix auto-compact race condition where stale messages were sent to model after compaction, causing context overflow in subagents. #357

## 0.115.3

- Fix MCP server auth being invalidated when only URL query parameters change.
- Fix MCP HTTP transport using stale auth token instead of reading latest from state, and retry initialization with token refresh on 403/4xx errors.
- Fix MCP initialize request sending server config name as client name instead of "ECA".

## 0.115.2

- Fix STDIO MCP server deadlock caused by list_changed notification handlers blocking the reader thread.
- Consider Anthropic internal server error as a retriable error.
- Improve MCP error logging to show error code, message, and data instead of null.
- Improve error handling when MCP promtps fail on server side.
- Use rewrite-json to edit jsons without losing formatting.
- Allow shell output redirections to `/tmp/` in plan/explorer agents instead of denying them.
- Fix crash when hook returns additionalContext and message has string content (e.g. `/compact` command).

## 0.115.1

- Improve OAuth callback error page to show error code, description, and error URI from the authorization server response.
- Bump plumcp to 0.2.0-beta4, simplify MCP tool call error handling now that HTTP 400/404/500 are returned as JSON-RPC errors.
- Fix MCP server incorrectly marked as running when HTTP transport returns 4xx (e.g. 401/403) during initialization.

## 0.115.0

- Improve native image size for smaller eca binaries
  - Drop UPX compression for all native image builds.
  - Optimize native image for size with `-Os`.
- Add optional `model` and `variant` parameters to `spawn_agent` tool, allowing users to run subagents on a different model or variant than the current conversation.
- Improve MCP OAuth spec compliance: add Protected Resource Metadata discovery (RFC 9728), OIDC Discovery 1.0 fallback for authorization server metadata, fix `scope` parameter formatting, include `resource` parameter (RFC 8707) in authorization and token requests, and support `clientId` in MCP server config for pre-registered OAuth applications.
- Add trust mode: clients can send `trust: true` in `chat/prompt` to auto-accept tool calls that would require manual approval.
- Improve MCP tool call error handling

## 0.114.2

- Fix completion requests failing with OpenAI subscription models by always streaming on the Responses API. eca-emacs#183
- Disable upx for Windows binaries. #362

## 0.114.1

- Fix native image on Windows not running on older CPUs by enabling `-march=compatibility`. #362
- Fix simple summaries in tool calls for ollama.
- Add MCP server instructions to LLM context. #361

## 0.114.0

- Delete chats older than 7 days on server startup.
- Use human-readable workspace cache directory names (e.g. `my-project_a1b2c3d4`), with automatic migration from old hash-only format.
- Show MCP server URL in the details page and allow editing command/args/url inline with `mcp/updateServer` endpoint.
- Add `mcp/updateServer` to support change mcp commands/urls from client UI.

## 0.113.1

- Fix MCP server threads blocking ECA shutdown when stuck during initialization; startup now uses daemon threads with interrupt-based cancellation for clean exit.
- Re-initialize MCP session and retry tool call on HTTP 404 (session expired) or 5xx (e.g. pod swap dropping the SSE stream), per MCP Streamable HTTP spec.
- Fix `preRequest` hook `all_messages` containing only the current turn instead of the full conversation history.

## 0.113.0

- Clarify Task tool prompt for task ordering, task granularity, concurrent starts, and clearing finished task lists.
- Improve MCP server auth: stop auto-opening browser on OAuth, add `mcp/connectServer` request for client-driven auth and `mcp/logoutServer` notification for clearing credentials.
- Replace MCP Java SDK with plumcp for MCP client communication. SSE transport is no longer supported (deprecated in MCP spec 2025-03-26).
- Fix crash on invalid YAML frontmatter in plugin skill files.
- Show "Waiting subagent" instead of "Calling tool" in progress messages during subagent execution.

## 0.112.1

- Fix MCP OAuth credentials cache not invalidating when the server URL changes.
- Add `isSubagent` condition variable for chat system instructions
- **Breaking:** Replace `bodyPattern` with `errorPattern` in `retryRules`, which matches against any error text (response body, error message, or exception message).
  - Retry on "Remote host terminated the handshake" TLS errors.
  - Fix empty "Error: " message on connection failures (e.g. DNS resolution, connection refused) and retry them as transient errors.

## 0.112.0

- Add `plugins` config for loading external configuration from git repos or local paths. #349
  - Plugins can provide skills, MCP servers, agents, commands, hooks, rules, and arbitrary config overrides.
  - Add commands `/plugins`, `/plugin-install`, and `/plugin-uninstall`.
  - Add official plugin marketplace as built-in plugin source (`eca`), available by default at `plugins.eca.dev`.
- Fix race condition where stopping a prompt and immediately sending a new one could cause two concurrent prompts with no way to stop the older one.
- Support `inherit` key in agent config to inherit settings from another agent.

## 0.111.0

- Fix MCP server initialization crash (`String cannot be cast to IPersistentCollection`) when OAuth metadata endpoint returns a non-JSON or error response.
- Auto-approve `eca__read_file` for tool call output cache files (`~/.cache/eca/toolCallOutputs`).
- Support configurable retry rules per provider via `retryRules`, allowing users to define custom HTTP status and/or body pattern matching for automatic retries with optional labels.

## 0.110.3

- Fix `outputTruncation.sizeKb` not being honored
- Improve tasks feature prompt

## 0.110.2

- Fix MCP OAuth client registration failing for servers that require Content-Type header
- Prevent MCP servers from getting stuck at "starting" when OAuth or other initialization errors occur.
- Fix GitHub Copilot premium request overconsumption:
  - Chat titles LLM request don't spend premium requests.
  - Subagents now use same premium request of primary agent.
  - gpt-5.3-codex and gpt-5.4 now spend way less premium requests.

## 0.110.1

- Fix MCP Streamable HTTP servers stuck at starting due to Java SDK DummyEvent bug on 202 notification responses, and spurious OAuth detection from proxies returning 401 without www-authenticate on HEAD requests.
- Retry MCP server initialization on transient HTTP errors (e.g. chunked encoding EOF from infrastructure closing SSE connections).

- Add support for gpt-5.4 variants

## 0.110.0

- Fix rollback when there are subagents messages in chat.
- Add Task tool #246
- Use OpenAI Responses API for GitHub Copilot models that require it (gpt-5.3-codex, gpt-5.4).

## 0.109.6

- Allow manually starting MCP servers even when configured with `disabled: true` (still not auto-started).
- Fix MCP OAuth discovery for servers that don't support HEAD requests (e.g. Glean) by falling back to POST, and fix two-step metadata discovery (PRM → Authorization Server Metadata per RFC 8414).

## 0.109.5

- Fix clear messages to reset usage tokens as well.

## 0.109.4

- Fix clear messages to reset last api used as well.
- Avoid server stuck during initialize due to threads unavailable. #169

## 0.109.3

- Fix invalid request 400, for tool calls with nil arguments failing when using Anthropic models via GitHub Copilot. #340

## 0.109.2

- Add `chat/clear` message.

## 0.109.1

- Strip markdown code fences from rewrite results via new `rewrite/contentReceived` `replace` content type. #336

## 0.109.0

- Improve /login text.
- Add support to workspace folders change via git worktree via `workspace/didChangeWorkspaceFolders`.

## 0.108.1

- Support other than text type of tool responses in MCPs. #331

## 0.108.0

- Add support for auto retry for http codes: 429, 500, 502, 503 and 529. #224

## 0.107.0

- Fix home (~) expand for command paths in config
- Add Context overflow recovery feature.

## 0.106.0

- Change Openai summary from detailed -> auto.
- Add variants feature #302
  - By default no variant is set, using model default.
  - Some models (openai/anthropic) will have built-in variants (low, medium, high, max etc).
  - Users can create its own variants for their providers/models.

## 0.105.0

- Add network configuration for custom CA certificates and mTLS client certificates. #327
  - New `network` config key with `caCertFile`, `clientCert`, `clientKey`, and `clientKeyPassphrase`.
  - Environment variable fallbacks: `SSL_CERT_FILE`, `NODE_EXTRA_CA_CERTS`, `ECA_CLIENT_CERT`, `ECA_CLIENT_KEY`, `ECA_CLIENT_KEY_PASSPHRASE`.
  - Custom CA certificates are additive to the JVM default trust store.

## 0.104.2

- Avoid showing empty chats in resume. #326
- Fix anthropic adaptive thinking option causing invalid request errors.
- Fix anthropic web server search corner case causing invalid request errors.

## 0.104.1

- Improve fetch models logging when failling. #313

## 0.104.0

- Allow disable chat title generation via `chat title` as `false`. #322

## 0.103.2

- Support dynamic string content in markdown configs (agents, skills). #317

## 0.103.1

- Improve /doctor command to show clearly model used + login providers.
- Fix disabled mcp tools not showing properly in mcp details UI.

## 0.102.0

- Fix `directory_tree` returning empty results for paths outside workspace folders.
- Fix anthropic "invalid_request_error" that may happen when doing server web-search + thinking, causing errors in chat.
- Allow fetching models from providers with no api keys required. #313
- Fix usage tokens for anthropic when doing server web-searches. #307
- Show server websearches as tool calls.
- Improve plan/explorer delegation guidance and reduce friction for common read-only investigation workflows.
- Make anthropic/claude-sonnet-4-6 default model for anthropic.

## 0.101.1

- Allow non JWT tokens for custom providers with openai api. #303
- Fix NPE when first time setting up ECA with no model. #304
- Minor explorer/tool call truncation prompt improvements.

## 0.101.0

- Foreground subagents support! #160

## 0.100.4

- Avoid tool call errors on anthropic api.
- fix model capabilities not being set properly for some custom models.

## 0.100.3

- Improve regex of denied commands in plan agent.
- Fix fetch models regression. #299

## 0.100.2

- Bump MCP java sdk to 0.17.2.
- Avoid duplicated sonnet-4-5 model.

## 0.100.1

- Improve anthropic login wording.
- Fix regression in check for available models. #297

## 0.100.0

- Add config.json schema. #293
- Use `models.dev` as the only dynamic model source for configured providers, with `fetchModels: false` as an opt-out to use only static config models. #292
- Deprecate `behavior` in favor of `agent`.

## 0.99.0

- Truncate tool call outputs automatically to avoid hit context size limit. #284
  - Save output to eca cache folde and tell LLM where the full content is.
  - Add `toolCall outputTruncation` config to customize size or lines.
- Improve shell command summary by stripping `cd <workspace-root> &&` prefix.

## 0.98.5

- Add openai via subscription `gpt-5.3-codex` model.

## 0.98.4

- Add claude-opus-4-6 model.

## 0.98.3

- Fix "approve and remember" tool call when checking files outside workspace.
- Improve MCP server shutdown. #287
- Improve grep tool to support different output modes. #289

## 0.98.2

- Lower default `autoCompactPercentage` from 85 -> 75.
- Add `x-initiator` to `github-copilot` requests, improving the usage of premium requests counter. #138

## 0.98.1

 - Fix openai-chat tool calls freezing when providers emit duplicate/invalid tool_calls[].id values.

## 0.98.0

- Add support for adding `extraHeaders` to models configuration.

## 0.97.7

- Remove the need to use codex instructions for codex sub, replacing with ECA prompt like all other providers.

## 0.97.6

- Improve Anthropic API to support more models like kimi-k2.5.

## 0.97.5

- Support moonshot models via anthropic API.

## 0.97.4

- Fix openai request when using non codex models but using openai subscription.

## 0.97.3

- Fix non sse remote mcps not working.

## 0.97.2

- Do not try to oauth remote mcp servers if they have Authorization header.

## 0.97.1

- Fix regression in last release MCPs not being started properly.

## 0.97.0

- Support update list of mcp tools when requested from server via list_changed notification.

## 0.96.1

- Fix `/resume` duplicating chats. #278
- Reduce noise in auto-compaction, not mentioning the summary. #280

## 0.96.0

- Add `/skill-create` command to create a ECA skill from a prompt. #277

## 0.95.0

- (OpenAI Chat) - Configurable reasoning history via `reasoningHistory` (model-level, default: all)
- Fix exception in autocompact that could happen some times.

## 0.94.2

- Fix autocompact not cleaning tokens in memory and thinking it should auto compact again.

## 0.94.1

- Fix tools prompt override not working via config.

## 0.94.0

- Mention in chat some missing Anthropic responses errors when happens.
- Auto compact via percentage defined in `autoCompactPercentage`. #257
- Do not remove conversation history visually when compacting chat.

## 0.93.2

- Fix `/compact` removing chat history when prompt is stopped or some error happens. #142

## 0.93.1

- Fix chat title generation regression.

## 0.93.0

- Improve copilot login to mention to enable model at Copilot settings page.
- New config API for prompts:
  - Support override any tool description via `prompts tools <toolName>` #271
  - Support override `/init` system prompt via `prompts init`
  - Support override `/compact` system prompt via `prompts compact`
  - Support override chat title system prompt via `prompts chatTitle`
  - Deprecate `systemPrompt` in favor of `prompts chat`
  - Deprecate `completion systemPrompt` in favor of `prompts completion`
  - Deprecate `rewrite systemPrompt` in favor of `prompts rewrite`

## 0.92.3

- Improve error handling on chat messages, avoiding stuck and losing chat history. #272
- Fix directories not working in user prompt. #273

## 0.92.2

- Fix whitespace handle in uris. #270

## 0.92.1

- Add `x-llm-application-name: eca` to prompt requests, useful to track and get metrics when using LLM gateways.

## 0.92.0

- Fix Gemini (OpenAI compatible). #247
- Improve login wording + add cancel option. #205

## 0.91.2

- Fix `eca_shell_command` to include stderr output even when exit 0.

## 0.91.1

- Fix openai pro login exceptions related to graalvm.

## 0.91.0

- Codex login support via `/login openai` and selecting `pro` option. #261
  - Add `gpt-5.2-codex` model.

## 0.90.1

- Fix tokens not renewing between tool calls. #258
- Fix diff correct numbers in added/removed. #259
- Fix post tool call hook trigger
- Fix Gemini tool calling. #247

## 0.90.0

- Skills support following https://agentskills.io . #241
  - Make skills available via commands as well e.g. `/my-skill`.
  - new command `/skills` to list available skills.

## 0.89.0

- Support http MCP servers that require oauth. #51
- Add basic username/password proxy authentication support and recognize lowercase http[s]_proxy env var alongside HTTP[S]_PROXY. #248
- Avoid tool call of invalid names

## 0.88.0

- Add dynamic model discovery via `fetchModels` provider config for OpenAI-compatible `/models` endpoints
- Improve error handling for incompatible models messages in chat. #209
- Support `server__tool_name` in `disabledTools` config as well.
- Fix clojure-mcp regression where ECA could not edit files via clojure-mcp even reading before using its tools.

## 0.87.2

- Fix openai-chat tool call + support for Mistral API #233
- Skip missing/unreadable @file references when building context
- Fix regression: /compact not working for some models. Related to #240

## 0.87.1

- Improve read-file summary to show final range properly.
- Improve model capabilities for providers which model name has slash: `my-provider/anthropic/my-model`

## 0.87.0

- Support Google Gemini thought signatures.
- Support `gemini-3-pro-preview` and `gemini-3-flash-preview` models in Google and Copilot providers.
- Fix deepseek reasoning with openai-chat API #228
- Support `~` in dynamic string parser.
- Support removing nullable values from LLM request body if the value in extraPayload is null. #232

## 0.86.0

- Improve agent behavior prompt to mention usage of editor_diagnostics tool. #230
- Use selmer syntax for prompt templates.


## 0.85.3

- Support `openai/gpt-5.2` and `github-copilot/gpt-5.2` by default.

## 0.85.2

- Support `providers <provider> httpClient version` config, allowing to use http-1.1 for some providers like lmstudio. #229

## 0.85.1

- Fix backwards compatibility for chat rollback.

## 0.85.0
- Enhanced hooks documentation with new types (sessionStart, sessionEnd, chatStart, chatEnd), JSON input/output schemas, execution options (timeout)

- Fix custom tools to support argument numbers.
- Improve read_file summary to mention offset being read.
- Enhanced hooks documentation with new types (sessionStart, sessionEnd, chatStart, chatEnd), JSON input/output schemas, execution options (timeout)
- Support rollback only messages, tool call changes or both in `chat/rollback`.

## 0.84.2

- Fix `${netrc:...} ` to consider `:netrcFile` config properly.

## 0.84.1

- Fix `${netrc:...} ` to consider `:netrcFile` config.

## 0.84.0

- Improve `/compact` UI in chat after running, cleaning chat and showing the new summary.
- Better config values dynamic string parse:
    - Support `${classapath:path/to/eca/classpath/file}` in dynamic string parse.
    - Support `${netrc:api.foo.com}` in dynamic string parse to parse keys. #200
    - Support default env values in `${env:MY_ENV:default-value}`.
    - Support for ECA_CONFIG and custom config file.
- Deprecate configs:
  - `systemPromptFile` in favor of `systemPrompt` using `${file:...}` or `${classpath:...}`
  - `urlEnv` in favor of `url` using `${env:...}`
  - `keyEnv` in favor of `key` using `${env:...}`
  - `keyRc` in favor of `key` using `${netrc:...}`
  - `compactPromptFile` in favor of `compactPrompt` using `${classpath:...}`

## 0.83.0

- Support dynamic string parse (`${file:/path/to/something}` and `${env:MY_ENV}`) in all configs with string values. #200

## 0.82.1

- Fix custom tools output to return stderr when tool error. #219

## 0.82.0

- Support nested folder for rules and commands. #220

## 0.81.0

- Support rollback file changes done by `write_file`, `edit_file` and `move_file`. #218
- Improve rollback to keep consistent UI before the rollback, fixing tool names and user messages.

## 0.80.4

- Fix binary for macos amd64. #217

## 0.80.3

- Fix release

## 0.80.2

- Update anthropic default models to include opus-4.5
- Update anthropic default models to use alias names.

## 0.80.1

- Add new models to GitHub config (Gpt 5.1 and Opus 4.5).

## 0.80.0

- Add support to rollback messages via `chat/rollback` and `chat/clear` messages. #42

## 0.79.1

- Improve system prompt to add project env context.

## 0.79.0

- Fix absolute paths being interpreted as commands. #199
- Remove non used sync models code during initialize. #100
- Fix system prompt to mention the user workspace roots.

## 0.78.4

- Fix regression exceptions on specific corner cases with log obfuscation.

## 0.78.3

- Add `openai/gpt-5.1` to default models.

## 0.78.2

- Add workspaces to `/doctor`
- Improve LLM request logs to include headers.

## 0.78.1

- Fix regression: completion broken after rewrite feature API changes.

## 0.78.0

- Prefix tool name with server to LLM: <server>__<toolname>. #196
- Remove `eca_` prefix from eca tools, we already pass server prefix (eca) after #196.
- Add `approval` arg to preToolCall hook input.
- Add error rewrite message content message.

## 0.77.1

- Fix token renew when using rewrite feature.
- Improve rewrite error handling.

## 0.77.0

- Custom providers do not require the existense of `key` or `keyEnv`. #194
- New feature: rewrite. #13

## 0.76.0

- Updated instructions for `/login` command and invalid input handling.
- Fix server name on `chat/contentReceived` when preparing tool call.
- Fix variable replacing in some tool prompts.
- Improve planning mode prompt and tool docs; clarify absolute-path usage and preview rules.
- Centralize path approval for tools and always list all missing required params in INVALID_ARGS.

## 0.75.4

- Fix 0.75.3 regression on custom openai-chat providers.

## 0.75.3

- Support custom think tag start and end for openai-chat models via `think-tag-start` and `think-tag-end` provider configs. #188
- Bump MCP java sdk to 0.15.0.

## 0.75.2

- Add missing models supported by Github Copilot
- Fix regression: openai-chat tool call arguments error on some models.

## 0.75.1

- Improve protocol for tool call output formatting for tools that output json.
- Fix inconsistencies in `eca_read_file` not passing correct content to LLM when json.

## 0.75.0

- Improved file contexts: now use :lines-range
- BREAKING ECA now only supports standard plain-text netrc as credential file reading. Drop authinfo and gpg decryption support. Users can choose to pass in their own provisioned netrc file from various secure source with `:netrcFile` in ECA config.

## 0.74.0

- Improved `eca_edit_file` to automatically handle whitespace and indentation differences in single-occurrence edits.
- Fix contexts in user prompts (not system contexts) not parsing lines ranges properly.
- Support non-stream providers on openai-chat API. #174

## 0.73.5

- Support use API keys even if subscription is logged. #175

## 0.73.4

- Fix tool call approval ignoring eca tools.

## 0.73.3

- Fix tool call approval ignoring configs for mcp servers.

## 0.73.2

- Fix tool call approval thread lock.

## 0.73.1

- Improve chat title generation.
- Fix completion error handling.
- Default to `openai/gpt-4.1` on completion.

## 0.73.0

- Add `:config-file` cli option to pass in config.
- Add support for completion. #12

## 0.72.2

- Run `preToolCall` hook before user approval if any. #170

## 0.72.1

- Only include `parallel_tool_calls` to openai-responses and openai-chat if true. #169

## 0.72.0

- Support clojureMCP dry-run flags for edit/write tools, being able to show preview of diffs before running tool.

## 0.71.3

- Assoc `parallel_tool_calls` to openai-chat only if truth.

## 0.71.2

- Fix regression in `/compact` command. #162
- Fix to use local zone for time presentation in `/resume`.

## 0.71.1

- Use web-search false if model capabiltiies are not found.

## 0.71.0

- Support `/resume` a specific chat.

## 0.70.6

- Fix `openai-chat` api not following `completionUrlRelativePath`.

## 0.70.5

- Fix web-search not working for custom models using openai/anthropic apis.

## 0.70.4

- Support `visible` field in hooks configuration to show or not in client.

## 0.70.3

- Deprecate prePrompt and postPrompt in favor of preRequest and prePrompt.

## 0.70.2

- Fix model capabilities for models with custom names.

## 0.70.1

- Fix prePrompt hook.

## 0.70.0

- Add hooks support. #43

## 0.69.1

- Fix regression on models with no extraPayload.

## 0.69.0

- Support multiple model configs with different payloads using same model name via `modelName` config. (Ex: gpt-5 and gpt-5-high but both use gpt-5)

## 0.68.1

- Add `anthropic/haiku-4.5` model by default.

## 0.68.0

- Unwrap mentioned @contexts in prompt appending as user message its content. #154

## 0.67.0

- Improved flaky test #150
- Obfuscate env vars in /doctor.
- Bump clj-otel to 0.2.10
- Rename $ARGS to $ARGUMENTS placeholder alias for custom commands.
- Support recursive AGENTS.md file inclusions with @file mention. #140

## 0.66.1

- Improve plan behavior prompt. #139

## 0.66.0

- Add support for secrets stored in authinfo and netrc files
- Added tests for stopping concurrent tool calls. #147
- Improve logging.
- Improve performance of `chat/queryContext`.

## 0.65.0

- Added ability to cancel tool calls. Only the shell tool currently. #145
- Bump mcp java sdk to 0.14.1.
- Improve json output for tools that output json.

## 0.64.1

- Fix duplicated arguments on `toolCallPrepare` for openai-chat API models. https://github.com/editor-code-assistant/eca-emacs/issues/56

## 0.64.0

- Add `server` to tool call messages.

## 0.63.3

- Fix last word going after tool call for openai-chat API.

## 0.63.2

- Fix retrocompatibility with some models not working with openai-chat like deepseek.

## 0.63.1

- Add `gpt-5-codex` model as default for `openai` provider.

## 0.63.0

- Support "accept and remember" tool call per session and name.
- Avoid generating huge chat titles.

## 0.62.1

- Add `claude-sonnet-4.5` for github-copilot provider.
- Add `prompt-received` metric.

## 0.62.0

- Use a default of 32k tokens for max_tokens in openai-chat API.
- Improve rejection prompt for tool calls.
- Use `max_completion_tokens` instead of `max_tokens` in openai-chat API.
- Support context/tokens usage/cost for openai-chat API.
- Support `anthropic/claude-sonnet-4.5` by default.

## 0.61.1

- More tolerant whitespace handling after `data:`.
- Fix login for google provider. #134

## 0.61.0

- Fix chat titles not working for some providers.
- Enable reasoning for google models.
- Support reasoning blocks in models who use openai-chat api.

## 0.60.0

- Support google gemini as built-in models. #50

## 0.59.0

- Deprecate repoMap context, will be removed in the future.
  - After lots of tunnings and improvements, the repoMap is no longer relevant as `eca_directory_tree` provides similar and more specific view for LLM to use.
- Support `toolCall shellCommand summaryMaxLength` to configure UX of command length. #130

## 0.58.2

- Fix MCP prompt for native image.

## 0.58.1

- Improve progress notification when tool is running.

## 0.58.0

- Bump MCP java sdk to 0.13.1
- Improve MCP logs on stderr.
- Support tool call rejection with reasons inputed by user. #127

## 0.57.0

- Greatly reduce token consuming of `eca_directory_tree`
  - Ignoring files in gitignore
  - Improving tool output for LLM removing token consuming chars.

## 0.56.4

- Fix renew oauth tokens when it expires in the same session.

## 0.56.3

- Fix metrics exception when saving to db.

## 0.56.2

- Fix db exception.

## 0.56.1

- Fix usage reporting.

## 0.56.0

- Return new chat metadata content.
  - Add chat title via prompt to LLM.

## 0.55.0

- Add support for OpenTelemetry via `otlp` config.
  - Export metrics of server tasks, tool calls, prompts, resources.

## 0.54.4

- Use jsonrpc4clj instead of lsp4clj.
- Bump graalvm to 24 and java to 24 improving native binary perf.

## 0.54.3

- Avoid errors on multiple same MCP server calls in parallel.

## 0.54.2

- Fix openai cache tokens cost calculation.

## 0.54.1

- Improve welcome message.

## 0.54.0

- Improve large file handling in `read-file` tool:
  - Replace basic truncation notice with detailed line range information and next-step instructions.
  - Allow users to customize default line limit through `tools.readFile.maxLines` configuration (keep the current 2000 as default).
- Moved the future in :on-tools-called and stored it in the db. #119
- Support `compactPromptFile` config.
- Fix tools not being listed for servers using mcp-remote.

## 0.53.0

- Add `/compact` command to summarize the current conversation helping reduce context size.
- Add support for images as contexts.

## 0.52.0

- Support http-streamable http servers (non auth support for now)
- Fix promtps that send assistant messages not working for anthropic.

## 0.51.3

- Fix manual anthropic login to save credentials in global config instead of cache.

## 0.51.2

- Minor log improvement of failed to start MCPs.

## 0.51.1

- Bump mcp java sdk to 1.12.1.
- Fix mcp servers default timeout from 20s -> 60s.

## 0.51.0

- Support timeout on `eca_shell_command` with default to 1min.
- Support `@cursor` context representing the current editor cursor position. #103

## 0.50.2

- Fix setting the `web-search` capability in the relevant models
- Fix summary text for tool calls using `openai-chat` api.

## 0.50.1

- Bump mcp-java-sdk to 0.12.0.

## 0.50.0

- Added missing parameters to `toolCallRejected` where possible.  PR #109
- Improve plan prompt present plan step.
- Add custom behavior configuration support. #79
  - Behaviors can now define `defaultModel`, `disabledTools`, `systemPromptFile`, and `toolCall` approval rules.
  - Built-in `agent` and `plan` behaviors are pre-configured.
  - Replace `systemPromptTemplateFile` with `systemPromptFile` for complete prompt files instead of templates.
- Remove `nativeTools` configuration in favor of `toolCall` approval and `disabledTools`.
  - Native tools are now always enabled by default, controlled via `disabledTools` and `toolCall` approval.

## 0.49.0

- Add `totalTimeMs` to reason and toolCall content blocks.

## 0.48.0

- Add nix flake build.
- Stop prompt does not change the status of the last running toolCall. #65
- Add `toolCallRunning` content to `chat/contentReceived`.

## 0.47.0

- Support more providers login via `/login`.
  - openai
  - openrouter
  - deepseek
  - azure
  - z-ai

## 0.46.0

- Remove the need to pass `requestId` on prompt messages.
- Support empty `/login` command to ask what provider to login.

## 0.45.0

- Support user configured custom tools via `customTools` config. #92
- Fix default approval for read only tools to be `allow` instead of `ask`.

## 0.44.1

- Fix renew token regression.
- Improve error feedback when failed to renew token.

## 0.44.0

- Support `deny` tool calls via `toolCall approval deny` setting.

## 0.43.1

- Safely rename `default*` -> `select*` in `config/updated`.

## 0.43.0

- Support `chat/selectedBehaviorChanged` client notification.
- Update models according with supported models given its auth or key/url configuration.
- Return models only authenticated or logged in avoid too much models on UI that won't work.

## 0.42.0

- New server notification `config/updated` used to notify clients when a relevant config changed (behaviors, models etc).
- Deprecate info inside `initialize` response, clients should use `config/updated` now.

## 0.41.0

- Improve anthropic extraPayload requirement when adding models.
- Add message to when config failed to be parsed.
- Fix context completion for workspaces that are not git. #98
- Fix session tokens calculation.

## 0.40.0

- Drop `agentFileRelativePath` in favor of behaviors customizations in the future.
- Unwrap `chat` config to be at root level.
- Fix token expiration for copilot and anthropic.
- Considerably improve toolCall approval / permissions config.
  - Now with thave multiple optiosn to ask or allow tool calls, check config section.

## 0.39.0

- Fix session-tokens in usage notifications.
- Support context limit on usage notifications.
- Fix session/message tokens calculation.

## 0.38.3

- Fix anthropic token renew.

## 0.38.2

- Fix command prompts to allow args with spaces between quotes.
- Fix anthropic token renew when expires.

## 0.38.1

- Fix graalvm properties.

## 0.38.0

- Improve plan-mode (prompt + eca_preview_file_change tool) #94
- Add fallback for matching / editing text in files #94

## 0.37.0

- Require approval for `eca_shell_command` if running outside workspace folders.
- Fix anthropic subscription.

## 0.36.5

- Fix pricing for models being case insensitive on its name when checking capabilities.

## 0.36.4

- Improve api url error message when not configured.

## 0.36.3

- Fix `anthropic/claude-3-5-haiku-20241022` model.
- Log json error parsing in configs.

## 0.36.2

- Add login providers and server command to `/doctor`.

## 0.36.1

- Improved the `eca_directory_tree` tool. #82

## 0.36.0

- Support relative contexts additions via `~`, `./` `../` and `/`. #61

## 0.35.0

- Anthropic subscription support, via `/login anthropic` command. #57

## 0.34.2

- Fix copilot requiring login in different workspaces.

## 0.34.1

- Fix proxy exception. #73

## 0.34.0

- Support custom UX details/summary for MCP tools. #67
  - Support clojureMCP tools diff for file changes.

## 0.33.0

- Fix reasoning titles in thoughts blocks for openai-responses.
- Fix hanging LSP diagnostics requests
- Add `lspTimeoutSeconds` to config
- Support `HTTP_PROXY` and `HTTPS_PROXY` env vars for LLM request via proxies. #73

## 0.32.4

- Disable `eca_plan_edit_file` in plan behavior until better idea on what plan behavior should do.

## 0.32.3

- Consider `AGENTS.md` instead of `AGENT.md`, following the https://agents.md standard.

## 0.32.2

- Fix option to set default chat behavior from config via `chat defaultBehavior`. #71

## 0.32.1

- Fix support for models with `/` in the name like Openrouter ones.

## 0.32.0

- Refactor config for better UX and understanding:
  - Move `models` to inside `providers`.
  - Make `customProviders` compatible with `providers`. models need to be a map now, not a list.

## 0.31.0

- Update copilot models
- Drop uneeded `ollama useTools` and `ollama think` configs.
- Refactor configs for config providers unification.
  - `<provider>ApiKey` and `<providerApiUrl>` now live in `:providers "<provider>" :key`.
  - Move `defaultModel` config from customProvider to root.

## 0.30.0

- Add `/login` command to login to providers
- Add Github Copilot models support with login.

## 0.29.2

- Add `/doctor` command to help with troubleshooting

## 0.29.1

- Fix args streaming in toolCallPrepare to not repeat the args. https://github.com/editor-code-assistant/eca-nvim/issues/28

## 0.29.0

- Add editor tools to retrieve information like diagnostics. #56

## 0.28.0

- Change api for custom providers to support `openai-responses` instead of just `openai`, still supporting `openai` only.
- Add limit to repoMap with default of 800 total entries and 50 per dir. #35
- Add support for OpenAI Chat Completions API for broad third-party model support.
  - A new `openai-chat` custom provider `api` type was added to support any provider using the standard OpenAI `/v1/chat/completions` endpoint.
  - This enables easy integration with services like OpenRouter, Groq, DeepSeek, Together AI, and local LiteLLM instances.

## 0.27.0

- Add support for auto read `AGENT.md` from workspace root and global eca dir, considering as context for chat prompts.
- Add `/prompt-show` command to show ECA prompt sent to LLM.
- Add `/init` command to ask LLM to create/update `AGENT.md` file.

## 0.26.3

- breaking: Replace configs `ollama host` and `ollama port` with `ollamaApiUrl`.

## 0.26.2

- Fix `chat/queryContext` to not return already added contexts
- Fix some MCP prompts that didn't work.

## 0.26.1

- Fix anthropic api for custom providers.
- Support customize completion api url via custom providers.

## 0.26.0

- Support manual approval for specific tools. #44

## 0.25.0

- Improve plan-mode to do file changes with diffs.

## 0.24.3

- Fix initializationOptions config merge.
- Fix default claude model.

## 0.24.2

- Fix some commands not working.

## 0.24.1

- Fix build

## 0.24.0

- Get models and configs from models.dev instead of hardcoding in eca.
- Allow custom models addition via `models <modelName>` config.
- Add `/resume` command to resume previous chats.
- Support loading system prompts from a file.
- Fix model name parsing.

## 0.23.1

- Fix openai reasoning not being included in messages.

## 0.23.0

- Support parallel tool call.

## 0.22.0

- Improve `eca_shell_command` to handle better error outputs.
- Add summary for eca commands via `summary` field on tool calls.

## 0.21.1

- Default to gpt-5 instead of o4-mini when openai-api-key found.
- Considerably improve `eca_shell_command` to fix args parsing + git/PRs interactions.

## 0.21.0

- Fix openai skip streaming response corner cases.
- Allow override payload of any LLM provider.

## 0.20.0

- Support custom commands via md files in `~/.config/eca/commands/` or `.eca/commands/`.

## 0.19.0

- Support `claude-opus-4-1` model.
- Support `gpt-5`, `gpt-5-mini`, `gpt-5-nano` models.

## 0.18.0

- Replace `chat` behavior with `plan`.

## 0.17.2

- fix query context refactor

## 0.17.1

- Avoid crash MCP start if doesn't support some capabilities.
- Improve tool calling to avoid stop LLM loop if any exception happens.

## 0.17.0

- Add `/repo-map-show` command. #37

## 0.16.0

- Support custom system prompts via config `systemPromptTemplate`.
- Add support for file change diffs on `eca_edit_file` tool call.
- Fix response output to LLM when tool call is rejected.

## 0.15.3

- Rename `eca_list_directory` to `eca_directory_tree` tool for better overview of project files/dirs.

## 0.15.2

- Improve `eca_edit_file` tool for better usage from LLM.

## 0.15.1

- Fix mcp tool calls.
- Improve eca filesystem calls for better tool usage from LLM.
- Fix default model selection to check anthropic api key before.

## 0.15.0

- Support MCP resources as a new context.

## 0.14.4

- Fix usage miscalculation.

## 0.14.3

- Fix reason-id on openai models afecting chat thoughts messages.
- Support openai o models reason text when available.

## 0.14.2

- Fix MCPs not starting because of graal reflection issue.

## 0.14.1

- Fix native image build.

## 0.14.0

- Support enable/disable tool servers.
- Bump mcp java sdk to 0.11.0.

## 0.13.1

- Improve ollama model listing getting capabilities, avoiding change ollama config for different models.

## 0.13.0

- Support reasoning for ollama models that support think.

## 0.12.7

- Fix ollama tool calls.

## 0.12.6

- fix web-search support for custom providers.
- fix output of eca_shell_command.

## 0.12.5

- Improve tool call result marking as error when not expected output.
- Fix cases when tool calls output nothing.

## 0.12.4

- Add chat command type.

## 0.12.3

- Fix MCP prompts for anthropic models.

## 0.12.2

- Fix tool calls

## 0.12.1

- Improve welcome message.

## 0.12.0

- Fix openai api key read from config.
- Support commands via `/`.
- Support MCP prompts via commands.

## 0.11.2

- Fix error field on tool call outputs.

## 0.11.1

- Fix reasoning for openai o models.

## 0.11.0

- Add support for file contexts with line ranges.

## 0.10.3

- Fix openai `max_output_tokens` message.

## 0.10.2

- Fix usage metrics for anthropic models.

## 0.10.1

- Improve `eca_read_file` tool to have better and more assertive descriptions/parameters.

## 0.10.0

- Increase anthropic models maxTokens to 8196
- Support thinking/reasoning on models that support it.

## 0.9.0

- Include eca as a  server with tools.
- Support disable tools via config.
- Improve ECA prompt to be more precise and output with better quality

## 0.8.1

- Make generic tool server updates for eca native tools.

## 0.8.0

- Support tool call approval and configuration to manual approval.
- Initial support for repo-map context.

## 0.7.0

- Add client request to delete a chat.

## 0.6.1

- Support defaultModel in custom providers.

## 0.6.0

- Add usage tokens + cost to chat messages.

## 0.5.1

- Fix openai key

## 0.5.0

- Support custom LLM providers via config.

## 0.4.3

- Improve context query performance.

## 0.4.2

- Fix output of errored tool calls.

## 0.4.1

- Fix arguments test when preparing tool call.

## 0.4.0

- Add support for global rules.
- Fix origin field of tool calls.
- Allow chat communication with no workspace opened.

## 0.3.1

- Improve default model logic to check for configs and env vars of known models.
- Fix past messages sent to LLMs.

## 0.3.0

- Support stop chat prompts via `chat/promptStop` notification.
- Fix anthropic messages history.

## 0.2.0

- Add native tools: filesystem
- Add MCP/tool support for ollama models.
- Improve ollama integration only requiring `ollama serve` to be running.
- Improve chat history and context passed to all LLM providers.
- Add support for prompt caching for Anthropic models.

## 0.1.0

- Allow comments on `json` configs.
- Improve MCP tool call feedback.
- Add support for env vars in mcp configs.
- Add `mcp/serverUpdated` server notification.

## 0.0.4

- Add env support for MCPs
- Add web_search capability
- Add `o3` model support.
- Support custom API urls for OpenAI and Anthropic
- Add `--log-level <level>` option for better debugging.
- Add support for global config file.
- Improve MCP response handling.
- Improve LLM streaming response handler.

## 0.0.3

- Fix ollama servers discovery
- Fix `.eca/config.json` read from workspace root
- Add support for MCP servers

## 0.0.2

- First alpha release

## 0.0.1
