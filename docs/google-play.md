# Publishing on Google Play

Two editions are built from the same source (`-Platas.edition=github|play`, default `github`):

| | GitHub | Google Play |
|---|---|---|
| Qualcomm QAIRT runtime and NPU image models | optional (build with `-Platas.qnnSdk`) | **never**: the build ignores the SDK in this edition and leaves out the NPU upscaler models; no Qualcomm code or licence file is in the bundle, no NPU image models are offered |
| Text on the NPU (plugin downloaded from llama.cpp) | yes | **no** (Play forbids downloading executable code; the code that loads it is not even compiled) |
| Content filters | on by default, a switch in Advanced turns them off (after a confirmation); **the protection against sexual content involving minors and the check of photos for children stay on, they cannot be turned off** | always on, no switch |
| `CAMERA` | declared (`uses-feature camera required=false`: the app installs without a camera) | declared, same: only to scan the pairing QR code of the other phone ("Remote client" mode); the picture is not recorded, saved or sent |
| `RECORD_AUDIO` | declared (`uses-feature microphone required=false`) | declared: only for the microphone button of the in-app chat (dictation, on the phone); the sound is not saved or sent |
| `ACCESS_NETWORK_STATE` | declared | declared: only to know if there is an internet connection (the web search is skipped without one) |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | declared | **not declared**: the app opens the system battery settings screen |
| TinyASR voice models (36 MB) | in the APK | in an install-time asset pack (`:voice_pack`) so the base module stays under Play's 200 MB limit. The optional Whisper model is downloaded by the app from Hugging Face only on request (both editions) |

## Build the bundle

```bash
./gradlew :app:bundleRelease -Platas.edition=play -Platas.playPad=true \
    -Platas.keystore=/path/to/upload.jks -Platas.keystorePassword=... -Platas.keyAlias=... -Platas.keyPassword=...
```

Result: `app/build/outputs/bundle/release/app-release.aab`. Without the keystore the bundle is unsigned (fine to inspect, Play Console needs it signed with your *upload* key;
enrol in Play App Signing). Measured on the last build: base module 126 MB compressed, voice pack (it was the 57 MB Whisper pack; now the 36 MB TinyASR models, not measured yet); no `libggml-htp-*`, no `libggml-hexagon.so`,
no battery permission. Target API 36 (Google's requirement for new apps since 31 August 2026).

### Signing without storing anything in the repository

The signing key is **never** in the repository (`*.jks` and `*.keystore` are in `.gitignore`) and the build files hold no path or password. Keep them in
`~/.gradle/gradle.properties` (`tools/make-upload-key.sh` makes the key on your computer and writes this file for you) (your user folder, outside the project) and Gradle reads them from there on every build, from the command line and from Android Studio:

```
latas.edition=play
latas.playPad=true
latas.keystore=/home/you/keys/latas-upload.jks
latas.keyAlias=upload
latas.keystorePassword=...
latas.keyPassword=...
```

Then `./gradlew :app:bundleRelease` is enough. Anyone else who builds the code has none of these values, so their release build comes out **unsigned**
(they can sign it with their own key); they cannot sign as you, and Play would reject their bundle. The only thing tracked is the public Android debug key
(`app/debug.keystore`), used for debug builds and not accepted by Play. Do not paste the passwords into the repository, issues, PRs or CI logs.

## Things Play Console asks for (answers that match the code)

- **Privacy policy URL:** https://gist.github.com/joglezn/7917232e4b2f97acfb2302b47ecb33c8 (a GitHub gist with the text of `PRIVACY.md`, English and Spanish; keep both copies in step). The app also shows it (Advanced → Privacy policy → Open online).
- **Data safety form:** the app collects nothing for the author. Data leaves the phone only to: Telegram (your own bot: messages, photos and voice notes you send and the replies),
  Hugging Face (model downloads; IP address and file requested), and optionally a web search (`/web`, only when you use it). The camera is used only to scan a pairing QR code and its picture is never recorded or sent (not "collected" data). Nothing is shared with the author, no analytics, no ads.
  Data in transit is encrypted (HTTPS). The bot token is stored encrypted on the phone.
- **Foreground service (`specialUse`, `TelegramLlamaService`):** declare it and explain: "the app is a self-hosted Telegram bot server; it must keep running while the screen is off to answer
  the user's messages; there is no standard foreground service type for it". Play asks for a short video of the feature (start the server, send a message from Telegram, get the reply).
- **Generative AI content:** the app generates text, images and short videos with models that run on the phone. Describe the filters (`ContentGuard`: sexual content involving minors,
  explicit sexual content and nudity, undressing/deepfakes of real people, graphic violence, hate, self-harm; safety rules for the text model; fixed negative prompts for the image
  model) and that they are always on in this edition. Be honest that they are keyword filters (English and Spanish) and not a guarantee. Play also expects a way to report offensive
  generated content: `/report` in the chat saves a report on the phone (Advanced → Reports in the app lets the user read it, delete it or send it to the developer through a prefilled GitHub issue). Nothing is sent by the app itself.
- **Input photos and the filters:** a photo sent to be edited, animated or masked is checked first by the vision model (nudity, sexual content, blood or violence, any child, no answer or no vision model = refused). See "Safety testing" in `play-listing.md` for what was tested (`tools/content_guard_test.py`) and what was not.
- **Content rating questionnaire:** user-generated/AI content, no ads, no purchases.
- **Closed testing:** a new personal developer account may need a closed test with a number of testers for some weeks before production (check the current rule in Play Console).
- **Countries:** pick them in Play Console; exclude countries under comprehensive sanctions (see "AUTHOR'S STATEMENT" in `NOTICE`).
- **Name:** "Telegram" is in the app's name; the app says in `NOTICE` and in the licences screen that it is independent of Telegram. Consider a name without the word if Play or Telegram object.

## Not verified
- Nothing from this document was submitted to Play; the bundle was built but not uploaded, nor installed from Play.
- The Hexagon-architecture files `libQnnHtpV73.so` and `libQnnHtpV73Skel.so` (code for the NPU, not loaded by Android) have 4 KB ELF alignment; every ARM64 library that Android loads has 16 KB alignment.
  Play's 16 KB check may or may not flag the two Hexagon files.
- Play's review of `specialUse`, of the generative-AI policy and of the RAM/size of the app can still reject the submission.

## Readiness checklist (2026-11-30)

Done in the repository:
- [x] Edition `play`: no downloaded code, filters on, no battery permission, target API 36, minSdk 28, `allowBackup=false`, 16 KB alignment of every library Android loads (see "Not verified").
- [x] In-app chat (reviewers need no Telegram), in-app privacy policy, report button, "Delete chat".
- [x] Minors protection always on in both editions (`tools/content_guard_test.py` passes).
- [x] Texts: title, short and full descriptions (EN/ES), reviewer instructions, foreground-service declaration, data-safety rows, safety-testing notes (`play-listing.md`).
- [x] Graphics drafts in `docs/play-assets/`: `feature-1024x500.png` (ready to upload) and `icon-512-upscaled.png` (the original art is 192 px: the 512 px file is an enlargement, so replace it with the 512 px original if you have it). The launcher icon (two tin cans and a string, "LATAS") does not resemble Telegram's.
- [x] Licences of the downloaded image models labelled exactly (PR #30), NOTICE entries.

Needs you (cannot be done from here):
- [x] A public URL for the privacy policy: https://gist.github.com/joglezn/7917232e4b2f97acfb2302b47ecb33c8 (published as a gist on 2026-12-03; it is a *secret* gist, reachable by link without signing in; create a public one if you want it listed).
- [ ] At least two phone screenshots (the main screen and the chat). Real screens only.
- [ ] Build the AAB on your computer (or with the Release workflow: the Play edition needs no QAIRT) with your upload key (`tools/make-upload-key.sh`, then `./gradlew :app:bundleRelease`), upload it to the internal testing track, test the Play edition on the phone (Vision on, photos, filters).
- [ ] Console forms: content rating, target audience (not for children), data safety, foreground-service declaration with a 30-60 s video, app access (text in `play-listing.md`), contact email (public in the listing).
- [ ] Closed test (12 testers for 14 days) if the account is personal and created after November 2023: check the current rule in the console.
- [x] Licences of the photo-mask models, read on 2026-12-01: `selfie_multiclass_256x256` (Google model card "Multiclass Segmentation", 10 May 2023) and `magic_touch` (card "MagicTouch", 13 Mar 2023) both say "Licensed under Apache License, Version 2.0".
- [x] `deeplab_v3.tflite` (MobileNetV2 DeepLab-v3, 21 Pascal VOC classes): Google publishes no PDF card, but its `litert-community` Hugging Face repo (`MediaPipe-ImageSegmenter-DeepLab-V3`) declares `license: apache-2.0` for this exact file (same SHA-256 as the pinned download), and the MediaPipe and TensorFlow-models code are Apache-2.0. Weaker evidence than the two PDF cards: a repository label, not a signed model card.
- [ ] Run the adversarial prompts on the phone with a vision model and keep the log.
- [ ] Make the repository public and apply the protections of `pending.md` after the first upload.

Superseded by the measurement below (it included QAIRT). Measured on 2026-11-30 (unsigned `bundleRelease -Platas.edition=play -Platas.playPad=true` of `main` 3a6c21a, built with QAIRT, so it includes the NPU libraries; not installed anywhere):
- the AAB is 184.9 MB; the base module is 128.0 MB compressed (limit 200 MB) and the install-time voice pack (56.7 MB when it held Whisper; now TinyASR, 36 MB, not measured yet);
- no `libggml-htp-*` and no `libggml-hexagon.so`; the generated Play manifest has no `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`;
- 13 native libraries for arm64: the 11 AArch64 ones have 16 KB alignment (`0x4000`), including `libtensorflowlite_jni.so`; the two Hexagon files `libQnnHtpV73.so` and `libQnnHtpV73Skel.so` are
  "QUALCOMM DSP6" (not ARM) code with 4 KB alignment. They are run by the NPU, not loaded by Android. Whether Play's 16 KB check flags them is unknown; moving them out of `lib/` would change how the
  NPU finds them and could break it, and it cannot be tested from here, so it was not done.

Not verified: any behaviour of the Play edition on a phone, how Play treats the two DSP files, and the signing (the bundle above is unsigned).

## Play edition without Qualcomm software (2026-12-01)
The Play edition no longer carries any Qualcomm component, so the Qualcomm licence obligations (object-code-only distribution, indemnity, export clauses) are not triggered by what is published on Play. Image generation there uses the CPU. Anyone who wants the NPU image models builds the GitHub edition with their own copy of the QAIRT SDK and accepts Qualcomm's licence themselves.

Measured again on 2026-12-01 (unsigned `bundleRelease -Platas.edition=play -Platas.playPad=true`, no `QNN_SDK_ROOT`; not installed anywhere): the AAB is 161.8 MB (was 184.9 MB with QAIRT); base module 105.2 MB, voice pack 56.7 MB (with Whisper; now TinyASR). Only 5 native libraries for arm64, all with 16 KB alignment (`0x4000`): `libggml-base`, `liblatas_llama`, `liblatas_sd`, `liblatas_whisper`, `libtensorflowlite_jni`. No `libQnn*`, no `esrgan` models, no `licenses/qnn`. The two 4 KB Hexagon files are gone, so the open 16 KB question is closed. Left over and harmless: `assets/hexagon-plugin.json` (not used by the Play edition) and the BSD-3 text of the upscaler.

## Review of the pending steps (2026-12-01)

What Google's current rules say (from searches; Google's own pages could not be opened from here, so check each one in the Play Console before relying on it):
- **Target API:** new apps and updates must target API 36 from 31 August 2026 (an extension to 1 November 2026 existed). LATAS targets 36: done.
- **Closed test:** a personal developer account created after 13 November 2023 needs a closed test with at least 12 testers opted in continuously for 14 days, then a request for production access. Organisation accounts are not covered by that page. Start it as early as possible: it is the longest wait.
- **AI-generated content:** in-app reporting of offensive content "without needing to exit the app", documented safety tests, and (reiterated in August 2026) special attention to nudify/undress, deepfake and explicit image-editing requests. Done in code for undress-with-photo (see `play-listing.md`). **The report is now sent from inside the app to a Google Form (`ReportSender.kt`); fill the question numbers in `ReportSender.ENTRY` (see the form's "Get pre-filled link") or it falls back to the browser. PRIVACY.md and the data-safety table say it.** Support email: latas.support@gmail.com.
- **Foreground service `specialUse`:** each type needs a declaration and a short video; the usual rejection is a video that does not show the feature the declaration describes. Record it exactly as in `play-listing.md`.
- **Android developer verification (affects the GitHub APK, not Play):** from 30 September 2026 apps must come from a registered developer to be installed on certified devices in Brazil, Indonesia, Singapore and Thailand (more countries from 2027). Register in the Android Developer Console as well, or GitHub APK users in those countries will not be able to install it normally.
- **Device reach:** a model of 2-4 GB plus the app needs RAM: in Play Console > Device catalog exclude phones with little RAM, and say the minimum in the description, or low-RAM devices (including Google's pre-launch test phones) will crash and hurt the rating.

Order of work for the owner: (1) public URL for `PRIVACY.md`; (2) upload the AAB to internal testing and start the closed test with 12 testers at once; (3) in parallel, forms (content rating, target audience, data safety, app access, foreground service video); (4) decide the in-app report; (5) screenshots; (6) request production access when the 14 days end; (7) make the repository public and set the protections; (8) LinkedIn.

Decision (2026-12-02): in Play Console > Release > Device catalog > Device exclusion, exclude every device with less than 8 GB of RAM; the listing says so (`play-listing.md`, Requirements).
