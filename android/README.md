# Freeapi Browser (Android)

Standalone Android app built on GeckoView. It is the browser, the profile
manager, and the local OpenAI-compatible API host.

## How to use

1. Install the debug APK and open the app.
2. Tap **Add profile**. A new isolated browser profile opens at Google. Sign in
   with the Google account you want this profile to use; the Gmail address is
   picked up as the profile name.
3. Tap **Claude** in the browser toolbar and sign in to `claude.ai` with Google.
   The app detects the Claude session and marks the profile as logged in.
4. Repeat for more accounts. Each profile has its own Gecko `contextId`, so
   cookies and storage never mix between accounts.
5. Tap **Start API server** on the dashboard. The single server button changes to
   **Stop API server** after startup. Point any OpenAI client at
   `http://127.0.0.1:8787/v1` and use the API key shown on the dashboard.
6. The account log under the dashboard shows which account handled each
   request, when it switched to a fallback account, and which accounts were
   skipped while cooling down.

## What works

- Real Firefox engine (GeckoView), not Android WebView.
- Multiple isolated browser profiles, each with its own cookie jar and storage.
- Google sign-in detection and `claude.ai` login detection through a bundled
  WebExtension content script.
- Dashboard with server state, base URL, endpoints, profile count, logged-in
  count, warm browser sessions, request counters, account rotation position,
  last error, and per-profile state/cooldown.
- Foreground service keeps the server alive; boot receiver restarts it.
- Local API: `/health`, `/status`, `/v1/models`, `/v1/accounts`,
  `/v1/chat/completions`. CORS preflight is answered.
- 15 model IDs: three base names (`sonnet-5.5`, `sonnet-5`, `haiku-5.5`)
  times five effort levels (`low`, `medium`, `high`, `extra`, `max`). The app
  sends the exact Claude model ID and the selected effort as separate fields.
- The dashboard shows a stable local API key with a Copy button. Send it as
  `Authorization: Bearer <key>` for `/v1/*` routes.
- Chat requests run as a `fetch` inside a hidden page of the same Gecko profile
  that signed in. Claude cookies stay in the engine and Cloudflare sees the
  same browser.
- Round-robin across logged-in profiles, with a cooldown on 401/403/429 and
  automatic fallback to the next account.
- Streaming (`stream: true`) forwards Claude deltas as OpenAI SSE chunks, and a
  non-streaming response is also available.
- OpenAI `tools` are rendered into Claude's XML tool format; `<tool_call>`
  blocks in the reply are converted back to OpenAI `tool_calls`.
- Assistant messages, `tool_calls` and `tool` role results are folded back into
  the prompt so multi-step tool loops work.
- Request options: `tools` and legacy `functions`; `tool_choice` (`auto`, `none`,
  `required`, or a named function) and legacy `function_call`;
  `parallel_tool_calls`; `response_format` (`json_object` or `json_schema`);
  `max_tokens` / `max_completion_tokens`; `stop` (string or array); and
  `reasoning_effort` / `reasoning.effort` to override the effort suffix.
- Tool result messages may omit `name`; the name is recovered from the matching
  assistant `tool_call_id`. Legacy `role: "function"` messages are accepted too.
- XML-escaped tool parameter values (`&lt;`, `&gt;`, `&amp;`) are unescaped
  before they are turned into JSON arguments.

## Limits and things not verified here

- `max_tokens` and `stop` are best-effort: Claude's web endpoint has no token
  budget or stop parameter, so the prompt states the limit and the returned text
  is trimmed afterwards (about 3 characters per token) with
  `finish_reason: "length"`. Tool arguments are never truncated.
- `temperature`, `top_p` and `n` cannot be forwarded to Claude web. They are
  accepted and ignored, except `n > 1`, which returns a clear 400 because the
  endpoint can produce only one choice.
- Only one `max_tokens` value is reported; `usage` token counts are rough
  estimates, not Claude's real numbers.
- The APK is built by CI. This environment has no JDK or Android SDK, so the
  code was not compiled locally and was **not** run on a phone. Google login,
  Claude login, real completions, streaming and account fallback still need a
  device test.
- Claude's web endpoints are unofficial and can change at any time. Cloudflare
  may challenge or block a hidden page even when the visible browser works.
- The server binds `127.0.0.1` only and needs port `8787` to be free. If the
  port is taken the notification says so and the service stops.
- When `tools` are supplied the reply is buffered instead of streamed live,
  because the text has to be inspected for tool calls before it can be split
  into content and tool-call chunks.
- Once part of an answer has been streamed, a mid-stream failure is reported to
  the client instead of silently retrying on another account. This avoids
  splicing two different replies together.
- Each logged-in profile keeps one hidden Gecko session warm, which costs
  memory and battery.
- `SessionVault` (AES/GCM cookie storage) is still present for deleting legacy
  profile data, but the current flow no longer copies cookies out of GeckoView.

## Build

CI builds the debug APK on every push to `main`:

```sh
gh run watch
```

The artifact is named `freeapi-browser-debug`. Local builds need Android SDK +
JDK 17.
