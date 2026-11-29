# Plan: in-app chat

Goal: use LATAS without Telegram, from a chat screen inside the app, with the same tools (text, web search, images, video and /videop presentations, photo description) and the same content filters. It also gives Google Play reviewers a way to test the app without a Telegram account, and a report button inside the app.

## Decisions
- One mode or the other, chosen in "Connection mode" (Telegram or In-app chat). Both at once is NOT wanted, now or later: there is no plan for it, and the code must not allow it.
- Both editions (GitHub and Play) get it.
- Voice notes are not in the first version (see pending.md).
- A "delete the whole chat" action: removes the conversation, the pictures, videos and documents it made, and the memory of that chat (see "Cleaning" below).

## Design
1. `ChatTransport`: the operations `TelegramBotEngine` needs (send text, send HTML, edit a message, send photo, video and document, download an attached file). The current Telegram code becomes `TelegramTransport` with no change in behaviour; `InAppTransport` is the new one.
2. The engine takes normalised incoming messages (text, photo with caption) instead of Telegram JSON, and answers through the transport the message came from. Telegram's polling loop, the age filter and the allowed chat stay in `TelegramTransport`.
3. "In-app chat" mode needs no bot token or chat ID. Its memory session is separate (`inapp`).
4. Chat screen: bubbles, text box, send, attach photo; shows the HTML subset the bot already uses; pictures inline; videos with a player; progress messages edit the same bubble.
5. A report button on every answer a model made: same `ReportStore` as `/report`.

## Cleaning
- Existing: "Start with no memory on every launch" and "Wipe all memory now".
- New: "Delete chat" in the chat screen and in Advanced: after a confirmation it deletes the messages shown, every file of the chat (pictures, videos, documents, attached photos, temporary files) and the chat's memory. Reports are kept unless the user deletes them in Advanced -> Reports (say so in the dialog). Nothing leaves the phone.
- In-app chat files live in one folder (`filesDir/chat/`) so deleting it is complete.

## Phases
1. New branch from `main`; split the transport without changing anything; check Telegram still behaves the same.
2. `InAppTransport` and the chat screen with text and /web.
3. Images, video, /videop, attach photo, report button, "Delete chat".
4. Texts for Play (app access without Telegram, service video, description) and the APKs.

## What has to be checked on a phone
Bubbles and the player, long videos (minutes) with the service alive, NPU/GPU/CPU image paths, photo description, links from /web, "Delete chat" really leaving no files.
