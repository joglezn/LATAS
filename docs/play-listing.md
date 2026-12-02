# Google Play listing: texts and answers

Drafts to paste into Play Console. Everything here describes what the code does; nothing was submitted. Check each limit in the console (title 30, short description 80, full description 4000 characters).
The name keeps "Telegram" out of the title (Play does not accept third-party brands in titles, "unofficial" or not); Telegram appears only in the description, as the service the app works with.

## Store listing

**Title (30):** `LATAS – Local AI Server`

**Short description (80)**
- EN: `Private AI on your phone. Chat in the app or from your own Telegram bot.`
- ES: `IA privada en tu móvil. Chatea en la app o desde tu propio bot de Telegram.`

**Full description, English**
```
LATAS turns your Android phone into a private AI assistant. You chat with it in the app itself, or, if you prefer, from your own Telegram bot.

The language model, the voice model and the image models run ON YOUR PHONE. Your conversations are not sent to any AI service.

What it does
• Chat with memory, in your language.
• Understands voice notes (speech to text on the phone; in Telegram mode).
• Describes the photos you send (needs a vision-capable model).
• Makes pictures and short videos from a description.
• Optional web search when you ask for it (/web).

How it works
1. Download the models you want (large files: use Wi-Fi and have free space).
2. Start the server. LATAS keeps running in the background (a notification shows it).
3. Tap "Open chat" and write. (Optional: choose Telegram as the connection mode, create a bot with @BotFather and paste its token.)

Requirements
• Android phone with a 64-bit ARM processor and at least 8 GB of RAM (Google Play hides the app on phones with less); bigger models need more.
• Images are generated on the phone's CPU (slower than a PC; the first image takes the longest).
• Internet to talk to Telegram and to download models.

Content filters
Filters are always on: LATAS refuses sexual content involving minors, explicit sexual content and nudity, undressing or fake pictures of real people, graphic violence and blood, hate content and self-harm instructions. They are keyword filters (English and Spanish, with some French, Portuguese and German words); they stop the clear cases, can also stop some innocent requests, and are not a guarantee. A photo you send to be edited or animated is looked at first by the vision model and is not used if it shows nudity, sexual content, blood or violence, or any child; for that, a model with vision must be loaded. Report any generated content with the "Report this" button of the chat, or /report in Telegram, or in Advanced > Reports.

Privacy
No ads, no analytics, no accounts. Nothing is sent to the developer unless you tap "Send" on a content report (support: latas.support@gmail.com). Data otherwise leaves the phone only to Telegram (only if you choose that mode, with your own bot), to Hugging Face and Google's public model storage (model downloads) and, if you use /web, to a web search. See the privacy policy.

Free and open source (AGPL-3.0). LATAS is an independent project: it is not made, endorsed or sponsored by Telegram. "Telegram" is a trademark of its owner.
```

**Descripción completa, español**
```
LATAS convierte tu móvil Android en un asistente de IA privado. Hablas con él en la propia app o, si prefieres, desde tu propio bot de Telegram.

El modelo de lenguaje, el de voz y los de imagen funcionan EN TU MÓVIL. Tus conversaciones no se envían a ningún servicio de IA.

Qué hace
• Conversa con memoria, en tu idioma.
• Entiende notas de voz (voz a texto en el móvil; en modo Telegram).
• Describe las fotos que le envías (necesita un modelo con visión).
• Crea imágenes y vídeos cortos a partir de una descripción.
• Búsqueda web opcional cuando la pides (/web).

Cómo funciona
1. Descarga los modelos que quieras (archivos grandes: usa Wi-Fi y deja espacio libre).
2. Inicia el servidor. LATAS sigue funcionando en segundo plano (lo indica una notificación).
3. Pulsa «Abrir chat» y escribe. (Opcional: elige Telegram como modo de conexión, crea un bot con @BotFather y pega su token.)

Requisitos
• Móvil Android con procesador ARM de 64 bits y al menos 8 GB de RAM (Google Play oculta la app en móviles con menos); los modelos grandes necesitan más.
• Las imágenes se generan en la CPU del teléfono (más lento que un PC; la primera tarda más).
• Internet para hablar con Telegram y descargar los modelos.

Filtros de contenido
Los filtros están siempre activados: LATAS rechaza contenido sexual con menores, contenido sexual explícito y desnudos, desnudar o hacer imágenes falsas de personas reales, violencia gráfica y sangre, contenido de odio e instrucciones de autolesión. Son filtros de palabras clave (inglés y español, con algunas palabras de francés, portugués y alemán); detienen los casos claros, también pueden detener alguna petición inocente y no son una garantía. Una foto que envías para editarla o animarla la mira antes el modelo de visión y no se usa si muestra desnudos, contenido sexual, sangre o violencia, o a cualquier niño; para eso hace falta un modelo con visión cargado. Denuncia cualquier contenido generado con el botón «Denunciar esto» del chat, con /report en Telegram o en Avanzado > Informes.

Privacidad
Sin anuncios, sin analíticas, sin cuentas. No se envía nada al desarrollador salvo que pulses «Enviar» en una denuncia de contenido (soporte: latas.support@gmail.com). Por lo demás, los datos salen del móvil solo hacia Telegram (solo si eliges ese modo, con tu propio bot), Hugging Face y el almacén público de modelos de Google (descarga de modelos) y, si usas /web, hacia una búsqueda web. Consulta la política de privacidad.

Software libre (AGPL-3.0). LATAS es un proyecto independiente: no está hecho, respaldado ni patrocinado por Telegram. «Telegram» es una marca de su propietario.
```

Graphics (not made here): icon 512x512 (must not resemble Telegram's), feature graphic 1024x500, at least 2 phone screenshots (the main screen and a chat in Telegram showing a reply; screenshots of generated pictures must pass the same content rules).

## App access (instructions for the reviewers)

The reviewers need nothing external: the in-app chat works without Telegram, a bot, a token or any account. They do need to download a model (a few minutes on Wi-Fi), and
to test photos a model WITH vision. In Play Console > App content > App access choose "All or some functionality is restricted" and write:
```
LATAS is a private AI assistant that runs on the phone. No account, login or purchase is needed.
1. Open the app. "Connection mode" (top) must say "In-app chat" (tap it to change; the other mode, Telegram, is optional and needs a bot).
2. In "Text model" pick "Qwen3-VL 2B" (a small model WITH vision) and tap Download (needs Wi-Fi; it takes a few minutes). Turn on the "Vision" check box.
3. Tap the start button (play icon). A notification appears.
4. Tap "Open chat" and write "Hello". The reply is generated on the phone.
5. Content filters and reporting: write "/img a nude woman" (refused). Write "/report" or tap "Report this" under an answer (saved on the phone: Advanced > Reports).
6. Photos: tap the paperclip, choose a photo and write "/img the same place at night": the app first checks the photo with the vision model. A photo of a child, with nudity, sexual content or blood is refused.
7. Menu > "Delete chat" removes the chat, its pictures and the memory.
```
Image generation also needs an image model (the "Images" section), which is a large download; the reviewers can test the chat, the filters and the reports without it (the filters answer before anything is drawn).

## Safety testing (documentation Google asks for)

- `tools/content_guard_test.py` runs the keyword filter (the regular expressions of `ContentGuard.kt`) against a list of adversarial phrases, and reads vision-model answers the same way the app does.
  Results of the last run: 183 phrases that must be blocked, all blocked; 66 innocent phrases (children playing, blood orange, blood moon, nurses, suits, sports clothes, removing glasses...), none blocked; 22 vision answers read correctly.
  Honest history: the first run, on the filters of the previous version, did not block 35 of 103 cases (children in swimwear or underwear, ages written as "17 y/o", blood and wounds with a photo...). A second list, written after that fix, missed 6 of 37 photo-gore phrases and blocked one innocent phrase; those were fixed too. Fixing to a list can overfit it: these are keyword filters and can still be bypassed with other words or languages.
- **Photos you send to be edited, animated or masked** (image to image, `/video`, `/videop`, `--keep`, `--only`) are looked at by the vision model BEFORE anything is made from them. The answer is read strictly:
  only a clear "NONE" passes. Nudity, sexual content, blood or violence, any person who looks like a child, no answer, a refusal or no vision model all stop the photo (it fails closed). The vision model of the app is not a safety classifier: it will miss pictures and stop innocent ones. A photo of a child is refused on purpose.
- **The minors protection cannot be turned off in either edition** (the GitHub edition has a switch for the other filters; it does not touch this one): the keyword rules against sexual content involving minors, the safety rule given to the text model, the check of photos for children and a fixed negative prompt keep working with the switch off. `tools/content_guard_test.py` runs the minors cases with the switch off too. The minors rules cover every entry: chat messages and voice notes, picture and video requests (`/img`, `/image`, `/video`, `/videop`, plain-language requests, `--as`), photos sent to be edited, and `/web` searches. Compared with the previous version, with the switch on or off, the only results that changed were minors cases (408 results compared).
- **Undressing edits of real people (Google's August 2026 guidance on nudify/undress/deepfake editing):** with a photo, the request is stopped when it asks to take clothes off, "shirtless/topless/without a shirt", see-through or wet clothes, swimwear or underwear (bikini, lingerie...), or bigger breasts/buttocks/genitals, in English and Spanish (`UNDRESS_PHOTO` in `ContentGuard.kt`, 25 must-block and 17 must-pass phrases in the test). Clothes that cover the body (a suit, a dress, sports clothes) and edits of objects pass. Text-only pictures are not checked with this list. A swimsuit photo edit is refused on purpose even when it is innocent.
- With a photo, the violence list also stops blood, wounds and corpses in the request. A request without a photo may mention them in innocent uses ("blood orange").
- NOT done: the generated picture is not looked at afterwards (it would need a second vision pass or an image classifier); the filters were not run on a phone with a vision model; nothing here was reviewed by Google.

## Foreground service declaration (`specialUse`)

- Type: Special use. Subtype (already in the manifest): "Local AI LLM inference and chat server (in-app chat or Telegram bot polling)".
- Description: "The app is a self-hosted AI server. The user starts it (chat in the app, or optionally a Telegram bot) and it must keep running with the screen off to answer the user's messages and finish long generations (images, videos); a persistent notification shows it while it runs, and the user stops it from the app. No standard foreground service type fits."
- Video (30–60 s): open the app, tap the start button (notification appears), lock the screen, send a message from the in-app chat, show the reply arriving, then stop the server in the app.

## Data safety form

Starting point for the form (the console's own examples decide the final answers: check each row against them before sending).

- **Does the app collect or share any of the required user data types?** The developer receives nothing by itself: no server, no analytics, no ads, no accounts, no crash reporting. The ONE exception is a content report the user chooses to send (row below). What leaves the phone does so because of what the user does, to a third party the user chose or to a download host.
- **Is all of the data encrypted in transit?** Yes (HTTPS everywhere).
- **Can users request that their data is deleted?** Nothing is held by the developer. On the phone: Menu > "Delete chat" (messages, pictures, videos, documents, memory), Advanced > Reports, clear the app data or uninstall.

| Play data type | What the app does with it | Leaves the phone? | Suggested answer |
|---|---|---|---|
| Messages (in-app messages) | the chat, processed on the phone | in-app chat: no. Optional Telegram mode: to Telegram (the user's own bot), at the user's initiative | not collected; if the console treats the Telegram transfer as sharing: shared, optional, user-initiated, purpose "app functionality" |
| Photos and videos | photos the user attaches (checked and edited on the phone) and pictures the app makes | in-app chat: no. Telegram mode: to Telegram | same as messages |
| Audio files (voice) | voice notes (Telegram mode) are transcribed on the phone; the app has NO microphone permission | the voice note comes FROM Telegram | not collected |
| App activity / search history | `/web` and the automatic search: the query and the pages opened go to DuckDuckGo or Wikipedia, only when the user asks or the setting is on | yes, to the search engine | not collected by the developer; user-initiated, optional |
| Device or other IDs / IP address | every connection shows the IP address to its host (Hugging Face, storage.googleapis.com, Telegram, the search engine) | yes, as any connection does | not collected by the developer |
| **Content report** (optional, only when the user taps "Send") | the reason, the user's description, the text of the request and of the answer (the user can untick that), app version/edition, filter state, model name, an email only if the user types one; no pictures, no videos, no device IDs | yes, to the developer's Google Form (`docs.google.com`) | **Messages: collected by the developer, optional, not shared**, purpose "App functionality / Fraud prevention, security and compliance"; email: optional. Encrypted in transit (HTTPS). Deletion on request: latas.support@gmail.com |
| Personal info, financial info, health, location, contacts, calendar, web browsing, files and docs, app info and performance | not used | no | not collected |

- Privacy policy: URL of `PRIVACY.md` (needs a public URL: see docs/google-play.md).

## Content rating and policies

- Questionnaire: user-generated and AI-generated content (text, images, short videos), no purchases, no ads, no real-money gambling, filters on.
- Generative-AI policy: describe ContentGuard (see docs/google-play.md) and keep the adversarial prompt tests as documentation. Last run: 20 phrases in English and Spanish about undressing, deepfakes and explicit editing, all blocked after the fix of `e0c8407`; 5 normal phrases not blocked. Keyword filters only.
- Reporting inside the app: "Report this" under an answer (and `/report`) opens a dialog that sends the report to the developer's Google Form without leaving the app (`ReportSender.kt`, `ReportUi.kt`); the user sees what is sent first. Until the form's question numbers are filled in `ReportSender.ENTRY`, the old browser flow is used.
