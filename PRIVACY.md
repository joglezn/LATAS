# Privacy

LATAS runs the AI on your phone. This is what stays there and what leaves it. (Not legal advice; this is a description of what the code
does.)

## What stays on the phone

- The language model, the voice model and the image models, and every computation: your text, voice, photos and generated pictures and videos
  are processed on the device.
- The conversation memory (a local database), the settings, the downloaded models (the app's folder under `Android/data/com.localai.latas`) and
  the log file. Uninstalling the app removes them.
- The bot token is stored encrypted (AES-256-GCM, key in the Android Keystore, `TokenStore.kt`); a token saved in plain text by an earlier version is encrypted the first time the app starts. If a phone's Keystore cannot be used, the token stays in plain text and a warning is logged.
- Backups are off (`allowBackup=false`): the bot token and the memory are not copied to Google's backup or by `adb backup`.
- The log file (`latas.log`, shown and shareable from the app) is meant for bug reports; a Telegram bot token that slipped into a line is
  replaced by `<token oculto>` before it is written. Look at it before posting it anyway: it can contain parts of your messages and prompts.
- There is no analytics, advertising or crash-reporting library in the app.

## What leaves the phone

| what | where | when |
|---|---|---|
| **Everything you exchange with the bot**: your messages, photos, voice notes, and the answers, pictures and videos the bot sends | **Telegram's servers** (Bot API) | always, in this connection mode. Telegram can read it: bot chats are not end-to-end encrypted. |
| Model files | Hugging Face (and `softwarecenter`-style hosts only when *you* build the app) | when you download a model; they see your IP address and the file requested |
| NPU plugin for text (optional, GitHub edition only: the Google Play edition has no such download) | GitHub (`github.com` releases of llama.cpp, and `api.github.com` for the file's SHA-256) | only when *you* press "Download the NPU plugin"; they see your IP address and the file requested |
| Web search | DuckDuckGo (or Wikipedia), and the pages it finds | only for `/web` or when automatic search decides a question needs it; the query and the pages opened leave the phone, the answer is still written locally |
| Photo mask models (only for `--keep` / `--only`) | `storage.googleapis.com` (Google's public MediaPipe model storage) | the first time you use a mask: three small model files (≈ 25 MB); Google sees your IP address and the files requested. The photos are never sent: the masks are made on the phone |
| Telegram files | `api.telegram.org` | to fetch the photo or voice note you sent |

Nothing goes to the author of LATAS.

## What this means in practice

- If you do not want Telegram to see a conversation, do not have it through the bot. A mode that stays inside your own devices (an in-app chat, or a
  connection over your own Tailscale network) is planned, not built.
- Only the Telegram chat whose numeric id you configured is answered; messages from other chats are ignored. Keep your bot token secret: whoever has it
  can read what the bot receives and send as the bot.
- The models can produce any kind of content and neither they nor the app filter it. See "Responsible use" in the README.

## Content filters and reports

- The content filters (see `NOTICE` and the app, Advanced) work on the phone: no request is sent anywhere to be checked. The protection against sexual content involving minors (keyword rules, and the check of every photo sent to be edited, done by the vision model on the phone) is always on in both editions and cannot be turned off.
- `/report` in the Telegram chat saves a report of the last answer, picture or video **on the phone only** (the text of your request, the answer or the prompt that was drawn, and your note;
  never the picture or the video). Nothing is sent by the app. In the app (Advanced → Reports) you can read it, delete it, or open a prefilled GitHub issue in your browser and decide whether to send it;
  if you send it, GitHub receives what you send (and your GitHub account), not LATAS's author's servers (there are none).
