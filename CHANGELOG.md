# Changelog

## 0.1.0-beta.2 (unreleased)

- **Offline knowledge.** Add PDFs (or .txt/.md) in the app ("Offline knowledge"): each file is read on the phone, cut into pieces of ~700 characters, tokenized (no accents, no stop words, light stemming) and indexed (BM25) in the app's database. For every question only the pieces that match are given to the model, with the document and page, so it answers from your documents with no internet and no extra model. A **depth** setting trades speed for knowledge (Fast ≈ +350 prompt tokens, Balanced ≈ +700, Deep ≈ +1300, always capped to a quarter of the context window); nothing is added when no piece matches well, and a question the documents cover skips the automatic web search. The memory stores the plain question, not the excerpts. Two options for more knowledge at the cost of time: **precise indexing** (pieces of 450 characters and word pairs, so a phrase of the question ranks its exact passage first) and **thorough search** (the model expands the question into keywords, synonyms and English/Spanish translations before searching, a few seconds per question). **Topics (collections):** each file can belong to a topic (a job, a subject); "Answer from…" picks the topic the bot uses, or all documents. Precise indexing is on by default. Neighbouring pieces chosen together lose their shared overlap, so no token is spent twice. Database version 3. Pieces of several documents are mixed by relevance, and no document takes more than half the places while others match. Files up to 500 MB. Scanned PDFs (pictures) have no text and need OCR first. Database version 2 (migration keeps all conversations). Not run on a phone yet.
- The home screen tagline no longer says "on Telegram"; the server status titles ("Loading", "Active", "Off") and the model descriptions follow the app language (some were frozen in Spanish by code that ran once at start).
- **Smaller native libraries:** the build now pins the NDK (`ndkVersion`), so Android Gradle can strip the debug information it was shipping inside the `.so` files (`liblatas_sd.so` 309 MB to 42 MB, `liblatas_llama.so` 81 MB to 11 MB). The Play bundle goes from 161.8 MB to 109.5 MB.
- The bundle carries the native debug symbols (`SYMBOL_TABLE`, in `BUNDLE-METADATA`, not delivered to phones) so Google Play can read native crashes.

## 0.1.0-beta.1 (internal test only)

First public version. The numbers 5.0 and 6.0 below are earlier internal milestones, from before anything was published; public numbering starts at 0.x.

First version meant to be published. Beta: a lot of it has not been run on a phone yet (see "Status" in the README).

- **Minors protection that cannot be turned off.** The rules against sexual content involving minors (text, with swimwear, underwear, bathing, undressing and ages written in words) and the check of photos sent to be edited, animated or masked (a photo with a child is refused, no vision model = refused) stay on in BOTH editions, whatever the content-filters switch says (GitHub edition only); that switch now covers the rest. Stronger rules for blood, wounds and corpses with a photo, and `tools/content_guard_test.py`.
- **Photos that are not square** are drawn whole between blurred bands, which are cut off at the end: the picture keeps the shape of the photo (before, the sides were cut off, and in a first version the bands stayed visible). With `--keep main`, what the main subject is (car, dog, person...) is found and added to the negative prompt, so a text that names it does not draw a second one.
- **`--ghost` and `--judge` (experimental).** `--ghost` puts a soft silhouette of the kept object (final size and place) in the picture the scene is drawn from; `--judge` has the vision model say if the object looks too big or small and rescales it (twice at most).
- **`--flip` and `--view` (experimental).** With `--keep`, `--flip` mirrors the object; `--view front|back|left|right|3/4|top` (+ `--as "white police SUV"`) draws it again from that side with the image model, cuts the new drawing out and pastes it where the old one was. A new drawing, not a 3D reconstruction.
- **Placing the kept object.** With `--keep`, `--scale 0.6` sets its size and `--at right near` (or `--at 0.3,0.8`) says where its feet go.
- **Options in view.** A bare `/img`, `/video` or `/videop` now also sends all its options as snippets to copy (in Telegram a tap copies each one; in the in-app chat a tap puts it in the message box), plus ready templates. The in-app chat has a 🧩 button that lists the commands.
- **Photo masks.** With a photo, `/img ... --keep car` keeps the car from your photo and redraws everything else; `--only body` changes only the body and leaves the rest. Names: person, face, hair, head, skin, body, clothes, car, bus, bicycle, motorbike, boat, aeroplane, train, cat, dog, horse, cow, sheep, bird, bottle, chair, sofa, table, plant, tv, or `subject`; join with `+`. Made on the phone with three small models (downloaded the first time from Google's MediaPipe storage). Not run on a phone yet; with `--keep` the object is erased from the picture the model starts from (so it does not draw a second one), a light second pass settles it into the scene (`--noblend` skips it), and the kept part is also nudged towards the light and colour of the new surroundings and gets a soft contact shadow (`--raw` turns it off); it is not truly re-lit.
- **Text on the NPU without the Hexagon SDK.** LATAS is no longer built with Qualcomm's Hexagon SDK and contains no file made with it. The app downloads, on request and after a licence note, the plugin that llama.cpp publishes (`libggml-hexagon.so` + the kernels of the phone's chip), picking the newest release of a range whose ggml equals ours (`tools/pin_hexagon_plugin.py`, `hexagon-plugin.json`). `libggml-base.so` is now shared. Tested on a Snapdragon 8 Gen 2 (same `/bench` as before).
- **All commands are in English.** `/imagen` is now `/image` (help, command menu, messages and docs); `/imagen` and `/modelos` (the old name of `/recommend`) still work but are not listed. The options (`--n`, `--seed`, `--strength`, …), the `/videop` script keys and the other commands were already English; the phrases the bot recognises without a command ("dibuja…", "busca en internet…") still work in Spanish and English.
- **NPU XL v4** (from the NPU XL branch): the app downloads the build pinned to Hugging Face commit `f49173a` (evenly spaced timesteps), into a new folder (the old one is deleted), default 6 steps (2-16). A separate chip **NPU XL hands** downloads the same model with the "nice hands" LoRA (MIT, ntc-ai) merged in, from `jaygensi/dreamshaper-xl-v2-turbo-hands-npu` (pinned to commit `8c72b7e`); its licence notice is in `NOTICE`.
- **NPU images keep their networks and the prompt between pictures** of one request (`/img --n`, `/video`, `/videop`); a text model running on the NPU is unloaded before drawing with an NPU image model; fix of the shape-check failure on the second request.
- **Long messages** are sent in several messages instead of being cut.
- **Adaptive context.** On the CPU the text model now asks for a window of up to 8192 tokens and takes the largest of 8192 / 4096 / 2048 / 1024 that fits the free RAM (same 2 GB headroom as before; the KV cache was already 8-bit). The GPU and the NPU keep 4096 at most. With the larger window the memory manager keeps more recent history (10 messages instead of 6, summary after 22 instead of 14, up to 14 000 characters instead of 6 000). `/stats` shows the real size. Not measured on a phone.
- **Messages from the native code** (RAM notes, load errors, NPU and image errors, the "running on" line) are in English by default and Spanish on a Spanish phone, like the rest of the app.
- **Text on the NPU, measured** on a Snapdragon 8 Gen 2 (Qwen3.5 4B, `/bench`): partly on the NPU 196 tok/s prompt and 11.45 tok/s generation, against 36.7 and 5.60 on the CPU (≈ 5 × and 2 ×). Details and limits in the README. A second run gave 201.4 and 11.93 against 36.8 and 9.17 (≈ 5.5 × the prompt, ≈ 1.3 × the generation; the first CPU run was probably held back by Android leaving only the slow cores).
- **NPU SD 1.5 and SD 2.1 removed** (Qualcomm AI Hub exports): LATAS's own NPU DS, Cyber and XL builds replace them. The README says how to add them back; their files stay on the phone, marked as retired.
- **Verified downloads.** After a model download finishes, its SHA-256 is compared with the one Hugging Face publishes for that file (`X-Linked-Etag`); a corrupt file is deleted and the app reports it. Files that are not on Hugging Face (the Qualcomm AI Hub zips) or have no published hash are accepted as before. This detects corruption and tampering in transit, not a malicious change in the repository itself (that would need hashes pinned in the app).
- **Bot token encrypted** with a key in the Android Keystore (`TokenStore.kt`); an old plain-text token is migrated.
- **Languages.** The whole app (screens, dialogs, bot replies, `/help`, command menu, model descriptions and the prompts sent to the text model) is in English by default and in Spanish when the phone's language is Spanish; it follows the phone's language, including the per-app language of Android 13+. `/videop` scripts accept English (`SLIDE`, `TITLE`, `TEXT`, `IMAGE`, `GENERAL_TITLE`, `VISUAL_STYLE`) and Spanish keys. Input recognition ("draw me…", "search the web for…") understands both languages. The English web-search decision prompt has not been tuned with a real model yet.
- **Image models.** DreamShaper XL Turbo and Z-Image Turbo on the CPU/GPU, RealVisXL V5.0 Lightning (photorealistic people), and on the NPU:
  Stable Diffusion 1.5 and 2.1 (Qualcomm AI Hub), DreamShaper 8, CyberRealistic v9 and DreamShaper XL (our own conversions, hosted on
  Hugging Face). Removed for licence reasons: SD-Turbo, SDXL-Turbo (Stability AI Community License) and LFM2.5 (revenue-capped licence);
  see "Removed models" in the README.
- **Photos as input.** A photo with `/img`, `/image`, `/video` or `/videop` in the caption: image to image on the CPU/GPU models and, with a
  separate VAE encoder, on the NPU models; a photo with no command is still analysed by the vision model.
- **Video.** `/video` makes a short low-frame-rate clip by chaining image-to-image pictures; `/videop` makes a slide presentation (text planned
  by the model or written by you).
- **Build and release.** Windows release builds work: the Hexagon check finds `python3`/`python`/`py -3` (and skips itself if none runs) and ignores CRLF line endings, and the no-QNN stub of the NPU engine links again (it lacked the `schedule` parameter). `.github/workflows/release.yml` builds an unsigned APK in one job without secrets and signs it in a second job (environment `release`, `v*` tags only) with `apksigner`; actions are pinned to SHAs and kept up to date by Dependabot. `BUILDING.md` says JDK 17/21 (not 25), Gradle 8.11.1 and how to set up the signing secrets.
- **`/img` options.** `--n` up to 10, `--refine N` up to 20 passes, `--strength`, `--vary`, a template when sent without text.
- **Text.** Qwen3.5 9B in the catalogue; part of a model that does not fit the NPU can run there.
- **Licensing and publication.** AGPL-3.0 with attribution terms, a commercial licence on request, SPDX headers, `NOTICE` with the third-party
  code and Qualcomm notices (also in the app, "Licencias y avisos"), release signing from an external key, backups disabled, Telegram tokens
  removed from the log, `PRIVACY.md`, `SECURITY.md`, `BUILDING.md`.

## 6.0 (earlier notes, internal milestone)

1. **llama.cpp upgraded `b5650` to `v1.0.0`:** the old snapshot could not load Qwen3-VL or Gemma 4 GGUFs ("unknown model architecture"), so the
   server never started. Vision (`mtmd`) is now compiled and linked (it was silently disabled before).
2. **Gemma 4 prompt format:** Gemma 4's `<|turn>` chat format is built natively and its thinking channel is stripped from replies.
3. **LLM loads first:** the Whisper download no longer blocks model loading; voice loads in the background.
4. **Optimised for modern phones:** native code is compiled for `armv8.2-a+dotprod+fp16+i8mm` (Snapdragon 8 Gen 2+, Dimensity 9200+,
   Tensor G3+, Exynos 2400) and inference runs only on the performance cores. Older CPUs get a clear error instead of a crash.
5. **Visible errors:** load failures stay on screen, are sent to the Telegram chat, and llama.cpp logs go to logcat (tag `LATAS_LLAMA`).

## 5.0 (earlier notes, internal milestone)

1. **Isolated CMake subprojects** (`ExternalProject_Add` and archive bundling) for `llama.cpp` and `whisper.cpp` (`v1.7.4`), so their `ggml`
   targets never collide during Gradle sync.
2. **Opus/Ogg `MediaFormat` safety** (`AudioDecoder.kt`): containers that emit the sample rate and channel count dynamically no longer crash on
   Telegram voice notes.
3. **`START_STICKY` service recovery** (`TelegramLlamaService.kt`): the token, chat id and model paths are restored from preferences if Android
   restarts the service with a null intent; explicit `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` on Android 14+.
4. **Clean multimodal history:** `[Imagen enviada]` is stored in the Room history instead of raw media tokens.
