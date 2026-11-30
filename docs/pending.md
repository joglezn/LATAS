# Pending

Things decided or found but not done. Move a line out when it is done (and say in CHANGELOG.md if it matters to users).

## In-app chat (see plan-in-app-chat.md)
- Voice notes in the in-app chat (record in the app and feed `VoiceManager`; today it only takes a Telegram file id). Left out of the first version.

## Photo editing with masks (see plan-masks.md)
- Help text (/help and the app help) now explains masks, the connection modes, the in-app chat and the filters. Everything left in the plan: dependency (MediaPipe tasks-vision 0.10.29), automatic masks, keep/only composition, then tap and brush in the chat.
- Read the MediaPipe privacy notice and the model cards (licences) before shipping.

## Web search
- Automatic web search for stock prices often finds nothing (prices are loaded by JavaScript, DuckDuckGo sometimes fails and the fallback is Wikipedia). Look at the log or add a quotes source (changes PRIVACY.md and the Play data-safety form).

## Safety (Google Play generative-AI policy)
- Run the adversarial prompts on a phone with a vision model and keep the log as documentation (the keyword filter was only tested with `tools/content_guard_test.py`; the vision screen of input photos was never run).
- The generated picture is not checked afterwards: add an image check (a vision pass, or a small open image classifier) before sending.
- Photo editing now needs the Vision option on (Play and GitHub with filters on): decide whether that is acceptable for users.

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
