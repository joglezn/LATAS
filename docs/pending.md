# Pending

Things decided or found but not done. Move a line out when it is done (and say in CHANGELOG.md if it matters to users).

## In-app chat (see plan-in-app-chat.md)
- Voice notes in the in-app chat (record in the app and feed `VoiceManager`; today it only takes a Telegram file id). Left out of the first version.
- Telegram and the in-app chat at the same time (the first version is one or the other, chosen in "Connection mode").

## Google Play
- Upload the first bundle (build it on your own computer with the QAIRT SDK: the one from CI has no NPU image generation) and finish the console forms (`play-listing.md`).
- Graphics: icon 512x512 (not like Telegram's), feature graphic 1024x500, at least two screenshots.
- Closed test with testers if the account needs it; video of the foreground service.
- Reporting inside the app: `/report` sends nothing by itself (a prefilled GitHub issue in the browser); the in-app chat adds a report button per answer, but sending is still manual.
- Possible review issues: `specialUse` foreground service, generative-AI policy (keyword filters only), the two Hexagon DSP files (`libQnnHtpV73*.so`) with 4 KB alignment.

## Repository
- After the app is uploaded, make the repository public and set: required reviewers and v* tag rule on the `release` environment, a tag ruleset for `v*`, approval for fork workflows, review collaborators. (Free only on public repositories.)
- Run the release workflow once from a v* tag to check it (it has never run): JDK 21 in the APK job may fail like `jlink` did locally.
- Five Dependabot branches for the pinned actions.

## Testing on the phone
- GPU/NPU switches on a Snapdragon (they must stay enabled; if disabled, detection failed: note the SoC model). Other Snapdragon generations (V75, V79, V81) untested.
- Vision error "Error al procesar tokens visuales" (cause unknown).
- Nothing in the content filters has been run on a phone; they were checked with a Python copy of the patterns.

## Licences and legal
- Qualcomm question about the Hexagon SDK licence (the plugin llama.cpp publishes is built with it).
- Optional: a branch without history for a clean new repository.

## Announcement
- Message for LinkedIn after the app is uploaded.
