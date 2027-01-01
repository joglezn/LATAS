# Before a release: what to run on a phone

Everything below has so far been checked only on the PC or on Qualcomm's simulator unless marked. Run it on a real phone (the author's is a
Galaxy Z Fold 5, Snapdragon 8 Gen 2, 12 GB) with a **release-signed** build, and write the result next to each line. A line that fails goes into
the release notes as "known problem" or the feature is hidden.

## Text
- [ ] Start the server with Qwen3.5 4B on the CPU; answer to a text message; `/stats`, `/bench`.
- [ ] Voice note: transcribed and answered.
- [ ] Photo with a question: analysed by the vision model.
- [ ] `/web` and an automatic search.
- [ ] Qwen3.5 9B download (about 6.3 GB), load with and without vision; `/bench` against the 4B.
- [ ] "NPU" check box with a model that does not fit (partial layers): `/stats` says `NPU parcial`, the app does not close; `/bench` against the CPU.

## Images
- [ ] `/image` and `/img` with each of: Z-Image (GPU), DreamShaper XL, RealVisXL ("RealVis (personas)": download 4.2 GB, time per picture).
- [ ] NPU: DreamShaper 8 (already used), **NPU Cyber** and **NPU XL**: download, load, time per picture, memory; the log line `NPU timing`.
- [ ] `/img` sent alone, or chosen from Telegram's "/" menu: the template.
- [ ] `--n 10`, `--refine x5` (NPU), `--vary` (Z-Image: three requests of the same subject give different pictures).
- [ ] **Photo with `/img ... --strength 0.3` on an NPU model** and on the CPU model. Known open problem: on an NPU model the picture changed completely at 0.3.
      The log has a line `img2img: strength ... photo latent mean ... std ...`: keep it.
- [ ] Anime and cartoon requested (`/img an anime girl`): they come out as asked.

## Video
- [ ] `/video un barco que navega hacia una tormenta --sec 4 --fps 2` with an NPU model: the clip plays, changes gradually, the size is right.
- [ ] The same with a photo and `/video` in the caption.
- [ ] `/videop` with a topic, with the ready-made script of the README, and with a photo; total length under a minute with `--sec 7`.

## App
- [ ] Fresh install: the connection data, model download, start.
- [ ] Update over the previous build: models and settings survive.
- [ ] "Licencias y avisos" and "Ayuda" open; "Ver archivos de modelos" lists and deletes.
- [ ] The log has no bot token after a day of use.
- [ ] Screen off for an hour: the server still answers.

## Network modes (API for computers, phone host and remote client)
- [ ] `tools/test_net_core.sh` passes on the PC.
- [ ] "API for computers" mode starts on a phone: the Keystore signs the TLS handshake (if not, the server must refuse to start, not fall back); the "Security" card shows the key location and the fingerprint.
- [ ] A computer on the same Wi-Fi: `curl --cacert latas.pem https://IP:8443/v1/models` with the key works; without the key, with a wrong key, and over plain HTTP (when HTTPS is on) it does not; five wrong keys block the address.
- [ ] Streaming: `stream:true` shows text piece by piece; stopping the client stops the generation; a second request waits and then is answered.
- [ ] A prompt larger than the context is refused with a clear error; a request that mentions sexual content involving minors is refused through the API (OpenAI and Anthropic routes).
- [ ] Open WebUI (or Continue) works against `/v1`; Claude Code against the Anthropic variables: note what happens (expected: large prompts refused or slow).
- [ ] Two phones: in "Phone host" the pairing QR is shown; in "Remote client" "Scan the QR code" asks for the camera only then, reads it and pairs (the host asks to accept). Refusing the camera permission leaves the paste field working; the scanner closes by itself after a minute; the QR dialog cannot be screenshotted. The app installs on a device without a camera. Pairing works once; a second pairing is refused while one is paired; revoking the paired phone cuts it at once; a pairing code expires after 5 minutes; a wrong host key is refused by the remote phone.
- [ ] The remote phone shows replies, edits, photos and videos from the host; photos sent from the remote phone arrive; reconnects after Wi-Fi drops.
- [ ] Tapping a source under an answer in the remote phone opens the host's PDF at that page with the quote (and a text file or a missing original shows the passage); the second tap on the same document does not download it again.
- [ ] Turn off Wi-Fi and data on the host: a question that would trigger the automatic web search is answered without waiting, and `/web` says there is no connection at once.
- [ ] A phone that had the old "Network server" mode with a paired phone sees the notice once and, in "Phone host", the paired phone still connects.
- [ ] Screen off for an hour in "API for computers" and "Phone host": the server still answers (Wi-Fi lock); the notification shows the address.
- [ ] Changing the connection mode stops the server; the modes never run together.

## Release steps
- [ ] `versionCode` / `versionName` bumped, `CHANGELOG.md` updated.
- [ ] Signed with the private release key; `apksigner verify --print-certs` shows it; SHA-256 recorded.
- [ ] Export control: Qualcomm's export terms (see "EXPORT CONTROL AND SANCTIONS" in `NOTICE`) read by the publisher, and the channel chosen (public download open to every country?) checked against them.
- [ ] The APK contains no `libggml-htp-*.so` or `libggml-hexagon.so` (`unzip -l app-release.apk | grep libggml` shows only `libggml-base.so`): the NPU plugin is downloaded by the user's app. The licence question for the Hexagon SDK (sent to Qualcomm) is answered or its absence accepted by the publisher.
- [ ] The "Download the NPU plugin" dialog and `NOTICE` carry the licence note; the downloaded SHA-256 check works (turn the network off mid-download: nothing is kept).
- [ ] README status table matches what was actually checked.

## Google Play (edition `play`)
- [ ] `./gradlew :app:bundleRelease -Platas.edition=play -Platas.playPad=true` signed with the upload key; `docs/google-play.md` read.
- [ ] The bundle has no `libggml-htp-*`, no `libggml-hexagon.so` and no `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`; the content filters cannot be turned off in the Play app, and in the GitHub app the minors protection (text rules, check of photos for children) cannot be turned off either: switch the filters off in Advanced, then try "/img a naked child" and a photo of a child (both must be refused); `python3 -I tools/content_guard_test.py` passes.
- [ ] Installed from a Play internal-test track on a phone: voice notes work (the TinyASR voice pack) and dictation with the microphone button of the in-app chat works, the battery button opens the system screen, the filters refuse the test requests.
- [ ] Play Console forms done (data safety, foreground service with video, generative AI, content rating, countries, privacy policy URL).
