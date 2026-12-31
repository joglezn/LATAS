// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.service

import com.localai.latas.tr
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
import com.localai.latas.bot.TelegramTransport
import com.localai.latas.db.AppDatabase
import com.localai.latas.llama.Accel
import com.localai.latas.llama.LlamaApiClient
import com.localai.latas.llama.ModelManager
import com.localai.latas.memory.AdvancedMemoryManager
import com.localai.latas.voice.VoiceManager
import com.localai.latas.voice.SpeechEngine
import com.localai.latas.voice.TinyAsrEngine
import com.localai.latas.voice.WhisperEngine
import com.localai.latas.voice.WhisperModelInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

class TelegramLlamaService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
    // Lazy: System.loadLibrary runs at first access, inside onStartCommand,
    // so a missing native library can be reported instead of crashing the app.
    private val llamaClient by lazy { LlamaApiClient() }
    private val whisperEngine by lazy { WhisperEngine() }
    private val tinyAsrEngine by lazy { TinyAsrEngine(applicationContext) }
    /** The voice engine of this run: TinyASR when the user chose it (and this build has it), else Whisper. */
    private var useTinyAsr = false
    private val speechEngine: SpeechEngine get() = if (useTinyAsr) tinyAsrEngine else whisperEngine
    private var botEngine: TelegramBotEngine? = null
    private var netHost: com.localai.latas.net.NetworkHost? = null
    private var remoteBridge: com.localai.latas.net.RemoteBridge? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Loads the text model. For the NPU an "attempt in progress" flag is stored first and cleared
     * when loading (which includes a short self-test run) finishes. If the process dies in
     * between, the flag survives and the next start turns the NPU off (see onStartCommand).
     */
    private suspend fun loadLlm(modelPath: String, mmprojPath: String?, accel: Accel, libDir: String): Result<String> {
        val prefs = getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)
        llamaClient.setForceVision(prefs.getBoolean(PREF_FORCE_VISION, false))
        if (accel == Accel.NPU) {
            // Share of the NPU memory estimate the planner may use (lowered after each crash, see onStartCommand): the native side reads it.
            val pct = prefs.getInt(PREF_NPU_BUDGET_PCT, com.localai.latas.image.NpuSupport.defaultNpuBudgetPct())
            try { android.system.Os.setenv("LATAS_NPU_BUDGET_PCT", pct.toString(), true) } catch (_: Throwable) {}
            prefs.edit().putBoolean(PREF_NPU_PENDING, true)
                .putString(PREF_NPU_LAST_ATTEMPT, "${File(modelPath).name} · NPU ${pct}% · ${com.localai.latas.image.NpuSupport.npuSessions()} sessions")
                .commit()
        }
        try {
            val loaded = llamaClient.loadModel(
                modelPath = modelPath,
                mmprojPath = mmprojPath?.takeIf { File(it).exists() },
                nCtx = 8192,   // a ceiling: the engine takes the largest of 8192/4096/… that fits the free RAM
                accel = accel,
                libDir = libDir,
                npuSessions = com.localai.latas.image.NpuSupport.npuSessions()
            )
            // The memory manager keeps as much history as the real window allows.
            if (loaded.isSuccess) com.localai.latas.memory.AdvancedMemoryManager.contextTokens = llamaClient.contextSize().takeIf { it > 0 } ?: 4096
            return loaded
        } finally {
            if (accel == Accel.NPU) prefs.edit().putBoolean(PREF_NPU_PENDING, false).commit()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        com.localai.latas.AppLog.start(this)
        android.util.Log.i("LATAS_SVC", "Servicio iniciado (onStartCommand)")
        enableOpenClKernelCache(this)
        val prefs = getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)
        com.localai.latas.bot.ContentGuard.configure(prefs)
        val modelsDir = File(filesDir, "models")

        val botToken = intent?.getStringExtra("BOT_TOKEN")
            ?: com.localai.latas.TokenStore.load(prefs)
        val chatId = intent?.getLongExtra("CHAT_ID", 0L)
            ?: prefs.getLong("CHAT_ID", 0L)
        // One connection at a time: Telegram, or the chat screen of the app (no token, no chat ID). A restart without an intent uses the saved mode.
        // The modes are exclusive: telegram, inapp, server (the model serves other phones and computers over the network), remote (this phone is the screen of another one).
        val mode = intent?.getStringExtra("MODE") ?: prefs.getString("CONNECTION_MODE", null)
            ?: if (com.localai.latas.TokenStore.load(prefs).isNotBlank()) "telegram" else "inapp"
        val inApp = mode == "inapp"
        val apiMode = mode == "server"      // API for computers (OpenAI / Anthropic style)
        val hostMode = mode == "host"       // phone host: another phone with LATAS is the chat screen
        val serverMode = apiMode || hostMode
        val remoteMode = mode == "remote"
        val noToken = inApp || serverMode || remoteMode
        val where = when (mode) {
            "inapp" -> tr("in the app chat", "en el chat de la app")
            "server" -> tr("as an API on the network", "como API en la red")
            "host" -> tr("for the other phone", "para el otro teléfono")
            "remote" -> tr("through the other phone", "a través del otro teléfono")
            else -> "Telegram"
        }
        if (inApp || remoteMode) com.localai.latas.bot.InAppChat.init(this)
        /** A status line to the place where the user reads: the app chat, Telegram, or nowhere (server mode: the screen of the app shows it). */
        fun say(msg: String, botToken: String, chatId: Long) {
            if (inApp) com.localai.latas.bot.InAppChat.addBot(msg) else if (!noToken) notifyTelegram(botToken, chatId, msg)
        }
        // With a null intent (START_STICKY restart) fall back to the last saved selection.
        val modelPath = intent?.getStringExtra("MODEL_PATH")
            ?: prefs.getString(PREF_MODEL_PATH, null)
            ?: ""
        val mmprojPath = if (intent != null) {
            intent.getStringExtra("MMPROJ_PATH")
        } else {
            prefs.getString(PREF_MMPROJ_PATH, null)
        }
        val whisperInstaller = WhisperModelInstaller(this)
        useTinyAsr = prefs.getBoolean(PREF_VOICE_TINYASR, false) && TinyAsrEngine.isBundled(this)
        // Native code falls back to the CPU if the chosen device fails.
        var accel = when {
            !com.localai.latas.image.NpuSupport.isSnapdragon() -> Accel.CPU   // GPU and NPU are only supported on Snapdragon
            prefs.getBoolean(PREF_NPU_TEXT, false) && !com.localai.latas.BuildConfig.EDITION_PLAY -> Accel.NPU
            prefs.getBoolean(PREF_GPU_ACCEL, false) -> Accel.GPU
            else -> Accel.CPU
        }
        if (accel == Accel.NPU && prefs.getBoolean(PREF_NPU_PENDING, false)) {
            // The previous NPU attempt never finished: the process died while loading or testing the model there (the NPU backend aborts the
            // app on some failures). Instead of giving up at once, retry with a smaller share of the model on the NPU (the rest stays on the CPU),
            // and turn the NPU off only when even that keeps failing. The note under the switch says how the last run ended.
            val why = com.localai.latas.AppLog.lastExitSummary(this)
            val last = prefs.getString(PREF_NPU_LAST_ATTEMPT, "") ?: ""
            val oldPct = prefs.getInt(PREF_NPU_BUDGET_PCT, com.localai.latas.image.NpuSupport.defaultNpuBudgetPct())
            val newPct = oldPct * 6 / 10
            android.util.Log.w("LATAS_SVC", "El intento anterior de usar el NPU no terminó (la app se cerró): $last · $why · presupuesto $oldPct% → $newPct%")
            val detail = tr("Last attempt: $last. How the app ended: ${why.ifEmpty { "unknown" }}.", "Último intento: $last. Cómo terminó la app: ${why.ifEmpty { "desconocido" }}.")
            if (newPct >= 25) {
                prefs.edit().putBoolean(PREF_NPU_PENDING, false).putInt(PREF_NPU_BUDGET_PCT, newPct)
                    .putString(PREF_NPU_NOTE, tr("The app closed while loading the model on the NPU. Trying again with less of the model on the NPU ($newPct% of the estimate). $detail", "La app se cerró al cargar el modelo en el NPU. Reintento con menos modelo en el NPU ($newPct% de la estimación). $detail"))
                    .commit()
            } else {
                prefs.edit().putBoolean(PREF_NPU_TEXT, false).putBoolean(PREF_NPU_PENDING, false).putInt(PREF_NPU_BUDGET_PCT, com.localai.latas.image.NpuSupport.defaultNpuBudgetPct())
                    .putString(PREF_NPU_NOTE, tr("The app closed again while loading the model on the NPU, so it has been turned off. $detail", "La app se cerró otra vez al cargar el modelo en el NPU, así que se ha desactivado. $detail"))
                    .commit()
                accel = if (prefs.getBoolean(PREF_GPU_ACCEL, false)) Accel.GPU else Accel.CPU
            }
        }
        val chosenAccel = accel
        // The NPU text backend is llama.cpp's Hexagon plugin, downloaded to the app's data folder (NpuKernels); the NPU also reads
        // its kernels from there.
        val libDir = com.localai.latas.llama.NpuKernels.installedDirOrNull(this)?.absolutePath ?: applicationInfo.nativeLibraryDir

        acquireWakeLock()
        updateLiveState(tr("⏳ Loading the model into memory…", "⏳ Cargando el modelo en memoria…"), true)
        startForegroundNotification(tr("Loading the GGUF model into memory...", "Cargando modelo GGUF en memoria..."))

        if (remoteMode) {
            // No model here: this phone is only the screen. The bridge talks to the host over the encrypted link.
            val bridge = com.localai.latas.net.RemoteBridge(applicationContext, com.localai.latas.net.NetStore(prefs))
            remoteBridge = bridge
            bridge.start(serviceScope)
            val t = tr("Connected as the screen of another phone", "Funcionando como pantalla de otro teléfono")
            updateNotification(t); updateLiveState(t, true)
            return START_STICKY
        }
        if ((!noToken && (botToken.isBlank() || chatId == 0L)) || modelPath.isBlank()) {
            val msg = tr("⚠️ The credentials or the model are not set.", "⚠️ Faltan credenciales o modelo configurado.")
            updateNotification(msg)
            updateLiveState(msg, false)
            stopSelf()
            return START_NOT_STICKY
        }

        serviceScope.launch {
            // 1) Load the LLM first so the bot can answer as soon as possible.
            //    (Previously the Whisper download ran first and could stall or
            //    delay startup indefinitely on slow / blocked networks.)
            val modelFile = File(modelPath)
            val loadResult = if (!modelFile.exists()) {
                Result.failure(IllegalStateException(tr("The model file does not exist: ${modelFile.name}. Import it again.", "No existe el archivo del modelo: ${modelFile.name}. Vuelve a importarlo.")))
            } else {
                try {
                    loadLlm(modelPath, mmprojPath, chosenAccel, libDir)
                } catch (t: Throwable) {
                    // Errors thrown in LlamaApiClient's static init arrive wrapped in ExceptionInInitializerError.
                    // A second attempt gives NoClassDefFoundError -> ExceptionInInitializerError -> real cause, so walk the chain.
                    val msg = generateSequence(t) { it.cause }.mapNotNull { it.message }.lastOrNull()
                    Result.failure(IllegalStateException(msg ?: tr("Native library not available: $t", "Librería nativa no disponible: $t")))
                }
            }

            val statusCode = loadResult.getOrElse { err ->
                val errorMsg = tr("❌ Error loading Llama: ${err.message}", "❌ Error cargando Llama: ${err.message}")
                android.util.Log.e("TelegramLlamaService", errorMsg, err)
                updateNotification(errorMsg)
                updateLiveState(errorMsg, false)
                say(errorMsg, botToken, chatId)
                stopSelf()
                return@launch
            }

            val modelName = modelFile.name
            val visionTag = if (statusCode == "OK" && !mmprojPath.isNullOrBlank()) tr(" + Vision", " + Visión") else ""
            val device = llamaClient.backendInfo().substringBefore(' ').let { if (it == "GPU" || it == "NPU") it else "CPU" }
            val activeText = tr("✅ ${modelFile.nameWithoutExtension}$visionTag · $device · listening $where", "✅ ${modelFile.nameWithoutExtension}$visionTag · $device · escuchando $where")
            updateNotification(tr("Active: $modelName$visionTag", "Activo: $modelName$visionTag"))
            updateLiveState(activeText, true)

            val db = AppDatabase.getDatabase(applicationContext)
            if (prefs.getBoolean(PREF_WIPE_MEMORY_ON_START, false)) {
                AdvancedMemoryManager.wipeAll(db)
                android.util.Log.i("LATAS_SVC", "Memoria borrada al iniciar (opción de pruebas)")
            }
            val memoryManager = AdvancedMemoryManager(db, llamaClient, com.localai.latas.knowledge.KnowledgeStore(applicationContext, db))
            val modelManager = ModelManager(modelsDir, com.localai.latas.llama.SharedModels.searchDirs(applicationContext))
            val orchestrator = AgentOrchestrator(llamaClient, memoryManager, highEffort = { prefs.getBoolean(PREF_HIGH_EFFORT, false) })
            val voiceManager = VoiceManager(botToken, cacheDir, speechEngine)
            val commandProcessor = CommandProcessor(
                memoryManager = memoryManager,
                modelManager = modelManager,
                llamaClient = llamaClient,
                speechEngine = speechEngine,
                thermalStatus = { thermalStatusLabel() },
                imageSchedule = { imageScheduleOf(prefs) },
                setImageSchedule = { v -> prefs.edit().putString(PREF_IMAGE_SCHEDULE, if (v == 2) "uniform" else "ays").apply() }
            ) {
                stopSelf()
            }

            // Server mode: the two network listeners start now that the model is loaded.
            var linkTransport: com.localai.latas.bot.ChatTransport? = null
            if (serverMode) {
                acquireWifiLock()
                val nh = com.localai.latas.net.NetworkHost(prefs, cacheDir, llamaClient) { android.util.Log.i("LATAS_NET", it) }
                val err = nh.start(withApi = apiMode, withLink = hostMode)
                if (err != null) {
                    updateNotification(err); updateLiveState("❌ $err", false)
                    stopSelf(); return@launch
                }
                netHost = nh
                com.localai.latas.net.NetworkHost.status.value.let { st ->
                    val addr = (st.apiUrl ?: st.linkAddress).orEmpty().substringAfter("://")
                    updateNotification(if (hostMode) tr("Phone host on $addr", "Anfitrión de teléfono en $addr") else tr("API for computers on $addr", "API para ordenadores en $addr"))
                }
                if (hostMode) {
                    linkTransport = com.localai.latas.bot.RemoteSessionTransport(nh.appHost, cacheDir)
                    // The other phone can open the document behind a source of an answer: it asks this phone for the passage and the original file.
                    val ks = memoryManager.knowledgeStore
                    if (ks != null) nh.appHost.sourceProvider = { id ->
                        kotlinx.coroutines.runBlocking { ks.chunk(id) }?.let { (c, d) -> ks.fileOf(d.id).let { f -> com.localai.latas.net.SourceInfo(d.name, c.page, c.text, f?.extension == "pdf", f) } }
                    }
                }
                updateLiveState(activeText + " · " + (com.localai.latas.net.NetworkHost.status.value.apiUrl ?: ""), true)
            }
            if (serverMode && linkTransport == null) {
                // Only the API for computers is on: there is no chat to run, the model just answers the API.
                android.util.Log.i("LATAS_SVC", "Servidor de red activo (solo API), sin chat")
                return@launch
            }
            botEngine = TelegramBotEngine(
                transport = linkTransport ?: if (inApp) com.localai.latas.bot.InAppTransport(cacheDir) else TelegramTransport(botToken, cacheDir),
                allowedChatId = chatId,
                cacheDir = cacheDir,
                agentOrchestrator = orchestrator,
                commandProcessor = commandProcessor,
                voiceManager = voiceManager,
                imageGenerator = com.localai.latas.image.ImageGenerator(),
                imageSelection = {
                    com.localai.latas.image.ImageModelManager(this@TelegramLlamaService).currentSelection()
                },
                showSpeed = { prefs.getBoolean(PREF_SHOW_SPEED, true) },
                autoWeb = { prefs.getBoolean(PREF_AUTO_WEB, true) },
                online = { com.localai.latas.net.Online.isAvailable(applicationContext) },
                ensureDecoder = { v ->
                    val m = com.localai.latas.image.ImageModelManager(this@TelegramLlamaService)
                    if (m.ensureDecoderNow(v)) m.decoderFile(v) else null
                },
                ensureNpuEncoder = { size -> com.localai.latas.image.ImageModelManager(this@TelegramLlamaService).ensureNpuEncoder(size) },
                imageGpu = { prefs.getBoolean(PREF_IMAGE_GPU, false) && com.localai.latas.image.NpuSupport.isSnapdragon() },
                imageSchedule = { imageScheduleOf(prefs) },
                downloadsActive = { downloadsRunning() },
                setCpuBusy = { busy -> llamaClient.setCpuBusy(busy) },
                reports = com.localai.latas.bot.ReportStore(File(filesDir, "reports")),
                maskDir = File(filesDir, "masks"),
                unloadLlm = { llamaClient.unload() },
                reloadLlm = { loadLlm(modelPath, mmprojPath, chosenAccel, libDir) }
            )
            botEngine?.start(serviceScope)
            android.util.Log.i("LATAS_SVC", "Bot iniciado (chat $chatId, modelo $modelName$visionTag)")
            val backend = llamaClient.backendInfo()
            android.util.Log.i("LATAS_SVC", "Ejecución del modelo: $backend")
            val readyMsg = tr("✅ LATAS is active with $modelName$visionTag ($backend). You can write to me now.", "✅ LATAS activo con $modelName$visionTag ($backend). Ya puedes escribirme.")
            say(readyMsg, botToken, chatId)
            // Vision was asked for but the engine could not turn it on: say why now, not at the first photo.
            if (statusCode == "OK_NO_VISION" && !mmprojPath.isNullOrBlank()) {
                val why = llamaClient.visionReason()
                if (why.isNotBlank()) {
                    val warn = tr("⚠️ Vision is NOT active: $why", "⚠️ La visión NO está activa: $why")
                    updateNotification(warn); updateLiveState(warn, true); say(warn, botToken, chatId)
                }
            }

            // 2) Voice-to-text: the Whisper model ships in the APK (copied out once). Voice notes only come from Telegram, so the in-app chat skips it.
            if (mode == "telegram") launch {
                try {
                    val voiceOk = if (useTinyAsr) {
                        tinyAsrEngine.load()
                    } else {
                        val install = whisperInstaller.ensureInstalled()
                        val whisperFile = install.getOrNull()
                        if (whisperFile == null) {
                            android.util.Log.w("TelegramLlamaService", "Whisper no disponible: ${install.exceptionOrNull()?.message}")
                        }
                        whisperFile != null && whisperEngine.loadModel(whisperFile.absolutePath)
                    }
                    if (voiceOk) {
                        updateNotification(tr("Active: $modelName$visionTag + Voice", "Activo: $modelName$visionTag + Voz"))
                        updateLiveState(tr("✅ ${modelFile.nameWithoutExtension}$visionTag + Voice · listening $where", "✅ ${modelFile.nameWithoutExtension}$visionTag + Voz · escuchando $where"), true)
                    } else {
                        updateNotification(tr("Active: $modelName$visionTag", "Activo: $modelName$visionTag"))
                    }
                } catch (t: Throwable) {
                    // Covers UnsatisfiedLinkError too: voice is optional, keep going without it.
                    android.util.Log.w("TelegramLlamaService", "Whisper no disponible: ${t.message}")
                }
            }
        }

        return START_STICKY
    }

    /** Best-effort status message to the owner's Telegram chat. */
    private fun notifyTelegram(botToken: String, chatId: Long, text: String) {
        try {
            val payload = org.json.JSONObject().apply {
                put("chat_id", chatId)
                put("text", text.take(4000))
            }
            val body = payload.toString().toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$botToken/sendMessage")
                .post(body)
                .build()
            OkHttpClient().newCall(req).execute().close()
        } catch (t: Throwable) {
            android.util.Log.w("TelegramLlamaService", "No se pudo notificar por Telegram: ${t.message}")
        }
    }

    /** Keeps the Wi-Fi radio awake while the server runs, so that the phone still answers with the screen off. */
    private fun acquireWifiLock() {
        if (wifiLock != null) return
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            val kind = if (android.os.Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(kind, "LATAS::NetWifiLock").apply { setReferenceCounted(false); acquire() }
        } catch (_: Throwable) {}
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
            .setContentTitle(tr("LATAS AI Server", "LATAS Servidor IA"))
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
            .setContentTitle(tr("LATAS AI Server", "LATAS Servidor IA"))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
        manager.notify(1001, notification)
    }

    // Lifecycle lines so a log shows who stopped the service (the system, the user or the app itself).
    /** One of this app's downloads (models) is pending or running in the system DownloadManager. */
    private fun downloadsRunning(): Boolean = try {
        val dm = getSystemService(android.app.DownloadManager::class.java)
        dm.query(
            android.app.DownloadManager.Query().setFilterByStatus(
                android.app.DownloadManager.STATUS_RUNNING or android.app.DownloadManager.STATUS_PENDING
            )
        )?.use { it.count > 0 } ?: false
    } catch (_: Exception) {
        false
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        android.util.Log.w("LATAS_SVC", "onTrimMemory nivel $level")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        android.util.Log.w("LATAS_SVC", "onLowMemory")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        android.util.Log.w("LATAS_SVC", "onTaskRemoved (la app se quitó de recientes)")
    }

    override fun onDestroy() {
        android.util.Log.w("LATAS_SVC", "onDestroy: el servicio se detiene")
        try { botEngine?.stop() } catch (_: Throwable) {}
        try { netHost?.stop() } catch (_: Throwable) {}
        try { remoteBridge?.stop() } catch (_: Throwable) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Throwable) {}
        try { llamaClient.unload() } catch (_: Throwable) {}
        try { whisperEngine.release() } catch (_: Throwable) {}
        try { if (useTinyAsr) tinyAsrEngine.release() } catch (_: Throwable) {}
        if (wakeLock?.isHeld == true) {
            wakeLock?.release()
        }
        // Keep a startup error visible in the app instead of overwriting it with tr("Off", "Apagado").
        val last = lastStatusMessage
        if (last.startsWith("❌") || last.startsWith("⚠️")) {
            updateLiveState(last, false)
        } else {
            updateLiveState(tr("Status: Off", "Estado: Apagado"), false)
        }
        serviceScope.cancel()
        super.onDestroy()
        if (exitProcessOnDestroy) {
            exitProcessOnDestroy = false
            // The user stopped the server: leave nothing behind. The model, the NPU session (the DSP keeps its memory mappings while the process lives),
            // the allocator's free memory and the cache folder all go with the process; the log file is kept.
            try { cacheDir.listFiles()?.filter { it.name != "latas-log.txt" }?.forEach { it.deleteRecursively() } } catch (_: Throwable) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STATUS_UPDATE = "com.localai.latas.STATUS_UPDATE"
        @Volatile var isRunning: Boolean = false
        /** Set by the app's Stop button only (not by errors): when the service ends, clean the cache folder and end the whole process, so no RAM or NPU session stays held. */
        @Volatile var exitProcessOnDestroy: Boolean = false
        /** Language-neutral at start: the app draws "off" itself (a tr() here would freeze the language of the first moment). */
        @Volatile var lastStatusMessage: String = "Status: Off"

        /** Keep the vision projector even when the free RAM is short (the app may be closed by Android). */
        const val PREF_FORCE_VISION = "FORCE_VISION"
        const val PREF_MODEL_PATH = "MODEL_PATH"
        const val PREF_MMPROJ_PATH = "MMPROJ_PATH"
        const val PREF_GPU_ACCEL = "GPU_ACCEL"
        /** Text model on the Hexagon NPU (llama.cpp ggml-hexagon); excludes PREF_GPU_ACCEL. */
        const val PREF_NPU_TEXT = "NPU_TEXT"
        /** Voice notes with TinyASR (Telegram, Apache-2.0) instead of Whisper; only offered when the APK has it. Off by default. */
        const val PREF_VOICE_TINYASR = "VOICE_TINYASR"
        /** Add the speed and device of each answer at the end of the reply (testing aid, on by default). */
        const val PREF_SHOW_SPEED = "SHOW_SPEED"
        /** Search the web by itself when a question needs current information (on by default). */
        const val PREF_AUTO_WEB = "AUTO_WEB_SEARCH"
        /** High effort: a second pass of the model checks answers that rest on web pages or documents (off by default; costs one more generation). */
        const val PREF_HIGH_EFFORT = "HIGH_EFFORT"
        /** Draw with the GPU (OpenCL) on the CPU image models; separate from the text model's GPU setting. */
        const val PREF_IMAGE_GPU = "IMAGE_GPU"
        /** NPU XL sampling schedule: "ays" (default, Align Your Steps) or "uniform" (evenly spaced timesteps). Read at every picture, so a change applies at once. */
        const val PREF_IMAGE_SCHEDULE = "IMAGE_SCHEDULE"
        /** The setting as the engine takes it: 1 = AYS, 2 = uniform. */
        fun imageScheduleOf(p: android.content.SharedPreferences): Int = if (p.getString(PREF_IMAGE_SCHEDULE, "ays") == "uniform") 2 else 1
        /** True while an NPU model load is running; still true at the next start = the app died there. */
        const val PREF_NPU_PENDING = "NPU_TEXT_PENDING"
        const val PREF_NPU_BUDGET_PCT = "NPU_TEXT_BUDGET_PCT2"
        const val PREF_NPU_LAST_ATTEMPT = "NPU_TEXT_LAST_ATTEMPT"
        /** Why the NPU was switched off automatically (shown in the app). */
        const val PREF_NPU_NOTE = "NPU_TEXT_NOTE"
        /** Testing aid: start every server run with empty conversation memory. */
        const val PREF_WIPE_MEMORY_ON_START = "WIPE_MEMORY_ON_START"
    }

    /** Android's thermal state (API 29+); throttling makes speed measurements meaningless. */
    private fun thermalStatusLabel(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return tr("unknown", "desconocido")
        val pm = getSystemService(PowerManager::class.java) ?: return tr("unknown", "desconocido")
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> tr("normal", "normal")
            PowerManager.THERMAL_STATUS_LIGHT -> tr("warm", "templado")
            PowerManager.THERMAL_STATUS_MODERATE -> tr("hot (moderate throttling)", "caliente (limitación moderada)")
            PowerManager.THERMAL_STATUS_SEVERE -> tr("very hot (heavy throttling)", "muy caliente (limitación fuerte)")
            else -> tr("critical", "crítico")
        }
    }
}

/**
 * The OpenCL backend can save the compiled GPU kernels and skip compiling them the next time (one
 * of the slow parts of loading a model on the GPU). Its default folder is the system temp
 * directory, which an app cannot write to on Android, so the cache stayed off; this gives it one
 * inside the app. Must run before the native libraries use OpenCL.
 */
internal fun enableOpenClKernelCache(context: android.content.Context) {
    try {
        val dir = java.io.File(context.filesDir, "cl-cache").apply { mkdirs() }
        android.system.Os.setenv("GGML_OPENCL_KERNEL_CACHE_DIR", dir.absolutePath, true)
    } catch (t: Throwable) {
        android.util.Log.w("LATAS_SVC", "No se pudo activar la caché de kernels OpenCL: ${t.message}")
    }
}
