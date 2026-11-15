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
1. Open the `LATAS` folder in **Android Studio** and let Gradle sync (CMake will automatically download and build `llama.cpp` + `whisper.cpp` on first sync).
2. Build and install the APK on your `arm64-v8a` Android device (**Build > Build Bundle(s) / APK(s) > Build APK(s)**).
3. Open **LATAS** on your phone:
   - Enter your **Bot Token** (`@BotFather`) and numeric **Chat ID** (`@userinfobot`).
   - Use the **Descargar Modelos (Hugging Face)** buttons to download:
     - Base model (`Q4_K_M.gguf`, e.g., `Qwen3-VL-8B-Instruct-Q4_K_M.gguf` or `gemma-4-12B-it-Q4_K_M.gguf`).
     - Vision projector (`mmproj-*.gguf`) for image analysis.
     - Optional Whisper voice model (`ggml-tiny.bin` or `ggml-base.bin`) for Telegram voice notes.
   - Tap **Importar Archivo** to copy them into LATAS private storage, select them in the dropdowns, and tap **Iniciar Servidor IA**.

## Model Links (Hugging Face)
Download the model `.gguf` **and** the `mmproj-*.gguf` from the same repository.

| Model | Notes | Link |
|---|---|---|
| Qwen3-VL 8B Instruct | Text + vision | https://huggingface.co/Qwen/Qwen3-VL-8B-Instruct-GGUF |
| Qwen3-VL 4B Instruct | Lighter / faster | https://huggingface.co/Qwen/Qwen3-VL-4B-Instruct-GGUF |
| Gemma 4 12B | Q4_K_M + mmproj | https://huggingface.co/ggml-org/gemma-4-12B-it-GGUF |
| Gemma 4 12B QAT Q4_0 | Google's quantization-aware Q4_0, fastest on i8mm CPUs | https://huggingface.co/google/gemma-4-12B-it-qat-q4_0-gguf |
| Gemma 4 E4B QAT Q4_0 | Lighter / faster | https://huggingface.co/google/gemma-4-E4B-it-qat-q4_0-gguf |
| Whisper (voice) | `ggml-tiny.bin` / `ggml-base.bin` | https://huggingface.co/ggerganov/whisper.cpp/tree/main |

Official Qwen page: https://huggingface.co/Qwen
