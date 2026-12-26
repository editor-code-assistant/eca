---
description: "Configure LLM providers in ECA: OpenAI, Anthropic, Copilot, Gemini, Ollama, and any OpenAI-compatible API endpoint."
---

# Providers / Models

!!! info Login

    Most providers can be configured via "Providers" tab in ECA settings UI (or `/login` command in chat), otherwise via `providers` config in json.
    
ECA support lots of providers via its supported APIs (openai-chat, openai-responses, anthropic, ollama), allowing to connect to most avaialble providers if configured properly, if your provider is not in this list, feel free to open a issue:

=== "Anthropic"

    1. Login to Anthropic via the chat command `/login`.
    2. Type 'anthropic' and send it.
    3. Type the chosen method
    4. Authenticate in your browser, copy the code.
    5. Paste and send the code and done!
    
    Warning: Using your Claude Pro/Max subscription in ECA is not officially supported by [Anthropic](https://anthropic.com) and ECA are not responsible for any actions on your account.

    **Cache retention:** By default, Anthropic prompt cache uses a 5-minute TTL. If your sessions have frequent pauses longer than 5 minutes, you can set `"cacheRetention": "long"` on the provider config to use a 1-hour TTL. This costs 2× base input price for cache writes (vs 1.25× for 5-min) but avoids full re-write costs after pauses. Only applies when using the direct Anthropic API (not proxies).

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "anthropic": {
          "cacheRetention": "long"
        }
      }
    }
    ```

=== "Antigravity (Google account)"

    Uses the Gemini models of your Google AI plan (e.g. AI Pro or Ultra) through Antigravity's Google login, with no API key.

    !!! warning "Against Google's terms"

        Google's Antigravity terms forbid using Antigravity's login outside Antigravity, and Google may suspend your account's Antigravity access for it. Use it at your own risk.

    1. Login via the chat command `/login`.
    2. Type 'antigravity' and send it.
    3. Sign in with your Google account in the browser ECA opens (it listens on `localhost:51121`), and done!

    ECA lists the models your account gets from Antigravity and shows their quota in `/quota`. A model offered at several thinking levels (e.g. `gemini-4-neon`) is one model whose variants are its levels (`low`, `medium`, `high`…); without a variant it uses your account's default level. The `antigravity` provider only authenticates with this login: it ignores and refuses API keys.

    ECA presents itself to Google as Antigravity 2.24.0. When Antigravity updates and new models don't show up, raise it:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "antigravity": {
          "antigravityClient": {"version": "2.30.0", "build": "1000400000"}
        }
      }
    }
    ```

=== "Azure OpenAI"

    1. Login via the chat command `/login`.
    2. Type 'azure' and send it.
    3. Specify your API key.
    4. Specify your API url with your resource, ex: 'https://your-resource-name.openai.azure.com'.
    5. Inform at least a model, ex: `gpt-5`
    6. Done, it should be saved to your global config.

    or manually via config:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "azure": {
          "api": "openai-responses",
          "url": "https://your-resource-name.openai.azure.com",
          "key": "your-api-key",
          "completionUrlRelativePath": "/openai/responses?api-version=2025-04-01-preview",
          "models": {
            "gpt-5": {}
           }
        }
      }
    }
    ```

=== "Cerebras"

    [Cerebras](https://www.cerebras.ai/inference) provides an OpenAI-compatible Chat Completions API.

    Export your API key:

    ```bash
    export CEREBRAS_API_KEY="csk-..."
    ```

    Configure Cerebras as a custom `openai-chat` provider:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "cerebras": {
          "api": "openai-chat",
          "url": "https://api.cerebras.ai/v1",
          "key": "${env:CEREBRAS_API_KEY}",
          "models": {
            "gemma-4-31b": {"imageInput": true},
            "gpt-oss-120b": {},
            "zai-glm-4.7": {}
          }
        }
      }
    }
    ```

    The `imageInput` setting enables vision for Gemma. The other listed models accept text only.

    Change the model list to match the models available to your account.

=== "Codex / Openai"

    1. Login to Openai via the chat command `/login`.
    2. Type 'openai' and send it.
    3. Type the chosen method
    4. Authenticate in your browser, copy the code.
    5. Paste and send the code and done!
    
=== "DeepSeek"

    [DeepSeek](https://deepseek.com) offers powerful reasoning and coding models:

    1. Login via the chat command `/login`.
    2. Type 'deepseek' and send it.
    3. Specify your Deepseek API key.
    4. Inform at least a model, ex: `deepseek-chat`
    5. Done, it should be saved to your global config.

    or manually via config:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "deepseek": {
          "api": "openai-chat",
          "url": "https://api.deepseek.com",
          "key": "your-api-key",
          "models": {
            "deepseek-chat": {},
            "deepseek-coder": {},
            "deepseek-reasoner": {}
           }
        }
      }
    }
    ```

=== "Github Copilot"

    1. Login to Github copilot via the chat command `/login`.
    2. Type 'github-copilot' and send it.
    3. Authenticate in Github in your browser with the given code.
    4. Type anything in the chat to continue and done!

	By default `eca` connects to `api.githubcopilot.com`, for 
	Copilot Business: `api.business.githubcopilot.com`
	Copilot Enterprise: `api.enterprise.githubcopilot.com`
	Copilot Pro and Pro+: `api.individual.githubcopilot.com`

	the configuration can be overwritten in ~/.config/eca/config.json

	```javascript title="~/.config/eca/config.json"
	  "providers": {
	    "github-copilot": {
      		"url": "https://api.business.githubcopilot.com"
			}
		}
	```	

	see - https://github.blog/changelog/2026-02-13-network-configuration-changes-for-copilot-coding-agent/#whats-changing

    **GitHub Enterprise login**

    The `url` setting above only changes the Copilot API endpoint, not the login. If your account lives on a GitHub Enterprise instance (e.g. `https://mycompany.ghe.com`), set `auth.url` so the `/login` device flow uses your enterprise host instead of `github.com`:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "github-copilot": {
          "auth": {
            "url": "https://mycompany.ghe.com"
          }
        }
      }
    }
    ```

    If your instance uses a custom OAuth application, also set `auth.clientId`.

    ECA lists the models Copilot's catalog marks as usable for your account (shown in the model picker and not disabled for your plan), and defaults to the first `versatile` one. Copilot Free and Student plans only offer auto model selection, which is restricted to GitHub's own clients, so they are not usable from ECA. A hidden model can still be added explicitly under `providers.github-copilot.models`.

    _Tip: check [Your Copilot plan](https://github.com/settings/copilot/features) to enable models to your account._

=== "Google / Gemini"

    1. Login to Google via the chat command `/login`.
    2. Type 'google' and send it.
    3. Choose 'manual' and type your Google/Gemini API key. (You need to create a key in [google studio](https://aistudio.google.com/api-keys))

=== "LiteLLM"

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "litellm": {
          "api": "openai-responses",
          "url": "https://litellm.my-company.com",
          "key": "your-api-key",
          "models": {
            "gpt-5": {},
            "deepseek-r1": {}
           }
        }
      }
    }
    ```

=== "llama.cpp"

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
	    "llama.cpp": {
		  "api": "openai-responses",
	      "url": "http://localhost:1234/v1",
	      "key": "your-api-key",
	      "models": {}
	    }
	  }
    }
    ```
    
=== "LM Studio"

    This config works with LM studio:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "lmstudio": {
            "api": "openai-chat",
            "url": "http://localhost:1234",
            "completionUrlRelativePath": "/v1/chat/completions",
            "httpClient": {
                "version": "http-1.1"
            },
            "models": {
                "your-model": {}
            }
        }
      }
    }
    ```

=== "AWS Bedrock"

    Uses the native Bedrock `Converse`/`ConverseStream` APIs, so models that are not exposed on Bedrock's OpenAI-compatible endpoint (e.g. Claude inference profiles) are reachable.

    Authentication uses a bearer token (`AWS_BEARER_TOKEN_BEDROCK`); the region is part of the runtime URL. `models` are Bedrock model ids or inference-profile ids.

    1. Login via the chat command `/login`.
    2. Type 'bedrock' and send it.
    3. Specify your API key, runtime URL and at least one model.
    4. Done, it should be saved to your global config.

    or manually via config:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "bedrock": {
          "api": "bedrock",
          "url": "https://bedrock-runtime.us-east-1.amazonaws.com",
          "key": "${env:AWS_BEARER_TOKEN_BEDROCK}",
          "models": {
            "us.anthropic.claude-sonnet-4-5-20250929-v1:0": {}
          }
        }
      }
    }
    ```

=== "Mistral"

    1. Login via the chat command `/login`.
    2. Type 'mistral' and send it.
    3. Paste your API key, then the models you want, separated by `,` (e.g. `mistral-large-4`).
    4. Done, it should be saved to your global config.

    or manually via config:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "mistral": {
          "api": "openai-chat",
          "url": "https://api.mistral.ai/v1",
          "key": "your-api-key",
          "models": {
            "mistral-large-4": {
              "variants": {
                "low": {"reasoning_effort": "low"},
                "medium": {"reasoning_effort": "medium"},
                "high": {"reasoning_effort": "high"}
              }
            }
          }
        }
      }
    }
    ```

    - Use `"api": "openai-chat"`. Mistral's `/v1/responses` endpoint rejects the conversation history that ECA sends with `openai-responses`.
    - Behind a proxy (a `url` not on `mistral.ai`), name the provider `mistral`, so ECA sends history in Mistral's format.

=== "Moonshot"

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "moonshot": {
          "api": "openai-chat",
          "url": "https://api.kimi.com/coding/v1",
          "key": "your-api-key",
          "models": {
            "kimi-k2.5": {"extraHeaders": {"User-Agent": "KimiCLI/1.3" }},
            "kimi-k2-thinking": {"extraHeaders": {"User-Agent": "KimiCLI/1.3" }},
            "kimi-for-coding": {"extraHeaders": {"User-Agent": "KimiCLI/1.3" }}
          }
        }
      }
    }
    ```

=== "OpenCode Go"

    [OpenCode Go](https://opencode.ai/go) is a low-cost subscription to coding models. Each model has a native API (OpenAI Chat Completions, OpenAI Responses or Anthropic Messages), listed in its [endpoints table](https://opencode.ai/docs/go/#endpoints), so add one provider per API and list each model under the matching one:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "opencode-go": {
          "api": "openai-chat",
          "url": "https://opencode.ai/inference/go/openai/v1",
          "key": "${env:OPENCODE_API_KEY}",
          "extraHeaders": {"User-Agent": "eca/1.0", "x-opencode-session": "<uuid>"},
          "fetchModels": false,
          "models": {"kimi-k3": {}, "glm-5.3": {}, "deepseek-v4-pro": {}}
        },
        "opencode-go-responses": {
          "api": "openai-responses",
          "url": "https://opencode.ai/inference/go/openai",
          "key": "${env:OPENCODE_API_KEY}",
          "extraHeaders": {"User-Agent": "eca/1.0", "x-opencode-session": "<uuid>"},
          "fetchModels": false,
          "models": {"gpt-6-luna": {}}
        },
        "opencode-go-anthropic": {
          "api": "anthropic",
          "url": "https://opencode.ai/inference/go/anthropic",
          "key": "${env:OPENCODE_API_KEY}",
          "extraHeaders": {"User-Agent": "eca/1.0", "x-opencode-session": "<uuid>"},
          "fetchModels": false,
          "models": {"claude-haiku-5-5": {}}
        }
      }
    }
    ```

    - Replace `<uuid>` with any UUID (e.g. from `uuidgen`): Go requires a session ID in `x-opencode-session` and asks clients to send their own `User-Agent`.
    - `fetchModels: false` keeps each provider to the models you list; otherwise the Chat Completions provider lists every Go model, including those with a different native API.
    - Keep the `url` values as shown: ECA appends `/chat/completions`, `/v1/responses` and `/v1/messages` to them.
    - For OpenCode's pay-as-you-go plan, remove `/go` from the URLs.

=== "OpenRouter"

    [OpenRouter](https://openrouter.ai) provides access to many models through a unified API:

    1. Login via the chat command `/login`.
    2. Type 'openrouter' and send it.
    3. Specify your Openrouter API key.
    4. Inform at least a model, ex: `openai/gpt-5`
    5. Done, it should be saved to your global config.

    or manually via config:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "openrouter": {
          "api": "openai-chat",
          "url": "https://openrouter.ai/api/v1",
          "key": "your-api-key",
          "models": {
            "anthropic/claude-3.5-sonnet": {},
            "openai/gpt-4-turbo": {},
            "meta-llama/llama-3.1-405b": {}
           }
        }
      }
    }
    ```
    
=== "Qwen"

    Double check if for your API the url is the same.

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "qwen": {
            "api": "openai-chat",
            "url": "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
            "key": "sk-ws-..."
        }
    }
    ```

=== "Z.ai"

    1. Login via the chat command `/login`.
    2. Type 'azure' and send it.
    3. Specify your API key.
    4. Inform at least a model, ex: `GLM-4.5`
    5. Done, it should be saved to your global config.

    or manually via config:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "z-ai": {
          "api": "anthropic",
          "url": "https://api.z.ai/api/anthropic",
          "key": "your-api-key",
          "models": {
            "GLM-4.5": {},
            "GLM-4.5-Air": {}
           }
        }
      }
    }
    ```
    
Models capabilities and configurations are retrieved from [models.dev](https://models.dev) API.
To use a mirror instead (e.g. in air-gapped environments), set the `ECA_MODELS_DEV_URL` env var to a URL serving the same JSON as `https://models.dev/api.json`.

## Config

Built-in providers have already base initial `providers` configs, so you can change to add models or set its key/url.

For more details, check the [config schema](./introduction.md).

Example:

```javascript title="~/.config/eca/config.json"
{
  "providers": {
    "openai": {
      "key": "your-openai-key-here", // configuring a key
      "models": {
        "o1": {}, // adding models to a built-in provider
        "o3": {
          "extraPayload": { // adding to the payload sent to LLM
            "temperature": 0.5
          }
        }
      }
    }
  }
}
```

**Environment Variables**: You can also set API keys using environment variables following `"<PROVIDER>_API_KEY"`, examples:

- `OPENAI_API_KEY` for OpenAI
- `ANTHROPIC_API_KEY` for Anthropic

!!! warning "API keys take precedence over login/subscription auth"

    A configured API key — including one provided via `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GOOGLE_API_KEY`, etc. — **takes precedence over `/login` (OAuth/subscription) auth**. If such a key is set, ECA uses it and may incur **paid API usage**, even when you are logged in with a subscription. Unset the env var (or remove the provider `key`) to use your login instead. ECA also warns about this during `/login` when a key is already configured.

!!! info "Variants"

    ECA supports the variants concept, allowing to customize the payload of models and quickly changing via UI, __useful for swaping different reasoning efforts__, for more information check [variants section](./variants.md)

## Multiple accounts for the same provider

To use more than one account of a provider, like a work and a personal Claude subscription, add a provider that `inherit`s from it. It behaves like its parent (login methods, models, request options) but has its own login:

```javascript title="~/.config/eca/config.json"
{
  "providers": {
    "anthropic-work": {"inherit": "anthropic"},
    "openai-work": {"inherit": "openai"}
  }
}
```

Then log in to each one, e.g. `/login anthropic` with your personal account and `/login anthropic-work` with the work one, and choose the account by choosing the model, like `anthropic-work/claude-sonnet-4-6`.

- The parent config is merged under the inheriting provider's own config, except credentials (`key`, `keyRc`, `keyEnv`), so it never uses the parent's API key. Its env var follows its own name, e.g. `ANTHROPIC_WORK_API_KEY`.
- Any provider can be inherited, including custom ones.

## Custom providers

ECA allows you to configure custom LLM providers that follow API schemas similar to OpenAI or Anthropic. This is useful when you want to use:

- Self-hosted LLM servers (like LiteLLM)
- Custom company LLM endpoints
- Additional cloud providers not natively supported

You just need to add your provider to `providers` and make sure add the required fields

Schema:

| Option                            | Type    | Description                                                                                                  | Required |
|-----------------------------------|---------|--------------------------------------------------------------------------------------------------------------|----------|
| `api`                             | string  | The API schema to use (`"openai-responses"`, `"openai-chat"`, or `"anthropic"`)                              | Yes      |
| `inherit`                         | string  | Provider to inherit config and behavior from, keeping a separate login (see [Multiple accounts](#multiple-accounts-for-the-same-provider)) | No       |
| `url`                             | string  | API URL (with support for dynamic strings like `${env:MY_URL}` or `${cmd:...}`)                              | No*      |
| `key`                             | string  | API key (with support for dynamic strings like `${env:MY_KEY}`, `${netrc:api.my-provider.com}` or `${cmd:pass show eca/key}`) | No*      |
| `completionUrlRelativePath`       | string  | Optional override for the completion endpoint path (see defaults below and examples like Azure)              | No       |
| `thinkTagStart`                   | string  | Optional override the think start tag tag for openai-chat (Default: "<think>") api                           | No       |
| `thinkTagEnd`                     | string  | Optional override the think end tag for openai-chat (Default: "</think>") api                                | No       |
| `httpClient`                      | map     | HTTP client options for this provider, such as `version` (`http-1.1` or `http-2`) and `connect-timeout` in milliseconds. | No       |
| `retryRules`                      | array   | Custom retry rules that match by HTTP status and/or error pattern (see [Retry Policy and Rules](#retry-policy-and-rules)) | No       |
| `retry`                           | map     | Retry count and exponential backoff policy for transient errors; applies to normal chats and sub-agents | No       |
| `rateLimitMaxWaitSeconds`         | integer | Maximum provider-supplied rate-limit reset wait, including ECA's one-second safety buffer (default: `60`) | No       |
| `responseHeadersTimeoutSeconds`   | integer | Overrides the [streaming request header timeout](network.md#streaming-requests) for this provider. Set `0` to disable. | No       |
| `streamIdleTimeoutSeconds`        | integer | Overrides the global `streamIdleTimeoutSeconds` for this provider                                     | No       |
| `extraHeaders`                    | map     | Extra headers sent on all requests to this provider (completion and models list fetch). Model-level `extraHeaders` win on conflicts | No       |
| `models`                          | map     | Key: model name, value: its config                                                                           | Yes      |
| `models <model> extraPayload`     | map     | Extra payload sent in body to LLM                                                                            | No       |
| `models <model> extraHeaders`     | map     | Extra headers sent to LLM request                                                                            | No       |
| `models <model> modelName`        | string  | Override model name, useful to have multiple models with different configs and names that use same LLM model | No       |
| `models <model> reasoningHistory` | string  | Controls reasoning in conversation history: `"all"` (default), `"turn"`, or `"off"`                          | No       |
| `models <model> imageInput`       | boolean | Override whether the model accepts image input (vision); useful when models.dev does not know the model       | No       |
| `models <model> imageOutput`      | boolean | Override whether the model outputs images itself: `openai-chat` requests then ask for them and send no output token limit, which Gemini's image models don't support (see [Images](../features.md#images)); useful when models.dev does not know the model | No       |
| `models <model> limit`            | map     | Override token limits `{ context, output }` (overrides models.dev); useful for local models or to cap a known model's context window | No       |
| `models <model> cost`             | map     | Override pricing `{ input, output, cacheRead, cacheWrite }`, per 1M tokens (overrides models.dev)            | No       |
| `cacheRetention`                  | string  | Prompt cache retention for Anthropic: `"short"` (5-min, default) or `"long"` (1-hour, higher write cost). Only applies to direct Anthropic API. | No       |
| `fetchModels`                     | boolean | Enable/disable automatic model loading from `models.dev` (enabled by default when `api` is set)              | No       |
| `transcription`                   | map     | [Voice dictation](../features.md#voice-dictation) through the provider's OpenAI-compatible transcription endpoint, with its key: `model` turns it on, `url` overrides the endpoint (see [Voice dictation through a gateway](#custom-providers)) | No       |

_* url and key will be searched as envs `<provider>_API_URL` and `<provider>_API_KEY`, they require the env to be found or config to work._

Examples:

=== "Custom provider"

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "my-company": {
          "api": "openai-chat",
          "url": "${env:MY_COMPANY_API_URL}",
          "key": "${env:MY_COMPANY_API_KEY}",
          "models": {
            "gpt-5": {},
            "deepseek-r1": {}
           }
        }
      }
    }
    ```

=== "Custom model settings / payload / header"

    Using `modelName`, you can configure multiple model names using same model with different settings:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "openai": {
          "api": "openai-responses",
          "models": {
            "gpt-5": {},
            "gpt-5-high": {
              "modelName": "gpt-5",
              "extraPayload": { "reasoning": {"effort": "high"}},
              "extraHeaders": { "User-Agent": "MyUserAgent"}
            }
          }
        }
      }
    }
    ```

    This way both will use gpt-5 model but one will override the reasoning to be high instead of the default.

=== "Provider-relative model alias"

    Define the same logical model name under multiple providers (using `modelName` to point at each provider's real model), then reference that name from an agent's `defaultModel`. A bare model id is resolved against the currently selected provider before being treated as a full id, so the same agent config follows whichever provider you switch to.

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "github-copilot": {
          "models": {
            "explorer-small": { "modelName": "raptor-mini" }
          }
        },
        "company-litellm": {
          "models": {
            "explorer-small": { "modelName": "hf-qwen3-32b-awq" }
          }
        }
      },
      "agent": {
        "explorer": {
          "defaultModel": "explorer-small"
        }
      }
    }
    ```

    With `github-copilot` selected, the `explorer` subagent uses `github-copilot/raptor-mini`; switching to `company-litellm` makes it use `company-litellm/hf-qwen3-32b-awq` with no agent config change. Full ids like `"anthropic/claude-sonnet-4-6"` still work and are used as-is.

=== "Override limits & pricing (local models)"

    Models that models.dev doesn't know about (e.g. a local model served via an OpenAI-compatible endpoint) have no context window or pricing, so the usage display shows no upper limit and auto-compaction never triggers. Set `limit` and/or `cost` to fix this. These values override models.dev, so you can also cap a known model's context window. Costs are per 1M tokens.

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "my-local": {
          "api": "openai-chat",
          "url": "http://localhost:8000/v1",
          "models": {
            "qwen3-coder-30b": {
              "limit": { "context": 131072, "output": 8192 },
              "cost": { "input": 0, "output": 0 } // free local model
            }
          }
        }
      }
    }
    ```

    The same `limit`/`cost` config works for Ollama models (under the `ollama` provider, keyed by the model name without the `ollama/` prefix).

=== "Voice dictation through a gateway"

    A gateway like LiteLLM serves OpenAI's transcription API next to the chat APIs it proxies, even in front of providers without audio like Anthropic. `transcription.model` makes the provider's models offer [voice dictation](../features.md#voice-dictation), transcribing through `<url>/v1/audio/transcriptions` with the provider's key and `extraHeaders`:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "my-gateway": {
          "api": "anthropic",
          "url": "https://litellm.my-company.com",
          "key": "${env:MY_GATEWAY_KEY}",
          "models": {"claude-sonnet-5": {}},
          "transcription": {"model": "openai/gpt-transcribe"}
        }
      }
    }
    ```

    `openai-chat` providers, whose `url` ends with `/v1`, transcribe through `<url>/audio/transcriptions`; `transcription.url` sets another endpoint. Providers ECA transcribes with itself, like `openai`, use it only for the logins or keys their own way can't take.

=== "Reasoning in conversation history"
	`reasoningHistory` - Controls whether and how the model's reasoning (thinking blocks, reasoning_content) is included in conversation history sent to the model.
	This **only applies** to `openai_chat` API and it controls both tag-based thinking and the preservation of  `reasoning_content`.

	**Available modes:**

	- **`"all"`** (default, safe choice) - Send all reasoning blocks back to the model. The model can see its full chain of thought from previous turns. This is the safest option.
	- **`"turn"`** - Send only reasoning from the current conversation turn (after the last user message). Previous reasoning is discarded before sending to the API.
	- **`"off"`** - Never send reasoning blocks to the model. All reasoning is discarded before API calls.

	**Note:** Reasoning is always shown to you in the UI and stored in chat history—this setting only controls what gets sent to the model in API requests.

    Default: `"all"`.

=== "Dynamic model discovery (models.dev)"

    For providers with `api` configured, ECA loads models from `models.dev` by default.
    Matching is done by provider `url` (against `models.dev` `api` field), where `${...}` placeholders in the `api` field (for example Cloudflare's `${CLOUDFLARE_ACCOUNT_ID}`) match any value without a `/`. If a models.dev provider has no `api` field (for example `anthropic`) or only a templated one (for example `cloudflare-workers-ai`), ECA falls back to provider id key.

    Providers whose `/models` endpoint reports token limits (e.g. OpenRouter's `context_length` and `top_provider.max_completion_tokens`, or llama.cpp/llama-swap's `meta.n_ctx` / `meta.n_ctx_train`) have those limits discovered and preferred over models.dev; your config `limit` overrides both.

    Set `fetchModels: false` to disable dynamic loading and use only models from your config:

    ```javascript title="~/.config/eca/config.json"
    {
      "providers": {
        "openrouter": {
          "api": "openai-chat",
          "url": "https://openrouter.ai/api/v1",
          "key": "your-api-key",
          "fetchModels": false
        }
      }
    }
    ```

    Static `models` config overrides/extends discovered models, allowing customization.

### API Types

When configuring custom providers, choose the appropriate API type:

- **`anthropic`**: Anthropic's native API for Claude models.
- **`openai-responses`**: OpenAI's new responses API endpoint (`/v1/responses`). Best for OpenAI models with enhanced features like reasoning and web search.
- **`openai-chat`**: Standard OpenAI Chat Completions API (`/v1/chat/completions`). Use this for most third-party providers:
    - OpenRouter
    - DeepSeek
    - Together AI
    - Groq
    - Local LiteLLM servers
    - Any OpenAI-compatible provider

Most third-party providers use the `openai-chat` API for compatibility with existing tools and libraries.

#### Endpoint override (completionUrlRelativePath)

Some providers require a non-standard or versioned completion endpoint path. Use `completionUrlRelativePath` to override the default path appended to your provider `url`.

Defaults by API type:
- `openai-responses`: `/v1/responses`
- `openai-chat`: `/chat/completions` (so its `url` usually ends with `/v1`)
- `anthropic`: `/v1/messages`

Only set this when your provider uses a different path or expects query parameters at the endpoint (e.g., Azure API versioning).

### Credential File Authentication

ECA also supports standard plain-text .netrc file format for reading credentials.

Use `keyRc` in your provider config to read credentials from `~/.netrc` without storing keys directly in config or env vars.

Example:

```javascript title="~/.config/eca/config.json"
{
  "providers": {
    "openai": {"keyRc": "api.openai.com"},
    "anthropic": {"keyRc": "work@api.anthropic.com"}
  }
}
```

keyRc lookup specification format: `[login@]machine[:port]` (e.g., `api.openai.com`, `work@api.anthropic.com`, `api.custom.com:8443`).

ECA by default search .netrc file stored in user's home directory. You can also provide the path to the actual file to use with `:netrcFile` in ECA config.

Tip for those wish to store their credentials encrypted with tools like gpg or age:

```bash
# via secure tempororay file
gpg --batch -q -d ./netrc.gpg > /tmp/netrc.$$ && chmod 600 /tmp/netrc.$$ && ECA_CONFIG='{"netrcFile": "/tmp/netrc.$$"}' eca server && shred -u /tmp/netrc.$$
```

Further reading on credential file formats:
- [Curl Netrc documentation](https://everything.curl.dev/usingcurl/netrc)
- [GNU Inetutils .netrc documentation](https://www.gnu.org/software/inetutils/manual/html_node/The-_002enetrc-file.html)

Notes:
- Authentication priority: a configured `key` (with dynamic string parse support, including `${env:OPENAI_API_KEY}`-style defaults that resolve from environment variables) takes precedence over `/login` (OAuth/subscription) auth, which in turn takes precedence over a bare `<PROVIDER>_API_KEY` env var. A configured/env key can therefore incur paid API usage even when you are logged in.
- All providers with API key auth can use credential files.

### Retry Policy and Rules

ECA automatically retries requests on common transient errors (429 and any 5xx server error, like 500, 503, 504, 520 or 529, as the OpenAI and Anthropic SDKs do), provider overload errors, and premature stream termination. An error a provider reports inside the stream, after its 200 status (like OpenRouter's mid-stream errors), counts as the same HTTP error. The provider-level `retry` object controls the retry budget and exponential backoff for both normal chats and sub-agents:

| Option | Default | Description |
|--------|---------|-------------|
| `maxRetries` | `10` | Retries for rate limits, overloaded providers, and custom retry rules; excludes the initial request |
| `prematureStopMaxRetries` | `3` | Retries when a stream ends before a terminal completion event; excludes the initial request |
| `maxAutoContinues` | `3` | Chat-level recovery prompts after partial output or exhausted request retries; applies to normal chats and sub-agents |
| `baseDelayMs` | `2000` | Initial backoff delay; ECA applies jitter from 50% to 150% |
| `backoffMultiplier` | `2` | Multiplier applied after each retry |
| `maxDelayMs` | `60000` | Backoff cap before jitter; provider reset waits are controlled separately by `rateLimitMaxWaitSeconds` |

A value of `0` for either retry count disables request retries in that category; `maxAutoContinues: 0` disables chat-level recovery prompts. If a provider supplies an explicit rate-limit reset time, that delay takes precedence over exponential backoff and is accepted only when it does not exceed `rateLimitMaxWaitSeconds`.

You can define custom retry rules per provider using `retryRules` to handle additional status codes or error patterns.

Each rule can match by:

- **`status`** (integer): HTTP status code to match
- **`errorPattern`** (string): Regex pattern to match against any error text — response body, error message, or exception message (case-insensitive). Useful for both HTTP response errors and connection-level errors (e.g. TLS handshake failures)
- **`label`** (string, optional): Human-readable text shown in the retry progress message

At least one of `status` or `errorPattern` is required. When both are specified, both must match. Custom rules are checked before built-in classification, so they can override default behavior.

```javascript title="~/.config/eca/config.json"
{
  "providers": {
    "my-company": {
      "api": "openai-chat",
      "url": "${env:MY_COMPANY_API_URL}",
      "key": "${env:MY_COMPANY_API_KEY}",
      "retry": {
        "maxRetries": 15,
        "prematureStopMaxRetries": 5,
        "maxAutoContinues": 5,
        "baseDelayMs": 2000,
        "backoffMultiplier": 2,
        "maxDelayMs": 60000
      },
      "retryRules": [
        {"status": 418, "label": "Corporate proxy throttle"},
        {"errorPattern": "capacity.*exceeded", "label": "Capacity exceeded"},
        {"status": 503, "errorPattern": "maintenance", "label": "Under maintenance"},
        {"errorPattern": "terminated.*handshake", "label": "TLS handshake failed"}
      ],
      "models": {
        "gpt-5": {}
      }
    }
  }
}
```

When a retry rule matches, the chat shows a progress message like:

> ⏳ Corporate proxy throttle. Retrying in 2s (attempt 1/10)
