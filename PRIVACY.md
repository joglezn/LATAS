# LATAS – Privacy policy

*Effective 3 December 2026. Applies to both editions of the app (Google Play and GitHub). Versión en español más abajo.*

**Developer and contact:** Jorge González Núñez, latas.support@gmail.com

LATAS ("Local AI Tools, Assistant & Server") is a free, open-source app (AGPL-3.0) that runs AI models on your phone. This policy says what stays on the phone and what can leave it.
(It describes what the code does; it is not legal advice.)

## In short

- The AI (text, voice, vision, images, video) runs **on your phone**. There are **no accounts, no ads, no analytics and no crash reporting** in the app.
- The developer has **no server** and receives **nothing**, except a content report that you yourself choose to send (see "Content reports").
- Data leaves the phone only in the cases in the table below, nearly always because you asked for it.
- LATAS is for adults (18+). It is not directed to children.

## What stays on the phone

- The language, voice and image models and every computation: your text, voice notes, photos and the pictures and videos LATAS makes are processed on the device.
- The chat and the conversation memory (a local database), your settings, the downloaded models (in the app's folder, `Android/data/com.localai.latas`), the reports you saved and a log file. **Menu → "Delete chat"** removes the chat, its pictures, videos and the memory; clearing the app's data or uninstalling the app removes everything (on Android 10 and later the uninstall dialog asks whether to keep the app's data, such as the downloaded models: if you keep it, it stays on the phone until you delete it).
- LATAS only reads the photos and files you choose to attach; it has no access to your gallery or your other files.
- If you use Telegram (optional), the bot token is stored encrypted (AES-256-GCM, with a key in the Android Keystore).
- The API key, the keys of the network modes and the list of paired phones stay on the phone (the key encrypted with a key in the Android Keystore). The content filters (including the always-on protection against sexual content involving minors) also apply to everything that arrives through the network.
- Android backups are off: nothing is copied to Google's backup.
- The log file is for bug reports; it can contain parts of your messages and prompts, so read it before you share it. A Telegram bot token that slipped into a line is hidden before it is written.

## What can leave the phone

Each place below sees your IP address and what you ask it for, as any server does.

| What | Where | When |
|---|---|---|
| Model files (language, vision, image) | Hugging Face | when you download a model (the TinyASR voice models come inside the app and are not downloaded) |
| Whisper voice model (57 MB, optional) | Hugging Face | only when you turn on "Use Whisper instead of TinyASR" and accept the download; the sound is always turned into text on the phone |
| Semantic search model (EmbeddingGemma 2, 310 MB) | Hugging Face | only when you turn on "Semantic search" and accept the download; the vectors of your documents stay on the phone |
| Photo mask models (≈ 25 MB, three files) | `storage.googleapis.com` (Google's public MediaPipe model storage) | the first time you use `--keep` or `--only` on a photo; **your photos are never sent**, the masks are made on the phone |
| Web search | DuckDuckGo or Wikipedia, and the pages they find | only for `/web` or when the "search the web when needed" setting decides a question needs it; the query and the pages opened leave the phone, the answer is written locally |
| **Telegram mode (optional)** | Telegram's servers (Bot API) | only if you choose Telegram as the connection mode, with **your own bot**: your messages, photos, voice notes and the replies, pictures and videos pass through Telegram, which can read them (bot chats are not end-to-end encrypted). In the default in-app chat nothing goes to Telegram. |
| **API for computers / Phone host (optional)** | the devices you connect, on your private network | only if you choose "API for computers" or "Phone host": computers using the API (with the key you give them) and phones you pair see your messages and the replies. Nothing goes through the developer or any relay; the server listens only on a private address (Wi-Fi or VPN), never on mobile data. If the host phone's address changes, the Remote client looks for it in the Wi-Fi or Ethernet network where it was last seen (the same /24 as the saved address, on the saved port; first after a minute, then every 5 and 30 minutes) and talks only to the phone whose key matches the saved fingerprint; nothing leaves your network. Phone-to-phone traffic is encrypted end to end (TLS 1.3, both phones identified by keys that never leave them); the computer API uses HTTPS by default, and plain HTTP only if you turn it on, with a warning. |
| **Network state (always)** | nobody: it stays on the phone | the app asks Android only whether there is a working internet connection (to skip the web search without one); no network name, address or history is read. |
| **Camera (optional)** | nobody: it stays on the phone | only when you tap "Scan the QR code" in Remote client mode, to read the pairing code of the host phone. The picture is not recorded, saved or sent anywhere. The permission is asked at that moment and can be refused (you can paste the code instead). |
| **Microphone (optional)** | nobody: it stays on the phone | only while you tap the microphone button of the in-app chat to dictate. The sound is turned into text on the phone by the voice model and is not saved or sent; only the text appears in the message box. The permission is asked at that moment and can be refused. |
| Content report | a Google Form of the developer (`docs.google.com`) | only if you tap "Send" in a report and confirm; see below |
| NPU text plugin (GitHub edition only; the Google Play edition has no such download) | GitHub (llama.cpp releases) | only when you press "Download the NPU plugin" |

## Content filters and reports

- The content filters run **on the phone**: nothing is sent anywhere to be checked. They are keyword rules (English and Spanish, with some French, Portuguese and German words) and a check of photos by the vision model on the phone. They stop the clear cases, can also stop some innocent requests and are not a guarantee.
- The protection against sexual content involving minors (including the check of every photo sent to be edited) is **always on** and cannot be turned off. In the Google Play edition all filters are always on.
- **Content reports:** "Report this" under an answer (or `/report`) saves a report **on your phone**: the text of your request, the answer or the prompt that was drawn, and your note. Never the picture or the video. Nothing is sent when it is saved.
  In the app (Advanced → Reports) you can read it, delete it or **send it to the developer**. When you tap "Send" the app shows you exactly what will be sent and sends it only after you confirm:
  the reason you choose, your description, the app version and edition, whether the filters were on, the name of the model, optionally the text of your request and of the answer (you can untick it) and optionally the email you type if you want an answer.
  It does not send pictures, videos or device identifiers.
- **What the developer does with a report:** reads it to improve the filters and the safety of the app and to follow Google Play's policy on AI-generated content. Legal basis: your consent (you tap "Send"). It is not shared with anyone except Google, which hosts the form. Reports are kept only while they are needed for that purpose, normally no longer than 12 months, and are deleted earlier if you ask.

## Your choices and rights

- Everything on the phone is yours: delete the chat, the reports, the models or the whole app at any time.
- To see or delete a report you sent, or to ask anything about your data, write to **latas.support@gmail.com** (mention the date and, if you can, the text you sent). The developer will answer and delete what he finds.
- Telegram, Hugging Face, Google, DuckDuckGo, Wikipedia and GitHub have their own privacy policies for the data they receive.

## Children

LATAS is not directed to children and is meant for adults. It refuses sexual content involving minors and does not edit or animate photos that show children.

## Changes

If this policy changes, the new version replaces this page with a new date. The app shows the policy under Advanced → Privacy policy.

---

# LATAS – Política de privacidad

*En vigor desde el 3 de diciembre de 2026. Vale para las dos ediciones de la app (Google Play y GitHub).*

**Desarrollador y contacto:** Jorge González Núñez, latas.support@gmail.com

LATAS («Local AI Tools, Assistant & Server») es una app libre y de código abierto (AGPL-3.0) que ejecuta modelos de IA en tu teléfono. Esta política explica qué se queda en el teléfono y qué puede salir de él.
(Describe lo que hace el código; no es asesoramiento legal.)

## En resumen

- La IA (texto, voz, visión, imágenes, vídeo) funciona **en tu teléfono**. La app **no tiene cuentas, anuncios, analíticas ni informes de fallos**.
- El desarrollador **no tiene ningún servidor** y **no recibe nada**, salvo una denuncia de contenido que tú decidas enviar (ver «Denuncias de contenido»).
- Los datos salen del teléfono solo en los casos de la tabla siguiente, casi siempre porque tú lo pides.
- LATAS es para adultos (18+). No está dirigida a niños.

## Qué se queda en el teléfono

- Los modelos de lenguaje, voz e imagen y todos los cálculos: tu texto, notas de voz, fotos y las imágenes y vídeos que crea LATAS se procesan en el dispositivo.
- El chat y la memoria de la conversación (una base de datos local), tus ajustes, los modelos descargados (en la carpeta de la app, `Android/data/com.localai.latas`), las denuncias que guardes y un archivo de registro. **Menú → «Borrar chat»** elimina el chat, sus imágenes, vídeos y la memoria; borrar los datos de la app o desinstalarla lo elimina todo (en Android 10 y posteriores, al desinstalar se pregunta si quieres conservar los datos de la app, como los modelos descargados: si los conservas, siguen en el teléfono hasta que los borres).
- LATAS solo lee las fotos y archivos que eliges adjuntar; no tiene acceso a tu galería ni a tus otros archivos.
- Si usas Telegram (opcional), el token del bot se guarda cifrado (AES-256-GCM, con una clave en el Android Keystore).
- La clave de la API, las claves de los modos de red y la lista de teléfonos emparejados se quedan en el teléfono (la clave, cifrada con una clave del Android Keystore). Los filtros de contenido (incluida la protección, siempre activa, contra el contenido sexual con menores) también se aplican a todo lo que llega por la red.
- Las copias de seguridad de Android están desactivadas: nada se copia a la copia de Google.
- El registro sirve para informar de fallos; puede contener partes de tus mensajes y prompts, así que léelo antes de compartirlo. Un token de Telegram que se colara en una línea se oculta antes de escribirse.

## Qué puede salir del teléfono

Cada sitio de abajo ve tu dirección IP y lo que le pides, como cualquier servidor.

| Qué | Dónde | Cuándo |
|---|---|---|
| Archivos de modelos (lenguaje, visión, imagen) | Hugging Face | cuando descargas un modelo (los modelos de voz de TinyASR vienen dentro de la app y no se descargan) |
| Modelo de voz Whisper (57 MB, opcional) | Hugging Face | solo cuando activas «Usar Whisper en vez de TinyASR» y aceptas la descarga; el sonido siempre se convierte en texto en el teléfono |
| Modelo de búsqueda semántica (EmbeddingGemma 2, 310 MB) | Hugging Face | solo cuando activas "Búsqueda semántica" y aceptas la descarga; los vectores de tus documentos se quedan en el teléfono |
| Modelos de máscaras (≈ 25 MB, tres archivos) | `storage.googleapis.com` (almacén público de modelos MediaPipe de Google) | la primera vez que usas `--keep` o `--only` con una foto; **tus fotos nunca se envían**, las máscaras se hacen en el teléfono |
| Búsqueda web | DuckDuckGo o Wikipedia, y las páginas que encuentran | solo con `/web` o cuando el ajuste «buscar en la web cuando haga falta» decide que una pregunta lo necesita; la consulta y las páginas abiertas salen del teléfono, la respuesta se escribe en local |
| **Modo Telegram (opcional)** | servidores de Telegram (Bot API) | solo si eliges Telegram como modo de conexión, con **tu propio bot**: tus mensajes, fotos, notas de voz y las respuestas, imágenes y vídeos pasan por Telegram, que puede leerlos (los chats con bots no tienen cifrado de extremo a extremo). En el chat de la app, que es el modo por defecto, no sale nada hacia Telegram. |
| **API para ordenadores / Anfitrión de teléfono (opcional)** | los dispositivos que conectes, en tu red privada | solo si eliges «API para ordenadores» o «Anfitrión de teléfono»: los ordenadores que usen la API (con la clave que les des) y los teléfonos que emparejes ven tus mensajes y las respuestas. Nada pasa por el desarrollador ni por ningún relé; el servidor escucha solo en una dirección privada (Wi-Fi o VPN), nunca en datos móviles. Si cambia la dirección del teléfono anfitrión, el Cliente remoto lo busca en la red Wi-Fi o Ethernet donde lo vio por última vez (la misma /24 que la dirección guardada, en el puerto guardado; primero al minuto, luego cada 5 y 30 minutos) y solo habla con el teléfono cuya clave coincide con la huella guardada; nada sale de tu red. El tráfico entre teléfonos va cifrado de extremo a extremo (TLS 1.3, ambos teléfonos se identifican con claves que no salen de ellos); la API para ordenadores usa HTTPS por defecto, y HTTP sin cifrar solo si lo activas, con un aviso. |
| **Estado de la red (siempre)** | nadie: se queda en el teléfono | la app solo le pregunta a Android si hay conexión a internet (para no buscar en la web sin ella); no se lee ningún nombre de red, dirección ni historial. |
| **Cámara (opcional)** | nadie: se queda en el teléfono | solo cuando pulsas «Escanear el código QR» en el modo Cliente remoto, para leer el código de emparejamiento del teléfono anfitrión. La imagen no se graba, ni se guarda ni se envía a ningún sitio. El permiso se pide en ese momento y puedes rechazarlo (puedes pegar el código en su lugar). |
| **Micrófono (opcional)** | nadie: se queda en el teléfono | solo mientras pulsas el botón del micrófono del chat en la app para dictar. El sonido se convierte en texto en el teléfono con el modelo de voz y no se guarda ni se envía; solo aparece el texto en el cuadro del mensaje. El permiso se pide en ese momento y puedes rechazarlo. |
| Denuncia de contenido | un formulario de Google del desarrollador (`docs.google.com`) | solo si pulsas «Enviar» en una denuncia y confirmas; ver abajo |
| Complemento NPU de texto (solo edición GitHub; la edición de Google Play no tiene esa descarga) | GitHub (releases de llama.cpp) | solo cuando pulsas «Descargar el complemento del NPU» |

## Filtros de contenido y denuncias

- Los filtros de contenido funcionan **en el teléfono**: no se envía nada a ningún sitio para comprobarlo. Son reglas de palabras clave (inglés y español, con algunas palabras de francés, portugués y alemán) y una revisión de las fotos con el modelo de visión del teléfono. Detienen los casos claros, también pueden detener alguna petición inocente y no son una garantía.
- La protección contra el contenido sexual con menores (incluida la revisión de cada foto que se envía para editarla) está **siempre activada** y no se puede desactivar. En la edición de Google Play todos los filtros están siempre activados.
- **Denuncias de contenido:** «Denunciar esto» bajo una respuesta (o `/report`) guarda una denuncia **en tu teléfono**: el texto de tu petición, la respuesta o el prompt que se dibujó, y tu nota. Nunca la imagen ni el vídeo. Al guardarla no se envía nada.
  En la app (Avanzado → Denuncias) puedes leerla, borrarla o **enviarla al desarrollador**. Al pulsar «Enviar», la app te muestra exactamente qué se enviará y solo lo envía cuando confirmas:
  el motivo que elijas, tu descripción, la versión y edición de la app, si los filtros estaban activos, el nombre del modelo, opcionalmente el texto de tu petición y de la respuesta (puedes desmarcarlo) y opcionalmente el correo que escribas si quieres respuesta.
  No envía imágenes, vídeos ni identificadores del dispositivo.
- **Qué hace el desarrollador con una denuncia:** la lee para mejorar los filtros y la seguridad de la app y cumplir la política de Google Play sobre contenido generado por IA. Base legal: tu consentimiento (pulsas «Enviar»). No se comparte con nadie salvo Google, que aloja el formulario. Las denuncias se conservan solo mientras hacen falta para eso, normalmente no más de 12 meses, y se borran antes si lo pides.

## Tus opciones y derechos

- Todo lo que está en el teléfono es tuyo: borra el chat, las denuncias, los modelos o la app entera cuando quieras.
- Para ver o borrar una denuncia que enviaste, o para preguntar cualquier cosa sobre tus datos, escribe a **latas.support@gmail.com** (indica la fecha y, si puedes, el texto que enviaste). El desarrollador responderá y borrará lo que encuentre.
- Telegram, Hugging Face, Google, DuckDuckGo, Wikipedia y GitHub tienen sus propias políticas de privacidad para los datos que reciben.

## Niños

LATAS no está dirigida a niños y es para adultos. Rechaza el contenido sexual con menores y no edita ni anima fotos en las que salgan niños.

## Cambios

Si esta política cambia, la nueva versión sustituye a esta página con una fecha nueva. La app muestra la política en Avanzado → Política de privacidad.
