# LATAS (Local AI Tools, Assistant & Server)


**An AI assistant that runs on your Android phone.** You talk to it from Telegram, from a chat screen inside the app, from another phone, or you use its model from a
computer through an OpenAI-style API. The language model, the voice model and the image models run on the phone (CPU, GPU, and the NPU of recent Snapdragons).
Free software under the AGPL-3.0.

*Resumen en español:* un asistente de IA que funciona en tu móvil Android. Lo manejas desde Telegram, desde un chat dentro de la app, desde otro móvil, o usas su modelo
desde un ordenador con una API estilo OpenAI: conversa con memoria, entiende notas de voz y fotos, busca en internet, dibuja imágenes y hace vídeos, con modelos que
corren en el propio teléfono. **Es una beta**: mucho de lo nuevo aún no se ha probado en un móvil (tabla de abajo).

**Languages:** English by default; Spanish when the phone's language is Spanish (screens, bot replies, help, prompts). Commands and `/videop` script keys work in both.

## What it does

- **Chat** with a local model (Qwen3.5, Qwen3-VL, Gemma 4, imported GGUFs), with memory and automatic summaries; **vision** (photos with a question) and
  **voice notes** and dictation in the in-app chat (TinyASR, on the phone; English, Spanish, Italian and Portuguese; Whisper is an optional download for more languages).
- **Web search** on request or automatically, answering with the sources.
- **Images:** `/image` (the model writes the prompt) and `/img` (your prompt as typed), with several image models, including ones converted for the
  Snapdragon NPU; image to image from a photo; up to 10 variants; refinement passes.
- **Video:** `/video` (a short low-frame-rate clip) and `/videop` (a slide presentation planned by the model or written by you).
- **Connectivity (five exclusive modes):** Telegram, an in-app chat, an **API for computers** (OpenAI style), a **phone host** (another phone is the screen, paired with a QR code) and a **remote client** (this phone is only the screen of another one). See [Connection modes](#connection-modes).
- **Use and export:** the author does not export LATAS and does not authorise uses contrary to Qualcomm's restrictions on its components (high-risk applications, export-control end uses). See the "Author's statement" in [NOTICE](NOTICE). LATAS is independent of Telegram (it uses your own bot through the Bot API).
- **Private by design:** nothing goes to the author, no analytics. In Telegram mode Telegram sees the chat; in the network modes the traffic stays between your own devices, on your private network: see [PRIVACY.md](PRIVACY.md).

Every command is explained by `/help` in the chat and by the **Ayuda** button of the app.

## Status: beta

Reported working on the author's phone (Galaxy Z Fold 5, Snapdragon 8 Gen 2, 12 GB): text chat on the CPU and, with an NPU build, partly on the NPU (about 5 × faster prompt
and 1.3-2 × faster generation than the CPU with Qwen3.5 4B in two runs on this phone; other chips may differ, see "Text model on the NPU"), images with Z-Image, DreamShaper XL and the NPU model DreamShaper 8.

**Not yet run on a phone** (written and compiled, checked on the PC or on Qualcomm's simulator): the **API for computers, phone host and remote client** (the TLS, the API and the pairing are tested on a PC with a fake model, not on phones; the QR scanning with the camera and the source viewer of a host phone have not run on a phone either), token streaming, NPU Cyber, NPU XL (v4) and NPU XL hands (the build with the LoRA), RealVisXL, photo input on the NPU
(an open problem: at strength 0.3 the picture changed completely), `/video` and `/videop`, `--refine`, Qwen3.5 9B, the 10-variant batches. The list to run before a release is in [docs/release-checklist.md](docs/release-checklist.md). **Do not rely on any of
it yet.**

## Requirements

- Android 9 or newer, **arm64**, a recent chip (the native code needs `armv8.2-a` with dot-product and fp16; older CPUs get a clear error).
- RAM decides the models: 8 GB for 2-4B models, **12 GB recommended** for 8B and the larger image models. The NPU options need a Snapdragon 8 Gen 2, 8 Gen 3,
  8 Elite or 8 Elite Gen 5.
  The Snapdragon 8 Gen 5 (SM8845, Hexagon V81) is **experimental**: the NPU text model may work (llama.cpp's Hexagon backend picks its kernels by the DSP's architecture) and
  the two Cyber XL image models have zips and photo-input encoders compiled for it (QNN soc id 97; the other image models do not); none of it was run on a device (`docs/pending.md`).
- Storage: 2-7 GB per text model, 1-4 GB per image model, downloaded from Hugging Face (not included in the app).
- Only for the Telegram mode: a Telegram bot (`@BotFather`) and your numeric chat id (`@userinfobot`). The in-app chat and the network modes need neither.
- Only for the network modes: both devices on the same private network (Wi-Fi, a VPN such as Tailscale, or the phone's hotspot).

## Quick start

1. Install the APK (or build it: [BUILDING.md](BUILDING.md)). Release APKs are signed with the author's private key (built and signed by GitHub Actions from a version tag, see [BUILDING.md](BUILDING.md)); never install a *debug* build
   from a source you do not trust.
2. Open LATAS and pick a **connection mode** (the card at the top):
   - *In-app chat* (default on a new install): pick a model, tap **▶** (missing files are downloaded), tap **Open chat**.
   - *Telegram*: enter the **bot token** and **chat id**, pick a model, tap **▶**, and write to your bot.
   - *API for computers* / *Phone host* / *Remote client*: see [Connection modes](#connection-modes).
3. Try `/help` (or the **Ayuda** button).

## Responsible use

The text and image models can produce any kind of content. The app has **content filters** (keyword rules in English and Spanish and a check of photos by the vision
model; always on in the Google Play edition, on by default and switchable in the GitHub edition), but they are not a guarantee: they stop the clear cases and can also stop innocent
requests. The protection against sexual content involving minors is **always on, cannot be turned off, and applies to every route**, the API included. The licences of the image models
(CreativeML Open RAIL-M and Open RAIL++-M) forbid, among other things, harming or exploiting minors, harassment, defamation, deceptive content and
passing off generated media as real, and they pass these restrictions on to whoever uses the model. Do not use LATAS to make or spread such content, and do
not draw or edit photos of real people without their consent. You are responsible for what you generate and for following the terms of Telegram (if you use it) and of any program that you connect to the API.

## Documentation

[BUILDING.md](BUILDING.md) · [PRIVACY.md](PRIVACY.md) · [SECURITY.md](SECURITY.md) · [CHANGELOG.md](CHANGELOG.md) ·
[docs/security-network.md](docs/security-network.md) (security model of the network modes) · [docs/plan-connectivity.md](docs/plan-connectivity.md) (design and decisions) ·
[docs/modelos.md](docs/modelos.md) (models, licences and what we recommend) · [docs/npu-finetune.md](docs/npu-finetune.md),
[docs/npu-sdxl.md](docs/npu-sdxl.md), [docs/npu-cyberrealistic.md](docs/npu-cyberrealistic.md) (how the NPU models were made) ·
[COMMERCIAL.md](COMMERCIAL.md) · [CONTRIBUTING.md](CONTRIBUTING.md) · [NOTICE](NOTICE)

---

## Connection modes

One mode at a time (the card at the top of the app; changing it stops the server). Same bot logic in all of them: commands, memory, web, images, video, filters.

| Mode | What it is | Needs |
|---|---|---|
| **Telegram** | you write to your own bot | bot token + chat id; Telegram sees the chat |
| **In-app chat** | a chat screen inside LATAS | nothing; no network |
| **API for computers** | computers and tools use the model of this phone through an OpenAI-style API (and an experimental Anthropic-style one) | both devices on the same private network |
| **Phone host** | another phone with LATAS is the chat screen and uses the model of this phone; paired by QR code | both phones on the same private network |
| **Remote client** | this phone is only the chat screen of another phone that runs the model (no model is loaded here) | a paired host phone |

### API for computers
Start the mode with ▶, then **Network settings** shows the address, the **key** and the **certificate**.

- OpenAI style: `GET /v1/models`, `POST /v1/chat/completions` (with and without `stream`).
- Anthropic style, **experimental**: `POST /v1/messages` (with streaming) and `POST /v1/messages/count_tokens`.

```sh
# save the certificate shown in the app as latas.pem; KEY is the key shown in the app
curl --cacert latas.pem https://192.168.1.5:8443/v1/chat/completions \
  -H "Authorization: Bearer KEY" -H "Content-Type: application/json" \
  -d '{"messages":[{"role":"user","content":"Hello"}],"stream":true}'

# OpenAI-style programs (Open WebUI, Continue, Aider…)
OPENAI_BASE_URL=https://192.168.1.5:8443/v1   OPENAI_API_KEY=KEY
# Claude Code (experimental)
ANTHROPIC_BASE_URL=https://192.168.1.5:8443  ANTHROPIC_API_KEY=KEY  NODE_EXTRA_CA_CERTS=latas.pem
```

**Honest limits.** One request at a time (others wait, then get 503). The phone model has a small context (2 000-8 000 tokens) and reads the prompt at roughly 100 tokens per second:
a prompt that does not fit is refused with a clear error, and very large ones such as Claude Code's (my estimate: 10 000-20 000 tokens) will usually fail or take minutes; the API works best with light
clients on small tasks. No images over the API, no embeddings, no guarantee that a small model follows tool definitions. If the phone's IP changes, copy the certificate again (the IP is in it).

### Phone host / Remote client: phone to phone
On the host phone: mode *Phone host*, ▶, **Network settings → Pair a phone**: it shows a **QR code**. On the other phone: mode *Remote client*, **Network settings → Scan the QR code** (the camera is only used for this; without one, paste the code as text), ▶, **Open chat**.
The code works once and for 5 minutes, and the host phone asks its owner to **accept** the pairing (name and key fingerprint) before the other phone gets in. **Only one phone can be paired at a time**: to pair another, revoke the current one first (also needed after reinstalling LATAS on the remote phone).

### Security in short
Details and limits: [docs/security-network.md](docs/security-network.md).
- **Phone to phone:** TLS 1.3 with mutual authentication, no certificate authority. Each phone has a key made in the Android Keystore (secure hardware when the phone has it, and the screen says which); the remote phone pins the host key from the pairing code and the host lets in only the paired key. Nothing is sent in clear text and nothing goes through any relay.
- **API:** a 256-bit key (stored encrypted, constant-time check, wrong attempts are slowed and then blocked), HTTPS by default (plain HTTP only if you turn it on, with a warning), listens only on a private Wi-Fi/VPN address and never on mobile data, refuses requests from browsers (`Origin`, wrong `Host`, no CORS), size and time limits, no key or message text in the logs.
- **Content filters apply on every route;** the protection of minors cannot be skipped through the API.
- The **Security** card in Network settings shows what protects each connection and the key fingerprints to compare. Not independently audited.
- **Router note:** use the main Wi-Fi network, not a guest network (those often stop devices from seeing each other); connecting a computer does not affect the computer's own Wi-Fi or internet.

### Tests and status
The network code that does not depend on Android (HTTP layer, strict JSON, certificates, TLS server, API with a fake model, pairing and the phone-to-phone link) is tested on a PC:
`tools/test_net_core.sh` (needs only a JDK and the Kotlin compiler that comes with Gradle). **Not yet run on phones** (Keystore signing of the TLS handshake, the service, the screens, speed): see the checklist in [docs/release-checklist.md](docs/release-checklist.md).
The code is in both editions; the Google Play version will get it in an update after the closed test is approved (privacy policy, data-safety form and foreground-service declaration first).

---

# Technical notes

## Fotos como punto de partida

Una **foto enviada al bot con un pie** que empiece por un comando se usa como entrada:

- **`/img <prompt> [--strength 0.1-1]`** o **`/image <descripción>`** con la foto: imagen a imagen. `ImageGenerator.prepareInit` la gira según su EXIF, la recorta a cuadrado y la escala al tamaño del modelo; el motor (`sd_engine.cpp`) se la pasa a stable-diffusion.cpp como `init_image` con `strength` (por defecto 0.6: 0.1 apenas cambia, 1 casi la ignora). Funciona con los modelos de CPU/GPU (DreamShaper XL, Z-Image) y con los **modelos NPU** (SD 1.5, SD 2.1, DreamShaper 8): en el NPU la foto pasa por un **codificador del VAE aparte** (`vae-encoder-{soc}.bin`, ≈ 42 MB, uno por chip y común a los tres modelos porque sus codificadores son casi idénticos), que se descarga la primera vez que se envía una foto con un modelo NPU (`ImageModelManager.ensureNpuEncoder`, URL `NPU_ENCODER_URL` en `jaygensi/sd-vae-encoder-npu`) y solo se carga en el NPU para esa imagen. El motor (`npu_engine.cpp`) codifica la foto, le añade ruido hasta el sigma que corresponde a `strength` y ejecuta solo el final del calendario (strength 0.6 de 30 pasos = 18 pasos). Cómo se hizo y cómo regenerarlo: `tools/npu_finetune/export_vae_encoder.py`.
- **`/video <qué pasa>`** con la foto: la foto es el primer fotograma de un clip que se anima (ver «Vídeo corto»).
- **`/videop [tema] [--base]`** con la foto (presentación): el modelo con visión la describe y el vídeo trata de ella (o del tema dado, con la foto como portada); la portada es la foto misma, sin dibujar. Con `--base` la foto es también el punto de partida (fuerza 0.75) de las demás imágenes (los modelos NPU necesitan el codificador). Sin tema hace falta un modelo con visión cargado.
- Una foto sin comando en el pie sigue siendo analizada por el modelo de visión, como antes.

**Límites:** no es edición exacta de objetos («quítale el sombrero»): ninguno de los modelos que usamos es un modelo de edición; es una variación guiada por el prompt. Las fotos enviadas como archivo (sin comprimir) no se leen todavía, solo las que Telegram manda como foto. Sin probar en un móvil. El codificador del NPU está publicado en <https://huggingface.co/jaygensi/sd-vae-encoder-npu> (CreativeML Open RAIL-M, con ficha y licencia); la app lo descarga de ahí.

**Ayuda en la app:** el botón «Ayuda: qué hace el bot y sus comandos» de la pantalla principal muestra el mismo texto que `/help` (`CommandProcessor.HELP_HTML`, con `<code>` y saltos de línea adaptados a `Html.fromHtml`; los bloques plegables de Telegram salen desplegados), precedido de un resumen de lo que se puede enviar al bot.

## Vídeo corto (`/video`)

`/video <idea> [--sec 2-10] [--fps 1-4] [--strength 0.2-0.9]` crea un vídeo mudo con **pocos fotogramas por segundo** (1-4 imágenes dibujadas por segundo, por defecto 4 s a 2 fps = 8 imágenes). El modelo de texto planifica una secuencia de la misma escena con cambios pequeños (`VideoPlanner.clipSystemPrompt` / `parseClip`: líneas `ESTILO:` y `n: etiquetas`); el modelo de imágenes dibuja la primera y cada siguiente **a partir de la anterior** (imagen a imagen con `--strength`, misma semilla; en los modelos NPU con el codificador del VAE) y `VideoEncoder.encodeClip` las une con fundidos para reproducirlas a 10 fps. Es una animación tipo stop-motion, no un modelo de vídeo. Con una foto y `/video` en el pie, la foto es el primer fotograma. Reglas de las imágenes planificadas: sin caras ni manos de cerca. Con modelos de CPU tarda varios minutos por imagen; con NPU, unos minutos en total. Sin probar en un móvil.

`--n` de `/img` admite ahora hasta 10 variantes.

**Negativos por defecto.** Solo cubren malas anatomías (manos, dedos, extremidades, caras mal hechas, calidad) y objetos que no pediste (`ImageGenerator.NPU_NEGATIVE_PROMPT`, `RealismGuard.NEGATIVE_ALWAYS`, `NEGATIVE_REALISTIC` en peticiones normales). **No se añade nada de estilo**: ni anti-anime ni etiqueta `photo`; anime, cartoon, dibujo o foto salen según lo que escribas. (Se probó un negativo anti-anime para fotos y personas y se quitó: ese estilo lo decide el usuario.) `/img` sin texto, o elegido desde el menú de Telegram (que solo envía `/img`), contesta con una plantilla para copiar con un negativo de ese tipo (`RealismGuard.SUGGESTED_NEGATIVE`).

**RealVisXL V5.0 Lightning** ("RealVis (personas)", `off-grid-ai/realvisxl-v5.0-lightning-GGUF` Q8_0, ≈ 4,2 GB, openrail++): SDXL fotorrealista, el que mejor dibuja personas y caras entre los modelos de CPU/GPU (DreamShaper y los NPU tiran a ilustración/anime). Ajustes: 5 pasos, CFG 1-2 (1,5 por defecto para que cuente el negativo; `--cfg 1` va al doble de rápido), 768 px; `dpm++2m_sde` con calendario `sgm_uniform` (con Karras a 5 pasos salían flecos de color y caras sobreafiladas; `docs/modelos.md` §6). Versión NPU: no hay todavía, pero ya existe el camino de SDXL en el NPU («NPU XL», `docs/npu-sdxl.md`) y RealVisXL se podría convertir con él; falta comprobar en el móvil que NPU XL carga (`docs/npu-cyberrealistic.md`, «RealVisXL as the alternative»). Sin probar en el móvil.

**Z-Image siempre da lo mismo.** Z-Image Turbo es un modelo destilado y varía muy poco con la semilla: la misma petición da casi siempre la misma montaña, el mismo castillo o la misma cara. Lo único que lo hace variar es el prompt, así que con `/image` y Z-Image el modelo de texto escribe el prompt con total libertad de composición, hora del día, clima, paleta y detalles del sujeto (temperatura 0,95 en vez de 0,4, `buildImagePrompt(creative = true)`), y `PromptVariety.pick` añade dos elecciones al azar (ángulo, luz, clima o paleta) de los grupos que la petición no fija ya. `/img ... --vary` hace lo mismo con un prompt escrito por ti, y `--novary` lo quita en Z-Image. Sin medir en el móvil cuánto diversifica.

`--refine N` (o `--refine xN`, 1-20): N pasadas de refinado en los modelos NPU (`--refine` solo = 1). Cada pasada vuelve a ensuciar el latente y lo limpia en 10 pasos, desde un nivel de ruido algo menor cada vez (sigma 1,2 la primera, hasta 0,6 la última), y suma otro ≈ 25 % de tiempo; con x20 la imagen tarda unas 6 veces más y puede quedar blanda. Sin medir en el móvil qué número de pasadas conviene.

## Presentaciones en vídeo (`/videop`)

`/videop <tema> [--slides 2-12] [--sec 4-15]` crea un MP4 sin audio: el modelo de texto planifica la presentación
(título, estilo visual común y, por diapositiva, título, texto e imagen; formato de líneas tolerante, `video/VideoPlan.kt`),
el modelo de imágenes elegido dibuja cada diapositiva (con los prompts limpiados por `PromptCleaner` en los modelos NPU y el
estilo común añadido), `SlideRenderer` compone cada fotograma 1280x720 (portada a pantalla completa, imagen + texto en las demás)
y `VideoEncoder` lo codifica en H.264 con MediaCodec a 10 fps: cada diapositiva se mantiene unos segundos con un fundido de
medio segundo. Sin `--slides` el modelo de texto decide cuántas diapositivas (4-10); sin `--sec` cada una dura 2 s + 1 s por cada 3 palabras de su texto (5-15 s). Con contenido ya preparado (`/videop` seguido de `TITULO_GENERAL / ESTILO_VISUAL / DIAPOSITIVA n / TITULO / TEXTO / IMAGEN`) se usa tal cual, sin plan del modelo de texto; si falta `IMAGEN`, el modelo de texto la escribe. Las imágenes planificadas no llevan caras ni manos (los modelos rápidos las dibujan mal; los primeros planos de objetos, paisajes o animales sí valen): el modelo de texto lo recibe como regla, `VideoPlanner.avoidCloseups` quita las etiquetas de cara o mano que se cuelen y el negativo lleva `portrait, face, hands, fingers`; lo que escribas tú en un guion preparado se usa tal cual, solo con ese negativo. Un solo paso del modelo de texto; con NPU y RAM libre el LLM no se descarga.

## Licence

LATAS is free software under the **GNU Affero General Public License v3.0** (`LICENSE`), with the attribution terms of
`NOTICE`: keep **"LATAS by Jorge González Núñez (joglezn) - https://github.com/joglezn/LATAS"** wherever the notices of the app, bot or source are shown.

**What the AGPL means for a company**
- It may use, run and modify LATAS **for free**, internally or commercially, if it complies with the AGPL.
- If it **modifies** LATAS and distributes it, or lets users reach its modified version over a network (a Telegram bot or
  any service counts), it must offer **the complete source of its version under the AGPL**, with its changes, and keep the notices.
- Using LATAS **unmodified** as a tool (running it for itself) carries no obligation to publish anything of its own.
- If it wants to **keep its code closed** (a proprietary product or service built on LATAS), the AGPL does not allow it:
  it **must contact the author first** for a commercial licence. See `COMMERCIAL.md`.

**Qualcomm notices:** builds that include the QNN runtime ship Qualcomm's licence and notices (`assets/licenses/qnn/`, shown in the app under "Licencias y avisos"); Qualcomm, Snapdragon and Hexagon are trademarks of Qualcomm Incorporated, used with permission; the runtime is not covered by the AGPL (full text in `NOTICE`).

Every source file of LATAS carries an `SPDX-License-Identifier: AGPL-3.0-only` header (the version 3 only, not "or later"); the vendored third-party code keeps its own.

Third-party code and models keep their own licences (`NOTICE`, `docs/modelos.md`). Contributing: `CONTRIBUTING.md`.

**The NPU model builds LATAS publishes on Hugging Face** (`jaygensi/dreamshaper-8-npu`, `jaygensi/dreamshaper-xl-v2-turbo-npu`) are derivatives of other people's models and keep **their** licences (CreativeML OpenRAIL-M / OpenRAIL++-M, with use restrictions that pass on to whoever receives the files), **not the AGPL**: the AGPL does not allow adding restrictions to a work it covers, so the two cannot govern the same files. The AGPL and `NOTICE` cover LATAS's software: the app, the engine and the conversion scripts in `tools/npu_finetune/`. The XL repository carries the AGPL text, the relevant part of `NOTICE` and an explanation of which licence applies to what; `COMMERCIAL.md` is about the software only and does not change the model licences. The licence texts are kept in `tools/npu_finetune/licences/`.

## Setup Instructions
1. Open the `LATAS` folder in **Android Studio** and let Gradle sync.
   - The first build compiles `llama.cpp`, `whisper.cpp` and the TinyASR voice engine (Rust: it needs `cargo`/rustup, the build adds the Android target itself), and downloads the TinyASR models (36 MB, checked against fixed SHA-256 values) **once** into `.latas-cache/` (git-ignored). They are packaged inside the APK, so the phone never downloads them. The optional Whisper model (57 MB) is not in the APK: the app downloads it only if the user turns on "Use Whisper instead of TinyASR".
2. Build and install the APK on your `arm64-v8a` phone (**Build > Build Bundle(s) / APK(s) > Build APK(s)**).
3. Open **LATAS**:
   - Pick a model in the **Modelo de IA** dropdown. ✅ = already downloaded, ⬇️ = not yet, 📁 = imported by you.
   - Tap **Descargar**, or just **Iniciar servidor**: missing files (model + `mmproj` for vision) are downloaded with Android's download manager (keeps going if you close the app, progress in the notification shade) and the server starts by itself when done. Downloaded models are never downloaded again.
   - Enter your **Bot Token** (`@BotFather`) and numeric **Chat ID** (`@userinfobot`).
   - Optional: **Importar un .gguf propio** to use any other GGUF (and its `mmproj` for vision).

## Big models on the CPU: RAM matters

A model that does not stay in RAM is paged in from storage on every token, which is 10-40x slower. On a phone with 12 GB, Android leaves roughly 5-7 GB to a foreground app, and a Qwen3-VL 8B Q4_K_M needs about 7 GB on the CPU (4.5 GB of repacked weights, 0.6 GB KV cache at context 4096, 0.9 GB compute buffer at micro-batch 1024, ~0.8 GB vision projector, Whisper and the app). A device log showed the signature: reading a 31-token prompt took 14 s and each generated token ~10 s, i.e. one pass over the weights at ~0.3-0.45 GB/s.

In CPU mode the app now reads the phone's free RAM (`MemAvailable`) when it loads a model, keeps about 2 GB of it free for Android (the system kills an app with `LOW_MEMORY` long before MemAvailable reaches zero: the 8B vision model was killed twice on a 12 GB phone when it was allowed 90%), and tightens what it can: first context 2048 and micro-batch 512 (images limited to 512 tokens), then it skips the vision projector, then context 1024 and micro-batch 256, and if the model still does not fit it says so ("RAM insuficiente, puede ir muy lento: usa un modelo más pequeño"). The decision is in `/stats`, and the log has `Memory before/after loading` and `CPU memory estimate` lines plus the free RAM every 32 generated tokens. The Qwen3-VL 4B (≈ 2.3 GB) is the realistic CPU model on a 12 GB phone.

## Seeing the speed of each answer

The "Mostrar velocidad en cada respuesta" switch (on by default, in the memory card) appends to every Telegram answer a line such as `⏱ 38 tokens · 4.2 tok/s · prompt 69 tokens en 21.6 s · CPU`, so a slow or unstable model can be told apart without reading logs. The log also records, while generating, the free RAM, which CPUs the process may use and their frequencies (`CPU state …`).

## Updating the app without losing the models

The downloaded models live in the app's own storage, which Android deletes when the app is uninstalled. Two things keep them:
- **Same signature:** debug builds are signed with the shared key in `app/debug.keystore` (the standard Android debug key, public by design), so a new APK installs *over* the old one without uninstalling. Builds made before this change were signed with each machine's own key; the first install of a build signed with the shared key still needs one uninstall.
- **Keep data on uninstall:** the app sets `hasFragileUserData`, so on Android 10+ the uninstall dialog asks whether to keep the app's data. Answer yes to keep the models. (`adb uninstall -k com.localai.latas` also keeps them.)

Release builds must use their own private signing key, never this one.

## Model Catalog (Hugging Face)
These are the dropdown entries; the app picks the quantization listed for each (`Q4_K_M` by default) and the `mmproj` from each repo automatically, skipping multi-token-prediction files (`mtp-*.gguf`).

| Model | Notes | Link |
|---|---|---|
| Qwen3-VL 8B Instruct | Text + vision | https://huggingface.co/Qwen/Qwen3-VL-8B-Instruct-GGUF |
| Qwen3-VL 4B Instruct | Lighter / faster | https://huggingface.co/Qwen/Qwen3-VL-4B-Instruct-GGUF |
| Qwen3-VL 2B Instruct | Smallest | https://huggingface.co/ggml-org/Qwen3-VL-2B-Instruct-GGUF |
| Gemma 4 12B | Most capable for 12 GB RAM; Google's QAT `Q4_0` (≈ 7.2 GB) | https://huggingface.co/google/gemma-4-12B-it-qat-q4_0-gguf |
| Gemma 4 E2B | Compact Gemma 4; Google's QAT `Q4_0` (≈ 4.3 GB) | https://huggingface.co/google/gemma-4-E2B-it-qat-q4_0-gguf |
| Qwen3.5 4B | Successor of Qwen3-VL 4B (2026), also good at code; text + vision, `Q4_0` from the MTP build (≈ 3.3 GB), fits in RAM with vision. Thinking is switched off (empty `<think>` block, as its template does with `enable_thinking = false`) | https://huggingface.co/unsloth/Qwen3.5-4B-MTP-GGUF |
| Qwen3.5 9B | The 4B's bigger sibling (Qwen's figures: MMLU-Pro 82.5 vs 79.1, GPQA 81.7 vs 76.2, LiveCodeBench 65.6 vs 55.8); text + vision, `Q4_0` (≈ 5.4 GB + 0.9 GB projector), about half the speed of the 4B | https://huggingface.co/unsloth/Qwen3.5-9B-GGUF |
| Gemma 4 E4B | Mid-size Gemma 4, good Spanish; Google's QAT `Q4_0` + vision (≈ 6.1 GB) | https://huggingface.co/google/gemma-4-E4B-it-qat-q4_0-gguf |
| Qwen3-VL 4B · GPU | `Q4_0`, shown while GPU acceleration is on | https://huggingface.co/unsloth/Qwen3-VL-4B-Instruct-GGUF |
| Qwen3-VL 2B · GPU | `Q4_0`, shown while GPU acceleration is on | https://huggingface.co/unsloth/Qwen3-VL-2B-Instruct-GGUF |

Gemma 4 entries use Google's QAT builds (quantization-aware training: the model was trained for 4-bit `Q4_0`, which keeps more quality than a plain 4-bit conversion).

**Speed on the CPU**
- **Prompt cache:** the KV cache is kept between messages and only the part of the prompt that differs from the previous one is read (system prompt, memory and history usually match). The log shows `prompt = N tokens (M reused from the cache, K to read)`. Checked on the PC with Qwen3.5 4B: the second turn read 19 of 69 tokens (0.4 s instead of 1.7 s) and gave exactly the same reply as a cold run. Hybrid models (Qwen3.5) keep a recurrent state that cannot be cut in the middle, so for them the cache only helps when the new prompt continues the previous one exactly (it falls back to a full read otherwise; also checked). For those models past replies get the same empty `<think>` block as the new one, so the history matches the cache.
- **KV cache in 8 bits** (`q8_0` K and V, with flash attention): half the RAM of f16 for the attention cache; if a model cannot use it the context is created again in f16.
- **Multi-token prediction (MTP) was tried and left out:** on the PC, Qwen3.5 4B with its MTP head ran at 6.9-7.6 tok/s against 9.0 without it (the hybrid model has to save and restore its state on every rejected draft), and Gemma 4 E2B with its MTP draft at 21.8-23.0 against 22.0. No gain worth the extra code on a CPU.

GPU acceleration (OpenCL, Adreno) only pays off with `Q4_0` / `Q8_0` / `F16` weights: the Adreno kernels are tuned for `Q4_0`, and on the Adreno 740 (compiler E031.41) K-quants such as `Q4_K_M` were no faster than the CPU. With GPU on, a K-quant model is loaded on the CPU automatically and `/stats` says why. Use `/bench` in Telegram to compare GPU and CPU on a cool phone.

Voice: TinyASR (https://github.com/dkaraush/tinyasr, Apache-2.0; English/Spanish/Italian/Portuguese pack) is bundled in the APK. Optional: Whisper `ggml-base-q5_1.bin` (https://huggingface.co/ggerganov/whisper.cpp), downloaded on request. On a PC test (FLEURS, 100 clips per language) TinyASR made 5.1% word errors in Spanish and 9.8% in English, against 12.1% and 10.9% for Whisper base q5_1, about 11x faster and with a third of the memory (97 MB against 243 MB peak); on the author's tablet it was about 20x faster.

Official Qwen page: https://huggingface.co/Qwen

## Web search

`/web <consulta>` (or "busca en internet …", "búscame en la web …") searches the web and the local model answers citing the sources:
- The query goes to DuckDuckGo's HTML results page (no API key); the first three results are opened and their paragraphs read (≈ 900 characters each, the model's context is small). If DuckDuckGo returns nothing, Wikipedia's search API (Spanish, then English) is used.
- **Compression before the model reads them** (`TextCompressor`): each page is read up to ≈ 3 600 characters, split into sentences, and only the sentences that share the most words with the question are kept (≈ 600 characters per source, in their original order). Words are weighted by how rare they are on the page (in an article about Madrid every sentence says "Madrid", few say "habitantes"); numeric questions (prices, population, results) favour sentences with figures; a sentence already given by another source is dropped. Words are never removed from inside a sentence: with small models that changes the meaning more than it saves. With no matching sentence the beginning of the page is kept. Checked on the Spanish Wikipedia article on Madrid: for "¿Cuántos habitantes tiene Madrid?" it kept the sentence with the population figures instead of the generic opening.
- The pages are given to the model for that turn only, with today's date; the answer ends with the list of sources. The memory keeps the question and the answer, not the pages.
- Only the query and the pages opened leave the phone.
- **Automatic search** ("Buscar en internet cuando haga falta", on by default): a normal message also searches when it needs current information. First keywords decide: news, prices, results, weather, elections, the latest version… or a recent year mean yes; greetings, orders and short messages mean no. For other questions, and messages with time words such as "hoy" or "ayer", the text model answers SI or NO in a short extra pass (with Qwen3.5 4B on the PC it got 7 of 7 test questions right: e.g. yes for "the current president of Argentina", "the next iPhone" and "inhabitants of Madrid", no for "capital of Australia", "photosynthesis" and a recipe) (the question goes inside the normal chat prompt, so the prompt cache keeps most of the work; on hybrid models such as Qwen3.5 the answer then has to read the prompt again). With no results it answers normally.
- Checked against the live sites: DuckDuckGo's results page parses (10 results with titles, real URLs and snippets for a Spanish query), paragraph extraction works on a Wikipedia article, and the Wikipedia API answers with the app's own user agent (it returns 429 to browser-like ones). Reference marks such as `[1]` are removed from page text so they do not mix with the source numbers.

## Converting a fine-tune for the NPU (in progress)

`docs/npu-finetune.md` and `tools/npu_finetune/` convert a fine-tuned SD 1.5 (DreamShaper 8) to QNN context binaries for the NPU: scripts to set up the QAIRT tools, export the UNet and the fine-tune's own text encoder, record calibration data, convert, quantize and compile, and compare the result with fp32 on the x86 HTP simulator. The full-size DreamShaper 8 UNet, text encoder and VAE decoder were built for the Snapdragon 8 Gen 2, 8 Gen 3, 8 Elite and 8 Elite Gen 5 (one ~920 MB zip per chip with the CreativeML OpenRAIL-M licence, the CLIP MIT notice and a model card). The second version of the UNet quantizes the linear layers per row, rounds the weights with GPTQ and keeps the 12 most sensitive layers at 16 bits: on the HTP simulator, with prompts not used for calibration, its error against fp32 is 0.9-2.7 %, 2.3-2.5 times lower than the first version and lower than Qualcomm's own SD 1.5 binary against base SD 1.5. Hosted at https://huggingface.co/jaygensi/dreamshaper-8-npu. In the app as "NPU DS", which downloads only the build for the phone's processor. Not yet run on a phone.

The same was done for **SDXL** (DreamShaper XL v2 Turbo at 768 px): the UNet is cut into three graphs, there are two text encoders and a VAE, and the engine has its own path for it (`docs/npu-sdxl.md`, `tools/npu_finetune/*sdxl*`). Built for the same four chips (one ~3.7 GB zip each, hosted at https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu), in the app as "NPU XL". On the HTP simulator its UNet differs from fp32 by 0.1-1.1 % per call and a complete picture is the same image as the fp32 one with small differences; not yet run on a phone.

## Cores Android lets the app use

Android changes the cores a process may use with its state. A log from the phone showed the server limited to CPUs 0-2 (the slow cores) while the screen was off: with the thread pool pinned to the performance cores 3-7, five threads ran on three slow cores and the reply went at 0.09 tok/s. Now:
- The thread pool is rebuilt before every reply for the cores allowed at that moment: pinned to the allowed performance cores, or unpinned on the allowed cores when no performance core is left. The log shows `CPU threads pinned to the N performance cores (…; allowed …)` or `CPU restricted by Android …`.
- The image engine does the same: its threads are limited to the allowed performance cores (never more threads than allowed cores), and the final image message warns when only slow cores were allowed.
- When restricted, the speed line ends with a warning that tells the user to turn power saving off and set LATAS's battery use to "Sin restricciones".
- Starting the server asks once to leave LATAS out of battery optimisation (and warns when power saving is on).

## Downloads and text speed

A large download (an image model) takes a performance core for TLS decryption and disk writes. The text model's threads are pinned to the performance cores and wait for each other, so one shared core slows every token. While one of the app's downloads is running, each new message runs the text model with one thread less (one performance core left free); the log shows `CPU busy (a download is running) … N threads` and `CPU free again` afterwards. Writing several GB also fills the page cache, which can push the model's memory to swap; the speed line's RAM and swap figures show it.

## App screen

From top to bottom:
- **Connection mode** card (Telegram, In-app chat, API for computers, Phone host, Remote client; tapping the mode name opens the selector; for Telegram "Datos de conexión" shows the bot token and chat ID, opened by itself while they are missing; for the network modes a **Network settings** button opens the key, certificate, pairing and security screen) with the server status, and a round **▶ / ■** button next to it to start or stop the server.
- **Text model** card: model list, download / delete, and the vision projector for imported models.
- Four check boxes: **GPU (texto)**, **Visión**, **NPU** (Snapdragons with an NPU only) and **Imágenes**.
- **Image model** card, shown while "Imágenes" is on: chips that wrap over several lines (DreamShaper XL, Z-Image, NPU DS, NPU Cyber, NPU XL; NPU 1.5 and 2.1 were removed later); turning "Imágenes" off stops drawing and turning it on brings back the last model. Inside it, **Dibujar en la GPU** draws the CPU image models (DreamShaper XL, Z-Image) on the GPU; it is separate from the text model's GPU box, so it does not change the text model list. `/img … --gpu` or `--cpu` overrides it for one request.
- **Empezar sin memoria en cada inicio** check box.
- **Ayuda** button: what the bot does and every command (the same text as `/help` in Telegram).
- **Avanzado** (collapsed): memory status, speed line, wiping the memory, voice notes, GPU/NPU notes, importing a `.gguf`, model files and the log.

## Image generation on the NPU (experimental)

Image generation (stable-diffusion.cpp) runs on the CPU by default. The OpenCL GPU build was tested and was about 1 min 40 s **slower** than the CPU, so it is not used. On the CPU (DreamShaper XL) the drawing threads are limited to the performance cores, the UNet uses flash attention (`diffusion_flash_attn`), the weights are memory-mapped (`enable_mmap`, the model is loaded per picture), and the result goes through the same Real-ESRGAN upscaler on the NPU as the NPU models (1024 px, `--x4` / `--noup`) when the build has the QNN runtime. The Turbo models now sample with the `sgm_uniform` schedule ("trailing" timesteps: 999, 499 for 2 steps), as diffusers runs SDXL-Turbo: the default `discrete` schedule spaced them 999 → 0, so the second of 2 steps ran at t = 0 and was nearly a wasted UNet pass. `/img … --steps N` overrides the steps (DreamShaper XL and RealVisXL 2-10, other Turbo 1-6, NPU 8-50). The CPU model **DreamShaper XL v2 Turbo** ("DS" in the app; `off-grid-ai/dreamshaper-xl-v2-turbo-GGUF`, Q8_0, ≈ 4.2 GB, openrail++ so commercial use is allowed), is a fine-tune with much better anatomy and faces. It was trained at 1024 px, so it is drawn at 768 px: 6 steps, guidance 2 (so the negative prompt against extra limbs counts), DPM++ 2M SDE with the `sgm_uniform` schedule (Karras at 4-5 steps gave neon halos and a filtered look; measured grid in `docs/modelos.md` §6). `--cfg 1 --steps 4` is the faster mode. `--size` (512-1024) and `--cfg` (1-4; 1.5-2 makes the negative prompt count, at twice the time) tune it. **Z-Image Turbo** ("Z", experimental; Tongyi-MAI, Apache-2.0) is a 6B diffusion transformer with the best anatomy of the options. It comes in three parts, downloaded together (≈ 6.2 GB): the transformer `leejet/Z-Image-Turbo-GGUF` Q4_0, its text encoder `unsloth/Qwen3-4B-GGUF` Q4_0 and the Flux VAE (`Comfy-Org/z_image_turbo`). To keep RAM down the chat model is unloaded while drawing (as for every image model), stable-diffusion.cpp loads each part lazily when it is first used (text encoder, then transformer, then VAE) and the files are memory-mapped, so pages of a part that is done can be dropped by the kernel. 8 steps (`--steps` 2-12), no guidance, Euler on its flow schedule, 512 px by default (`--size` up to 1024). Much slower than DreamShaper XL on the CPU. To speed it up: 4 steps by default instead of 8 (`--steps 8` for the full quality), the tiny decoder is checked before every picture and downloaded on the spot (≈ 10 MB) if it is missing: a phone log showed the full Flux VAE decoding in tiles on the CPU at 196 s per tile, 9 tiles, ≈ 30 minutes (a model download that was still pending or had failed silently left the tiny decoder out), and with the tiny decoder the full VAE is not even loaded; its text encoder in Q3_K_M (2.08 GB instead of 2.38 GB: it encodes the prompt once, so the smaller file mostly saves loading time and RAM; its per-token states stay close to Q5_K_M's, cosine 0.980 vs 0.989 for Q4_0 on the PC; a Q4_0 copy already on the phone is still used), the model kept loaded between the pictures of one request (`--n 3` loads the ~6 GB once instead of three times), the TAEF1 tiny decoder (MIT, for Flux-family latents) instead of the full Flux VAE, and stable-diffusion.cpp's step cache for diffusion transformers (`cache_dit`: DBCache + TaylorSeer, warm-up lowered to 2 steps; `--nocache` turns it off). `--gpu` runs the diffusion model on the Adreno GPU, and Z-Image does so by default (`--cpu` for the CPU): measured on the phone, a CPU step took 492 s and a GPU step 68 s. The GPU loads more slowly (the weights are copied to the GPU and its kernels compiled), so the OpenCL kernel cache is now switched on with a folder inside the app (the backend's default, the system temp directory, is not writable for an app, which kept it off); the first picture compiles the kernels, the next ones reuse them. (OpenCL; Z-Image's transformer is mostly Q4_0 matrix products, which the Adreno kernels are tuned for, unlike the SD UNets that were slower there); the text encoder and the VAE stay on the CPU, and if the GPU context cannot be created it draws on the CPU. The image library is now built with the OpenCL backend (same stub setup and CMake kernel embedding as the llama.cpp copy), but every model stays on the CPU unless `--gpu` is given. Not measured on a phone. While a picture is made the Telegram status message follows it (updated every 30 s): the text model writing the prompt (`/image`), freeing the text model's RAM, loading the image model, each step (i/N, seconds per step, time left), decoding, upscaling and reloading the text model; at the end it lists how long each phase took (the image engine reports its stage through `progress.h` / `ImageGenerator.progress()`). The Turbo models run without guidance, so a negative prompt has no effect on them; the default rules go into the prompt instead. Not measured on a phone yet. With an NPU image model the text model is no longer unloaded for every picture when at least ≈ 3.6 GB of RAM are free (the NPU models take ≈ 1.1-1.5 GB, plus ≈ 2 GB of headroom for Android): that saves unloading and reading it again, and keeps its prompt cache; with less free RAM it is unloaded as before. **Image session (CPU/GPU models):** after a direct `/img` the image model stays loaded and the text model stays unloaded, so the next `/img` skips both reloads (no "freeing RAM", no model loading, no text-model reload). Any other message (it needs the text model, e.g. a chat question or `/image`), five idle minutes, a failed picture or stopping the bot ends the session: the image model is freed and the text model is loaded again (that reload is paid then, not after every picture). While a session is open the image model's RAM (≈ 4 GB for DreamShaper XL) is held and the memory summary of the chat is postponed. Switching to another image model in the app just loads the new one. NPU models are not covered yet (their binaries are still loaded per picture). Not measured on a phone, Kotlin not compiled here. The **NPU** option runs Stable Diffusion 1.5 on the Snapdragon NPU (Hexagon HTP) through Qualcomm's QNN runtime, with LATAS's own engine (option B below, commercial-friendly). It has not been tested on a phone yet.

**How it works**
- **Model:** Qualcomm AI Hub's `stable_diffusion_v1_5` w8a16 export, compiled as QNN context binaries per chip (`text_encoder.bin`, `unet.bin`, `vae.bin`, ~710 MB zip, ~1.1 GB unpacked, fixed 512×512). The app downloads the build that matches the phone (`Build.SOC_MODEL`):

  | Phone chip | NPU | AI Hub build |
  |---|---|---|
  | Snapdragon 8 Gen 2 (SM8550) | V73 | `qcs8550_proxy` (the IoT version of the same chip) |
  | Snapdragon 8 Gen 3 (SM8650) | V75 | `snapdragon_8gen3` |
  | Snapdragon 8 Elite (SM8750) | V79 | `snapdragon_8_elite_for_galaxy` |
  | Snapdragon 8 Elite Gen 5 (SM8850) | V81 | `snapdragon_8_elite_gen5_for_galaxy` |

- **Engine** (`app/src/main/cpp/sd_subproject/npu_engine.cpp`):
  - CPU: the CLIP tokenizer (stable-diffusion.cpp's, matches Hugging Face's), DPM++ 2M Karras sampling, and guidance 7.5;
  - NPU: the text encoder, the UNet (twice per step) and the VAE decoder;
  - tensor names, shapes and int16 quantization are read from each context binary at run time and logged (tag `LATAS_NPU`);
  - the NPU is set to burst mode while generating.
- Qualcomm's published timing for the UNet on the QCS8550 is about 0.11 s per pass, so 20 steps should take a few seconds instead of minutes.
- The QNN runtime is loaded at run time: an APK built without the SDK still works, and the NPU option then explains why it is unavailable.

**Models for the NPU images.** NPU 1.5 and NPU 2.1 (below) were removed from the app: see "NPU SD 1.5 and SD 2.1" under "Removed models". Their notes stay here because the engine still supports them:
- **SD 1.5** (`stable_diffusion_v1_5`, ≈ 710 MB download): DPM++ 2M Karras sampler on the epsilon prediction, 40 steps with guidance 7.5. The base model is not distilled, so more steps and quality tags in the prompt help.
- **SD 2.1** (`stable_diffusion_v2_1`, ≈ 873 MB download, 1.38 GB unpacked): Qualcomm's export of the 768 v-prediction model compiled at 512×512, 32 steps. It differs from 1.5 in the text encoder (OpenCLIP, 1024-d embeddings, padding with token 0 instead of end-of-text) and in the sampler (v-prediction instead of epsilon; the same DPM++ 2M Karras solver works on both). The UNet takes ~50 % longer per pass (162 ms vs 108 ms on the QCS8550 / Snapdragon 8 Gen 2, Qualcomm's figures). Licence: CreativeML Open RAIL++-M (`creativeml-openrail-m` on the card), plus Qualcomm's licence for the compiled files.
- **DreamShaper 8** ("NPU DS", ≈ 0.92 GB download, 1.12 GB unpacked): Lykon's fine-tune of SD 1.5 (better faces, hands and anatomy), converted by LATAS for the NPU (its own text encoder, UNet and VAE, w8a16; how and how well: `docs/npu-finetune.md`). Hosted at https://huggingface.co/jaygensi/dreamshaper-8-npu with one zip per chip (8 Gen 2, 8 Gen 3, 8 Elite, 8 Elite Gen 5); the app downloads only the one for the phone's processor. 30 steps, CFG 7, same engine and speed as SD 1.5. Licence: CreativeML OpenRAIL-M (shown before the download). Not tested on a phone yet.
- **CyberRealistic v9** ("NPU Cyber", ≈ 0.92 GB download, 1.12 GB unpacked): Cyberdelia's photorealistic fine-tune of SD 1.5 (natural skin and light, the cleanest people in our PC comparison), converted by LATAS the same way as DreamShaper 8 (its own text encoder, UNet and VAE decoder, w8a16; how and how well: `docs/npu-cyberrealistic.md`). Hosted at https://huggingface.co/jaygensi/cyberrealistic-npu with one zip per chip; the app downloads only the one for the phone's processor. 28 steps, CFG 6.5, clip skip 1, same engine and expected speed as NPU DS. Photos as input use the shared SD 1.5 VAE encoder (CyberRealistic's is bit-identical to it). Licence: CreativeML OpenRAIL-M (shown before the download). **Quality numbers come from Qualcomm's x86 simulator only; not tested on a phone yet** (compare `NPU timing` and people against NPU DS on the same prompt and seed).
- **DreamShaper XL v2 Turbo** ("NPU XL", ≈ 3.7 GB download): Lykon's SDXL fine-tune at 768 px, default 6 steps (2-16), CFG 2, DPM++ 2M SDE with the Align Your Steps schedule by default (a switch in the app's image section, `/sched ays|uniform` in Telegram and `/img ... --sched uniform` per request choose evenly spaced timesteps instead, applied at once; AYS was chosen in a blind comparison; the binaries were calibrated on evenly spaced timesteps and checked down to t = 13; Karras gave halos); converted by LATAS (two text encoders, the UNet cut in three graphs, the VAE; how and how well: `docs/npu-sdxl.md`). Hosted at https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu with one zip per chip (8 Gen 2, 8 Gen 3, 8 Elite, 8 Elite Gen 5); the app downloads only the one for the phone's processor. Licence: CreativeML Open RAIL++-M (shown before the download), with MIT notices for the CLIP and OpenCLIP text encoders. Not tested on a phone yet.
  - **Version and link:** the app downloads **v4**, pinned to Hugging Face commit `f49173a` of `jaygensi/dreamshaper-xl-v2-turbo-npu` (the activations were calibrated on evenly spaced timesteps; the engine uses Align Your Steps by default and `/sched uniform` gives the calibrated schedule); the older folder `image-dreamshaper-xl-npu` is deleted once v4 is installed. Changing the model means changing that commit in `ImageModelManager.kt` and the local folder name (a folder that holds all the files counts as installed).
  - **With the LoRA:** the separate chip **NPU XL hands** (next to this one) downloads `jaygensi/dreamshaper-xl-v2-turbo-hands-npu`, the same model with the "nice hands" LoRA merged in (details just below). The licences of the base model and of the LoRA (MIT) both apply; the LoRA's MIT text is in `NOTICE`, in `tools/npu_finetune/licences/LICENSE-NTC-NICE-HANDS.txt` and inside that zip.
  - **Download it in the app:** tick "Imágenes", choose the **NPU XL** chip (it appears on phones with a supported Snapdragon) and tap **Descargar ≈ 3.7 GB**. The app shows the size and the licence first, downloads only the zip for this phone's chip and unpacks it. It needs ≈ 7.8 GB of free storage for a while (the zip and the unpacked model) and refuses to start with less. To skip the download, copy the six `.bin` files (`text_encoder.bin`, `text_encoder_2.bin`, `unet_1.bin`, `unet_2.bin`, `unet_3.bin`, `vae.bin`) into `Android/data/com.localai.latas/files/models/image-dreamshaper-xl-npu-v4/`.
  - **Limits:** 768 px (`--x4` makes a 1536 px picture); starting from a photo works through the SDXL VAE encoders ([`jaygensi/dreamshaper-xl-vae-encoder-npu`](https://huggingface.co/jaygensi/dreamshaper-xl-vae-encoder-npu), one file per chip and picture size, downloaded the first time a photo is sent; photo input has not been run on a phone), while `/video` and `--base` slides still draw each picture from scratch (they only use the 512 px SD 1.x encoder); the text model is unloaded while it draws; steps 2-16 with `/img --steps`. Speed and memory on a phone are **not measured**: the log (`LATAS_NPU`, "NPU timing (SDXL)") prints them on the first run.
- **DreamShaper XL + "nice hands" LoRA** ("NPU XL hands", ≈ 3.7 GB download, separate chip next to NPU XL): the same model with the SDXL slider LoRA [`ntc-ai/SDXL-LoRA-slider.nice-hands`](https://huggingface.co/ntc-ai/SDXL-LoRA-slider.nice-hands) (MIT) merged into the UNet at strength 2.0 before conversion, so it is fixed and cannot be switched off. Hosted at https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-hands-npu (zips `dreamshaper-xl-hands-npu-<chip>.zip`, same chips as NPU XL; the app links to a pinned commit). Licence: CreativeML Open RAIL++-M for the files, with the MIT notice of the LoRA (`LICENSE-NTC-NICE-HANDS.txt`) next to the CLIP / OpenCLIP ones. **What it does, honestly:** on the fp32 model with the same seeds it reduced tangled arms and extra hands in 2 of 4 hug seeds (in one of them a face got worse) and made no consistent difference in 9 other prompt/seed cases (`docs/npu-sdxl.md`, section "LoRA variant"); hands stay SDXL's weak point. Manual install folder: `Android/data/com.localai.latas/files/models/image-dreamshaper-xl-hands-npu/`. Not tested on a phone. **An experimental 1024 px build of it** (chip "NPU XL 1024 (exp.)", Built for all four supported chips (zip per chip; only the 8 Gen 2 one has been run on a phone), https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-1024-hands-npu, folder `image-dreamshaper-xl-1024-npu/`) compiles and has been run once on a Galaxy Z Fold 5 (one picture: load 3 s, 6 steps 15 s = 2.4 s per step, decode 3 s). It was not simulated at that size and memory was not measured.
- **CyberRealistic XL + SDXL-Lightning** ("NPU Cyber XL" 768 px and "NPU Cyber XL 1024", ≈ 3.7-3.8 GB, all four supported Snapdragons (8 Gen 2, 8 Gen 3, 8 Elite, 8 Elite Gen 5; run on a phone only on the 8 Gen 2 at 1024 px) and, experimentally, the 8 Gen 5 (SM8845, binaries compiled for QNN soc id 97, never run on a device), experimental): Cyberdelia's photorealistic SDXL fine-tune with ByteDance's 8-step SDXL-Lightning LoRA merged in (CyberRealistic XL: CreativeML Open RAIL-M as declared on its Hugging Face card, with all of its Civitai permissions on; SDXL-Lightning: Open RAIL++-M; commercial use allowed within the use restrictions of both). A distilled model: exactly 8 Euler steps, CFG 1 (no negative prompt), so it is faster per step than DreamShaper XL. Hosted at https://huggingface.co/jaygensi/cyberrealistic-xl-lightning-npu. Ran on a Galaxy Z Fold 5 at 1024 px with natural photographic results; add words such as `visible skin pores, natural skin texture, fine film grain, unretouched, RAW photo` to the prompt, because the plain look is smooth. `--x4` gets the original's fine texture put back (the upscaler smooths skin). Details, numbers and what was not checked in [`docs/npu-sdxl.md`](docs/npu-sdxl.md) (a DMD2 variant exists on Hugging Face but is non-commercial and not in the app).
- Sampler: **DPM++ 2M Karras** (k-diffusion's `sample_dpmpp_2m` + Karras sigmas, rho 7) replaced Euler/DDIM for both models; it gets cleaner detail from the same number of steps. Checked numerically against an independent re-implementation of the k-diffusion algorithm (sigmas, timesteps and a full loop agree to 1e-6, epsilon and v-prediction).
- **Prompts for the NPU models** (`ImagePrompt.kt`): `/image` asks the text model for a SHORT tag list in the style each model likes, instead of a long description that carries contradictions the small models then mix. NPU 1.5: 8-12 tags; NPU 2.1 (OpenCLIP): one short descriptive phrase plus 3-4 tags and only "highly detailed"; NPU DS (DreamShaper): tags with "masterpiece, best quality, highly detailed" and photo or illustration vocabulary; NPU Cyber (`ImagePromptStyle.PHOTO`): the same tag list, photographic by default, suffix "best quality, highly detailed" (no medium word, so a drawing request is not contradicted). The reply is then checked in code (`PromptCleaner`): repeats, sentences and quality words are dropped (the style's own are added once, last); negations ("no people": the model would draw people) go to the negative prompt; only one side of a contradiction stays (photo OR illustration, night OR day OR sunset OR sunrise, close-up OR wide shot, black and white OR colourful), the one the request names (in English or Spanish) or else the first written; a time of day or medium the request names is added when the text model left it out; and the whole thing stays within CLIP's 77 tokens. A sentence where a tag was asked for is split into its noun phrases, so the subject is kept. `/img` is untouched. Checked with sample replies in Kotlin on the PC; not yet with a real model's output.
- **Default look** (`RealismGuard` in `ImageIntent.kt`): two layers. Always (except `/img --free`): nothing the user did not ask for, no floating objects, and proportions/anatomy that are consistent *for the requested style and subject* (anime proportions in an anime, a dragon's anatomy for a dragon, a believable muscular build for a very muscular character); for `/image` the text model is told this too, and the NPU models add "consistent proportions, coherent anatomy" to the prompt. Realistic *human* proportions ("realistic proportions, natural" and the matching negatives) only for photographic requests; a request that is stylised or fantastical (anime, cartoon, dragon, painting, muscular, surreal…) skips that layer so it does not fight the style. Your own `| negative` goes **first**, with the photo layer, followed by a short default list and these layers (`NegativePrompt.kt`): the NPU engine reads only the first 75 tokens of the negative prompt, and the old order (defaults first) pushed the user's negative and everything after the 75th token out of the model's sight; whole tags are kept in priority order. Details and numbers: `docs/npu-cyberrealistic.md`, section "NPU negative prompt". Not tested on a phone.
- **Refine pass** (`--refine`, NPU models): after sampling, noise is put back into the finished latent up to sigma 1.2 (timestep ≈ 400) and 10 more DPM++ steps denoise it again ("restart" sampling, Xu et al. 2023). It works on the latent we already hold, so it needs no VAE encoder (a real img2img over the decoded picture would). Cost ≈ +25 %. Expect cleaner fine detail and fewer leftover artifacts, not fixed anatomy. To judge it, repeat a prompt with the same `--seed` with and without `--refine`. Not checked on a phone.
- **Upscaler** (NPU models): the finished 512×512 picture goes through **Real-ESRGAN-General-x4v3** on the NPU (Qualcomm AI Hub export, 128×128 tiles → ×4, float, ≈ 2 ms per tile on a Snapdragon 8 Gen 2 according to Qualcomm; 25 tiles per picture) and is returned at 1024×1024 (averaged down from the 2048 ×4 result, which is cleaner than a plain ×2). `--x4` keeps 2048×2048 (sent as a file), `--noup` skips it. It adds texture and sharpness; it does not fix anatomy (hands, faces).
  - The model is bundled in the APK (`app/src/main/assets/upscaler/esrgan_v73|v75|v79|v81.bin`, ≈ 2.7 MB each, one per Hexagon generation) so there is nothing to download. Licence: the card says BSD-3-Clause (original Real-ESRGAN, xinntao), so redistribution is allowed with the licence notice.
  - How the `.bin` files were made (the AI Hub release only ships DLC/ONNX/TFLite): download `real_esrgan_general_x4v3-qnn_dlc-float.zip` from the model card, then with the QAIRT 2.51 x86 tools: `qnn-context-binary-generator --backend libQnnHtp.so --model libQnnModelDlc.so --dlc_path real_esrgan_general_x4v3.dlc --binary_file esrgan --config_file be.json`, where `be.json` points to `libQnnHtpNetRunExtensions.so` and an HTP config with `"devices":[{"soc_id":43,"dsp_arch":"v73"}]` (SoC ids 43 / 57 / 69 / 87 for v73 / v75 / v79 / v81). The tiling (8 px margin discarded per tile side) is checked on the PC against a fake model: every output pixel is written exactly once and matches. Not checked on a phone: the real output quality and speed, and the v75/v79/v81 builds.
- Checked against the references: the tokenizer padding matches the SD 2.1 tokenizer. Not checked on a phone: image quality and speed.

**Building with NPU support**
1. Download the **Qualcomm AI Runtime SDK (QAIRT) 2.51** (Community edition, free): `https://softwarecenter.qualcomm.com/api/download/software/sdks/Qualcomm_AI_Runtime_Community/All/2.51.0.260929/v2.51.0.260929.zip` (~3 GB), and unzip it. The models were built with QAIRT 2.50, so the runtime must be 2.50 or newer.
2. Point the build at it: add `latas.qnnSdk=/path/to/qairt/2.51.0.260929` to `gradle.properties` (or pass `-Platas.qnnSdk=…`, or set `QNN_SDK_ROOT`).
3. Build as usual. Gradle then compiles the NPU engine against the SDK headers and copies the runtime into the APK (about 90 MB more):
   - `libQnnHtp.so`, `libQnnSystem.so`;
   - for V73/V75/V79/V81: `libQnnHtpV<NN>Stub.so`, `libQnnHtpV<NN>.so` and `libQnnHtpV<NN>Skel.so`;
   - Qualcomm's `LICENSE.pdf` and notices, under `assets/licenses/qnn/`.
4. In the app: **Generación de imágenes → NPU → Descargar** (~710 MB, unpacked automatically).

Never commit the SDK or its files to this repository: its license allows distributing it only inside the app.

## Text model on the NPU (experimental)

Separate from image generation: the text model (any GGUF) can run on the Hexagon NPU through **llama.cpp's own Hexagon backend** (`ggml-hexagon`, MIT). LATAS does not compile it and does not contain it: the app **downloads the plugin that the llama.cpp project publishes** (see "The NPU plugin" below). It has been run on the author's phone (Snapdragon 8 Gen 2): results below.

- **Formats:** the backend has NPU kernels for Q4_0, Q8_0 and K-quants (Q4_K, Q5_K, …), so the regular Q4_K_M models are candidates too. Use `/bench` to compare it with the CPU.
- **Measured on a phone** (`/bench`: 512 prompt tokens + 64 generated; Galaxy Z Fold 5, Snapdragon 8 Gen 2, Qwen3.5 4B with vision, phone cold, temperature "normal" before and after; one run each, so treat it as an order of magnitude):

  | where it ran | prompt (512 tok) | generation (64 tok) |
  |---|---|---|
  | **NPU, partial**: the last 30 of 33 layers on the Hexagon NPU, the rest on the CPU | **196.0 tok/s** (2.6 s) | **11.45 tok/s** (5.6 s) |
  | CPU only (performance cores) | 36.7 tok/s (14.0 s) | 5.60 tok/s (11.4 s) |
  | NPU vs CPU | ≈ 5.3 × faster | ≈ 2.0 × faster |
  | **Second run, later** (same phone and model): NPU, partial | **201.4 tok/s** (2.5 s) | **11.93 tok/s** (5.4 s) |
  | Second run: CPU only | 36.8 tok/s (13.9 s) | 9.17 tok/s (7.0 s) |
  | Second run: NPU vs CPU | ≈ 5.5 × faster | ≈ 1.3 × faster |

  The prompt figures repeat (≈ 5.3-5.5 ×). The CPU's generation speed did not: 5.60 tok/s in the first run and 9.17 in the second. The log of that phone shows Android sometimes leaving the app only the slow cores (CPUs 0-2, "CPU restricted by Android"), which would explain the slow CPU run, so the generation advantage of the NPU is probably nearer the second figure (≈ 1.3 ×) than the first (≈ 2 ×).

  **Do not generalise it.** It is one run, one model and one chip. A study of llama.cpp's Hexagon backend on a Snapdragon 8 Gen 3 (Hexagon V75; arXiv 2605.27435, as summarised in its abstract) found the opposite for the prompt stage (the CPU up to 1.6 × faster than the NPU), only 1.05-1.2 × for generation, and up to 51 % more energy with more NPU offload. Newer chips also have faster CPUs, so the NPU's advantage can shrink. Check it on your phone with `/bench` (NPU switch on and off) before relying on it.

  Not measured: the GPU on the same model, other models, quality differences between the two paths, battery use and a longer run (heat). Re-run `/bench` on your phone; the NPU needs the plugin that the app downloads (see "The NPU plugin" below).
- **In the app:** "Texto en el NPU (experimental)", next to the GPU switch (CPU = both off). Only one accelerator can be on at a time.
  - It is shown on every supported Snapdragon (8 Gen 2/3, 8 Elite, 8 Elite Gen 5).
  - It stays off and says why when the APK was built without the NPU kernels (`libggml-htp-v*.so`).
  - With the NPU on, the regular model list is shown (K-quants are supported there); with the GPU on, only the Q4_0 builds.
  - If the NPU fails to start, the model loads on the CPU and `/stats` says why.
- **How it runs:**
  - The Hexagon backend is **registered only when the NPU is chosen**: the app loads the downloaded plugin with `dlopen` and registers it then (`ggml_backend_hexagon_reg`). Registered at start-up it opened an NPU session and took part in every graph (`HTP0` buffers appeared even in CPU mode).
  - "CPU" now means CPU only: the model gets an explicit empty device list, so neither the GPU nor the NPU is used.
  - **The NPU has very little memory.** Everything the model needs there (weights, KV cache, compute buffers) must be mapped into the DSP's address space: about **3000 MiB per session on Hexagon V73** (Snapdragon 8 Gen 2). When it runs out, `fastrpc_mmap` fails ("possibly out of IOVA space") and the backend throws, which aborts the app. On V73 the backend also forces **one** session ("forcing ndev to 1 for SoCs archs lower than v75"), so a model cannot be split; newer chips (8 Gen 3 and up) can split it by layers over up to 4 sessions.
  - Before touching the NPU the app estimates what the model needs from its GGUF header (weights +10%, KV cache from layers and heads, ~1 MiB of compute buffer per micro-batch token) and compares it with ≈ 2.6 GB per session. A model that fits runs entirely on the NPU. One that does not runs **partly on the NPU**: llama.cpp offloads the last N layers of a model to a device, so the app computes how many consecutive layers (weights +10 %, their share of the KV cache, compute buffer) fit and puts those on the NPU and the rest on the CPU, with one hand-over of the activations per token in each direction (`/stats` says `NPU parcial: últimas N de M capas`). Every weight is used once per token, so what a layer offloads is proportional to its bytes: the best choice is simply as many consecutive layers as fit; there is no "most important" layer for speed, and the maths is identical on both sides. If fewer than a third of the layers (and 8) fit, it is not worth it and the model loads on the CPU as before, with the reason in `/stats`. The Hexagon backend has kernels for the operations of Qwen3.5's gated delta-net layers (`GATED_DELTA_NET`, `SSM_CONV`, `SOLVE_TRI`, `CUMSUM`), so those layers can run there too. On an 8 Gen 2: **Qwen3-VL 2B fits whole (≈ 1.7 GB); Qwen3.5 4B (≈ 3.4 GB) should put roughly 29 of its 32 layers on the NPU (estimate from the file size, not run); the 8B (≈ 5.7 GB) would get about half and, with the 2.6 GB limit, is likely not worth it.** Not yet run on a phone: whether the NPU is faster than the CPU for decoding on the V73 (decoding is bound by memory bandwidth, which the NPU shares; prompt reading is compute-bound and is where the NPU should win): compare with `/bench`.
  - NPU mode uses a smaller context (2048) and micro-batch (256), images limited to 256 tokens, and tensors kept on the CPU stay in normal memory (`no_host`, `GGML_HEXAGON_HOSTBUF=0`).
  - After loading on the NPU the app runs a short self-test (one prompt batch and one token). C++ exceptions from the NPU backend are caught there and the model loads on the CPU instead.
  - **Crash guard:** an "attempt in progress" flag is stored before every NPU load and cleared when the load (with its self-test) ends. If the app dies in between, the next start switches the NPU off by itself and the app says so under the switch; otherwise a crash would repeat on every start.
- **The NPU plugin (what is downloaded, and from where):**
  - Button **"Download the NPU plugin"** in Advanced. After a confirmation that carries the licence note, the app downloads llama.cpp's `llama-<tag>-bin-android-arm64-snapdragon.tar.gz` (≈ 66 MB) from its GitHub releases, checks its SHA-256 against the digest GitHub publishes for the file, and keeps `libggml-hexagon.so` and the `libggml-htp-v<arch>.so` of the phone's chip in `files/hexagon/` (read-only). The same button deletes them.
  - **Version:** not pinned. The app looks, newest first, for a release in the range `minBuild`–`maxBuild` of `app/src/main/assets/hexagon-plugin.json` that has the package. The range is the set of llama.cpp builds whose ggml (public headers, `ggml-backend-impl.h`, `ggml-impl.h` and all of `ggml-hexagon`, 153 files) is byte-identical to the one in this repository; `tools/pin_hexagon_plugin.py --around <build>` computes it (`--check` verifies it offline). The plugin links against `libggml-base.so`, so that one library is built shared (exact SONAME, `LATAS_GGML_BASE_SHARED`); the rest of ggml and llama stays static.
  - **Building LATAS needs no Hexagon SDK** and the repository and the APK contain no file built with it. Only the QAIRT SDK is still needed, for the NPU *image* models.
  - Not available on Google Play-style stores that forbid downloading executable code; it is fine for GitHub and other stores.
  - Tested on a Snapdragon 8 Gen 2 (V73): same `/bench` as before (partly on the NPU, ≈ 160 tok/s prompt, ≈ 11.6 tok/s generation).
- **Licence:** the plugin and the NPU kernels are built by the llama.cpp project with Qualcomm's Hexagon SDK. LATAS did not build or redistribute them and has found no licence text for that SDK that says what may be done with files built with it (the SDK download shows none). Whoever downloads the plugin accepts the terms of those files and is responsible for the use made of them; see `NOTICE` (also shown in the app).
- **Not verified:** other chips (V75, V79, V81 are listed but untested here); the plugin matching our ggml is checked by source, not by running every build in the range.

### License findings (checked November 2026, not legal advice)
- **Qualcomm runtime / AI Hub assets** — "AI Model & Software License" (Qualcomm Innovation Center; the license the Maven `qnn-runtime` package points to):
  - allows using it to develop your apps, modifying the parts given as source (e.g. the SampleApp) for your apps, and distributing it **only in object code and only incorporated in your app** (never on its own);
  - forbids reverse engineering and removing copyright notices;
  - is revocable by Qualcomm at any time, without cause;
  - makes you indemnify Qualcomm for claims arising from your use, including publishing the app in an app store;
  - adds US export-control rules and a list of prohibited uses (biometric surveillance, social scoring, …), none of which apply to image generation;
  - has no non-commercial restriction.
  - The QAIRT SDK itself ships Qualcomm Technologies' "AI Stack License" (`LICENSE.pdf`), with the same grant and restrictions. Its headers are marked "Confidential and Proprietary", so they are used from the local SDK and not copied into the repo.
- **Local Dream** (github.com/xororz/local-dream), an Android app that already runs SD 1.5 / SDXL on the Snapdragon NPU:
  - its code is **CC BY-NC 4.0**: reuse needs attribution and is **non-commercial only**, and the reused parts stay non-commercial inside LATAS;
  - its NPU loader (`QnnModel.hpp`) is built on Qualcomm's SampleApp from the SDK, so that part's terms come from Qualcomm, not from Local Dream;
  - it uses MNN (Apache 2.0) for the CLIP text encoder on the CPU, and tokenizers-cpp (Apache 2.0, needs a Rust toolchain to build).
- **Models:**
  - Local Dream's converted models (`xororz/sd-qnn`, e.g. `AbsoluteReality_qnn2.28_8gen2.zip`) contain `unet.bin` and `vae_decoder.bin` (NPU), and `clip_v2.mnn`, `token_emb.bin`, `pos_emb.bin` and `tokenizer.json` (CPU).
  - The `xororz/sd-qnn` repository declares no license. Its models are community SD 1.5 checkpoints, so at least CreativeML OpenRAIL-M use restrictions apply. LATAS does not use them.
  - **Used by LATAS (until it was removed from the app, see "Removed models"):** Qualcomm AI Hub's Stable Diffusion 1.5 (`qualcomm/Stable-Diffusion-v1.5`, license `creativeml-openrail-m`; the compiled files are covered by the Qualcomm license above). CreativeML OpenRAIL-M allows commercial use but passes its use restrictions on to users.
  - **Also used by LATAS (our own conversions, hosted on Hugging Face):** DreamShaper 8 (`jaygensi/dreamshaper-8-npu`, CreativeML OpenRAIL-M) and DreamShaper XL v2 Turbo (`jaygensi/dreamshaper-xl-v2-turbo-npu`, CreativeML Open RAIL++-M, the licence of SDXL and of Lykon's model). Their binaries are Derivatives of those models. What the licence asks of whoever distributes them, and what each zip therefore carries: the licence text (`LICENSE.txt`); a prominent notice that the files were changed (exported, quantized, compiled: listed in the card); the use-based restrictions (paragraph 5, Attachment A) passed on to users, which the app also shows before the download; and the attribution and third-party notices (Stability AI for SDXL, Lykon for DreamShaper, OpenAI's CLIP ViT-L/14 and LAION's OpenCLIP ViT-bigG/14, both MIT, with their copyright notices in `LICENSE-CLIP.txt` and `LICENSE-OPENCLIP.txt`). The licence texts are kept in `tools/npu_finetune/licences/`. Commercial use is allowed within those terms and the licensors claim no rights in the pictures. No Qualcomm file is in the zips (they are outputs of the SDK's tools, see the next point).

### Options compared (B was chosen)

| | A. Reuse Local Dream's engine | B. Own engine (commercial-friendly) |
|---|---|---|
| License | CC BY-NC 4.0: **non-commercial only**, attribution | Qualcomm license + our own code: commercial OK |
| NPU loading (context binaries, HTP backend) | Copy `QnnModel.hpp` / `QnnRuntime.hpp` (~1300 lines) | Write ~400–600 lines on the same Qualcomm SampleApp |
| SD pipeline (text encoder → UNet loop → decoder) | Copy, then strip the HTTP server, SDXL, DiT and upscalers (~1000 lines kept of ~15 000) | Write ~300–400 lines; the CLIP tokenizer and Euler sampler can come from the stable-diffusion.cpp already in the repo (MIT) |
| Text encoder | MNN on the CPU, as Local Dream does | On the NPU: Qualcomm's model includes it, no MNN needed |
| Tokenizer | tokenizers-cpp (adds a Rust toolchain to the build) or swap in stable-diffusion.cpp's | stable-diffusion.cpp's CLIP tokenizer, no Rust |
| Model input/output details | Already handled in its code | Read from the context binary at run time (QNN system API), cross-checked with the model's `metadata.json` and Qualcomm's BSD-3 pipeline code |
| Models | Local Dream's zips (license unknown) | Qualcomm AI Hub's SD 1.5/2.1 (clearer license), or Local Dream's zips once their license is checked |
| Work | Integration and stripping: roughly 60–70 % of the work of B | Mostly the same integration, plus ~800–1000 lines of new code |
| Risk | Lower: the pipeline is proven on real phones | Higher at first: more device test rounds (build → log → fix) |

Both options need the same build changes (QAIRT SDK, packaging the Hexagon libraries, Snapdragon detection with CPU fallback) and the same device testing, which is the largest part of the work. The extra cost of B is mainly writing the pipeline and the context-binary loader ourselves, so the gap between the two is moderate rather than large.


## Modelos

Qué modelos hemos publicado en Hugging Face, cuáles descarga la app de otros orígenes y cuáles recomendamos: [`docs/modelos.md`](docs/modelos.md). Incluye una explicación sencilla de cómo funcionan los modelos NPU (la cadena de redes, por qué hay un zip por chip, qué es cuantizar y cómo leer las cifras de calidad): [sección 5](docs/modelos.md#5-cómo-funcionan-los-modelos-npu-explicación-sencilla).

## Removed models, and how to add them back

**SD-Turbo ("Lite") and SDXL-Turbo ("XL") were removed** from the app's image options, and so was **LFM2.5 8B-A1B** from the
text catalogue, because of their licences (read on 2026-11-21 in the model repositories; not legal advice):

| model | licence | why it was removed |
|---|---|---|
| SD-Turbo | Stability AI Community License | free for research and personal use; commercial use needs registering with Stability AI and stops above USD 1 M of yearly revenue; whoever distributes a product that uses it must include the licence, a `NOTICE` and show "Powered by Stability AI"; it cannot be used to train another generative model |
| SDXL-Turbo | `sai-nc-community` (its `LICENSE.md` today is the same Community License) | the label says non-commercial and the text is ambiguous; treated as non-commercial until Stability confirms |
| LFM2.5 8B-A1B | LFM Open License v1.0 | commercial use is only licensed for organisations under USD 10 M of yearly revenue |

DreamShaper XL Turbo (OpenRAIL++), Z-Image (Apache-2.0) and the NPU models replace them. Phones that had "Lite" or "XL"
selected now fall back to DreamShaper XL; the downloaded files stay on the phone (`image-sd-turbo.gguf`, `image-taesd.safetensors`,
`image-sdxl-turbo.gguf`, `lfm2.5-8b-a1b.gguf`) and are listed first, marked "Modelo retirado", under "Ver archivos de modelos", where tapping one deletes it.

**To add one back** (for personal use, or once you have read and accept the licence):

1. `app/src/main/java/com/localai/latas/image/ImageModelManager.kt`: paste the entry into the `ImageVariant` enum, before `DSXL`:

```kotlin
LITE(
    key = "lite", label = "SD-Turbo (Lite)", fileName = "image-sd-turbo.gguf",
    url = "https://huggingface.co/Green-Sky/SD-Turbo-GGUF/resolve/main/sd_turbo-f16-q8_0.gguf?download=true",
    approxGb = 2.0, steps = 4,
    // SD 2.x shares the SD 1.x latent space, so it uses the original TAESD.
    decoderFileName = "image-taesd.safetensors",
    decoderUrl = "https://huggingface.co/madebyollin/taesd/resolve/main/diffusion_pytorch_model.safetensors?download=true",
    licence = "Stability AI Community License"      // shown before the download
),
XL(
    key = "xl", label = "SDXL-Turbo (XL)", fileName = "image-sdxl-turbo.gguf",
    url = "https://huggingface.co/OlegSkutte/sdxl-turbo-GGUF/resolve/main/sd_xl_turbo_1.0.q8_0.gguf?download=true",
    approxGb = 4.1, steps = 2,
    decoderFileName = "image-taesdxl.safetensors",
    decoderUrl = "https://huggingface.co/madebyollin/taesdxl/resolve/main/diffusion_pytorch_model.safetensors?download=true",
    licence = "Stability AI Community License (non-commercial)"
),
```

2. In the same file, `selectedVariant()`: add `"lite" -> ImageVariant.LITE` and `"xl" -> ImageVariant.XL` before the `else`.
3. `res/layout/activity_main.xml`: add two `Chip`s with ids `btnImgLite` and `btnImgXl` (copy `btnImgDs`) in `toggleImageModel`.
4. `MainActivity.kt`: map the ids in the `when` of the chip listener (`R.id.btnImgLite -> ImageVariant.LITE`, `R.id.btnImgXl -> ImageVariant.XL`)
   and in `chipFor`, and mention them in the text of `renderImageModel()`.
5. Help texts (`CommandProcessor.HELP_HTML` and the `/img` usage in `TelegramBotEngine.kt`): add "XL/Lite" to the `--cfg`, `--size`,
   `--gpu`, `--steps` lines (Turbo models take 1-6 steps, by default 4 for Lite and 2 for XL).
6. If you publish the app with them, comply with the licence (registration, attribution, the `NOTICE` file) and keep
   SDXL-Turbo out of anything commercial.

LFM2.5 goes back into `llama/ModelCatalog.kt`:

```kotlin
CatalogModel(
    id = "lfm2.5-8b-a1b", displayName = "LFM2.5 8B-A1B",
    description = "Liquid AI, MoE con ~1,5B activos: el más rápido de su tamaño en CPU. Solo texto.",
    repo = "LiquidAI/LFM2.5-8B-A1B-GGUF", approxSizeGb = 4.8,
    quantPreference = listOf("Q4_0", "Q4_K_M"), hasVision = false
),
```

### NPU SD 1.5 and SD 2.1 (Qualcomm AI Hub)

**"NPU 1.5" and "NPU 2.1" were removed** from the image options: LATAS's own builds (NPU DS, NPU Cyber, NPU XL) draw better and the base
models only cost a download, a licence notice and a chip each in the screen. They were Qualcomm AI Hub's exports of Stable Diffusion 1.5 and 2.1
(`stable_diffusion_v1_5`, `stable_diffusion_v2_1`, w8a16, CreativeML OpenRAIL-M). The native engine (`npu_engine.cpp`) still runs them (`sdVersion` 1 and 2),
so adding them back is only app code. Phones that had one selected now use NPU DS; the unpacked files (`image-sd15-npu`, `image-sd21-npu`) stay on the
phone, marked "retirado", under "Ver archivos de modelos", where tapping one deletes it.

**To add them back:**

1. `image/ImageModelManager.kt`: paste the entries into the `ImageVariant` enum, before `NPUDS`, and in `selectedVariant()` map `"npu"` and `"npu21"`
   (replace the line that sends them to NPU DS):

```kotlin
// Qualcomm AI Hub's Stable Diffusion 1.5 (w8a16), every network on the NPU: about
// 0.1 s per UNet pass on a Snapdragon 8 Gen 2 class NPU (Qualcomm's figures), so 20
// steps with guidance take a few seconds. Fixed 512x512.
NPU(
    key = "npu",
    label = "SD 1.5 · NPU",
    fileName = "image-sd15-npu",
    url = "",
    approxGb = 0.7,
    // 40 steps (DPM++ 2M Karras, which converges faster than the old Euler; lower the count to trade quality for speed): the base SD 1.5 is not distilled, so more steps still help; each step is
    // ~0.2 s on the NPU, so the cost is a couple of seconds.
    steps = 40,
    decoderFileName = "",
    decoderUrl = "",
    npu = true,
    guidance = 7.5f,
    licence = "CreativeML OpenRAIL-M"
),
// Qualcomm AI Hub's Stable Diffusion 2.1 (the 768 v-prediction model, w8a16, compiled at
// 512x512): OpenCLIP text encoder (1024-d), DDIM sampler. About 50% slower per UNet pass
// than 1.5 (162 ms vs 108 ms on this chip, Qualcomm's figures), usually cleaner images.
NPU21(
    key = "npu21",
    label = "SD 2.1 · NPU",
    fileName = "image-sd21-npu",
    url = "",
    approxGb = 0.9,
    steps = 32,
    decoderFileName = "",
    decoderUrl = "",
    npu = true,
    guidance = 7.5f,
    sdVersion = 2,
    licence = "CreativeML OpenRAIL-M"
),
```

2. `image/NpuSupport.kt`: the Qualcomm builds are named after the chipset in `CHIPSETS`; re-add the constant and make `modelUrl` fall back to it when there is no template.
   Give `modelUrl` back its `sdVersion` parameter and pass `v.sdVersion` from `ImageModelManager.downloadUrl`:

```kotlin
private const val MODELS_BASE = "https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/"

fun modelUrl(template: String, sdVersion: Int = 1): String? {
    val chipset = soc()?.let { CHIPSETS[it] } ?: return null
    if (template.isNotEmpty()) return SOC_FAMILY[chipset]?.let { template.replace("{soc}", it) }
    val model = if (sdVersion == 2) "stable_diffusion_v2_1" else "stable_diffusion_v1_5"
    return "$MODELS_BASE$model/releases/v0.66.0/$model-qnn_context_binary-w8a16-qualcomm_$chipset.zip"
}
```

3. `res/layout/activity_main.xml`: two `Chip`s with ids `btnImgNpu` ("NPU 1.5") and `btnImgNpu21` ("NPU 2.1"), copied from `btnImgNpuDs`.
4. `MainActivity.kt`: show them like the other NPU chips (`isVisible`), map them in the chip listener and in `chipFor`, and describe them in `renderImageModel()`.
5. `TelegramBotEngine.kt`: `ImageVariant.NPU21 -> ImagePromptStyle.SD21` in the three `when (sel.variant)` that choose the prompt style (SD 1.5 uses the default, `SD15`).
6. These downloads (from `qaihub-public-assets.s3...`) have no published SHA-256, so the app cannot verify them (`Integrity.kt`). Keep Qualcomm's model licence with the notices.

