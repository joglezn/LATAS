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
Owner requirement (2026-12-07): **phone to phone must be 100 % private and encrypted; the API as secure as possible.**

### Phone to phone (host <-> remote client)
- **TLS 1.3 only, mutual authentication (mTLS), no certificate authority.** The host and each client have their own key pair made in the Android Keystore (EC P-256, the private key never leaves the secure hardware where the phone has it) with a self-signed certificate.
- **Pairing** (once per client): the host shows a code with its address, port, the SHA-256 fingerprint of its certificate and a **one-time secret of 128 bits** that expires in 5 minutes and works once. The client connects, **pins the host fingerprint from the code** (a man in the middle cannot present another certificate), sends its own certificate and the secret; the host then stores the client fingerprint as authorised. After that the client is recognised only by its certificate: no password travels.
- **Every later connection** must present an authorised client certificate and the host must present the pinned one; anything else is closed before a single byte of the application is read.
- The host lists the paired phones and can **revoke** one (or all); a revoked phone cannot connect again without a new pairing.
- Nothing is sent in clear text, there is no fallback to HTTP in this mode, and nothing goes through any server of the developer or a relay: the two phones talk directly on the private network (or a VPN such as Tailscale).

### API for a computer
- **Off by default**; started by the owner; optional automatic stop after a chosen time; it stops when the mode is changed.
- **HTTPS by default** (TLS 1.3, self-signed certificate of the phone; the app shows its fingerprint and lets the owner copy/export the certificate so that the computer can trust it: `curl --cacert`, `NODE_EXTRA_CA_CERTS` for Claude Code, etc.). Plain HTTP exists only as an option behind an explicit warning, for clients that cannot trust a certificate.
- **Bind** to the address of the Wi-Fi interface only (private ranges 10/8, 172.16/12, 192.168/16 and 100.64/10 for Tailscale), never to mobile data or `0.0.0.0`. The server checks that every connecting peer is also from a private range.
- **A key is always required**: 256 random bits, shown in the app, stored encrypted like the Telegram token, regenerable (which disconnects everyone). Accepted as `Authorization: Bearer` or `x-api-key`; never in the URL. Compared in constant time. After repeated failures from one address the server answers 429 and then ignores it for a growing time.
- **Browser attacks closed**: no CORS headers, requests that carry an `Origin` header are refused, and the `Host` header must be the phone's own IP or the chosen name (stops DNS rebinding and a web page in the computer's browser from talking to the phone).
- **ContentGuard applies on every route**: the minors protection (keywords and the safety clause in the system prompt) cannot be skipped by using the API; the other categories follow the edition rules. Images over the API are not accepted in the first version.
- **Limits**: header size, body size, message count and total prompt size, `max_tokens`, request time, idle time, number of concurrent connections, one generation at a time. Only the methods and paths that exist; everything else is 404.
- **Logs** never contain the key or the text of the messages; only method, path, status and the (private) address.
- **No new network permissions beyond INTERNET/ACCESS_NETWORK_STATE/WIFI**; no data leaves toward anybody but the clients the owner authorised.

## UI
- "Connection mode" gets the two new entries. **Network server:** model, start button, URL, key (show, copy, regenerate), port, and the example lines for curl, Open WebUI and the Anthropic variables. **Remote client:** field for the pairing code (or host, port and key), connection state, and the normal chat.
- Wi-Fi lock and the foreground service stay on while the server runs.

## Play
- Code in both editions; the Play upload waits for the closed test. Then: privacy policy (the server, the key, that data goes to the devices the owner pairs and to nobody else), data-safety form, foreground-service text, and a new video that shows the server.
- The local-network permission of Android 17 (not required for target 36) is to be checked before raising the target.
- The first version had no new permissions (the pairing code was typed or pasted). Beta.4 added the QR code, which needs the camera permission (asked only when scanning) and `ACCESS_NETWORK_STATE` (to skip the web search without internet).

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

## Update (beta.4): the modes were split

The "Network server" mode of the decisions above became two exclusive modes: **API for computers** (OpenAI/Anthropic-style API, key and HTTPS) and **Phone host** (another phone with LATAS is the chat screen), so there are five modes in total (Telegram, In-app chat, API for computers, Phone host, Remote client). Pairing two phones is done with a QR code (the pairing code as text still works). The rest of this plan is the original design; where it says "Network server", read the mode that applies.

## Done after beta.4: the client finds the host again

The remote client stores the host as address + port + key fingerprint. When connecting fails twice in a row (connection refused, timeout, no route, a TLS error) it probes the other addresses of the /24 network of the saved host address, if one of its own Wi-Fi/Ethernet addresses (not VPN, hotspot or mobile data) is in that network, on the saved port (`HostFinder`, 32 parallel probes of 0.7 s, 12 s budget; pauses of 1, 5 and 30 minutes between searches that find nothing, and cancelled with the bridge); only the host whose key matches the pinned fingerprint answers (the pinned check refuses any other device before the client sends its certificate), and the new address is saved. It does not cross networks: if the router itself changed (another /24), pair again; between different routers it needs Tailscale/WireGuard, below.

## Pending (noted, not done)

- **Phone to phone on different networks (Tailscale / WireGuard).** Today `NetStore.privateAddresses()` puts the Wi-Fi first and `NetworkHost.start` listens only on that address (`addrs.first()`); the QR code carries the same address. With a VPN in between, the other phone cannot reach it. Planned change: listen on all private addresses (still refusing clients that are not on a private network), put the VPN address in the QR when there is one, and let the user choose when there are several. Untested: it needs two phones with Tailscale on different networks.
- **Without a router.** Bluetooth would be the only option that never touches Wi-Fi (slow, fine for text); Wi-Fi Direct is fast but on some phones it drops the Wi-Fi. For now the decision is: same Wi-Fi network.
