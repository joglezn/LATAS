# LATAS (Local AI Telegram Android Server)

Self-hosted, offline multimodal AI server for Android powered by `llama.cpp` (`mtmd` vision) and `whisper.cpp` (voice) via NDK/JNI, controlled privately through your personal Telegram bot.

## What Was Fixed in v6 (Server Startup)
1. **llama.cpp upgraded `b5650` → `v1.0.0`:** the old snapshot could not load Qwen3-VL or Gemma 4 GGUFs ("unknown model architecture"), so the server never started. Vision (`mtmd`) is now actually compiled and linked (it was silently disabled before).
2. **Gemma 4 prompt format:** Gemma 4's `<|turn>` chat format is built natively (the non-jinja template engine does not support it) and its thinking channel is stripped from replies.
3. **LLM loads first:** the Whisper download no longer blocks model loading; voice loads in the background.
4. **Optimized for modern phones:** native code is compiled for `armv8.2-a+dotprod+fp16+i8mm` (Snapdragon 8 Gen 2+, Dimensity 9200+, Tensor G3+, Exynos 2400) and inference runs only on the performance cores. Older CPUs get a clear "CPU no compatible" error instead of a crash.
5. **Visible errors:** load failures stay on screen (no longer overwritten by "Apagado"), are sent to your Telegram chat, and llama.cpp logs go to logcat (tag `LATAS_LLAMA`).

## What Was Fixed in v5 (Final Out-of-the-Box Audit)
1. **Isolated CMake Subprojects (`ExternalProject_Add` + Archive Bundling):**
   - Separated `llama.cpp` (now `v1.0.0`) and `whisper.cpp` (`v1.7.4`) into isolated CMake subprojects (`llama_subproject` and `whisper_subproject`) so their internal `ggml` CMake targets never collide during Android Studio Gradle sync.
   - Top-level `latas_llama` and `latas_whisper` remain native `SHARED` targets recognized directly by Android Gradle Plugin's CMake File API (`codemodel-v2`).
2. **Android Opus/Ogg `MediaFormat` Safety (`AudioDecoder.kt`):**
   - Handles containers where `KEY_SAMPLE_RATE` / `KEY_CHANNEL_COUNT` are emitted dynamically on `INFO_OUTPUT_FORMAT_CHANGED`, preventing `NullPointerException` on Telegram voice notes.
3. **Resilient `START_STICKY` Service Recovery (`TelegramLlamaService.kt`):**
   - Automatically restores `BOT_TOKEN`, `CHAT_ID`, and model paths from `SharedPreferences` if Android restarts the foreground service with a `null` intent, and uses explicit `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` on Android 14+.
4. **Clean Multimodal History (`AgentOrchestrator.kt`):**
   - Stores `[Imagen enviada]` in Room history instead of raw `<__media__>` tokens so follow-up text-only turns remain clean.

## Setup Instructions
1. Open the `LATAS` folder in **Android Studio** and let Gradle sync.
   - The first build compiles `llama.cpp` + `whisper.cpp` and downloads the Whisper voice model (`ggml-base-q5_1.bin`, 57 MB) **once** into `.latas-cache/` (git-ignored). It is packaged inside the APK, so the phone never downloads it. Use another model with `-Platas.whisperModel=ggml-small-q5_1.bin`.
2. Build and install the APK on your `arm64-v8a` phone (**Build > Build Bundle(s) / APK(s) > Build APK(s)**).
3. Open **LATAS**:
   - Pick a model in the **Modelo de IA** dropdown. ✅ = already downloaded, ⬇️ = not yet, 📁 = imported by you.
   - Tap **Descargar**, or just **Iniciar servidor**: missing files (model + `mmproj` for vision) are downloaded with Android's download manager (keeps going if you close the app, progress in the notification shade) and the server starts by itself when done. Downloaded models are never downloaded again.
   - Enter your **Bot Token** (`@BotFather`) and numeric **Chat ID** (`@userinfobot`).
   - Optional: **Importar un .gguf propio** to use any other GGUF (and its `mmproj` for vision).

## Model Catalog (Hugging Face)
These are the dropdown entries; the app picks the `Q4_K_M` file and the `mmproj` from each repo automatically.

| Model | Notes | Link |
|---|---|---|
| Qwen3-VL 8B Instruct | Text + vision | https://huggingface.co/Qwen/Qwen3-VL-8B-Instruct-GGUF |
| Qwen3-VL 4B Instruct | Lighter / faster | https://huggingface.co/Qwen/Qwen3-VL-4B-Instruct-GGUF |
| Qwen3-VL 2B Instruct | Smallest | https://huggingface.co/ggml-org/Qwen3-VL-2B-Instruct-GGUF |
| Gemma 4 12B | Most capable for 12 GB RAM | https://huggingface.co/ggml-org/gemma-4-12B-it-GGUF |
| Gemma 4 E2B | Compact Gemma 4 | https://huggingface.co/ggml-org/gemma-4-E2B-it-GGUF |
| Qwen3-VL 4B · GPU | `Q4_0`, shown while GPU acceleration is on | https://huggingface.co/unsloth/Qwen3-VL-4B-Instruct-GGUF |
| Qwen3-VL 2B · GPU | `Q4_0`, shown while GPU acceleration is on | https://huggingface.co/unsloth/Qwen3-VL-2B-Instruct-GGUF |

GPU acceleration (OpenCL, Adreno) only pays off with `Q4_0` / `Q8_0` / `F16` weights: the Adreno kernels are tuned for `Q4_0`, and on the Adreno 740 (compiler E031.41) K-quants such as `Q4_K_M` were no faster than the CPU. With GPU on, a K-quant model is loaded on the CPU automatically and `/stats` says why. Use `/bench` in Telegram to compare GPU and CPU on a cool phone.

Voice: Whisper `ggml-base-q5_1.bin` is bundled in the APK (https://huggingface.co/ggerganov/whisper.cpp).

Official Qwen page: https://huggingface.co/Qwen

## Image generation on the NPU (planned, not implemented)

Image generation (stable-diffusion.cpp) runs on the CPU. The OpenCL GPU build was tested and was about 1 min 40 s **slower** than the CPU, so it is not used. The Snapdragon NPU (Hexagon, through Qualcomm's QNN runtime) is the fast option, but it is a separate engine with its own models (not GGUF).

### SDK requirements (build machine)
- **Qualcomm AI Runtime SDK (QAIRT, formerly "AI Engine Direct" / QNN SDK)**, free download from Qualcomm. The build needs it for:
  - the QNN C headers (`QnnInterface.h`, `HTP/QnnHtpContext.h`, …);
  - Qualcomm's sample loader source (`examples/QNN/SampleApp`), which handles loading the runtime and context binaries;
  - the runtime libraries packaged in the APK: `libQnnHtp.so`, `libQnnSystem.so`, and for each Hexagon generation `libQnnHtpV<NN>Stub.so`, `libQnnHtpV<NN>.so` and `libQnnHtpV<NN>Skel.so` (V73 = Snapdragon 8 Gen 2; V68 is the oldest supported);
  - its `LICENSE.pdf`, `NOTICE.txt` and `QNN_NOTICE.txt`, which must ship with the app.
- The SDK location is given to CMake through `QNN_SDK_ROOT`. The runtime `.so` files are also published on Maven Central as `com.qualcomm.qti:qnn-runtime`, but the headers and sample code only come with the SDK.
- Models are QNN *context binaries* compiled per Hexagon generation and QNN version, at a fixed resolution (usually 512×512): a phone needs the file built for its chip.

### License findings (checked November 2026, not legal advice)
- **Qualcomm runtime / AI Hub assets** — "AI Model & Software License" (Qualcomm Innovation Center; the license the Maven `qnn-runtime` package points to):
  - allows using it to develop your apps, modifying the parts given as source (e.g. the SampleApp) for your apps, and distributing it **only in object code and only incorporated in your app** (never on its own);
  - forbids reverse engineering and removing copyright notices;
  - is revocable by Qualcomm at any time, without cause;
  - makes you indemnify Qualcomm for claims arising from your use, including publishing the app in an app store;
  - adds US export-control rules and a list of prohibited uses (biometric surveillance, social scoring, …), none of which apply to image generation;
  - has no non-commercial restriction.
  - The QAIRT SDK zip has its own `LICENSE.pdf`, which could not be read yet; read it before shipping.
- **Local Dream** (github.com/xororz/local-dream), an Android app that already runs SD 1.5 / SDXL on the Snapdragon NPU:
  - its code is **CC BY-NC 4.0**: reuse needs attribution and is **non-commercial only**, and the reused parts stay non-commercial inside LATAS;
  - its NPU loader (`QnnModel.hpp`) is built on Qualcomm's SampleApp from the SDK, so that part's terms come from Qualcomm, not from Local Dream;
  - it uses MNN (Apache 2.0) for the CLIP text encoder on the CPU, and tokenizers-cpp (Apache 2.0, needs a Rust toolchain to build).
- **Models:**
  - Local Dream's converted models (`xororz/sd-qnn`, e.g. `AbsoluteReality_qnn2.28_8gen2.zip`) contain `unet.bin` and `vae_decoder.bin` (NPU), and `clip_v2.mnn`, `token_emb.bin`, `pos_emb.bin` and `tokenizer.json` (CPU).
  - Their license could not be checked (Hugging Face was not reachable). They are community SD 1.5 checkpoints, so at least CreativeML OpenRAIL-M use restrictions apply.
  - Qualcomm AI Hub also publishes SD 1.5 / 2.1 compiled for these chips, under the Qualcomm license above plus CreativeML OpenRAIL-M. That is the clearer choice for commercial use.

### Options compared

| | A. Reuse Local Dream's engine | B. Own engine (commercial-friendly) |
|---|---|---|
| License | CC BY-NC 4.0: **non-commercial only**, attribution | Qualcomm license + our own code: commercial OK |
| NPU loading (context binaries, HTP backend) | Copy `QnnModel.hpp` / `QnnRuntime.hpp` (~1300 lines) | Write ~400–600 lines on the same Qualcomm SampleApp |
| SD pipeline (text encoder → UNet loop → decoder) | Copy, then strip the HTTP server, SDXL, DiT and upscalers (~1000 lines kept of ~15 000) | Write ~300–400 lines; the CLIP tokenizer and Euler sampler can come from the stable-diffusion.cpp already in the repo (MIT) |
| Text encoder (CPU) | MNN, as Local Dream does | MNN too (Apache 2.0); the code that calls it is ours |
| Tokenizer | tokenizers-cpp (adds a Rust toolchain to the build) or swap in stable-diffusion.cpp's | stable-diffusion.cpp's CLIP tokenizer, no Rust |
| Model input/output details | Already handled in its code | Read from the context binary at run time (QNN system API); facts like file layout and tensor shapes can be taken from Local Dream's docs |
| Models | Local Dream's zips (license unknown) | Qualcomm AI Hub's SD 1.5/2.1 (clearer license), or Local Dream's zips once their license is checked |
| Work | Integration and stripping: roughly 60–70 % of the work of B | Mostly the same integration, plus ~800–1000 lines of new code |
| Risk | Lower: the pipeline is proven on real phones | Higher at first: more device test rounds (build → log → fix) |

Both options need the same build changes (QAIRT SDK, MNN, packaging the Hexagon libraries, Snapdragon detection with CPU fallback) and the same device testing, which is the largest part of the work. The extra cost of B is mainly writing the pipeline and the context-binary loader ourselves, so the gap between the two is moderate rather than large.

