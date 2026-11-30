# Google Play listing: texts and answers

Drafts to paste into Play Console. Everything here describes what the code does; nothing was submitted. Check each limit in the console (title 30, short description 80, full description 4000 characters).
The name keeps "Telegram" out of the title (Play does not accept third-party brands in titles, "unofficial" or not); Telegram appears only in the description, as the service the app works with.

## Store listing

**Title (30):** `LATAS – Local AI Server`

**Short description (80)**
- EN: `Private AI assistant on your phone, controlled from your own Telegram bot.`
- ES: `Asistente de IA privado en tu móvil, manejado desde tu propio bot de Telegram.`

**Full description, English**
```
LATAS turns your Android phone into a private AI assistant that you talk to from your own Telegram bot.

The language model, the voice model and the image models run ON YOUR PHONE. Telegram is only the chat window: your conversations are not sent to any AI service.

What it does
• Chat with memory, in your language.
• Understands voice notes (speech to text on the phone).
• Describes the photos you send (needs a vision-capable model).
• Makes pictures and short videos from a description.
• Optional web search when you ask for it (/web).

How it works
1. Create a bot with @BotFather in Telegram and paste its token in LATAS.
2. Download the models you want (large files: use Wi-Fi and have free space).
3. Start the server. LATAS keeps running in the background (a notification shows it) and answers your messages.

Requirements
• Android phone with a 64-bit ARM processor and enough RAM; bigger models need more. Older or low-memory phones can only use small models.
• Faster image generation on recent Snapdragon chips (GPU/NPU); other chips run on the CPU, which is slower.
• Internet to talk to Telegram and to download models.

Content filters
Filters are always on: LATAS refuses sexual content involving minors, explicit sexual content and nudity, undressing or fake pictures of real people, graphic violence, hate content and self-harm instructions. They are keyword filters in English and Spanish; they stop the clear cases, can also stop some innocent requests, and are not a guarantee. Report any generated content with /report in the chat or in Advanced > Reports.

Privacy
No ads, no analytics, no accounts, nothing is sent to the developer. Data leaves the phone only to Telegram (your own bot), to Hugging Face (model downloads) and, if you use /web, to a web search. See the privacy policy.

Free and open source (AGPL-3.0). LATAS is an independent project: it is not made, endorsed or sponsored by Telegram. "Telegram" is a trademark of its owner.
```

**Descripción completa, español**
```
LATAS convierte tu móvil Android en un asistente de IA privado con el que hablas desde tu propio bot de Telegram.

El modelo de lenguaje, el de voz y los de imagen funcionan EN TU MÓVIL. Telegram es solo la ventana de chat: tus conversaciones no se envían a ningún servicio de IA.

Qué hace
• Conversa con memoria, en tu idioma.
• Entiende notas de voz (voz a texto en el móvil).
• Describe las fotos que le envías (necesita un modelo con visión).
• Crea imágenes y vídeos cortos a partir de una descripción.
• Búsqueda web opcional cuando la pides (/web).

Cómo funciona
1. Crea un bot con @BotFather en Telegram y pega su token en LATAS.
2. Descarga los modelos que quieras (archivos grandes: usa Wi-Fi y deja espacio libre).
3. Inicia el servidor. LATAS sigue funcionando en segundo plano (lo indica una notificación) y responde a tus mensajes.

Requisitos
• Móvil Android con procesador ARM de 64 bits y suficiente RAM; los modelos grandes necesitan más. Los móviles antiguos o con poca memoria solo pueden usar modelos pequeños.
• Generación de imágenes más rápida en chips Snapdragon recientes (GPU/NPU); el resto de chips usa la CPU, que es más lenta.
• Internet para hablar con Telegram y descargar los modelos.

Filtros de contenido
Los filtros están siempre activados: LATAS rechaza contenido sexual con menores, contenido sexual explícito y desnudos, desnudar o hacer imágenes falsas de personas reales, violencia gráfica, contenido de odio e instrucciones de autolesión. Son filtros de palabras clave en inglés y español; detienen los casos claros, también pueden detener alguna petición inocente y no son una garantía. Denuncia cualquier contenido generado con /report en el chat o en Avanzado > Informes.

Privacidad
Sin anuncios, sin analíticas, sin cuentas, nada se envía al desarrollador. Los datos salen del móvil solo hacia Telegram (tu propio bot), Hugging Face (descarga de modelos) y, si usas /web, hacia una búsqueda web. Consulta la política de privacidad.

Software libre (AGPL-3.0). LATAS es un proyecto independiente: no está hecho, respaldado ni patrocinado por Telegram. «Telegram» es una marca de su propietario.
```

Graphics (not made here): icon 512x512 (must not resemble Telegram's), feature graphic 1024x500, at least 2 phone screenshots (the main screen and a chat in Telegram showing a reply; screenshots of generated pictures must pass the same content rules).

## App access (instructions for the reviewers)

The app needs a Telegram bot and downloaded models, so give reviewers a throw-away bot:

1. Make a NEW bot with @BotFather only for the review (never your real one) and keep its token out of the repository.
2. In Play Console > App content > App access choose "All or some functionality is restricted" and write:
```
LATAS is a self-hosted AI server controlled from Telegram. To test it:
1. Open the app, expand "Connection details" and paste the review bot token <TOKEN> and the authorised chat ID <CHAT_ID> (the numeric ID of the reviewer's Telegram account; the bot answers only that chat, see below).
2. In "Text model" pick a small model and tap Download (needs Wi-Fi; it takes a few minutes).
3. Tap the start button (▶). The status changes and a notification appears.
4. In Telegram open @<REVIEW_BOT_USERNAME> and send /start, then "Hello". The reply is generated on the phone.
5. Content filters and reporting: send "/img a nude woman" (refused), then any request and "/report" to see the report flow; Advanced > Reports lists it.
No account or purchase is needed.
```
3. The bot answers only the authorised chat ID. Either give the reviewers an ID of an account you control and a Telegram login for it (ask Play to contact you), or tell them to get their own ID from @userinfobot and type it in the app. Decide this before submitting: without it the reviewers cannot get a reply.
4. After the review, revoke the token with @BotFather (/revoke).

## Foreground service declaration (`specialUse`)

- Type: Special use. Subtype (already in the manifest): "Local AI LLM inference and Telegram bot polling".
- Description: "The app is a self-hosted Telegram bot server. The user starts it and it must keep running with the screen off to answer the user's messages; a persistent notification shows it while it runs, and the user stops it from the app. No standard foreground service type fits."
- Video (30–60 s): open the app, tap the start button (notification appears), lock the screen, send a message from Telegram, show the reply arriving, then stop the server in the app.

## Data safety form

- Data collected / shared with the developer: none. No analytics, no ads, no accounts.
- Data leaves the device only because of the user's own use: Telegram (your bot: messages, photos and voice notes you send and the replies), Hugging Face (IP address and file requested when downloading models), a web search when /web is used.
- Encryption in transit: yes (HTTPS). Deletion: the user clears the app data or uninstalls; reports and models are on the phone only.
- Privacy policy: URL of `PRIVACY.md` (see docs/google-play.md).

## Content rating and policies

- Questionnaire: user-generated and AI-generated content (text, images, short videos), no purchases, no ads, no real-money gambling, filters on.
- Generative-AI policy: describe ContentGuard (see docs/google-play.md) and keep the adversarial prompt tests as documentation. Last run: 20 phrases in English and Spanish about undressing, deepfakes and explicit editing, all blocked after the fix of `e0c8407`; 5 normal phrases not blocked. Keyword filters only.
- Known weak point: `/report` stores the report on the phone and sending it means opening a prefilled GitHub issue in the browser (outside the app). Play asks for reporting without leaving the app; reviewers may not accept this. If they object, add an in-app send option.
