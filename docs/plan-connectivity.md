# Plan: connectivity (network server, OpenAI/Anthropic-style API, app to app)

Goal: let other devices use the model that runs on this phone, in two ways:
1. **App to app:** one phone (the host) runs the model; another phone with LATAS (the remote client) is only the chat screen and controls it.
2. **API for a computer:** a server on a private IP that speaks the OpenAI chat API (and, experimentally, the Anthropic Messages API) so that tools on a PC can use the phone's model.

## Decisions (owner, 2026-12-07)
- **New exclusive modes**, chosen in "Connection mode", one at a time: Telegram, In-app chat, **Network server** (host) and **Remote client**. No mode runs together with another (same rule as Telegram / in-app chat).
- **Both editions** (GitHub and Play) get the code. **Nothing new is uploaded to Play until the closed test is approved**; the Play update comes afterwards, with the privacy policy, the data-safety form and the foreground-service declaration updated first.
- **OpenAI-style API plus an experimental Anthropic-style endpoint** (`/v1/messages`).
- **Real streaming** (token by token) in the native engine.

## What to expect (honest limits)
- Claude Code speaks the Anthropic protocol and sends a very large context (roughly 10 000 to 20 000 tokens; an estimate). A 4B model on a phone has a context of 2 000 to 8 000 tokens on the CPU and reads the prompt at about 100 tokens per second: pointing Claude Code at the phone will most likely fail or take minutes per request. The Anthropic endpoint is built so that it can be tried, and it is marked experimental.
- The API works best with light clients: Open WebUI, Continue, Aider and Cline on small tasks, scripts, LangChain, curl.
- One request at a time (the engine has one context). Others wait, or get a "busy" error after a limit.
- Only the model of the phone: no cloud fallback, no embeddings, no tool calling guarantees (a small model may ignore tool definitions).

## Architecture
- **Engine** (unchanged logic): `TelegramBotEngine` talks to a chat only through `ChatTransport`.
- **Streaming:** `run_token_generation_loop` gets an optional callback per token piece; JNI `generateStreamNative`; Kotlin `LlamaApiClient.generateChatCompletionStream`. Cancelling (client disconnects) sets `g_abort`. The old non-streaming calls keep working as they are.
- **Server (`bot/net/`)**: a small HTTP/1.1 server on plain `ServerSocket`s, written for this app (no new library, so nothing new to licence or update): request parser (line, headers, `Content-Length` body, size limits), router, bearer/`x-api-key` authentication, JSON replies, chunked and SSE replies, timeouts, one worker per connection with a cap.
  - OpenAI: `GET /v1/models`, `POST /v1/chat/completions` (`stream` true and false).
  - Anthropic (experimental): `POST /v1/messages` with `message_start`, `content_block_delta`, `message_delta`, `message_stop` events.
  - App to app: `/app/*` (pairing check, send a message or photo, event stream, files).
- **Remote client:** the host runs one logical chat per paired client with a `RemoteSessionTransport : ChatTransport` that pushes sends and edits to that client's event stream, and receives its messages through `poll`. The client app mirrors the events into the existing `InAppChat` message list, so `ChatActivity` stays almost the same and loads no model.

## Security
- **Bind** to the address of the Wi-Fi interface only (private ranges 10/8, 172.16/12, 192.168/16 and 100.64/10 for Tailscale), never to mobile data or `0.0.0.0`. The URL is shown in the app.
- **A key is always required**, 32 random bytes, shown once in the app, stored encrypted like the Telegram token (`TokenStore`), can be regenerated (which disconnects everyone). Compared in constant time. Failed attempts are counted and slowed.
- **ContentGuard applies on every route**: the minors protection (keywords and the safety clause in the system prompt) cannot be skipped by using the API; the other categories follow the edition rules. Images over the API are not accepted in the first version (the photo check by the vision model would have to run on each one).
- **App to app** is meant to use TLS with a self-signed certificate made in the Android Keystore and pinned by the fingerprint that the pairing code carries. The computer API is plain HTTP with the key by default (what the clients expect); the screen says that anyone on the same network can read it, and HTTPS is optional.
- **Limits:** body size, header size, message count, `max_tokens`, request time, concurrent connections.
- **Logs** never contain the key or the text of the messages.

## UI
- "Connection mode" gets the two new entries. **Network server:** model, start button, URL, key (show, copy, regenerate), port, and the example lines for curl, Open WebUI and the Anthropic variables. **Remote client:** field for the pairing code (or host, port and key), connection state, and the normal chat.
- Wi-Fi lock and the foreground service stay on while the server runs.

## Play
- Code in both editions; the Play upload waits for the closed test. Then: privacy policy (the server, the key, that data goes to the devices the owner pairs and to nobody else), data-safety form, foreground-service text, and a new video that shows the server.
- The local-network permission of Android 17 (not required for target 36) is to be checked before raising the target.
- No new permissions in the first version (the pairing code is typed or pasted, no camera). A QR code would add the camera permission: later, if wanted.

## Phases
1. Streaming in the engine (needs a phone test: the old calls must behave the same).
2. Server with the OpenAI API, then the Anthropic endpoint.
3. App to app: host session and remote client.
4. UI, help text, privacy, notices.
5. Phone tests (owner): speed with streaming, a PC client on the same Wi-Fi, two phones, a phone on Tailscale.

## Not verified / open
- Everything is untested on a phone until phase 5.
- How Open WebUI and Continue react to a server that is slow to answer; timeouts will need tuning.
- Whether a phone on mobile data behind carrier NAT can be reached: no, by design (private network or VPN only).
