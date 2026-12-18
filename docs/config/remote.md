---
description: "Configure ECA Remote: control your ECA session from a web browser."
---

# Remote

ECA Remote lets you control, approve, and observe your ECA session from a web browser.
When enabled, ECA starts an embedded HTTPS server that the web frontend at [web.eca.dev](https://web.eca.dev) connects to in real-time.

Remote is the `eca/remote` [module](./modules.md), off by default: `remote.enabled: true` turns it on. `/modules enable eca/remote` also starts the server for the session, and `/modules disable eca/remote` stops it.

!!! warning "Keep the password secret"
    The password is all that guards the remote API: whoever has it can prompt the agent and approve its tools, running commands as you. If you set your own, make it long and random; when unset, ECA generates a 12-character one. Run `/remote` to see it.

![](../images/features/remote.png)

## Connection Methods

=== "LAN / Private IPs"

    The simplest approach — connect directly from `https://web.eca.dev` to your machine on the local network. Works in all browsers with no extra setup.

    **Config:**

    ```javascript title="~/.config/eca/config.json"
    {
      "remote": {
        "enabled": true,
        "password": "something" // optional — or ${env:MY_PASS}
      }
    }
    ```

    **Steps:**

    1. Start ECA and run `/remote` in a chat — it shows a connection URL you can open directly:

        ```
        https://web.eca.dev?host=192-168-1-42.local.eca.dev:7777&pass=k3f9x2mqp7zd&protocol=https
        ```

    2. Or open `https://web.eca.dev`, enter your machine's LAN IP (e.g. `192.168.1.42`) and password — the web UI automatically resolves it to the secure `*.local.eca.dev` hostname.

    ECA serves HTTPS for `*.local.eca.dev` using a certificate it fetches from `tls.eca.dev` on first use and caches locally (you can self-supply or override the source via `remote.tls`). On startup, the server detects your LAN IP and serves HTTPS using a hostname like `192-168-1-42.local.eca.dev`, which resolves back to your IP via [sslip.io](https://sslip.io) DNS. This gives you a valid HTTPS connection to a private IP — no mixed-content blocking, no browser prompts.

    !!! note "Firewall"
        Make sure your firewall allows incoming TCP on ports `7777`–`7796` from your LAN.
        ECA uses port `7777` by default and increments if busy.

=== "VPN / Tailscale"

    For connecting from outside your LAN. [Tailscale](https://tailscale.com) (free) creates a secure private network between your devices with valid HTTPS certificates.

    **Config:**

    ```javascript title="~/.config/eca/config.json"
    {
      "remote": {
        "enabled": true,
        "password": "something-here",
        "host": "my-machine.tail1234.ts.net" // optional — used in the connect URL
      }
    }
    ```

    **Steps:**

    1. Install Tailscale and enable [HTTPS certificates](https://tailscale.com/kb/1153/enabling-https)
    2. Expose ECA's port via Tailscale HTTPS serve:

        ```bash
        sudo tailscale serve --bg --https 7777 https+insecure://localhost:7777
        sudo tailscale serve --bg --https 7778 https+insecure://localhost:7778
        # ... repeat for as many ports as you need (7777–7796)
        ```

        !!! warning "Use `--https`, not `--tcp`"
            `--tcp` creates a raw TCP proxy that browsers cannot connect to.
            `--https` creates a proper HTTPS reverse proxy with valid certificates.

        !!! note "Why `https+insecure://`?"
            ECA's built-in server runs HTTPS with a `*.local.eca.dev` certificate.
            Tailscale Serve must connect to it over TLS (`https+insecure://`), not plain
            HTTP. The `+insecure` flag tells Tailscale to skip certificate verification
            since the local cert won't match your Tailscale hostname.

    3. Start ECA and run `/remote` in a chat — it shows a connection URL you can open directly:

        ```
        https://web.eca.dev?host=my-machine.tail1234.ts.net:7777&pass=k3f9x2mqp7zd&protocol=https
        ```

    4. Open `https://web.eca.dev` and enter your Tailscale hostname and password

    !!! tip "Binding to a specific interface"
        Set `bindHost` to pin the server to a specific interface — e.g. your
        Tailscale IP — instead of the default auto-detection. ECA then binds
        only that interface:

        ```javascript title="~/.config/eca/config.json"
        {
          "remote": {
            "enabled": true,
            "bindHost": "100.101.146.110"
          }
        }
        ```

=== "Local Docker"

    Run the web frontend locally over HTTP — useful for development or restricted environments.

    **Config:**

    ```javascript title="~/.config/eca/config.json"
    {
      "remote": {
        "enabled": true,
        "password": "something-here"
      }
    }
    ```

    **Steps:**

    1. Run the web frontend locally via Docker:

        ```bash
        docker run --pull=always -p 8080:80 ghcr.io/editor-code-assistant/eca-web
        ```

    2. Open `http://localhost:8080` and connect to `localhost:7777`

## Config Options

```javascript title="~/.config/eca/config.json"
{
  "remote": {
    "enabled": true,
    // optional — override the hostname in the connect URL (e.g. Tailscale DNS).
    // Display-only; does NOT change which interface the server binds to.
    "host": "my-machine.tail1234.ts.net",
    // optional — pin the interface the server binds to (e.g. a Tailscale IP).
    // When unset, ECA auto-detects. Use "0.0.0.0" to bind all interfaces.
    "bindHost": "100.101.146.110",
    // optional — defaults to 7777, auto-increments up to 7796 if busy
    "port": 9876,
    // optional — a random 12-character one when unset (see /remote), supports ${env:MY_PASS}
    "password": "my-secret-token",
    // optional — HTTPS cert for *.local.eca.dev. Fetched from tls.eca.dev and
    // cached by default; supply your own or override the fetch source.
    "tls": {
      "certFile": "/path/to/fullchain.pem", // use your own cert (with keyFile)
      "keyFile": "/path/to/privkey.pem",
      "certUrl": "https://tls.eca.dev/local-eca-dev-fullchain.pem", // or override source
      "keyUrl": "https://tls.eca.dev/local-eca-dev-privkey.pem"
    },
    // optional - the push notifications a device gets unless it chooses
    "push": {
      "kinds": ["finished", "approval", "question"]
    }
  }
}
```

## Push notifications

Web clients can subscribe a device to [Web Push](https://developer.mozilla.org/docs/Web/API/Push_API) notifications, so a phone or a closed browser tab learns when a chat needs the user.

The remote API serves them:

- `GET /api/v1/push/vapid-public-key` answers `{"publicKey": ...}`, the server's VAPID key a browser subscribes with (`applicationServerKey`).
- `GET /api/v1/push/config` answers `{"kinds": [...]}`, the kinds a device gets unless it chooses.
- `POST /api/v1/push/subscribe` stores the browser's `PushSubscription` JSON (an `https` endpoint and its `keys.p256dh` and `keys.auth`), with an optional `prefs.kinds` choosing its kinds. Subscribing the same endpoint again replaces it.
- `DELETE /api/v1/push/subscribe` with `{"endpoint": ...}` removes it.

ECA keeps its VAPID keypair and the subscriptions in `~/.cache/eca/push/` (`vapid-keys.json` and `subscriptions.json`), readable by their owner only. The keypair is created on first use and must stay: subscriptions are bound to it. If `vapid-keys.json` can't be read, ECA logs an error and sends nothing instead of replacing it; fix or delete the file (deleting it means devices must subscribe again). A subscription the push service reports gone is removed.

Every ECA of a user on a machine shares these files (several workspaces each run their own). A subscription records the host of the server that took it, and each server pushes only to its own, so a device gets one notification per event. Subscriptions stored before ECA recorded the host reach every server until their client connects again, which subscribes again.

Each notification is encrypted for its device ([RFC 8291](https://www.rfc-editor.org/rfc/rfc8291)): the push service only relays ciphertext. It carries the chat id, its kind, and, when known, the chat's title, the workspace name, the tool call or question, and the host to open the chat on.

ECA pushes only while the remote server runs, never about inline chats (answered in the editor), and these kinds:

- `finished`: a chat finished, going idle after running or stopping. Subagents don't push.
- `approval`: a tool call waits on approval, once while anything in the chat (its subagents included) waits.
- `question`: the agent asks a question.

`approval` and `question` are sent with high urgency and expire after an hour undelivered; `finished` with normal urgency. `remote.push.kinds` sets the kinds a device subscribing without `prefs.kinds` gets (all three by default).

## Web UI

The web frontend provides a connect form where you enter the host and password (or open the deep-link URL `/remote` shows).

**Auto-discovery** — When you enter a host and click "Discover & Connect", the web UI scans ports `7777`–`7796` in parallel and finds all running ECA instances automatically.

**Multi-session** — You can connect to multiple ECA instances simultaneously. Each connection appears as a tab in the top bar.

**Voice dictation** — With the `eca/transcription` module on, the web UI records your microphone and transcribes it (`POST /api/v1/transcribe`, as editors' `audio/transcribe`) in the chats whose model's provider can transcribe.
