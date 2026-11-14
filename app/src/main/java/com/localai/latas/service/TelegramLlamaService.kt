package com.localai.latas.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.localai.latas.bot.AgentOrchestrator
import com.localai.latas.bot.CommandProcessor
import com.localai.latas.bot.TelegramBotEngine
import com.localai.latas.db.AppDatabase
import com.localai.latas.llama.LlamaApiClient
import com.localai.latas.llama.ModelManager
import com.localai.latas.memory.AdvancedMemoryManager
import com.localai.latas.voice.VoiceManager
import com.localai.latas.voice.WhisperEngine
import com.localai.latas.voice.WhisperModelInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

class TelegramLlamaService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
    // Lazy: System.loadLibrary runs at first access, inside onStartCommand,
    // so a missing native library can be reported instead of crashing the app.
    private val llamaClient by lazy { LlamaApiClient() }
    private val whisperEngine by lazy { WhisperEngine() }
    private var botEngine: TelegramBotEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)
        val modelsDir = File(filesDir, "models")

        val botToken = intent?.getStringExtra("BOT_TOKEN")
            ?: prefs.getString("BOT_TOKEN", "")
            ?: ""
        val chatId = intent?.getLongExtra("CHAT_ID", 0L)
            ?: prefs.getLong("CHAT_ID", 0L)
        val modelPath = intent?.getStringExtra("MODEL_PATH")
            ?: prefs.getString("SELECTED_MODEL", null)?.let { File(modelsDir, it).absolutePath }
            ?: ""
        val mmprojPath = intent?.getStringExtra("MMPROJ_PATH")
            ?: prefs.getString("SELECTED_MMPROJ", null)?.let { File(modelsDir, it).absolutePath }
        val whisperInstaller = WhisperModelInstaller(modelsDir)

        acquireWakeLock()
        updateLiveState("⏳ Cargando modelo GGUF en memoria...", true)
        startForegroundNotification("Cargando modelo GGUF en memoria...")

        if (botToken.isBlank() || chatId == 0L || modelPath.isBlank()) {
            val msg = "⚠️ Faltan credenciales o modelo configurado."
            updateNotification(msg)
            updateLiveState(msg, false)
            stopSelf()
            return START_NOT_STICKY
        }

        serviceScope.launch {
            // Voice-to-text: auto-install the Whisper model on first run, then load it.
            var whisperLoaded = false
            try {
                var whisperFile = whisperInstaller.findInstalledModel()
                if (whisperFile == null) {
                    updateLiveState("⏳ Descargando modelo de voz Whisper (${WhisperModelInstaller.WHISPER_TINY_SIZE_MB} MB)...", true)
                    updateNotification("Descargando modelo de voz Whisper...")
                    val download = whisperInstaller.ensureInstalled { percent ->
                        if (percent % 10 == 0) {
                            updateNotification("Descargando voz Whisper: $percent%")
                        }
                    }
                    whisperFile = download.getOrNull()
                    if (whisperFile == null) {
                        android.util.Log.w("TelegramLlamaService", "Descarga de Whisper falló: ${download.exceptionOrNull()?.message}")
                    }
                }
                if (whisperFile != null) {
                    whisperLoaded = whisperEngine.loadModel(whisperFile.absolutePath)
                }
            } catch (t: Throwable) {
                // Covers UnsatisfiedLinkError too: voice is optional, keep going without it.
                android.util.Log.w("TelegramLlamaService", "Whisper no disponible: ${t.message}")
            }

            val loadResult = try {
                llamaClient.loadModel(
                    modelPath = modelPath,
                    mmprojPath = mmprojPath,
                    nCtx = 4096
                )
            } catch (t: Throwable) {
                Result.failure(IllegalStateException("Librería nativa no disponible: ${t.message}"))
            }
            loadResult.onSuccess { statusCode ->
                val modelName = File(modelPath).name
                val tags = mutableListOf<String>()
                if (statusCode == "OK" && !mmprojPath.isNullOrBlank()) tags.add("Visión")
                if (whisperLoaded) tags.add("Voz")
                val extraTag = if (tags.isNotEmpty()) " + ${tags.joinToString("/")}" else ""

                val activeText = "✅ Activo ($modelName$extraTag) - Escuchando Telegram"
                updateNotification("Activo: $modelName$extraTag")
                updateLiveState(activeText, true)

                val db = AppDatabase.getDatabase(applicationContext)
                val memoryManager = AdvancedMemoryManager(db.chatDao(), llamaClient)
                val modelManager = ModelManager(modelsDir)
                val orchestrator = AgentOrchestrator(llamaClient, memoryManager)
                val voiceManager = VoiceManager(botToken, cacheDir, whisperEngine)
                val commandProcessor = CommandProcessor(
                    memoryManager = memoryManager,
                    modelManager = modelManager,
                    llamaClient = llamaClient,
                    whisperEngine = whisperEngine
                ) {
                    stopSelf()
                }

                botEngine = TelegramBotEngine(
                    botToken = botToken,
                    allowedChatId = chatId,
                    cacheDir = cacheDir,
                    agentOrchestrator = orchestrator,
                    commandProcessor = commandProcessor,
                    voiceManager = voiceManager
                )
                botEngine?.start(serviceScope)
            }.onFailure { err ->
                val errorMsg = "❌ Error cargando Llama: ${err.message}"
                updateNotification(errorMsg)
                updateLiveState(errorMsg, false)
                stopSelf()
            }
        }

        return START_STICKY
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LATAS::InferenceWakeLock")
            wakeLock?.acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun updateLiveState(msg: String, running: Boolean) {
        isRunning = running
        lastStatusMessage = msg
        val intent = Intent(ACTION_STATUS_UPDATE).apply {
            setPackage(packageName)
            putExtra("STATUS_MSG", msg)
            putExtra("IS_RUNNING", running)
        }
        sendBroadcast(intent)
    }

    private fun startForegroundNotification(text: String) {
        val channelId = "latas_service_channel"
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(channelId, "LATAS AI Server", NotificationManager.IMPORTANCE_LOW)
        manager.createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("LATAS Servidor IA")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1001, notification)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        val notification = NotificationCompat.Builder(this, "latas_service_channel")
            .setContentTitle("LATAS Servidor IA")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
        manager.notify(1001, notification)
    }

    override fun onDestroy() {
        try { botEngine?.stop() } catch (_: Throwable) {}
        try { llamaClient.unload() } catch (_: Throwable) {}
        try { whisperEngine.release() } catch (_: Throwable) {}
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
        updateLiveState("Estado: Apagado", false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STATUS_UPDATE = "com.localai.latas.STATUS_UPDATE"
        @Volatile var isRunning: Boolean = false
        @Volatile var lastStatusMessage: String = "Estado: Apagado"
    }
}
