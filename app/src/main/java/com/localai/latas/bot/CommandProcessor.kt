// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.bot

import com.localai.latas.llama.LlamaApiClient
import com.localai.latas.llama.ModelManager
import com.localai.latas.memory.AdvancedMemoryManager
import com.localai.latas.voice.WhisperEngine

class CommandProcessor(
    private val memoryManager: AdvancedMemoryManager,
    private val modelManager: ModelManager,
    private val llamaClient: LlamaApiClient,
    private val whisperEngine: WhisperEngine,
    /** Device temperature state, e.g. "normal" or "moderado"; a hot phone throttles and skews /bench. */
    private val thermalStatus: () -> String = { "desconocido" },
    private val serviceCallback: () -> Unit
) {
    suspend fun processCommand(sessionId: String, text: String): String {
        val command = text.trim().lowercase()
        return when {
            command.startsWith("/reset") -> {
                memoryManager.deleteFullSession(sessionId)
                "🔄 Sesión reseteada por completo."
            }
            command.startsWith("/clear") -> {
                memoryManager.clearRecentHistory(sessionId)
                "🧹 Historial reciente limpiado (resumen conservado)."
            }
            command.startsWith("/compact") -> {
                val ok = memoryManager.forceCompactHistory(sessionId)
                if (ok) "🗜️ Contexto compactado." else "ℹ️ No hay suficientes mensajes para compactar."
            }
            command.startsWith("/stats") -> {
                val loaded = if (llamaClient.isLoaded()) "Sí (Activo en RAM)" else "No"
                val vision = if (llamaClient.isVisionLoaded()) "Activa (mmproj cargado)" else "Inactiva"
                val voice = if (whisperEngine.isLoaded()) "Activo (Whisper cargado)" else "Inactivo"
                "📊 Estado LATAS:\n- Modelo LLM: $loaded\n- Ejecución: ${llamaClient.backendInfo()}\n- Memoria: ${memoryManager.describe(sessionId)}\n- Visión: $vision\n- Voz: $voice\n- Contexto: 4096 tokens (Reserva 2 GB)"
            }
            command.startsWith("/bench") -> {
                if (!llamaClient.isLoaded()) return "⚠️ No hay ningún modelo cargado."
                val before = thermalStatus()
                llamaClient.bench().fold(
                    onSuccess = { line ->
                        "⏱️ Benchmark (512 tokens de prompt + 64 generados)\n" +
                            "- Ejecución: ${llamaClient.backendInfo()}\n" +
                            "- $line\n" +
                            "- Temperatura del teléfono: $before → ${thermalStatus()}\n" +
                            "Para comparar GPU y CPU, repítelo con el teléfono frío y el interruptor de GPU cambiado."
                    },
                    onFailure = { "⚠️ Benchmark fallido: ${it.message}" }
                )
            }
            command.startsWith("/recommend") || command.startsWith("/modelos") -> {
                modelManager.getRecommendations()
            }
            command.startsWith("/ls_models") -> {
                modelManager.getModelsReport()
            }
            command.startsWith("/rm_model ") -> {
                val name = text.removePrefix("/rm_model ").trim()
                modelManager.deleteModel(name)
            }
            command.startsWith("/stop") -> {
                serviceCallback.invoke()
                "🛑 Apagando servidor LATAS..."
            }
            command.startsWith("/help") || command.startsWith("/start") -> HELP_MARKER
            else -> "⚠️ Comando desconocido. Escribe /help para ver todos."
        }
    }

    fun isCommand(text: String): Boolean = text.trim().startsWith("/")

    companion object {
        /** Returned for /help: the bot sends [HELP_HTML] instead (Telegram HTML, with collapsible sections). */
        const val HELP_MARKER = "\u0000help"

        /**
         * What every command does, as Telegram HTML: each group is an expandable quote (tap to open),
         * so the list stays short now that there are many commands.
         */
        val HELP_HTML = """📖 <b>Comandos de LATAS</b>
Toca cada grupo para ver qué hace cada comando.

🎨 <b>Imágenes</b>
<blockquote expandable><b>/imagen &lt;descripción&gt;</b>
El modelo de texto convierte tu idea en un prompt en inglés (más detallado) y la dibuja.
Ej: <code>/imagen un gato astronauta</code>

<b>/img &lt;prompt&gt;</b>
Dibuja EXACTAMENTE lo que escribes, sin reescribirlo. Si lo eliges del menú de Telegram o lo envías sin texto, el bot te contesta con una <b>plantilla lista para copiar</b> (con un negativo ya puesto). Opciones:
• <code>| negativo</code>: lo que no quieres (se suma al de serie). Para fotos y personas ya se añade solo <code>anime, cartoon, illustration, 3d render, painting, drawing, sketch, cgi, semi-realistic</code> (los modelos NPU tiran a anime); en /imagen, además, el prompt lleva la etiqueta <code>photo</code> y sin etiquetas de ilustración
• <code>--n 1-10</code>: variantes (cada una tarda lo suyo)
• <code>--seed N</code>: repetir una imagen
• <code>--refine</code>: una pasada extra de mejora general (+25 % de tiempo). <code>--refine N</code> o <code>--refine xN</code> (1-20): N pasadas, cada una desde un nivel de ruido algo menor (la primera repinta más, las últimas solo pulen). Cada pasada suma otro +25 %, así que x20 tarda unas 6 veces más que sin refine; solo en los modelos NPU. Más pasadas no es siempre mejor: con muchas la imagen puede quedar blanda
• <code>--x4</code>: ampliar a 2048 px (se envía como archivo)
• <code>--noup</code>: sin ampliar (512 px)
• <code>--art</code>: quieres un dibujo, anime, cartoon o pintura a propósito: sin las reglas de foto (el negativo anti-anime y la etiqueta <code>photo</code>). Pedirlo con palabras (anime, cartoon, ilustración, acuarela, 3D…) también lo desactiva. Vale en <code>/img</code> y en <code>/imagen</code>
• <code>--free</code>: sin las reglas por defecto
• <code>--cfg X</code>: (RV/DS/Z) guía 1-4; con 1.5-2 cuenta el prompt negativo (mejor anatomía), el doble de tiempo
• <code>--size N</code>: (RV/DS/Z) tamaño 512-1024
• <code>--gpu</code> / <code>--cpu</code>: dibuja en la GPU o en la CPU esta vez (RV/DS/Z). Por defecto manda la casilla «Dibujar en la GPU» de la app (independiente de la GPU del texto); Z-Image usa la GPU siempre, salvo con <code>--cpu</code>
• <code>--strength 0.1-1</code>: solo con una foto, ver «Fotos»
• <code>--vary</code>: añade al azar ángulo, luz, clima y paleta al prompt, para que la misma petición no dé siempre la misma imagen. <code>/imagen</code> con Z-Image ya lo hace solo (<code>--novary</code> en /img lo desactiva): Z-Image Turbo es un modelo destilado que apenas varía con la semilla
• <code>--nocache</code>: (Z) sin la caché de pasos, que está activada por defecto
• <code>--steps N</code>: pasos de muestreo (RV/DS 1-6, por defecto 5/4; Z 2-12, por defecto 5; NPU 8-50). Más pasos, más detalle y más tiempo
Por defecto: sin objetos inventados ni flotantes, y proporciones coherentes con el estilo que pidas (anatomía de anime en un anime, de dragón en un dragón, un cuerpo musculoso creíble…). Las proporciones humanas realistas solo se exigen en peticiones fotográficas. <code>--free</code> lo desactiva todo.
Las imágenes se amplían a 1024 px con Real-ESRGAN en el NPU.
Ej: <code>/img red fox, snow, 85mm photo | blurry --n 3 --refine x4</code></blockquote>

📷 <b>Fotos: analizar, variar y vídeo</b>
<blockquote expandable>Envía una <b>foto</b> (como foto normal de Telegram, no como archivo) y lo que escribas en el <b>pie</b> decide qué hace:

• <b>Sin comando</b> (o con una pregunta): el modelo con visión la mira y responde. Hace falta un modelo con visión (Qwen3-VL, Qwen3.5, Gemma 4).
• <b>/img o /imagen</b> + descripción: dibuja una variación a partir de tu foto (imagen a imagen). Ej: <code>/img misma escena de noche, lluvia --strength 0.6</code>
  – <code>--strength 0.1-1</code> (por defecto 0.6): cuánto puede alejarse de tu foto. 0.3 = cambios pequeños (luz, color, estilo); 0.6 = conserva la composición pero cambia mucho; 0.9 = casi una imagen nueva. Cuanto más alto, más pasos y más tiempo.
  – La foto se recorta a un cuadrado centrado.
  – <b>No es una edición exacta</b>: no se puede pedir «quítale el sombrero». Es una variación guiada por tu texto; puede cambiar más de lo que quieres. Si no gusta, prueba otra fuerza o <code>--seed</code>.
  – Funciona con DreamShaper XL y Z-Image (CPU/GPU) y con los modelos NPU (SD 1.5, SD 2.1, DreamShaper 8). Con los NPU se descarga una vez un pequeño codificador de imagen (≈ 42 MB) que solo se carga cuando envías una foto.
• <b>/video</b> + lo que debe pasar: la foto es el primer fotograma y se anima (ver «Vídeo»). Ej: <code>/video el barco avanza hacia la tormenta</code>
• <b>/videop</b> (con o sin tema): presentación sobre la foto: el modelo con visión la describe y el vídeo trata de ella; con <code>/videop el tema</code> trata del tema y la foto es la portada. La foto es siempre la diapositiva 1, sin dibujarla. Con <code>--base</code> también es el punto de partida de las demás imágenes (conserva colores y composición). Sin tema hace falta un modelo con visión.</blockquote>

💡 <b>Sin comandos</b>
<blockquote expandable>• Escribe normal y el modelo conversa; recuerda la conversación (con resumen automático).
• <b>Nota de voz</b>: la transcribe y responde.
• <b>Dibujar sin comando</b>: «dibuja un gato astronauta», «hazme una imagen de…», «draw a cat…» equivalen a /imagen.
• <b>Buscar sin comando</b>: «busca en internet…» equivale a /web; con la búsqueda automática, también cuando la pregunta es de actualidad.</blockquote>

🧭 <b>Qué modelo de imagen elegir</b> (en la app LATAS → «Generación de imágenes»)
<blockquote expandable>• <b>NPU SD 2.1 o DreamShaper 8</b>: unos segundos por imagen, 512 px (se amplía a 1024). La mejor opción para probar y para vídeos con muchas diapositivas. DreamShaper 8 debería dibujar mejores caras y manos; compáralos con el mismo prompt. SD 1.5 es el más rápido y flojo. Solo en móviles Snapdragon con NPU compatible.
• <b>RealVisXL Lightning</b> («RealVis (personas)»): fotorrealista, el mejor de los de CPU/GPU para personas y caras; 768 px, 5 pasos, varios minutos por imagen. Los modelos NPU y DreamShaper tienden al estilo ilustración/anime.
• <b>Z-Image Turbo</b>: la mejor anatomía y calidad, el más lento (con la GPU activada, mucho menos que en CPU).
• <b>DreamShaper XL Turbo</b>: buena calidad en CPU, 768 px, licencia que permite uso comercial.
• Los modelos NPU escriben mejor con prompts cortos en inglés, en forma de etiquetas; el bot ya los reescribe así con /imagen.
• Los modelos rápidos dibujan mal caras y manos de cerca: los vídeos evitan primeros planos de ellas.</blockquote>

🎬 <b>Vídeo</b>
<blockquote expandable><b>/video &lt;idea&gt;</b>
Vídeo corto y mudo con <b>pocos fotogramas por segundo</b>. El modelo de texto planifica una secuencia de imágenes de la misma escena que cambian poco de una a la siguiente (el sujeto avanza, la cámara se acerca, cambia la luz); el modelo de imágenes dibuja la primera y cada una de las siguientes partiendo de la anterior (imagen a imagen, misma semilla), y se unen con fundidos para que se vea fluido (10 fps de reproducción). Es como un stop-motion, no un vídeo de verdad.
• <code>--sec 2-10</code>: duración (por defecto 4 s)
• <code>--fps 1-4</code>: imágenes dibujadas por segundo (por defecto 2). Más fps = más fluido pero más imágenes que dibujar (4 s a 2 fps = 8 imágenes)
• <code>--strength 0.2-0.9</code>: cuánto cambia cada imagen respecto a la anterior (por defecto 0.55): bajo = movimiento suave pero la escena casi no avanza; alto = más movimiento pero se pierde coherencia
Con una foto y <code>/video</code> en el pie, la foto es el primer fotograma. Con un modelo NPU tarda unos minutos (necesita el codificador de imagen del NPU, descarga única); con los de CPU, varios minutos por imagen: mejor un modelo NPU. Evita caras y manos de cerca.
Ej: <code>/video un barco que navega hacia una tormenta --sec 6 --fps 2</code>

<b>/videop &lt;tema&gt;</b> (presentación)
Presentación en vídeo: el modelo de texto planifica las diapositivas (título, texto y qué imagen enseñar) y el modelo de imágenes dibuja cada una. Se envía un MP4 sin audio, con cada diapositiva el tiempo de leerla.
• <code>--slides 2-12</code>: fijar el número de diapositivas (sin esto lo decide el modelo según el tema, 4-10)
• <code>--sec 4-15</code>: fijar los segundos por diapositiva (sin esto cada una dura lo que se tarda en leer su texto, 5-15 s)
Ej: <code>/videop historia del café --slides 8 --sec 6</code>
Con el contenido ya preparado, escríbelo tú después del comando (sin que el modelo de texto lo invente):
<code>/videop --sec 6
TITULO_GENERAL: El café
ESTILO_VISUAL: flat illustration
DIAPOSITIVA 1
TITULO: Origen
TEXTO: El café nació en Etiopía.
IMAGEN: coffee plant, green hills
DIAPOSITIVA 2
…</code>
ESTILO_VISUAL e IMAGEN son opcionales: si falta IMAGEN la escribe el modelo de texto.
Con un modelo NPU tarda unos minutos; con los de CPU, varios minutos por diapositiva.</blockquote>

🔎 <b>Internet</b>
<blockquote expandable><b>/web &lt;consulta&gt;</b>
Busca en internet (DuckDuckGo, o Wikipedia si falla), lee las primeras páginas y el modelo responde citando las fuentes. También vale escribir «busca en internet …».
Con «Buscar en internet cuando haga falta» activado en la app, el bot busca solo: si la pregunta habla de algo actual (hoy, precio, noticias, resultados, el tiempo…) o, en otras preguntas, si el modelo decide que lo necesita.
Solo la consulta y las páginas abiertas salen del teléfono; la respuesta la escribe el modelo local.
Ej: <code>/web precio de la gasolina hoy en España</code></blockquote>

💬 <b>Conversación y memoria</b>
<blockquote expandable><b>/reset</b>: borra todo: historial y resumen.
<b>/clear</b>: borra los mensajes recientes pero conserva el resumen.
<b>/compact</b>: resume ahora la conversación para liberar contexto.</blockquote>

📊 <b>Estado y velocidad</b>
<blockquote expandable><b>/stats</b>: modelo cargado, dónde corre (CPU/GPU/NPU), memoria, visión y voz.
<b>/bench</b>: mide la velocidad del modelo (512 tokens de prompt + 64 generados).</blockquote>

📦 <b>Modelos</b>
<blockquote expandable><b>/recommend</b> (o /modelos): modelos recomendados para tu teléfono.
<b>/ls_models</b>: modelos descargados y su tamaño.
<b>/rm_model &lt;nombre&gt;</b>: borra un modelo descargado.</blockquote>

🛑 <b>Servidor</b>
<blockquote expandable><b>/stop</b>: apaga el servidor LATAS del teléfono (hay que volver a encenderlo desde la app).
<b>/help</b>: esta ayuda.</blockquote>

⚖️ <b>Licencias</b>: en la app, «Licencias y avisos». Cada modelo conserva su licencia; algunas restringen el uso comercial.
📜 LATAS by Jorge González Núñez (joglezn) · AGPL-3.0 · https://github.com/joglezn/LATAS · uso comercial cerrado: contacta antes con el autor
"""
    }
}
