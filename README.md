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

Voice: Whisper `ggml-base-q5_1.bin` is bundled in the APK (https://huggingface.co/ggerganov/whisper.cpp).

Official Qwen page: https://huggingface.co/Qwen
