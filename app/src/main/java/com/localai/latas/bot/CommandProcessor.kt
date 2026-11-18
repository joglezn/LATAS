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
            command.startsWith("/help") || command.startsWith("/start") -> HELP
            else -> "⚠️ Comando desconocido.\n\n$HELP"
        }
    }

    fun isCommand(text: String): Boolean = text.trim().startsWith("/")

    companion object {
        /** What every command does; shown by /help and for unknown commands. */
        const val HELP = """📖 Comandos de LATAS

🎨 Imágenes
/imagen <descripción>: el modelo de texto convierte tu idea en un prompt en inglés (más detallado) y la dibuja. Ej: /imagen un gato astronauta
/img <prompt>: dibuja EXACTAMENTE lo que escribes, sin reescribirlo. Opciones: "| negativo" (lo que no quieres, se suma al de serie), --n 1-4 (variantes), --seed N (repetir una imagen), --x4 (ampliar a 2048 px, se envía como archivo), --noup (sin ampliar), --refine (pasada extra de mejora general, +25 % de tiempo). En el NPU las imágenes se amplían a 1024 px con Real-ESRGAN. Ej: /img red fox, snow, 85mm photo | blurry --n 3

💬 Conversación y memoria
/reset: borra todo: historial y resumen.
/clear: borra los mensajes recientes pero conserva el resumen.
/compact: resume ahora la conversación para liberar contexto.

📊 Estado y velocidad
/stats: modelo cargado, dónde corre (CPU/GPU/NPU), memoria, visión y voz.
/bench: mide la velocidad del modelo (512 tokens de prompt + 64 generados).

📦 Modelos
/recommend (o /modelos): modelos recomendados para tu teléfono.
/ls_models: modelos descargados y su tamaño.
/rm_model <nombre>: borra un modelo descargado.

🛑 Servidor
/stop: apaga el servidor LATAS del teléfono (hay que volver a encenderlo desde la app).
/help: esta ayuda."""
    }
}
