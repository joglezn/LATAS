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
            else -> "⚠️ Comandos disponibles: /reset, /clear, /compact, /stats, /bench, /recommend, /ls_models, /rm_model, /imagen, /img, /stop"
        }
    }

    fun isCommand(text: String): Boolean = text.trim().startsWith("/")
}
