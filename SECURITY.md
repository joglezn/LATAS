# Security

## Reporting a problem

Please do not open a public issue for a security problem. Use GitHub's private vulnerability reporting on this repository
(Security tab, "Report a vulnerability"). If that is not available, open an issue that only says you have a security report and ask for a private
channel, without details.

LATAS is maintained by one person: expect a reply in days, not hours.

## What is and is not protected

- The bot answers **only one Telegram chat** (the numeric id configured in the app). The bot token is stored in the app's private preferences,
  not backed up, and not written to the log.
- The app has no server and opens no port: it polls Telegram. Nothing on the network can reach it directly.
- The models and the app do not filter content (see "Responsible use" in the README).
- Android `debug` builds are signed with the public Android debug key (`app/debug.keystore`): **never install a debug build from a source you do not
  trust, and never publish one**. Official release builds are signed with a private key; check the signature and the SHA-256 given in the release notes.
- Native code (llama.cpp, stable-diffusion.cpp, whisper.cpp, Qualcomm's runtime) parses model files and audio/images you send: a malformed
  file could crash it. Only download models from sources you trust.

## Supported versions

Only the latest release.
