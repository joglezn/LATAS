# Security

## Reporting a problem

Please do not open a public issue for a security problem. Use GitHub's private vulnerability reporting on this repository
(Security tab, "Report a vulnerability"). If that is not available, open an issue that only says you have a security report and ask for a private
channel, without details.

LATAS is maintained by one person: expect a reply in days, not hours.

## What is and is not protected

- The bot answers **only one Telegram chat** (the numeric id configured in the app). The bot token is stored encrypted (AES-GCM, key in the Android
  Keystore) in the app's private preferences, not backed up, and redacted from the log. If the Keystore cannot be used, the token is kept only in
  memory and is not written to disk.
- In Telegram mode the app has no server: it polls Telegram. In the **API for computers** and **phone host** modes it does open a port, only on
  the phone's private Wi-Fi address (never 0.0.0.0, never mobile data, and connections from public addresses are dropped). The API is protected by
  a key (constant-time comparison) and TLS; the phone-to-phone link uses mutual TLS pinned to the paired key, a one-use 5-minute pairing code and the
  host owner's approval. The HTTP parser is strict and limits sizes and connections. Turning HTTPS off in the API mode sends the key and the text
  unencrypted: do it only on a network you trust. Nothing is reachable from the internet unless you forward a port or use a VPN yourself.
- The models and the app do not filter content (see "Responsible use" in the README).
- Android `debug` builds are signed with the public Android debug key (`app/debug.keystore`): **never install a debug build from a source you do not
  trust, and never publish one**. Official release builds are signed with a private key; check the signature and the SHA-256 given in the release notes.
- **Downloads that run native code.** The Snapdragon NPU kernel package (GitHub edition) is fetched from llama.cpp's GitHub releases and only
  installed if its SHA-256 equals one stored in the app (`KNOWN_SHA256` in `NpuKernels.kt`); the NPU image models (zips of binaries for the
  Hexagon DSP) and VAE encoders come from the Hugging Face account `jaygensi`, pinned to a fixed commit. Model files from Hugging Face are checked against the SHA-256 it
  publishes. A compromised account or host could therefore ship malicious binaries: download only on networks you trust.
- Native code (llama.cpp, stable-diffusion.cpp, whisper.cpp, Qualcomm's runtime) parses model files and audio/images you send: a malformed
  file could crash it. Only download models from sources you trust.

## Supported versions

Only the latest release.
