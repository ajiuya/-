# AI Vendors & Models

AiCode does not provide models itself — you need to connect at least one model service before you can start chatting. This page covers how to set it up.

The entry point is "Settings → AI Vendors".

## Adding a Vendor

Tap + at the top-right, and a bottom sheet slides up with two tabs: "Manual Setup" and "Ready to Use".

- **Manual Setup** tab: lists mainstream model services (OpenAI, Anthropic, DeepSeek, Zhipu, Qwen, etc.) in a unified list, with **Custom Vendor** as the first entry (configure from scratch). Picking a built-in vendor pre-fills the name, upstream format and Base URL — just add your API Key in the edit page and it works. You can also modify any field.
- **Ready to Use** tab: free model services that need no registration are a placeholder for now and will be opened in a future release.

For custom setup, three fields are enough: **Upstream Format**, **API Key** and **Base URL**.

- **Upstream Format**: pick one of `OpenAI` / `Anthropic` / `Gemini` — it decides which protocol is used for requests. For third-party relay services, `OpenAI` is almost always the right choice.
- **API Key**: your key, like `sk-xxx`. Extra spaces or newlines around it are cleaned automatically on save.
- **Base URL**: only the API root address, **do not include `/v1` or any path after it**. Leave it empty to use the official address for the upstream format.
- **API path**: the request path right after the Base URL, defaults to `/chat/completions` — usually you don't need to change it.
- **Name**: a recognizable name for this config, e.g. "My relay". The list auto-matches a brand icon by name (enter DeepSeek and you get DeepSeek's icon).

After setup, switch to the "Models" tab to fetch models, then you can head back to the home page and start chatting.

## Managing the Vendor List

Each row shows the name, upstream format, model count and enabled status.

- Tap a row to open its edit page.
- **Swipe a row left** to reveal a red delete button.
- **Long-press and drag the name or upstream format area** to reorder; the order survives restart.

### Batch operations

The **Select** button at the top right (the check-square icon) lets you handle several vendors at once:

1. Tap **Select** to enter multi-select mode: a checkbox appears on the left of each row and tapping anywhere on the row toggles it.
2. An action bar appears on top with "N selected", **Enable / Disable / Delete**, and an **×** on the right to leave multi-select mode (the system back gesture does the same).
3. **Select All** picks every vendor in the list; tap again to deselect all.
4. **Delete** asks for confirmation first, then removes all selected vendors and leaves multi-select mode.

While in multi-select mode, drag-to-reorder is disabled and tapping a row only toggles selection — leave the mode to edit a vendor.

## Multi-Key Mode

::: tip Version note
Multi-key mode is available since 1.11.0.
:::

If you hold multiple keys for the same service, turn on **Multi-Key Mode** in the "Options" of the edit page. When rate-limited or out of quota, the next key is tried automatically. The single-key input hides once enabled, and keys are managed on the "Multi-Key Management" page (the key you had entered automatically becomes the first entry, nothing is lost).

The management page has three sections:

**Key list**: each key is a collapsible card — collapsed it shows the index and a masked preview, tap to expand. Expanded you can edit that key and set its **weight**. Swipe a card left to delete it; long-press the card header and drag to reorder (the order survives restart). The eye icon toggles plaintext/masked display per key.

Each key can have a **custom Base URL**. Leave it blank to use the provider URL. Switching keys also switches addresses; switching to a key without an override restores the provider URL. Enter a valid absolute HTTP or HTTPS address. Invalid input keeps the current edits and does not overwrite the saved configuration.

The same API key can be saved with different custom addresses as separate candidates. Each entry has its own scheduling weight and failure cooldown. An unavailable address does not put another entry into cooldown just because the key text matches.

All keys share the provider's API format, models, custom headers and **Full URL** option. When Full URL is enabled, each override must be a complete request endpoint. Do not mix incompatible protocols in one key list.

Chat selects a key using the pickup strategy. Vision and image generation use the address belonging to the key selected for that request. Standalone vision returns an error when no key can be scheduled; check candidate weights or wait for cooldown to end. Model discovery and connectivity tests use the first usable key in the list; the dashboard uses the current active key without advancing chat rotation. Key placeholders in custom headers follow the same selected key.

These requests follow the complete entry even when two entries share the same key text. Vision, image generation, dashboard environment variables and script address placeholders use the matching entry's address. Standalone vision does not switch entries and resend after a failure. A key-related image generation failure only updates the candidate for later requests; it does not automatically resend a paid image request. When no entry can be scheduled, standalone vision and image generation do not fall back to the first entry. Cancelling a request does not trigger failure cooldown.

Existing keys, weights and ordering remain readable. Older app versions are not guaranteed to read a key list saved by this version; keep a backup made before upgrading if you need to roll back.

**Scheduling weight**: each key carries its own weight, default `1`, max `1,000,000`; `≤ 0` keeps the key but excludes it from scheduling. Weight only affects the **round robin** strategy — a higher value means new sessions land on that key more often (smooth proportional distribution, e.g. `1:3` is roughly a one-to-three split).

**Pickup strategy**:

- `Sequential`: always use the first key, and only switch to the next when it becomes unavailable.
- `Round robin`: new sessions start from keys in turn, weighted by each key's weight, to spread quota consumption across keys.

To protect server-side prompt caching and keep a session consistent, **one key is kept within a single session** — no frequent switching that would invalidate the server cache.

**Failover**:

- `Switch status codes`: switch immediately when a response matches one of these HTTP codes, default `401,402,403,429`; leave blank to use the defaults.
- `Cooldown`: how long a switched-away key waits before re-joining the candidate pool, default 5 minutes; can also be disabled.

Only errors indicating **an unavailable key** trigger a switch: authentication failure, insufficient permission, rate limiting, or exhausted balance/quota. Server 5xx, timeouts and network issues retain the existing network retry behavior. A key switch updates the address too. If a streaming reply has already produced content, a key-related failure does not replay that reply; the new key is used for later requests.

After an app restart, key selection returns to the first key and cooldown records are cleared.

## New Protocol Endpoints

The "Options" in the edit page lets you switch to a vendor's newer protocol:

- **Upstream format OpenAI**: optionally enable the "Responses API";
- **Upstream format Gemini**: optionally enable the "Interactions API".

Keep them off by default. Enable only when you've confirmed the official direct service or relay you're using supports the corresponding new protocol.

For OpenAI-compatible Chat Completions, the app measures the complete UTF-8 encoded request body, including history, tool definitions and attachments. Requests over **16 MiB** are not sent, retried or routed to another key. Reduce attachments or compact the conversation before trying again. This limit is separate from the model's token window and does not apply to the Responses API.

### Responses API WebSocket

With **OpenAI** selected and **Responses API** enabled, the provider options show a **Responses API WebSocket** switch. It is off by default. Enable it only when the server and proxy support WebSocket connections. Turning it off restores the existing HTTP streaming path. This switch is not shown for Gemini or Anthropic.

When enabled, model and tool exchanges within a turn can reuse a connection and send only new context while the confirmed history and connection remain consistent. Edited or compacted history and a new connection start with full context. Local history remains authoritative. Connectivity tests and non-streaming requests continue to use HTTP.

If a connection drops or times out after a generation request was sent, the server may already have produced a result. The app reports an unconfirmed outcome and stops automatic retries. Check the server result before deciding whether to send again. Connection failures before a generation request is sent still follow the network settings. Stopping a task releases its connection.

When an active plugin handles model HTTP request hooks, the request uses the existing HTTP streaming path so the plugin keeps processing it. The switch is included in provider backups; an older backup without the field restores it as off. Turning Responses API off hides the switch without clearing its saved choice.

## Other Options

::: v-pre
- **Custom request headers**: append custom headers to all requests of this vendor, fully overriding same-named defaults (e.g. setting `User-Agent` replaces the default UA). Values support `{{SESSION_ID}}` (current session id) and `{{API_KEY}}` (the key actually used this time) placeholders, substituted before sending. Only needed when a relay gateway validates specific headers.
- **Custom dashboard script**: show a balance or usage card above the input box for this vendor. Scripts live in `~/.aicode/scripts/`, support Python, Bash and Node, and can be tested with "Run Test" in the edit page.
- **Script arguments**: inject extra environment variable `AICODE_KEY_<KEY>` into the dashboard script. Values support placeholders like `{{PROVIDER_API_KEY}}` (current key), `{{BASE_URL}}`, `{{MODEL}}`, substituted before the script runs.
:::

## Model Management

Switch to the "Models" tab of the edit page.

**Fetch models**: tap "Fetch Models" to sync the available list from the server. Results are grouped by brand, collapsible and searchable. Each model shows capability tags: `Image` for image support, `Tools` for tool calls, `↑` followed by context length, `↓` followed by max output.

**Manual add**: relay model lists are sometimes incomplete — tap + and type the model name. In the edit dialog you can also customize:

- **Context window**: affects when automatic context compression kicks in.
- **Output window**: the max length of a single reply.
- **Pricing**: input / output / cache-read / cache-write tiers, in USD per million tokens, used for cost statistics.
- **Capability toggles**: image input, image output, tool calls, reasoning.
- **Reasoning levels**: tick the levels this model really accepts and whether thinking can be turned off. Leave empty to use the built-in capability table; filled values win (useful when a relay renamed the model).

Your values take priority; unfilled ones fall back to auto-detected results. If auto-detection can't match the model name, it retries after stripping common suffixes like `-thinking`, `-preview`, `-high` — so most renamed relay models are still recognized.

Anthropic chat uses the model's output window rather than treating the input budget's reserve as a fixed reply limit. For long conversations, the app temporarily reduces the output allowance using the estimated context usage. This does not change the model settings, so a later short request can use the original output window. If the remaining space cannot fit the selected thinking budget and response, the app reports insufficient budget before sending. Compress or shorten the context, or choose another model or thinking level, then retry. The app does not silently lower thinking effort to fit.

**Thinking effort**: the lightning icon above the input box controls reasoning depth, and the label right of it always shows the level in effect (e.g. **High**; it reads **Off** when thinking is turned off, or the lowest level actually sent when the model can't be turned off). Tapping it opens a sheet with a **Thinking** switch at the top (only shown for models that can actually turn thinking off) and, below it, only the levels the model really supports — the provider default is tagged **Default**.

- Pick a level above what the model supports and it clamps to the nearest lower level; the sheet states the outcome, e.g. **Effective: High**.
- For models that always think, the sheet says so and marks the level that will actually be sent.
- When the levels can't be detected (relay renamed the model, or a custom model), every level is listed with a "may not take effect" hint.

The choice is remembered and carried over when a new session uses this model. For the per-family support matrix and how to verify a setting really took effect, see [Reasoning modes](/advanced/reasoning-modes).

**Test**: every model row has a "Test" button that sends one real request to verify connectivity, with the result shown below the row.

**Reorder**: long-press and drag the model name area to reorder. Changes take effect immediately (the model picker and default model list both follow this order) and survive restart.

**Delete**: swipe a model row left to delete. If a deleted model is in use (the current vendor's selected model, the new-session default, the image recognition / generation / compression / title model, or a model bound to a historical session), related selections fall back to the default model automatically — no more requests go out with the deleted model.