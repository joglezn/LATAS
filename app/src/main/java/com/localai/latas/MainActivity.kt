// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CompoundButton
import android.widget.Filter
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.localai.latas.db.AppDatabase
import com.localai.latas.image.ImageModelManager
import com.localai.latas.image.ImageVariant
import com.localai.latas.image.NpuSupport
import com.localai.latas.llama.CatalogModel
import com.localai.latas.llama.DownloadState
import com.localai.latas.llama.ModelCatalog
import com.localai.latas.llama.SharedModels
import com.localai.latas.llama.ModelDownloader
import com.localai.latas.llama.ModelManager
import com.localai.latas.memory.AdvancedMemoryManager
import com.localai.latas.service.TelegramLlamaService
import com.localai.latas.voice.TinyAsrEngine
import com.localai.latas.voice.VoiceEngines
import com.localai.latas.voice.WhisperModelInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** An entry of the model dropdown: a catalog model or a user-imported GGUF. */
sealed class ModelOption {
    abstract val key: String
    abstract val title: String
    // final: otherwise the data classes generate their own toString(), which the dropdown shows.
    final override fun toString(): String = title

    data class Catalog(val model: CatalogModel) : ModelOption() {
        override val key get() = "catalog:${model.id}"
        override val title get() = model.displayName
    }

    data class Local(val file: File) : ModelOption() {
        override val key get() = "local:${file.name}"
        override val title get() = file.nameWithoutExtension
    }
}

class MainActivity : AppCompatActivity() {

    private lateinit var cardStatus: MaterialCardView
    private lateinit var viewStatusDot: View
    private lateinit var tvStatusTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var progressServer: LinearProgressIndicator
    private lateinit var btnToggleServer: MaterialButton

    private lateinit var actvModel: MaterialAutoCompleteTextView
    private lateinit var tvModelInfo: TextView
    private lateinit var progressDownload: LinearProgressIndicator
    private lateinit var btnDownload: MaterialButton
    private lateinit var btnDelete: MaterialButton
    private lateinit var btnOpenRepo: MaterialButton
    // Check boxes in the main screen (GPU / Visión / NPU / Imágenes).
    private lateinit var switchVision: CompoundButton
    private lateinit var switchGpu: CompoundButton
    private lateinit var switchNpuText: CompoundButton
    private lateinit var checkImage: CompoundButton
    private lateinit var cardImage: View
    private lateinit var tilMmproj: TextInputLayout
    private lateinit var actvMmproj: MaterialAutoCompleteTextView
    private lateinit var btnImportModel: MaterialButton
    private lateinit var btnShowFiles: MaterialButton
    private lateinit var btnReports: MaterialButton
    private lateinit var btnPrivacy: MaterialButton
    private lateinit var switchContentFilters: CompoundButton
    private lateinit var tvContentFilters: TextView
    private lateinit var btnNpuKernelsTest: MaterialButton
    private lateinit var tvNpuKernelsTest: TextView
    private lateinit var btnShowLicences: MaterialButton
    private lateinit var btnShowLog: MaterialButton

    private lateinit var tvImageStatus: TextView
    private lateinit var progressImage: LinearProgressIndicator
    private lateinit var btnImageDownload: MaterialButton
    private lateinit var btnImageDelete: MaterialButton
    private lateinit var imageManager: ImageModelManager
    private lateinit var toggleImageModel: com.google.android.material.chip.ChipGroup
    private var lastImageState: Any? = null

    private lateinit var tvMemoryStatus: TextView
    private lateinit var switchWipeOnStart: CompoundButton
    private lateinit var switchShowSpeed: MaterialSwitch
    private lateinit var switchForceVision: MaterialSwitch
    private lateinit var btnWipeMemory: MaterialButton

    private lateinit var tvWhisperStatus: TextView
    private lateinit var tvWhisperBadge: TextView

    private lateinit var etBotToken: TextInputEditText
    private lateinit var etChatId: TextInputEditText
    private lateinit var tvConnMode: TextView
    private lateinit var btnOpenChat: MaterialButton
    private lateinit var btnNetwork: MaterialButton
    private lateinit var tvConnConfigToggle: TextView
    private lateinit var llConnConfig: View

    private lateinit var prefs: SharedPreferences
    /** Keeps the NPU XL schedule checkbox in step with the preference when the Telegram command changes it. Held here: SharedPreferences keeps listeners weakly. */
    private var imageScheduleListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private lateinit var modelManager: ModelManager
    private lateinit var downloader: ModelDownloader
    private lateinit var whisperInstaller: WhisperModelInstaller

    private var options: List<ModelOption> = emptyList()
    private var selected: ModelOption? = null
    private var localMmprojs: List<File> = emptyList()
    private var selectedMmproj: File? = null
    private val downloadStates = mutableMapOf<String, DownloadState>()
    private val failures = mutableMapOf<String, String>()
    private lateinit var modelAdapter: ModelOptionAdapter

    /** Start the server automatically once the selected model finishes downloading. */
    private var startWhenDownloaded = false
    private var importing = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val statusMsg = intent?.getStringExtra("STATUS_MSG") ?: return
            renderServerState(intent.getBooleanExtra("IS_RUNNING", false), statusMsg)
        }
    }

    private val pickModelLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importModel(uri)
    }

    override fun onDestroy() {
        if (::prefs.isInitialized) imageScheduleListener?.let { prefs.unregisterOnSharedPreferenceChangeListener(it) }
        super.onDestroy()
    }

    private var sharedModelsGranted = false

    override fun onResume() {
        super.onResume()
        // Access to the shared models folder was just granted (or taken away): rebuild so the model lists use the right folders.
        if (SharedModels.enabled && ::prefs.isInitialized && SharedModels.granted() != sharedModelsGranted) recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        AppLog.start(this)
        setContentView(R.layout.activity_main)
        applyInsets()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        bindViews()

        prefs = getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)
        sharedModelsGranted = SharedModels.granted()
        if (SharedModels.enabled && !sharedModelsGranted) {
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("Shared models folder", "Carpeta de modelos compartida"))
                .setMessage(tr(
                    "This test build keeps its models in Downloads/LATAS/models so other test builds can use them too. Allow \"all files access\" on the next screen. Without it the models stay inside this app.",
                    "Esta versión de prueba guarda los modelos en Descargas/LATAS/models para que otras versiones de prueba los usen también. Permite el «acceso a todos los archivos» en la pantalla siguiente. Sin él, los modelos se quedan dentro de esta app."))
                .setPositiveButton(tr("Open settings", "Abrir ajustes")) { _, _ ->
                    try { startActivity(SharedModels.requestIntent(this)) } catch (_: Exception) { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                }
                .setNegativeButton(tr("Not now", "Ahora no"), null)
                .show()
        }
        downloader = ModelDownloader(this)
        modelManager = ModelManager(File(filesDir, "models"), SharedModels.searchDirs(this))
        whisperInstaller = WhisperModelInstaller(this)
        imageManager = ImageModelManager(this)
        // The NPU option only appears on Snapdragons with a published NPU model.
        findViewById<View>(R.id.btnImgNpuDs).isVisible = imageManager.downloadUrl(ImageVariant.NPUDS) != null || imageManager.selectedVariant() == ImageVariant.NPUDS
        findViewById<View>(R.id.btnImgNpuCy).isVisible = imageManager.downloadUrl(ImageVariant.NPUCY) != null || imageManager.selectedVariant() == ImageVariant.NPUCY
        findViewById<View>(R.id.btnImgNpuXl).isVisible = imageManager.downloadUrl(ImageVariant.NPUXL) != null || imageManager.selectedVariant() == ImageVariant.NPUXL
        findViewById<View>(R.id.btnImgNpuXlH).isVisible = imageManager.downloadUrl(ImageVariant.NPUXLH) != null || imageManager.selectedVariant() == ImageVariant.NPUXLH
        // Every NPU model is shown where a zip can be downloaded for this chip (the four supported ones, and the SM8845 for the models that list it): shown where a zip can be downloaded (or if it is the chosen model).
        findViewById<View>(R.id.btnImgNpuXl1k).isVisible = imageManager.downloadUrl(ImageVariant.NPUXL1K) != null || imageManager.selectedVariant() == ImageVariant.NPUXL1K
        findViewById<View>(R.id.btnImgNpuXlL).isVisible = imageManager.downloadUrl(ImageVariant.NPUXLL) != null || imageManager.selectedVariant() == ImageVariant.NPUXLL
        findViewById<View>(R.id.btnImgNpuXlL1k).isVisible = imageManager.downloadUrl(ImageVariant.NPUXLL1K) != null || imageManager.selectedVariant() == ImageVariant.NPUXLL1K
        if (com.localai.latas.BuildConfig.EDITION_PLAY) {
            // The Play edition has no NPU image models at all (no Qualcomm software): none of their buttons is shown, whatever the phone is.
            listOf(R.id.btnImgNpuDs, R.id.btnImgNpuCy, R.id.btnImgNpuXl, R.id.btnImgNpuXlH, R.id.btnImgNpuXl1k, R.id.btnImgNpuXlL, R.id.btnImgNpuXlL1k)
                .forEach { findViewById<View>(it).isVisible = false }
        }
        toggleImageModel.check(chipFor(imageManager.selectedVariant()
            ?: lastImageVariant()))
        toggleImageModel.setOnCheckedStateChangeListener { _, checkedIds ->
            syncImageDropdown()
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            if (!checkImage.isChecked) return@setOnCheckedStateChangeListener
            val v = when (checkedId) {
                R.id.btnImgOff -> null
                R.id.btnImgDs -> ImageVariant.DSXL
                R.id.btnImgRv -> ImageVariant.RVXL
                R.id.btnImgZ -> ImageVariant.ZIMG
                R.id.btnImgNpuDs -> ImageVariant.NPUDS
                R.id.btnImgNpuCy -> ImageVariant.NPUCY
                R.id.btnImgNpuXl -> ImageVariant.NPUXL
                R.id.btnImgNpuXlH -> ImageVariant.NPUXLH
                R.id.btnImgNpuXl1k -> ImageVariant.NPUXL1K
                R.id.btnImgNpuXlL -> ImageVariant.NPUXLL
                R.id.btnImgNpuXlL1k -> ImageVariant.NPUXLL1K
                else -> ImageVariant.DSXL
            }
            imageManager.select(v)
            if (v != null) prefs.edit().putString(PREF_LAST_IMAGE, v.key).apply()
            lastImageState = null
            renderImageModel()
        }
        // "Imágenes" check box: on = the image model card and the last chosen model; off = no drawing.
        checkImage.isChecked = imageManager.selectedVariant() != null
        cardImage.isVisible = checkImage.isChecked
        checkImage.setOnCheckedChangeListener { _, checked ->
            cardImage.isVisible = checked
            if (checked) {
                val last = lastImageVariant()
                imageManager.select(last)
                toggleImageModel.check(chipFor(last))
                syncImageDropdown()
            } else {
                imageManager.select(null)
            }
            lastImageState = null
            renderImageModel()
        }
        btnImageDownload.setOnClickListener {
            val v = imageManager.selectedVariant() ?: return@setOnClickListener
            if (imageManager.state(v) is DownloadState.Downloading) {
                imageManager.cancel(v)
            } else {
                imageManager.start(v).onFailure {
                    Toast.makeText(this, it.message ?: tr("The download could not be started.", "No se pudo iniciar la descarga."), Toast.LENGTH_LONG).show()
                }
            }
            lastImageState = null
            renderImageModel()
        }
        btnImageDelete.setOnClickListener {
            val v = imageManager.selectedVariant() ?: return@setOnClickListener
            if (TelegramLlamaService.isRunning) {
                Toast.makeText(this, tr("Stop the server before deleting the image model.", "Detén el servidor antes de eliminar el modelo de imágenes."), Toast.LENGTH_SHORT).show()
            } else {
                imageManager.delete(v)
                lastImageState = null
                renderImageModel()
            }
        }

        etBotToken.setText(TokenStore.load(prefs))
        prefs.getLong("CHAT_ID", 0L).takeIf { it != 0L }?.let { etChatId.setText(it.toString()) }
        setupConnectionCard()
        showModeSplitNotice()
        setupHelpAndAdvanced()
        switchVision.isChecked = prefs.getBoolean(PREF_VISION, true)
        switchGpu.isChecked = prefs.getBoolean(TelegramLlamaService.PREF_GPU_ACCEL, false)
        // NPU for the text model (llama.cpp's Hexagon backend). The switch is shown on every
        // supported Snapdragon, so the option is visible and testable; it stays off and
        // explains why when this build lacks the NPU kernels.
        val npuTextReason = NpuSupport.textUnsupportedReason(this)
        val npuTextChip = NpuSupport.textChipSupported()
        switchNpuText.isVisible = npuTextChip
        findViewById<View>(R.id.tvNpuTextHint).isVisible = npuTextChip
        switchNpuText.isEnabled = npuTextReason == null
        switchNpuText.isChecked = npuTextReason == null && prefs.getBoolean(TelegramLlamaService.PREF_NPU_TEXT, false)
        val npuNote = prefs.getString(TelegramLlamaService.PREF_NPU_NOTE, null)
        if (npuTextReason != null) {
            findViewById<TextView>(R.id.tvNpuTextHint).text = "⚠️ $npuTextReason"
        } else if (npuNote != null) {
            findViewById<TextView>(R.id.tvNpuTextHint).text = if (prefs.getBoolean(TelegramLlamaService.PREF_NPU_TEXT, false)) "⚠️ $npuNote"
                else tr("⚠️ $npuNote You can turn it on again.", "⚠️ $npuNote Puedes volver a activarlo.")
        }
        switchNpuText.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(TelegramLlamaService.PREF_NPU_TEXT, checked)
                .remove(TelegramLlamaService.PREF_NPU_NOTE).apply()
            if (checked && switchGpu.isChecked) switchGpu.isChecked = false  // one accelerator at a time
            if (TelegramLlamaService.isRunning) {
                Toast.makeText(this, tr("It will apply when the server restarts.", "Se aplicará al reiniciar el servidor."), Toast.LENGTH_SHORT).show()
            }
        }
        switchGpu.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(TelegramLlamaService.PREF_GPU_ACCEL, checked).apply()
            if (checked && switchNpuText.isChecked) switchNpuText.isChecked = false
            // The model list switches between the GPU (Q4_0) builds and the regular ones.
            reloadOptions(selected?.key)
            if (TelegramLlamaService.isRunning) {
                Toast.makeText(this, tr("It will apply when the server restarts.", "Se aplicará al reiniciar el servidor."), Toast.LENGTH_SHORT).show()
            }
        }

        // Not a Snapdragon (MediaTek, Tensor, Exynos...): GPU and NPU are not supported yet; the switches stay visible but off and disabled.
        NpuSupport.accelUnsupportedReason()?.let { why ->
            prefs.edit().putBoolean(TelegramLlamaService.PREF_GPU_ACCEL, false).putBoolean(TelegramLlamaService.PREF_NPU_TEXT, false)
                .putBoolean(TelegramLlamaService.PREF_IMAGE_GPU, false).apply()
            switchGpu.isChecked = false
            switchGpu.isEnabled = false
            switchNpuText.isVisible = !com.localai.latas.BuildConfig.EDITION_PLAY   // the Play edition has no text on the NPU at all
            switchNpuText.isChecked = false
            switchNpuText.isEnabled = false
            findViewById<View>(R.id.tvNpuTextHint).isVisible = true
            findViewById<TextView>(R.id.tvNpuTextHint).text = "⚠️ $why"
            findViewById<CompoundButton>(R.id.checkImageGpu).apply { isChecked = false; isEnabled = false }
            if (!com.localai.latas.BuildConfig.EDITION_PLAY) listOf(R.id.btnImgNpuDs, R.id.btnImgNpuCy, R.id.btnImgNpuXl, R.id.btnImgNpuXlH).forEach {
                findViewById<View>(it).apply { isVisible = true; isEnabled = false }
            }
        }

        syncImageDropdown()
        modelAdapter = ModelOptionAdapter()
        actvModel.setAdapter(modelAdapter)
        actvModel.setOnItemClickListener { _, _, position, _ ->
            selectOption(options[position])
        }
        actvMmproj.setOnItemClickListener { _, _, position, _ ->
            selectedMmproj = localMmprojs.getOrNull(position - 1)
            prefs.edit().putString(PREF_LOCAL_MMPROJ, selectedMmproj?.name).apply()
        }

        reloadOptions(prefs.getString(PREF_SELECTED, null))

        btnToggleServer.setOnClickListener { onToggleServer() }
        btnDownload.setOnClickListener { onDownloadButton() }
        btnDelete.setOnClickListener { onDeleteButton() }
        btnOpenRepo.setOnClickListener {
            (selected as? ModelOption.Catalog)?.let { openUrl(it.model.repoUrl) }
        }
        switchVision.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(PREF_VISION, checked).apply()
            renderSelection()
            // The box is read when the server starts: a running server keeps what it had.
            if (TelegramLlamaService.isRunning) android.widget.Toast.makeText(this, tr("Stop the server and start it again for this to take effect.", "Para y vuelve a iniciar el servidor para que esto tenga efecto."), android.widget.Toast.LENGTH_LONG).show()
        }
        btnImportModel.setOnClickListener { pickModelLauncher.launch(arrayOf("*/*")) }
        btnShowFiles.setOnClickListener { showModelFiles() }
        setupNpuKernelsTest()
        setupContentFilters()
        setupReportsAndPrivacy()
        btnShowLicences.setOnClickListener { showLicences() }
        btnShowLog.setOnClickListener { showLog() }

        // Unpack the bundled TinyASR models in the background so voice is ready at once.
        renderVoice(preparing = VoiceEngines.chosen(this) == VoiceEngines.TINYASR && !TinyAsrEngine.isUnpacked(this))
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { try { if (TinyAsrEngine.isBundled(this@MainActivity)) TinyAsrEngine.unpackAll(this@MainActivity) } catch (_: Throwable) {} }
            renderVoice(preparing = false)
        }

        switchShowSpeed.isChecked = prefs.getBoolean(TelegramLlamaService.PREF_SHOW_SPEED, true)
        switchShowSpeed.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(TelegramLlamaService.PREF_SHOW_SPEED, checked).apply()
        }
        switchForceVision.isChecked = prefs.getBoolean(TelegramLlamaService.PREF_FORCE_VISION, false)
        switchForceVision.setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(TelegramLlamaService.PREF_FORCE_VISION, checked).apply() }
        switchWipeOnStart.isChecked = prefs.getBoolean(TelegramLlamaService.PREF_WIPE_MEMORY_ON_START, false)
        switchWipeOnStart.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(TelegramLlamaService.PREF_WIPE_MEMORY_ON_START, checked).apply()
        }
        btnWipeMemory.setOnClickListener { confirmWipeMemory() }
        setupKnowledge()
        findViewById<CompoundButton>(R.id.checkImageGpu).apply {
            isChecked = prefs.getBoolean(TelegramLlamaService.PREF_IMAGE_GPU, false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(TelegramLlamaService.PREF_IMAGE_GPU, checked).apply()
            }
        }
        // NPU XL schedule: on = AYS (default), off = uniform. The bot reads the preference at every picture and /sched changes the same one, so
        // the box follows it live while the app is open.
        findViewById<CompoundButton>(R.id.checkImageSchedule).apply {
            val key = TelegramLlamaService.PREF_IMAGE_SCHEDULE
            fun ays() = prefs.getString(key, "ays") != "uniform"
            isChecked = ays()
            setOnCheckedChangeListener { _, checked ->
                val v = if (checked) "ays" else "uniform"
                if (prefs.getString(key, "ays") != v) prefs.edit().putString(key, v).apply()
            }
            val box = this
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
                if (changed == key) runOnUiThread { if (box.isChecked != ays()) box.isChecked = ays() }
            }
            imageScheduleListener = listener
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }
        setupWhisperOption(prefs)
        findViewById<CompoundButton>(R.id.checkAutoWeb).apply {
            isChecked = prefs.getBoolean(TelegramLlamaService.PREF_AUTO_WEB, true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(TelegramLlamaService.PREF_AUTO_WEB, checked).apply()
            }
        }

        findViewById<CompoundButton>(R.id.checkHighEffort).apply {
            isChecked = prefs.getBoolean(TelegramLlamaService.PREF_HIGH_EFFORT, false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(TelegramLlamaService.PREF_HIGH_EFFORT, checked).apply()
            }
        }

        // Memory counts while the screen is visible (the bot writes to it in the background).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    renderMemory()
                    delay(3000)
                }
            }
        }

        // Poll download progress while the screen is visible.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    pollDownloads()
                    delay(800)
                }
            }
        }
    }

    private suspend fun renderMemory() {
        val dao = AppDatabase.getDatabase(this).chatDao()
        val messages = dao.countMessages()
        val summaries = dao.countSummaries()
        tvMemoryStatus.text = if (messages == 0 && summaries == 0) {
            tr("Empty: the bot remembers no conversation.", "Vacía: el bot no recuerda ninguna conversación.")
        } else {
            tr("$messages recent messages", "$messages mensajes recientes") + if (summaries > 0) tr(" and a summary of what came before.", " y un resumen de lo anterior.") else "."
        }
    }

    // ---- Offline knowledge: PDFs the bot answers from ----------------------------------------------------------------

    private val pickKnowledgeLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) askTopicThenImport(uris)
    }

    /**
     * Semantic search switch: needs the embeddings model (EmbeddingGemma 2, 310 MB, downloaded once after the user agrees). While the pieces
     * of the documents are being embedded in the background, the line below the switch shows how far it is.
     */
    private fun setupSemanticSearch(store: com.localai.latas.knowledge.KnowledgeStore) {
        val sw = findViewById<CompoundButton>(R.id.switchKnowledgeSemantic)
        val line = findViewById<TextView>(R.id.tvKnowledgeSemantic)
        sw.text = tr("Semantic search: also find passages by meaning, not only by words (downloads a 310 MB model once; your documents are processed in the background)",
            "Búsqueda semántica: encontrar también fragmentos por su significado, no solo por palabras (descarga una vez un modelo de 310 MB; tus documentos se procesan en segundo plano)")
        var internal = false
        fun setChecked(v: Boolean) { internal = true; sw.isChecked = v; internal = false }
        setChecked(store.semantic)
        suspend fun refreshLine() {
            if (!store.semantic) { line.visibility = View.GONE; return }
            val prog = store.embedProgress.value
            val (done, pending) = store.embedCounts()
            line.visibility = View.VISIBLE
            line.text = when {
                prog != null -> {
                    val elapsed = (System.currentTimeMillis() - store.embedStartedAt) / 1000.0
                    val left = if (prog.first >= 5 && elapsed > 0) ((prog.second - prog.first) * elapsed / prog.first / 60.0).toInt() + 1 else -1
                    tr("Processing the documents for the semantic search: ${prog.first} of ${prog.second} pieces" + (if (left > 0) " (about $left min left)…" else "…"),
                        "Procesando los documentos para la búsqueda semántica: ${prog.first} de ${prog.second} fragmentos" + (if (left > 0) " (faltan unos $left min)…" else "…"))
                }
                store.embedError != null -> store.embedError!!
                pending > 0 -> tr("$pending pieces are not processed yet (they are searched by words only).", "$pending fragmentos aún sin procesar (se buscan solo por palabras).")
                else -> tr("Semantic search ready ($done pieces).", "Búsqueda semántica lista ($done fragmentos).")
            }
        }
        lifecycleScope.launch { store.embedProgress.collect { refreshLine() } }
        lifecycleScope.launch { refreshLine() }
        store.startEmbedding()   // resumes what an earlier run left unfinished
        sw.setOnCheckedChangeListener { _, checked ->
            if (internal) return@setOnCheckedChangeListener
            if (!checked) { store.semantic = false; lifecycleScope.launch { refreshLine() }; return@setOnCheckedChangeListener }
            if (store.semanticReady()) { store.semantic = true; lifecycleScope.launch { refreshLine() }; return@setOnCheckedChangeListener }
            setChecked(false)
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("Download the semantic search model?", "¿Descargar el modelo de búsqueda semántica?"))
                .setMessage(tr("EmbeddingGemma 2 by Google DeepMind (Apache-2.0), 310 MB, from Hugging Face. It is used on this device only; your documents never leave it. Processing a library takes a few minutes in the background.",
                    "EmbeddingGemma 2 de Google DeepMind (Apache-2.0), 310 MB, desde Hugging Face. Se usa solo en este dispositivo; tus documentos no salen de él. Procesar una biblioteca tarda unos minutos en segundo plano."))
                .setNegativeButton(tr("Cancel", "Cancelar"), null)
                .setPositiveButton(tr("Download", "Descargar")) { _, _ ->
                    line.visibility = View.VISIBLE
                    sw.isEnabled = false
                    lifecycleScope.launch {
                        var last = 0L
                        val res = com.localai.latas.knowledge.Embedder.download(this@MainActivity) { bytes ->
                            if (bytes - last > 4_000_000) { last = bytes; runOnUiThread { line.text = tr("Downloading the model: ${bytes / 1_000_000} of ${com.localai.latas.knowledge.Embedder.SIZE / 1_000_000} MB…", "Descargando el modelo: ${bytes / 1_000_000} de ${com.localai.latas.knowledge.Embedder.SIZE / 1_000_000} MB…") } }
                        }
                        sw.isEnabled = true
                        if (res.isSuccess) { store.semantic = true; setChecked(true) }
                        else Toast.makeText(this@MainActivity, tr("The download failed: ", "La descarga falló: ") + (res.exceptionOrNull()?.message ?: ""), Toast.LENGTH_LONG).show()
                        refreshLine()
                    }
                }
                .show()
        }
    }

    private var importingKnowledge = false
    private lateinit var knowledge: com.localai.latas.knowledge.KnowledgeStore

    private fun setupKnowledge() {
        knowledge = com.localai.latas.knowledge.KnowledgeStore(this, AppDatabase.getDatabase(this))
        val store = knowledge
        val add = findViewById<MaterialButton>(R.id.btnKnowledgeAdd)
        findViewById<TextView>(R.id.tvKnowledgeTitle).text = tr("Offline knowledge", "Conocimiento sin conexión")
        add.text = tr("Add PDF", "Añadir PDF")
        findViewById<MaterialButton>(R.id.btnKnowledgeRemove).apply {
            text = tr("Manage", "Gestionar")
            icon = null
            setOnClickListener { manageKnowledge() }
        }
        findViewById<CompoundButton>(R.id.switchKnowledge).apply {
            text = tr("Answer using my documents", "Responder usando mis documentos")
            isChecked = store.enabled
            setOnCheckedChangeListener { _, checked -> store.enabled = checked }
        }
        findViewById<CompoundButton>(R.id.switchKnowledgePriority).apply {
            text = tr("Prioritize my documents: use them even on loose matches. Off: only on clear matches, so other questions answer faster",
                "Priorizar mis documentos: usarlos aunque coincidan poco. Desactivado: solo si coinciden claramente, y las demás preguntas responden más rápido")
            isChecked = store.prioritize
            setOnCheckedChangeListener { _, checked -> store.prioritize = checked }
        }
        findViewById<CompoundButton>(R.id.switchKnowledgeThorough).apply {
            text = tr("Thorough search: the model expands the question (synonyms, translations; a few seconds slower)",
                "Búsqueda minuciosa: el modelo amplía la pregunta (sinónimos, traducciones; unos segundos más lenta)")
            isChecked = store.thorough
            setOnCheckedChangeListener { _, checked -> store.thorough = checked }
        }
        findViewById<CompoundButton>(R.id.switchKnowledgeSynonyms).apply {
            text = tr("Synonyms: also look for words that mean the same (offline dictionary; instant, finds rewordings)",
                "Sinónimos: buscar también palabras que significan lo mismo (diccionario sin conexión; instantáneo, encuentra otras formas de decirlo)")
            isChecked = store.synonyms
            setOnCheckedChangeListener { _, checked -> store.synonyms = checked }
        }
        findViewById<CompoundButton>(R.id.switchKnowledgeReason).apply {
            text = tr("Reasoning questions (why, explain, compare…) get more text from the documents: slower, up to ≈ +1300 tokens",
                "Las preguntas de razonar (por qué, explica, compara…) reciben más texto de los documentos: más lento, hasta ≈ +1300 tokens")
            isChecked = store.reasonDeeper
            setOnCheckedChangeListener { _, checked -> store.reasonDeeper = checked }
        }
        setupSemanticSearch(store)
        findViewById<CompoundButton>(R.id.switchKnowledgePrecise).apply {
            text = tr("Precise indexing for new files: smaller pieces and word pairs (slower to add). To redo a file, remove it and add it again",
                "Indexado preciso en archivos nuevos: fragmentos menores y pares de palabras (tarda más al añadir). Para rehacer un archivo, quítalo y añádelo de nuevo")
            isChecked = store.preciseIndex
            setOnCheckedChangeListener { _, checked -> store.preciseIndex = checked }
        }
        val depthBtn = findViewById<MaterialButton>(R.id.btnKnowledgeDepth)
        val ctx = { com.localai.latas.memory.AdvancedMemoryManager.contextTokens }
        fun names() = listOf(
            tr("Fast: short excerpts, quickest answer", "Rápido: fragmentos cortos, respuesta más veloz"),
            tr("Balanced: good for most questions", "Equilibrado: bueno para casi todo"),
            tr("Deep: more text, slower (needs a large context)", "Profundo: más texto, más lento (pide contexto grande)")
        )
        fun refreshDepth() {
            val d = store.currentDepth()
            depthBtn.text = tr("Depth: ", "Profundidad: ") + names()[d.ordinal].substringBefore(':') + " (≈ +${d.approxTokens(ctx())} tokens)"
        }
        refreshDepth()
        depthBtn.setOnClickListener {
            val items = names().mapIndexed { i, n -> n + " (≈ +${com.localai.latas.knowledge.Depth.of(i).approxTokens(ctx())} tokens)" }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("Speed or knowledge", "Velocidad o conocimiento"))
                .setSingleChoiceItems(items, store.depth) { dlg, which -> store.depth = which; refreshDepth(); dlg.dismiss() }
                .show()
        }
        findViewById<MaterialButton>(R.id.btnKnowledgeTopic).setOnClickListener { chooseActiveTopic() }
        add.setOnClickListener { pickKnowledgeLauncher.launch(arrayOf("application/pdf", "text/plain", "text/markdown")) }
        lifecycleScope.launch { renderKnowledge() }
    }

    private suspend fun renderKnowledge() {
        val store = knowledge
        val docs = store.documents()
        // A topic that no longer exists cannot stay selected.
        if (store.activeTopic.isNotEmpty() && docs.none { it.topic == store.activeTopic }) store.activeTopic = ""
        val none = tr("No topic", "Sin tema")
        findViewById<MaterialButton>(R.id.btnKnowledgeRemove).isEnabled = docs.isNotEmpty()
        findViewById<MaterialButton>(R.id.btnKnowledgeTopic).text = tr("Answer from: ", "Responder desde: ") +
            (store.activeTopic.ifEmpty { tr("all documents", "todos los documentos") })
        findViewById<TextView>(R.id.tvKnowledgeStatus).text = if (docs.isEmpty()) {
            tr("Add PDFs and the bot will answer from them, with no internet. Each file is read on the phone, cut into pieces and tokenized; only the pieces that match a question are given to the model. Group files in topics (a collection per job or subject) and pick the one you are working on.",
                "Añade PDFs y el bot responderá a partir de ellos, sin internet. Cada archivo se lee en el teléfono, se divide en fragmentos y se tokeniza; al modelo solo se le dan los fragmentos que encajan con la pregunta. Agrupa los archivos en temas (una colección por trabajo o materia) y elige aquel en el que estés trabajando.")
        } else docs.groupBy { it.topic }.toSortedMap().entries.joinToString("\n") { (t, list) ->
            (if (t.isEmpty()) "▸ $none" else "▸ $t") + "\n" + list.joinToString("\n") { "   • ${it.name} (${it.pages} ${tr("pages", "págs.")}, ${it.chunks} ${tr("pieces", "fragmentos")})" }
        }
    }

    private fun chooseActiveTopic() {
        lifecycleScope.launch {
            val topics = knowledge.topics()
            if (topics.isEmpty()) {
                Toast.makeText(this@MainActivity, tr("No topics yet: give one to a file when you add it, or in Manage.", "Aún no hay temas: ponle uno a un archivo al añadirlo, o en Gestionar."), Toast.LENGTH_LONG).show()
                return@launch
            }
            val items = (listOf(tr("All documents", "Todos los documentos")) + topics).toTypedArray()
            val current = if (knowledge.activeTopic.isEmpty()) 0 else topics.indexOf(knowledge.activeTopic) + 1
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(tr("Answer from…", "Responder desde…"))
                .setSingleChoiceItems(items, current) { dlg, which ->
                    knowledge.activeTopic = if (which == 0) "" else topics[which - 1]
                    dlg.dismiss()
                    lifecycleScope.launch { renderKnowledge() }
                }
                .show()
        }
    }

    /** Asks which topic the new files belong to (an existing one, a new one, or none), then imports them. */
    private fun askTopicThenImport(uris: List<Uri>) {
        lifecycleScope.launch {
            pickTopic(tr("Topic of the new files", "Tema de los archivos nuevos")) { topic -> importKnowledge(uris, topic) }
        }
    }

    /** A dialog with the existing topics, "new topic…" and "no topic"; [onPicked] gets the topic ("" = none). */
    private suspend fun pickTopic(title: String, onPicked: (String) -> Unit) {
        val topics = knowledge.topics()
        val newLabel = tr("＋ New topic…", "＋ Tema nuevo…")
        val noneLabel = tr("No topic", "Sin tema")
        val items = (topics + newLabel + noneLabel).toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(items) { _, which ->
                when {
                    which < topics.size -> onPicked(topics[which])
                    which == topics.size -> {
                        val input = android.widget.EditText(this).apply { hint = tr("e.g. Geology, Pumps…", "p. ej. Geología, Bombas…"); setSingleLine() }
                        MaterialAlertDialogBuilder(this)
                            .setTitle(tr("Name of the topic", "Nombre del tema"))
                            .setView(input)
                            .setNegativeButton(tr("Cancel", "Cancelar"), null)
                            .setPositiveButton("OK") { _, _ -> onPicked(input.text.toString().trim().take(40)) }
                            .show()
                    }
                    else -> onPicked("")
                }
            }
            .setNegativeButton(tr("Cancel", "Cancelar"), null)
            .show()
    }

    private fun importKnowledge(uris: List<Uri>, topic: String) {
        if (importingKnowledge) return
        importingKnowledge = true
        val store = knowledge
        val add = findViewById<MaterialButton>(R.id.btnKnowledgeAdd)
        val status = findViewById<TextView>(R.id.tvKnowledgeStatus)
        add.isEnabled = false
        lifecycleScope.launch {
            val errors = ArrayList<String>()
            for (uri in uris) {
                try {
                    store.import(uri, topic) { line -> runOnUiThread { status.text = line } }
                } catch (e: Exception) {
                    errors.add(e.message ?: e.javaClass.simpleName)
                } catch (e: OutOfMemoryError) {
                    errors.add(tr("Not enough memory for this file.", "No hay memoria suficiente para este archivo."))
                }
            }
            importingKnowledge = false
            add.isEnabled = true
            renderKnowledge()
            if (errors.isNotEmpty()) Toast.makeText(this@MainActivity, errors.joinToString("\n"), Toast.LENGTH_LONG).show()
            else Toast.makeText(this@MainActivity, tr("Added to the knowledge.", "Añadido al conocimiento."), Toast.LENGTH_SHORT).show()
        }
    }

    /** Lists the documents: tap one to change its topic or remove it; the last entry removes them all. */
    private fun manageKnowledge() {
        lifecycleScope.launch {
            val docs = knowledge.documents()
            if (docs.isEmpty()) return@launch
            val names = (docs.map { d -> d.name + if (d.topic.isEmpty()) "" else "  [${d.topic}]" } + tr("Remove all", "Quitar todos")).toTypedArray()
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(tr("Documents", "Documentos"))
                .setItems(names) { _, which ->
                    if (which == docs.size) {
                        lifecycleScope.launch { knowledge.clear(); renderKnowledge() }
                        return@setItems
                    }
                    val doc = docs[which]
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle(doc.name)
                        .setItems(arrayOf(tr("Change topic", "Cambiar de tema"), tr("Remove", "Quitar"))) { _, action ->
                            lifecycleScope.launch {
                                if (action == 1) { knowledge.delete(doc.id); renderKnowledge() }
                                else pickTopic(tr("Topic of ${doc.name}", "Tema de ${doc.name}")) { t ->
                                    lifecycleScope.launch { knowledge.setTopic(doc.id, t); renderKnowledge() }
                                }
                            }
                        }
                        .setNegativeButton(tr("Cancel", "Cancelar"), null)
                        .show()
                }
                .setNegativeButton(tr("Cancel", "Cancelar"), null)
                .show()
        }
    }

    private fun confirmWipeMemory() {
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Delete all the memory?", "¿Borrar toda la memoria?"))
            .setMessage(tr("All saved conversations and summaries are deleted. The bot will start from zero. This cannot be undone.", "Se eliminan todas las conversaciones y resúmenes guardados. El bot empezará de cero. No se puede deshacer."))
            .setNegativeButton(tr("Cancel", "Cancelar"), null)
            .setPositiveButton(tr("Delete", "Borrar")) { _, _ ->
                lifecycleScope.launch {
                    AdvancedMemoryManager.wipeAll(AppDatabase.getDatabase(this@MainActivity))
                    renderMemory()
                    Toast.makeText(this@MainActivity, tr("Memory deleted.", "Memoria borrada."), Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    override fun onStart() {
        super.onStart()
        renderServerState(TelegramLlamaService.isRunning, TelegramLlamaService.lastStatusMessage)
        val filter = IntentFilter(TelegramLlamaService.ACTION_STATUS_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(statusReceiver)
    }

    // ------------------------------------------------------------------ setup

    private fun bindViews() {
        cardStatus = findViewById(R.id.cardStatus)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        tvStatusTitle = findViewById(R.id.tvStatusTitle)
        tvStatus = findViewById(R.id.tvStatus)
        progressServer = findViewById(R.id.progressServer)
        btnToggleServer = findViewById(R.id.btnToggleServer)
        actvModel = findViewById(R.id.actvModel)
        tvModelInfo = findViewById(R.id.tvModelInfo)
        progressDownload = findViewById(R.id.progressDownload)
        btnDownload = findViewById(R.id.btnDownload)
        btnDelete = findViewById(R.id.btnDelete)
        btnOpenRepo = findViewById(R.id.btnOpenRepo)
        switchVision = findViewById(R.id.switchVision)
        switchGpu = findViewById(R.id.switchGpu)
        switchNpuText = findViewById(R.id.switchNpuText)
        tvMemoryStatus = findViewById(R.id.tvMemoryStatus)
        switchWipeOnStart = findViewById(R.id.switchWipeOnStart)
        switchShowSpeed = findViewById(R.id.switchShowSpeed)
        switchForceVision = findViewById(R.id.switchForceVision)
        btnWipeMemory = findViewById(R.id.btnWipeMemory)
        tilMmproj = findViewById(R.id.tilMmproj)
        actvMmproj = findViewById(R.id.actvMmproj)
        btnImportModel = findViewById(R.id.btnImportModel)
        btnShowFiles = findViewById(R.id.btnShowFiles)
        btnReports = findViewById(R.id.btnReports)
        btnPrivacy = findViewById(R.id.btnPrivacy)
        switchContentFilters = findViewById(R.id.switchContentFilters)
        tvContentFilters = findViewById(R.id.tvContentFilters)
        btnNpuKernelsTest = findViewById(R.id.btnNpuKernelsTest)
        tvNpuKernelsTest = findViewById(R.id.tvNpuKernelsTest)
        btnShowLicences = findViewById(R.id.btnShowLicences)
        btnShowLog = findViewById(R.id.btnShowLog)
        tvImageStatus = findViewById(R.id.tvImageStatus)
        progressImage = findViewById(R.id.progressImage)
        toggleImageModel = findViewById(R.id.toggleImageModel)
        btnImageDownload = findViewById(R.id.btnImageDownload)
        btnImageDelete = findViewById(R.id.btnImageDelete)
        tvWhisperStatus = findViewById(R.id.tvWhisperStatus)
        tvWhisperBadge = findViewById(R.id.tvWhisperBadge)
        etBotToken = findViewById(R.id.etBotToken)
        etChatId = findViewById(R.id.etChatId)
        checkImage = findViewById(R.id.checkImage)
        cardImage = findViewById(R.id.cardImage)
        tvConnMode = findViewById(R.id.tvConnMode)
        btnOpenChat = findViewById(R.id.btnOpenChat)
        btnNetwork = findViewById(R.id.btnNetwork)
        tvConnConfigToggle = findViewById(R.id.tvConnConfigToggle)
        llConnConfig = findViewById(R.id.llConnConfig)
    }

    private fun applyInsets() {
        val content = findViewById<View>(R.id.contentRoot)
        val baseTop = content.paddingTop
        val baseBottom = content.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.updatePadding(top = baseTop + bars.top, bottom = baseBottom + bars.bottom)
            insets
        }
    }

    // ------------------------------------------------------------ model list

    private fun reloadOptions(selectKey: String?) {
        options = ModelCatalog.forGpu(switchGpu.isChecked).map { ModelOption.Catalog(it) } +
            modelManager.getImportedBaseModels().map { ModelOption.Local(it) }
        ModelCatalog.models.forEach { m -> downloadStates[m.id] = downloader.state(m) }

        localMmprojs = modelManager.getImportedMmprojModels()
        val mmprojLabels = listOf("Ninguno") + localMmprojs.map { it.nameWithoutExtension }
        actvMmproj.setAdapter(NoFilterArrayAdapter(this, mmprojLabels))
        val savedMmproj = prefs.getString(PREF_LOCAL_MMPROJ, null)
        selectedMmproj = localMmprojs.firstOrNull { it.name == savedMmproj } ?: localMmprojs.firstOrNull()
        actvMmproj.setText(selectedMmproj?.nameWithoutExtension ?: "Ninguno", false)

        modelAdapter.notifyDataSetChanged()
        selectOption(options.firstOrNull { it.key == selectKey } ?: options.first())
    }

    private fun selectOption(option: ModelOption) {
        if (selected?.key != option.key) startWhenDownloaded = false
        selected = option
        prefs.edit().putString(PREF_SELECTED, option.key).apply()
        actvModel.setText(option.title, false)
        renderSelection()
    }

    private fun renderImageModel() {
        val variant = imageManager.selectedVariant()
        if (variant == null) {
            if (lastImageState == NO_IMAGE_STATE) return
            lastImageState = NO_IMAGE_STATE
            tvImageStatus.text = tr("🚫 Off: the bot does not draw and no memory is used for images.\n", "🚫 Desactivada: el bot no dibuja y no se usa memoria para imágenes.\n") +
                tr("RealVis: RealVisXL Lightning, ≈ ${ImageVariant.RVXL.approxGb} GB, photorealistic, the best of the CPU/GPU ones for people and faces, 768 px, 5 steps. ", "RealVis: RealVisXL Lightning, ≈ ${ImageVariant.RVXL.approxGb} GB, fotorrealista, el mejor para personas y caras entre los de CPU/GPU, 768 px, 5 pasos. ") +
                tr("DS: DreamShaper XL Turbo, ≈ ${ImageVariant.DSXL.approxGb} GB, good anatomy and faces, 768 px with guidance 2 (the negative prompt counts). ", "DS: DreamShaper XL Turbo, ≈ ${ImageVariant.DSXL.approxGb} GB, buena anatomía y caras, 768 px con guía 2 (cuenta el prompt negativo). ") +
                tr("Z: Z-Image Turbo, ≈ ${ImageVariant.ZIMG.approxGb} GB in 3 files, the best anatomy, the slowest (experimental).", "Z: Z-Image Turbo, ≈ ${ImageVariant.ZIMG.approxGb} GB en 3 archivos, la mejor anatomía, el más lento (experimental).") +
                (if (NpuSupport.hasNpuBuilds()) tr("\nNPU DS: DreamShaper 8 on the NPU, ≈ ${ImageVariant.NPUDS.approxGb} GB (only the version for this phone\'s processor), ", "\nNPU DS: DreamShaper 8 en el NPU, ≈ ${ImageVariant.NPUDS.approxGb} GB (solo la versión para el procesador de este teléfono), ") +
                    tr("better faces, hands and anatomy than plain Stable Diffusion 1.5, a few seconds per picture. ", "mejores caras, manos y anatomía que Stable Diffusion 1.5 normal, unos segundos por imagen. ") +
                    tr("NPU Cyber: CyberRealistic v9 on the NPU, ≈ ${ImageVariant.NPUCY.approxGb} GB (only the version for this phone\'s processor), ", "NPU Cyber: CyberRealistic v9 en el NPU, ≈ ${ImageVariant.NPUCY.approxGb} GB (solo la versión para el procesador de este teléfono), ") +
                    tr("photorealistic, the best at drawing people of the 512 px ones; same time as NPU DS (not tested on a phone yet). ", "fotorrealista, el que mejor dibuja personas de los de 512 px; mismo tiempo que NPU DS (sin probar todavía en un móvil). ") +
                    tr("NPU XL: DreamShaper XL Turbo on the NPU, ≈ ${ImageVariant.NPUXL.approxGb} GB (only the version for this phone\'s processor), ", "NPU XL: DreamShaper XL Turbo en el NPU, ≈ ${ImageVariant.NPUXL.approxGb} GB (solo la versión para el procesador de este teléfono), ") +
                    tr("768 px, 6 steps by default with guidance 2, the highest quality of the NPU options and slower than NPU DS.", "768 px, 6 pasos por defecto con guía 2, la mayor calidad de las opciones NPU y más lento que NPU DS. ") +
                    tr("NPU XL hands: the same with the \'nice hands\' LoRA merged in (it reduced tangled arms in some hug pictures; hands stay a weak point), ≈ ${ImageVariant.NPUXLH.approxGb} GB.", "NPU XL hands: lo mismo con el LoRA \'nice hands\' fusionado (redujo brazos enredados en algunos abrazos; las manos siguen siendo un punto débil), ≈ ${ImageVariant.NPUXLH.approxGb} GB.") else "")
            progressImage.isVisible = false
            btnImageDownload.isVisible = false
            btnImageDelete.isVisible = false
            return
        }
        if (variant.npu) {
            val reason = NpuSupport.unsupportedReason(this)
            if (reason != null) {
                if (lastImageState == reason) return
                lastImageState = reason
                tvImageStatus.text = tr("⚠️ $reason\nPick RealVis, DS (DreamShaper XL) or Z to generate on the CPU.", "⚠️ $reason\nElige RealVis, DS (DreamShaper XL) o Z para generar en la CPU.")
                progressImage.isVisible = false
                btnImageDownload.isVisible = false
                btnImageDelete.isVisible = imageManager.isDownloaded(variant)
                return
            }
        }
        val state = imageManager.state(variant)
        // Also fetches the small fast decoder for models downloaded before it was added.
        if (state is DownloadState.Downloaded) imageManager.ensureDecoder(variant)
        val key = variant to state
        if (key == lastImageState) return
        lastImageState = key
        val modelPath = imageManager.modelFile(variant)
        val size = ModelManager.formatSize(
            if (modelPath.isDirectory) modelPath.listFiles()?.sumOf { it.length() } ?: 0L else modelPath.length()
        )
        tvImageStatus.text = when (state) {
            is DownloadState.Downloaded ->
                tr("✅ ${variant.label} ready · $size\nAsk for a picture on Telegram: \"draw an astronaut cat\" or /image …", "✅ ${variant.label} listo · $size\nPide una imagen por Telegram: \"dibuja un gato astronauta\" o /image …")
            is DownloadState.Downloading -> if (imageManager.isExtracting(variant)) {
                tr("📦 Unpacking the NPU model (≈ ${if (variant.sdVersion == 3) "3.7" else "1.1"} GB)…", "📦 Descomprimiendo el modelo NPU (≈ ${if (variant.sdVersion == 3) "3,7" else "1,1"} GB)…")
            } else {
                val pct = if (state.percent >= 0) "${state.percent} %" else "…"
                tr("⏳ Downloading $pct · ${ModelManager.formatSize(state.downloadedBytes)}", "⏳ Descargando $pct · ${ModelManager.formatSize(state.downloadedBytes)}") +
                    (if (state.totalBytes > 0) tr(" of ${ModelManager.formatSize(state.totalBytes)}", " de ${ModelManager.formatSize(state.totalBytes)}") else "")
            }
            is DownloadState.Failed -> "⚠️ ${state.reason}"
            else -> tr("⬇️ ${variant.label} not downloaded · ≈ ${variant.approxGb} GB. Needed for the bot to draw (it is generated on the phone).", "⬇️ ${variant.label} no descargado · ≈ ${variant.approxGb} GB. Necesario para que el bot dibuje (se genera en el teléfono).") +
                (if (variant.npuUrl.isNotEmpty()) tr("\nOnly the version for this phone\'s processor is downloaded (${NpuSupport.soc()}).", "\nSe descarga solo la versión para el procesador de este teléfono (${NpuSupport.soc()}).") else "") +
                (if (variant.licence.isNotEmpty()) tr("\nLicence ${variant.licence}: by downloading it you accept its use restrictions ", "\nLicencia ${variant.licence}: al descargarlo aceptas sus restricciones de uso ") +
                    tr("(do not use it to harm, deceive or harass, nor for illegal content; full text on the model page).", "(no usarlo para dañar, engañar, acosar, ni para contenido ilegal; texto completo en la página del modelo).") else "")
        }
        progressImage.isVisible = state is DownloadState.Downloading
        if (state is DownloadState.Downloading) {
            progressImage.isIndeterminate = state.percent < 0
            if (state.percent >= 0) progressImage.setProgressCompat(state.percent, true)
        }
        btnImageDownload.isVisible = state !is DownloadState.Downloaded
        btnImageDownload.text = when (state) {
            is DownloadState.Downloading -> tr("Cancel", "Cancelar")
            is DownloadState.Failed -> tr("Retry", "Reintentar")
            else -> tr("Download ≈ ${variant.approxGb} GB", "Descargar ≈ ${variant.approxGb} GB")
        }
        btnImageDelete.isVisible = state is DownloadState.Downloaded
    }

    private fun pollDownloads() {
        renderImageModel()
        var changed = false
        ModelCatalog.models.forEach { m ->
            val old = downloadStates[m.id]
            val new = downloader.state(m)
            if (new is DownloadState.Failed) failures[m.id] = new.reason
            if (old != new) {
                downloadStates[m.id] = new
                changed = true
            }
        }
        if (!changed) return

        modelAdapter.notifyDataSetChanged()
        renderSelection()

        val sel = selected as? ModelOption.Catalog ?: return
        when (downloadStates[sel.model.id]) {
            is DownloadState.Downloaded -> if (startWhenDownloaded) {
                startWhenDownloaded = false
                onToggleServer()
            }
            is DownloadState.Failed -> startWhenDownloaded = false
            else -> Unit
        }
    }

    // ------------------------------------------------------------- rendering

    private fun renderSelection() {
        val option = selected ?: return
        when (option) {
            is ModelOption.Catalog -> {
                val m = option.model
                val state = downloadStates[m.id] ?: DownloadState.NotDownloaded
                btnOpenRepo.isVisible = true
                switchVision.isEnabled = m.hasVision
                tilMmproj.isVisible = false

                val statusLine = when (state) {
                    is DownloadState.Downloaded ->
                        tr("✅ Downloaded · ${ModelManager.formatSize(downloader.downloadedSizeBytes(m))}", "✅ Descargado · ${ModelManager.formatSize(downloader.downloadedSizeBytes(m))}")
                    is DownloadState.Downloading -> {
                        val pct = if (state.percent >= 0) "${state.percent} %" else "…"
                        tr("⏳ Downloading $pct · ${ModelManager.formatSize(state.downloadedBytes)}", "⏳ Descargando $pct · ${ModelManager.formatSize(state.downloadedBytes)}") +
                            (if (state.totalBytes > 0) tr(" of ${ModelManager.formatSize(state.totalBytes)}", " de ${ModelManager.formatSize(state.totalBytes)}") else "") +
                            (if (startWhenDownloaded) tr("\nIt will start when it finishes.", "\nSe iniciará al terminar.") else "")
                    }
                    else -> failures[m.id]?.let { "⚠️ $it" } ?: tr("⬇️ Not downloaded · ≈ ${m.approxSizeGb} GB", "⬇️ No descargado · ≈ ${m.approxSizeGb} GB")
                }
                tvModelInfo.text = "${m.description}\n$statusLine"

                progressDownload.isVisible = state is DownloadState.Downloading
                if (state is DownloadState.Downloading) {
                    progressDownload.isIndeterminate = state.percent < 0
                    if (state.percent >= 0) progressDownload.setProgressCompat(state.percent, true)
                }

                when (state) {
                    is DownloadState.Downloaded -> {
                        btnDownload.isVisible = false
                        btnDelete.isVisible = true
                    }
                    is DownloadState.Downloading -> {
                        btnDownload.isVisible = true
                        btnDownload.text = tr("Cancel", "Cancelar")
                        btnDownload.setIconResource(R.drawable.ic_close)
                        btnDelete.isVisible = false
                    }
                    else -> {
                        btnDownload.isVisible = true
                        btnDownload.text = if (failures.containsKey(m.id)) tr("Retry", "Reintentar") else tr("Download ≈ ${m.approxSizeGb} GB", "Descargar ≈ ${m.approxSizeGb} GB")
                        btnDownload.setIconResource(R.drawable.ic_download)
                        btnDelete.isVisible = false
                    }
                }
            }

            is ModelOption.Local -> {
                tvModelInfo.text = tr("📁 Imported model · ${ModelManager.formatSize(option.file.length())}", "📁 Modelo importado · ${ModelManager.formatSize(option.file.length())}")
                progressDownload.isVisible = false
                btnDownload.isVisible = false
                btnDelete.isVisible = true
                btnOpenRepo.isVisible = false
                switchVision.isEnabled = localMmprojs.isNotEmpty()
                tilMmproj.isVisible = switchVision.isChecked && localMmprojs.isNotEmpty()
            }
        }
    }

    private fun renderServerState(running: Boolean, message: String) {
        val loading = message.startsWith("⏳")
        val error = !running && (message.startsWith("❌") || message.startsWith("⚠️"))
        val active = running && !loading

        val (title, containerColor, onContainerColor, dotColor) = when {
            loading -> Quad(
                tr("Loading…", "Cargando…"),
                MaterialColors.getColor(cardStatus, com.google.android.material.R.attr.colorSecondaryContainer),
                MaterialColors.getColor(cardStatus, com.google.android.material.R.attr.colorOnSecondaryContainer),
                ContextCompat.getColor(this, R.color.status_loading_dot)
            )
            active -> Quad(
                tr("Active", "Activo"),
                ContextCompat.getColor(this, R.color.status_active_container),
                ContextCompat.getColor(this, R.color.status_on_active_container),
                ContextCompat.getColor(this, R.color.status_active_dot)
            )
            error -> Quad(
                "Error",
                MaterialColors.getColor(cardStatus, com.google.android.material.R.attr.colorErrorContainer),
                MaterialColors.getColor(cardStatus, com.google.android.material.R.attr.colorOnErrorContainer),
                ContextCompat.getColor(this, R.color.status_error_dot)
            )
            else -> Quad(
                tr("Off", "Apagado"),
                MaterialColors.getColor(cardStatus, com.google.android.material.R.attr.colorSurfaceVariant),
                MaterialColors.getColor(cardStatus, com.google.android.material.R.attr.colorOnSurfaceVariant),
                ContextCompat.getColor(this, R.color.status_off_dot)
            )
        }

        cardStatus.setCardBackgroundColor(containerColor)
        tvStatusTitle.text = title
        tvStatusTitle.setTextColor(onContainerColor)
        tvStatus.setTextColor(onContainerColor)
        viewStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        tvStatus.text = when {
            message == "Status: Off" || message == "Estado: Apagado" -> tr("Choose a model and tap ▶.", "Elige un modelo y pulsa ▶.")
            else -> message.removePrefix("✅ ").removePrefix("⏳ ")
        }
        progressServer.isVisible = loading

        // Round icon-only button next to the connection card.
        if (running) {
            btnToggleServer.contentDescription = tr("Stop server", "Detener servidor")
            btnToggleServer.setIconResource(R.drawable.ic_stop)
        } else {
            btnToggleServer.contentDescription = tr("Start server", "Iniciar servidor")
            btnToggleServer.setIconResource(R.drawable.ic_play)
            if (startWhenDownloaded) tvStatus.text = tr("Downloading the model… it will start by itself.", "Descargando el modelo… se iniciará solo.")
        }
    }

    /**
     * With battery optimisation (or power saving) on, Android can confine the server to the slow
     * cores while the screen is off: a log showed CPUs 0-2 only and 0.09 tok/s. Asks once to leave
     * LATAS unrestricted; returns true when a dialog was shown (start again afterwards).
     */
    private fun askForUnrestrictedBattery(): Boolean {
        val pm = getSystemService(android.os.PowerManager::class.java) ?: return false
        if (pm.isPowerSaveMode) {
            Toast.makeText(this, tr("Battery saver is on: Android will limit LATAS to the slow cores.", "El ahorro de energía está activado: Android limitará LATAS a los núcleos lentos."), Toast.LENGTH_LONG).show()
        }
        if (pm.isIgnoringBatteryOptimizations(packageName) || prefs.getBoolean(PREF_BATTERY_ASKED, false)) return false
        prefs.edit().putBoolean(PREF_BATTERY_ASKED, true).apply()
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Unrestricted battery", "Batería sin restricciones"))
            .setMessage(
                tr("With battery optimisation, Android can leave LATAS only the slow cores when the ", "Con la optimización de batería, Android puede dejar a LATAS solo los núcleos lentos cuando la ") +
                    tr("screen is off, and the bot gets far slower. Allow LATAS to run without battery restrictions?", "pantalla está apagada, y el bot va muchísimo más lento. ¿Permitir que LATAS funcione sin restricciones de batería?")
            )
            .setNegativeButton(tr("Not now", "Ahora no")) { _, _ -> onToggleServer() }
            .setPositiveButton(tr("Allow", "Permitir")) { _, _ ->
                // The Play edition does not declare the permission: it opens the system list ("Not optimised" -> LATAS -> "Don't optimise").
                try {
                    if (com.localai.latas.BuildConfig.EDITION_PLAY) throw IllegalStateException("settings screen")
                    startActivity(
                        Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                    )
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    }
                }
            }
            .show()
        return true
    }

    private fun chipFor(v: ImageVariant?): Int = when (v) {
        null -> R.id.btnImgOff
        ImageVariant.DSXL -> R.id.btnImgDs
        ImageVariant.RVXL -> R.id.btnImgRv
        ImageVariant.ZIMG -> R.id.btnImgZ
        ImageVariant.NPUDS -> R.id.btnImgNpuDs
        ImageVariant.NPUCY -> R.id.btnImgNpuCy
        ImageVariant.NPUXL -> R.id.btnImgNpuXl
        ImageVariant.NPUXLH -> R.id.btnImgNpuXlH
        ImageVariant.NPUXL1K -> R.id.btnImgNpuXl1k
        ImageVariant.NPUXLL -> R.id.btnImgNpuXlL
        ImageVariant.NPUXLL1K -> R.id.btnImgNpuXlL1k
        else -> R.id.btnImgDs
    }

    /**
     * tr("Connection mode", "Modo de conexión"): the mode name opens a selector (only Telegram exists for now) and
     * "Datos de conexión" shows or hides that mode's settings (bot token and chat ID).
     */
    /**
     * The old "Network server" mode became two: "API for computers" and "Phone host". A phone that was paired as the host of another
     * phone and still has the old mode gets this notice once: the link with phones is only in "Phone host" now, and both phones need this version.
     */
    private fun showModeSplitNotice() {
        try {
            if (prefs.getBoolean("NOTICE_MODE_SPLIT", false) || connMode() != MODE_SERVER) return
            if (com.localai.latas.net.NetStore(prefs).pairedStore.load().isEmpty()) return
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("The network mode changed", "El modo de red ha cambiado"))
                .setMessage(tr("\"Network server\" is now two modes. This phone is in \"API for computers\" (OpenAI-style API), and the link with your paired phone is no longer there.\n\nTo keep using it as the host of the other phone, choose \"Phone host\" in the connection mode. Update LATAS on the other phone too, and pair again with the QR code if it asks.",
                    "«Servidor de red» ahora son dos modos. Este teléfono está en «API para ordenadores» (API estilo OpenAI) y el enlace con tu teléfono emparejado ya no está ahí.\n\nPara seguir usándolo como anfitrión del otro teléfono, elige «Anfitrión de teléfono» en el modo de conexión. Actualiza también LATAS en el otro teléfono y vuelve a emparejar con el código QR si te lo pide."))
                .setOnDismissListener { prefs.edit().putBoolean("NOTICE_MODE_SPLIT", true).apply() }
                .setPositiveButton(tr("Understood", "Entendido"), null).show()
        } catch (_: Exception) { }
    }

    private fun setupConnectionCard() {
        applyConnectionMode()
        tvConnMode.setOnClickListener {
            val names = arrayOf("Telegram", getString(R.string.conn_mode_inapp), getString(R.string.conn_mode_server), getString(R.string.conn_mode_host), getString(R.string.conn_mode_remote))
            val modes = arrayOf(MODE_TELEGRAM, MODE_INAPP, MODE_SERVER, MODE_HOST, MODE_REMOTE)
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("Connection mode", "Modo de conexión"))
                .setSingleChoiceItems(names, modes.indexOf(connMode()).coerceAtLeast(0)) { dialog, which ->
                    val mode = modes[which]
                    if (mode != connMode()) {
                        // One mode at a time: switching stops the server; start it again in the new mode.
                        if (TelegramLlamaService.isRunning) {
                            stopService(Intent(this, TelegramLlamaService::class.java))
                            renderServerState(false, tr("Status: Off", "Estado: Apagado"))
                        }
                        prefs.edit().putString(PREF_CONN_MODE, mode).apply()
                        applyConnectionMode()
                    }
                    dialog.dismiss()
                }
                .setNegativeButton(tr("Close", "Cerrar"), null)
                .show()
        }
        btnOpenChat.setOnClickListener { startActivity(Intent(this, ChatActivity::class.java)) }
        btnNetwork.setOnClickListener { startActivity(Intent(this, NetworkActivity::class.java)) }
        tvConnConfigToggle.setOnClickListener { showConnConfig(!llConnConfig.isVisible) }
    }

    /** The saved connection mode. A phone that never chose one uses Telegram if a bot token is already saved (an older install) and the in-app chat otherwise (a new install). */
    private fun connMode(): String = prefs.getString(PREF_CONN_MODE, null)
        ?: if (com.localai.latas.TokenStore.load(prefs).isNotBlank()) MODE_TELEGRAM else MODE_INAPP

    /** The modes that need no bot token and no chat ID. */
    private fun inAppMode() = connMode() != MODE_TELEGRAM

    /** Shows the settings of the chosen mode: the bot token and chat ID for Telegram, only the chat button for the in-app chat. */
    private fun applyConnectionMode() {
        val inApp = inAppMode()
        val m = connMode()
        tvConnMode.text = (when (m) { MODE_INAPP -> getString(R.string.conn_mode_inapp); MODE_SERVER -> getString(R.string.conn_mode_server); MODE_HOST -> getString(R.string.conn_mode_host); MODE_REMOTE -> getString(R.string.conn_mode_remote); else -> "Telegram" }) + " ▾"
        btnOpenChat.isVisible = m == MODE_INAPP || m == MODE_REMOTE
        btnNetwork.isVisible = m == MODE_SERVER || m == MODE_HOST || m == MODE_REMOTE
        tvConnConfigToggle.isVisible = !inApp
        if (inApp) llConnConfig.isVisible = false
        else showConnConfig(etBotToken.text.isNullOrBlank() || etChatId.text.isNullOrBlank())
    }

    private fun showConnConfig(show: Boolean) {
        llConnConfig.isVisible = show
        tvConnConfigToggle.text = if (show) tr("Connection details ▾", "Datos de conexión ▾") else tr("Connection details ▸", "Datos de conexión ▸")
    }

    private fun setupHelpAndAdvanced() {
        findViewById<View>(R.id.btnHelp).setOnClickListener { showHelp() }
        setupTabs()
        setupAccordions()
        // Documents: the search options are folded away so the card stays short.
        val optBody = findViewById<View>(R.id.llKnowledgeOptions)
        val optHeader = findViewById<TextView>(R.id.tvKnowledgeOptionsToggle)
        fun applyOpts(open: Boolean) {
            optBody.isVisible = open
            optHeader.text = (if (open) "▾ " else "▸ ") + tr("Search options", "Opciones de búsqueda")
        }
        applyOpts(false)
        optHeader.setOnClickListener { applyOpts(!optBody.isVisible) }
        // The same document manager as the card's "Manage" button, next to the memory wipe.
        findViewById<MaterialButton>(R.id.btnDataDocs).apply {
            text = tr("Manage or delete documents", "Gestionar o borrar documentos")
            setOnClickListener { manageKnowledge() }
        }
    }

    /** "Main" and "Settings" tabs: the screen is two short pages instead of one long scroll. */
    private fun setupTabs() {
        val tabs = findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabsMain)
        val main = findViewById<View>(R.id.pageMain)
        val settings = findViewById<View>(R.id.pageSettings)
        val scroll = findViewById<androidx.core.widget.NestedScrollView>(R.id.scrollRoot)
        tabs.addTab(tabs.newTab().setText(tr("Main", "Principal")))
        tabs.addTab(tabs.newTab().setText(tr("Settings", "Configuración")))
        fun show(i: Int) {
            main.isVisible = i == 0
            settings.isVisible = i == 1
            scroll.scrollTo(0, 0)
            prefs.edit().putInt(PREF_TAB, i).apply()
        }
        tabs.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) = show(tab.position)
            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
        })
        val start = prefs.getInt(PREF_TAB, 0).coerceIn(0, 1)
        tabs.getTabAt(start)?.select()
        show(start)
    }

    /** Settings groups: a header row opens or closes its body, one at a time, so the page never becomes a long list. */
    private fun setupAccordions() {
        val groups = listOf(
            Triple(R.id.hdrData, R.id.bodyData, tr("🧠 Memory and data", "🧠 Memoria y datos")),
            Triple(R.id.hdrAccel, R.id.bodyAccel, tr("⚡ Voice and acceleration", "⚡ Voz y aceleración")),
            Triple(R.id.hdrTools, R.id.bodyTools, tr("🛠️ Models and tools", "🛠️ Modelos y herramientas")),
            Triple(R.id.hdrPrivacy, R.id.bodyPrivacy, tr("🔒 Privacy, filters and legal", "🔒 Privacidad, filtros y legal"))
        )
        fun open(openId: Int?) {
            groups.forEach { (h, b, t) ->
                val isOpen = b == openId
                findViewById<View>(b).isVisible = isOpen
                findViewById<TextView>(h).text = (if (isOpen) "▾  " else "▸  ") + t
            }
            prefs.edit().putInt(PREF_SETTINGS_OPEN, openId ?: 0).apply()
        }
        groups.forEach { (h, b, _) ->
            findViewById<View>(h).setOnClickListener { open(if (findViewById<View>(b).isVisible) null else b) }
        }
        val saved = prefs.getInt(PREF_SETTINGS_OPEN, 0)
        open(groups.firstOrNull { it.second == saved }?.second)
    }

    /** Keeps the compact image-model dropdown in step with the (hidden) chips that hold the selection. */
    private fun syncImageDropdown() {
        val actv = findViewById<MaterialAutoCompleteTextView>(R.id.actvImageModel)
        val chips = (0 until toggleImageModel.childCount).mapNotNull { toggleImageModel.getChildAt(it) as? com.google.android.material.chip.Chip }
            .filter { it.isVisible }
        val checked = toggleImageModel.checkedChipId
        val labels = chips.map { it.text.toString() + if (!it.isEnabled && it.id != checked) tr("  (not available)", "  (no disponible)") else "" }
        actv.setAdapter(NoFilterArrayAdapter(this, labels))
        actv.setText(chips.firstOrNull { it.id == checked }?.text?.toString().orEmpty(), false)
        actv.setOnItemClickListener { _, _, pos, _ ->
            val chip = chips[pos]
            if (chip.isEnabled) toggleImageModel.check(chip.id)
            else {
                actv.setText(chips.firstOrNull { it.id == checked }?.text?.toString().orEmpty(), false)
                Toast.makeText(this, NpuSupport.accelUnsupportedReason() ?: tr("Not available on this phone.", "No disponible en este teléfono."), Toast.LENGTH_LONG).show()
            }
        }
    }

    /** What the bot does and every command, from the same text as Telegram's /help. */
    private fun showHelp() {
        val intro = tr("<b>What you can send the bot</b><br>", "<b>Qué puedes enviar al bot</b><br>") +
            tr("📝 Text: it answers, remembering the conversation.<br>", "📝 Texto: responde recordando la conversación.<br>") +
            tr("🎤 Voice note (Telegram mode): it is transcribed on the phone (TinyASR, or Whisper if you chose it) and answered.<br>", "🎤 Nota de voz (modo Telegram): se transcribe en el teléfono (TinyASR, o Whisper si lo elegiste) y se responde.<br>") +
            tr("🖼️ Photo: it is analysed with vision (\"Vision\" check box); the caption is your question. With /img, /image or /video in the caption, the photo is the starting point of a picture or a video.<br>", "🖼️ Foto: se analiza con la visión (casilla «Visión»); el pie de foto es tu pregunta. Con /img, /image o /video en el pie, la foto es el punto de partida de una imagen o de un vídeo.<br>") +
            tr("🎭 Masks: with a photo, <tt>--keep car</tt> keeps the car and redraws the rest (<tt>--keep main</tt> keeps the main thing in the photo); <tt>--only body</tt> changes only the body. Example: <tt>/img a red car on a mountain road --keep car --strength 0.75</tt>. Names, tips and limits in the \"Masks\" section below.<br>", "🎭 Máscaras: con una foto, <tt>--keep coche</tt> conserva el coche y redibuja el resto (<tt>--keep principal</tt> conserva lo principal de la foto; también <tt>--conservar</tt> y <tt>--solo</tt>); <tt>--only cuerpo</tt> cambia solo el cuerpo. Ejemplo: <tt>/img un coche rojo en una carretera de montaña --keep coche --strength 0.75</tt>. Nombres, consejos y límites en la sección «Máscaras» de más abajo.<br>") +
            tr("🎨 Draw: \"draw an astronaut cat\", /image or /img (\"Images\" check box and a downloaded model).<br>", "🎨 Dibujar: «dibuja un gato astronauta», /image o /img (casilla «Imágenes» y un modelo descargado).<br>") +
            tr("🎬 Video: /video with a topic, with your slides already written, or with a photo; /videop makes a presentation.<br>", "🎬 Vídeo: /video con un tema, con tus diapositivas ya escritas o con una foto; /videop crea una presentación.<br>") +
            tr("🔎 Web: /web or a question about current events (\"Search the web when needed\").<br>", "🔎 Web: /web o una pregunta de actualidad (casilla «Buscar en la web cuando haga falta»).<br>") +
            tr("🚩 /report reports the last answer, picture or video (kept on the phone: Settings → Privacy → Reports).<br>", "🚩 /report denuncia la última respuesta, imagen o vídeo (se guarda en el teléfono: Configuración → Privacidad → Informes).<br>") +
            (if (com.localai.latas.BuildConfig.EDITION_PLAY) "" else tr("⚙️ Setting by command: /sched ays|uniform changes the NPU XL schedule at once (same switch as in \"Images\").<br>", "⚙️ Ajuste por comando: /sched ays|uniform cambia el calendario de NPU XL al momento (el mismo interruptor que en «Imágenes»).<br>")) + "<br><br>" +
            tr("<b>Connection mode</b> (top of the screen): <i>Telegram</i> (you talk to your own bot; needs the bot token and your chat ID), <i>In-app chat</i> (a chat screen in this app, with no Telegram and no accounts), <i>API for computers</i> (computers and tools use the model of this phone through an OpenAI-style API), <i>Phone host</i> (another phone with LATAS is the screen and uses the model of this phone) or <i>Remote client</i> (this phone is only the screen of another phone that runs the model). One at a time: changing the mode stops the server; start it again with ▶.<br>", "<b>Modo de conexión</b> (arriba): <i>Telegram</i> (hablas con tu propio bot; hacen falta el token del bot y tu chat ID), <i>Chat en la app</i> (una pantalla de chat en esta app, sin Telegram ni cuentas), <i>API para ordenadores</i> (ordenadores y herramientas usan el modelo de este teléfono con una API estilo OpenAI), <i>Anfitrión de teléfono</i> (otro teléfono con LATAS es la pantalla y usa el modelo de este teléfono) o <i>Cliente remoto</i> (este teléfono es solo la pantalla de otro teléfono que ejecuta el modelo). Uno a la vez: al cambiar de modo se para el servidor; vuelve a iniciarlo con ▶.<br>") +
            tr("<b>In-app chat</b>: start the server, tap \"Open chat\" and write. 📎 attaches a photo (the text you write is its caption). \"Report this\" under an answer saves a report on the phone. The menu → \"Delete chat\" erases every message, picture, video and document of the chat, the photos you attached and the conversation memory (reports are kept; delete them in Settings → Privacy → Reports). Voice notes are not available there yet.<br><br>", "<b>Chat en la app</b>: inicia el servidor, pulsa «Abrir chat» y escribe. 📎 adjunta una foto (el texto que escribas es su pie). «Denunciar esto» bajo una respuesta guarda una denuncia en el teléfono. El menú → «Borrar chat» elimina todos los mensajes, imágenes, vídeos y documentos del chat, las fotos que adjuntaste y la memoria de la conversación (las denuncias se conservan; bórralas en Configuración → Privacidad → Informes). Las notas de voz aún no están disponibles ahí.<br><br>") +
            tr("<b>Network: use the model from a computer or another phone</b><br><b>Before you start</b>: both devices on the same Wi-Fi (the main network of the router, not a guest network: those usually block devices from seeing each other), or both on a VPN such as Tailscale, or the computer connected to this phone's hotspot. The server never listens on mobile data and nothing goes through any server of the developer.<br><b>A computer (API)</b>: 1) choose the mode <i>API for computers</i>, 2) press ▶ and wait for the model to load, 3) tap \"Network settings\": it shows the address (for example https://192.168.1.5:8443) and lets you copy the <b>key</b> and the <b>certificate</b>. 4) Save the certificate on the computer as <tt>latas.pem</tt> and use it with the key:<br><tt>curl --cacert latas.pem https://IP:8443/v1/chat/completions -H \"Authorization: Bearer KEY\" -H \"Content-Type: application/json\" -d '{\"messages\":[{\"role\":\"user\",\"content\":\"Hello\"}]}'</tt><br>OpenAI-style programs (Open WebUI, Continue, Aider…): base URL <tt>https://IP:8443/v1</tt> and API key = the key. Claude Code (experimental, Anthropic style): <tt>ANTHROPIC_BASE_URL=https://IP:8443</tt>, <tt>ANTHROPIC_API_KEY=KEY</tt>, <tt>NODE_EXTRA_CA_CERTS=latas.pem</tt>. If the phone's IP changes, copy the certificate again. Turning HTTPS off is possible but the key and the text then travel unencrypted.<br>Limits: one request at a time; the phone model has a small context, so very large prompts (such as Claude Code's) can be refused or take minutes; images are not accepted; the content filters, including the protection of minors, apply to every request.<br><b>Another phone with LATAS</b> (the other phone is only the screen): on the phone that runs the model choose <i>Phone host</i>, press ▶, \"Network settings\" → \"Pair a phone\": it shows a <b>QR code</b>. On the other phone choose <i>Remote client</i>, \"Network settings\" → \"Scan the QR code\" (if there is no camera you can paste the code as text), then press ▶ and \"Open chat\". The code works once and for 5 minutes, and the host asks you to accept the phone (name and fingerprint) before it gets in: share the code only with that phone. Only <b>one phone</b> can be paired at a time: to pair another, revoke the current one first (also needed after reinstalling LATAS on the remote phone). The link is encrypted end to end and only the paired phone gets in.<br><b>Security</b>: the \"Security\" card in Network settings shows what protects each connection and the fingerprints to compare. Change the key (\"New key\") if you think it leaked: the old one stops working at once.<br><br>", "<b>Red: usar el modelo desde un ordenador u otro teléfono</b><br><b>Antes de empezar</b>: los dos dispositivos en la misma Wi-Fi (la red principal del router, no la de invitados: suelen impedir que los dispositivos se vean), o los dos en una VPN como Tailscale, o el ordenador conectado a la zona Wi-Fi de este teléfono. El servidor nunca escucha en datos móviles y nada pasa por ningún servidor del desarrollador.<br><b>Un ordenador (API)</b>: 1) elige el modo <i>API para ordenadores</i>, 2) pulsa ▶ y espera a que cargue el modelo, 3) pulsa «Ajustes de red»: muestra la dirección (por ejemplo https://192.168.1.5:8443) y deja copiar la <b>clave</b> y el <b>certificado</b>. 4) Guarda el certificado en el ordenador como <tt>latas.pem</tt> y úsalo con la clave:<br><tt>curl --cacert latas.pem https://IP:8443/v1/chat/completions -H \"Authorization: Bearer CLAVE\" -H \"Content-Type: application/json\" -d '{\"messages\":[{\"role\":\"user\",\"content\":\"Hola\"}]}'</tt><br>Programas estilo OpenAI (Open WebUI, Continue, Aider…): URL base <tt>https://IP:8443/v1</tt> y clave de API = la clave. Claude Code (experimental, estilo Anthropic): <tt>ANTHROPIC_BASE_URL=https://IP:8443</tt>, <tt>ANTHROPIC_API_KEY=CLAVE</tt>, <tt>NODE_EXTRA_CA_CERTS=latas.pem</tt>. Si cambia la IP del teléfono, copia otra vez el certificado. Se puede desactivar HTTPS, pero entonces la clave y el texto viajan sin cifrar.<br>Límites: una petición a la vez; el modelo del teléfono tiene un contexto pequeño, así que los prompts muy grandes (como los de Claude Code) pueden rechazarse o tardar minutos; no se aceptan imágenes; los filtros de contenido, incluida la protección de menores, se aplican a todas las peticiones.<br><b>Otro teléfono con LATAS</b> (el otro teléfono es solo la pantalla): en el teléfono que ejecuta el modelo elige <i>Anfitrión de teléfono</i>, pulsa ▶, «Ajustes de red» → «Emparejar un teléfono»: muestra un <b>código QR</b>. En el otro teléfono elige <i>Cliente remoto</i>, «Ajustes de red» → «Escanear el código QR» (sin cámara puedes pegar el código como texto); después ▶ y «Abrir chat». El código vale una vez y 5 minutos, y el anfitrión te pide aceptar el teléfono (nombre y huella) antes de que entre: comparte el código solo con ese teléfono. Solo puede haber <b>un teléfono</b> emparejado a la vez: para emparejar otro, revoca primero el actual (también hace falta tras reinstalar LATAS en el teléfono remoto). El enlace va cifrado de extremo a extremo y solo entra el teléfono emparejado.<br><b>Seguridad</b>: la tarjeta «Seguridad» de los ajustes de red muestra qué protege cada conexión y las huellas para comparar. Cambia la clave («Nueva clave») si crees que se filtró: la anterior deja de funcionar en el acto.<br><br>") +
            tr("<b>Content filters</b>: on by default (Settings; the protection of minors is always on and cannot be turned off); they refuse sexual content involving minors, explicit sexual content, undressing or fake pictures of real people, graphic violence, hate and self-harm. They are keyword filters: they stop the clear cases and are not a guarantee.<br><br>", "<b>Filtros de contenido</b>: activados por defecto (Configuración; la protección de menores está siempre activada y no se puede desactivar); rechazan contenido sexual con menores, contenido sexual explícito, desnudar o hacer imágenes falsas de personas reales, violencia gráfica, odio y autolesión. Son filtros de palabras clave: detienen los casos claros y no son una garantía.<br><br>") +
            tr("Everything runs on the phone, without sending data to AI servers.<br><br>", "Todo funciona en el teléfono, sin enviar datos a servidores de IA.<br><br>")
        // Android's Html has no <code> (<tt> is monospace) and ignores line breaks; Telegram's expandable blocks show open.
        // The help opens as a list of folded sections (no endless scroll): the app guide first, then each command group.
        val sections = mutableListOf<Pair<String, String>>()
        intro.split(Regex("(?<=<br><br>)(?=<b>)")).forEach { part ->
            val title = Regex("<b>(.*?)</b>").find(part)?.groupValues?.get(1)?.trim()?.trimEnd(':') ?: return@forEach
            sections += title to part.removePrefix("<b>$title</b>").trimStart(':', ' ').removePrefix("<br>").removeSuffix("<br><br>")
        }
        var curTitle: String? = null
        val cur = StringBuilder()
        fun flush() {
            curTitle?.let { sections += it to cur.toString().trim().replace("\n", "<br>") }
            cur.setLength(0)
        }
        com.localai.latas.bot.CommandProcessor.HELP_HTML.replace("<code>", "<tt>").replace("</code>", "</tt>")
            .replace(Regex("<blockquote[^>]*>"), "").replace("</blockquote>", "").lines().forEach { line ->
                val t = line.trim()
                val heading = t.isNotEmpty() && t[0].code > 0x2000 && t.endsWith("</b>") && t.indexOf("<b>") in 1..4
                if (heading) { flush(); curTitle = t.replace(Regex("<[^>]+>"), "").trim() } else cur.append(line).append('\n')
            }
        flush()
        sections.removeAll { it.second.isBlank() }
        HelpActivity.open(this, sections)
    }

    private fun renderVoice(preparing: Boolean) {
        val whisper = VoiceEngines.chosen(this) == VoiceEngines.WHISPER
        val available = whisper || TinyAsrEngine.isBundled(this)
        tvWhisperStatus.text = when {
            whisper -> tr("${whisperInstaller.displayName} · downloaded (more languages)", "${whisperInstaller.displayName} · descargado (más idiomas)")
            available -> tr("${TinyAsrEngine.DISPLAY_NAME} · included in the app", "${TinyAsrEngine.DISPLAY_NAME} · incluido en la app")
            else -> tr("This build does not include the voice engine", "Esta compilación no incluye el motor de voz")
        }
        val (text, attrBg, attrFg) = when {
            !available -> Triple(tr("Not available", "No disponible"), com.google.android.material.R.attr.colorErrorContainer, com.google.android.material.R.attr.colorOnErrorContainer)
            preparing ->
                Triple(tr("Preparing", "Preparando"), com.google.android.material.R.attr.colorSecondaryContainer, com.google.android.material.R.attr.colorOnSecondaryContainer)
            else -> Triple(tr("✓ Ready", "✓ Listo"), com.google.android.material.R.attr.colorPrimaryContainer, com.google.android.material.R.attr.colorOnPrimaryContainer)
        }
        tvWhisperBadge.text = text
        tvWhisperBadge.backgroundTintList = ColorStateList.valueOf(MaterialColors.getColor(tvWhisperBadge, attrBg))
        tvWhisperBadge.setTextColor(MaterialColors.getColor(tvWhisperBadge, attrFg))
    }

    /**
     * Whisper switch under "Voice notes": TinyASR (included, English/Spanish/Italian/Portuguese) is the default; Whisper covers more languages but is
     * slower and its 57 MB model is downloaded only if the user turns this on. Only the chosen engine is loaded in memory.
     */
    private fun setupWhisperOption(prefs: SharedPreferences) {
        val sw = findViewById<CompoundButton>(R.id.switchWhisper)
        sw.visibility = View.VISIBLE
        sw.text = tr("Use Whisper instead of TinyASR: more languages, but slower (downloads a 57 MB model once)",
            "Usar Whisper en vez de TinyASR: más idiomas, pero más lento (descarga una vez un modelo de 57 MB)")
        var internal = false
        fun setChecked(v: Boolean) { internal = true; sw.isChecked = v; internal = false }
        setChecked(VoiceEngines.chosen(this) == VoiceEngines.WHISPER)
        fun applyNote() {
            renderVoice(preparing = false)
            if (TelegramLlamaService.isRunning) Toast.makeText(this, tr("It will apply when the server restarts.", "Se aplicará al reiniciar el servidor."), Toast.LENGTH_SHORT).show()
        }
        sw.setOnCheckedChangeListener { _, checked ->
            if (internal) return@setOnCheckedChangeListener
            if (!checked) {
                prefs.edit().putString(VoiceEngines.PREF_VOICE_ENGINE, VoiceEngines.TINYASR).apply()
                applyNote(); return@setOnCheckedChangeListener
            }
            if (whisperInstaller.findInstalledModel() != null) {
                prefs.edit().putString(VoiceEngines.PREF_VOICE_ENGINE, VoiceEngines.WHISPER).apply()
                applyNote(); return@setOnCheckedChangeListener
            }
            setChecked(false)
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("Download the Whisper model?", "¿Descargar el modelo Whisper?"))
                .setMessage(tr("OpenAI Whisper base (MIT, converted by the whisper.cpp project), 57 MB, from Hugging Face. It is used on this device only. It understands many more languages than TinyASR but is much slower. While it is on, TinyASR is not loaded.",
                    "OpenAI Whisper base (MIT, convertido por el proyecto whisper.cpp), 57 MB, desde Hugging Face. Se usa solo en este dispositivo. Entiende muchos más idiomas que TinyASR pero es mucho más lento. Mientras esté activado, TinyASR no se carga."))
                .setNegativeButton(tr("Cancel", "Cancelar"), null)
                .setPositiveButton(tr("Download", "Descargar")) { _, _ ->
                    sw.isEnabled = false
                    lifecycleScope.launch {
                        var lastPct = -1
                        val res = whisperInstaller.download { bytes ->
                            val pct = (bytes * 100 / WhisperModelInstaller.SIZE).toInt()
                            if (pct != lastPct) { lastPct = pct; runOnUiThread { tvWhisperStatus.text = tr("Downloading Whisper… $pct %", "Descargando Whisper… $pct %") } }
                        }
                        sw.isEnabled = true
                        if (res.isSuccess) {
                            prefs.edit().putString(VoiceEngines.PREF_VOICE_ENGINE, VoiceEngines.WHISPER).apply()
                            setChecked(true)
                            applyNote()
                        } else {
                            renderVoice(preparing = false)
                            Toast.makeText(this@MainActivity, tr("The download failed: ${res.exceptionOrNull()?.message}", "Falló la descarga: ${res.exceptionOrNull()?.message}"), Toast.LENGTH_LONG).show()
                        }
                    }
                }
                .show()
        }
    }


    // --------------------------------------------------------------- actions

    private fun onToggleServer() {
        if (TelegramLlamaService.isRunning) {
            // Stop = free everything: the service empties the cache; the app stays open.
            TelegramLlamaService.exitProcessOnDestroy = true
            stopService(Intent(this, TelegramLlamaService::class.java))
            renderServerState(false, tr("Status: Off", "Estado: Apagado"))
            Toast.makeText(this, tr("Server stopped: cache freed.", "Servidor parado: caché liberada."), Toast.LENGTH_SHORT).show()
            return
        }
        if (askForUnrestrictedBattery()) return

        if (connMode() == MODE_REMOTE) {
            // The screen of another phone: no model here.
            if (com.localai.latas.net.NetStore(prefs).remoteHost == null) { startActivity(Intent(this, NetworkActivity::class.java)); return }
            renderServerState(true, tr("⏳ Connecting to the other phone…", "⏳ Conectando con el otro teléfono…"))
            startForegroundService(Intent(this, TelegramLlamaService::class.java).apply { putExtra("MODE", MODE_REMOTE) })
            return
        }
        val inApp = inAppMode()
        val token = if (inApp) "" else etBotToken.text.toString().trim()
        val chatId = if (inApp) com.localai.latas.bot.InAppChat.CHAT_ID else etChatId.text.toString().trim().toLongOrNull() ?: 0L
        if (!inApp) {
            if (token.isEmpty() || chatId == 0L) {
                showConnConfig(true)
                renderServerState(false, tr("⚠️ Enter your Bot Token and your numeric Chat ID.", "⚠️ Introduce tu Bot Token y tu Chat ID numérico."))
                return
            }
            if (!TokenStore.save(prefs, token)) {
                Toast.makeText(this, tr("This phone's secure storage is not available: the bot token is kept only while the app is open and is not saved.", "El almacén seguro de este teléfono no está disponible: el token del bot solo se conserva mientras la app esté abierta y no se guarda."), Toast.LENGTH_LONG).show()
            }
            prefs.edit().putLong("CHAT_ID", chatId).apply()
        }

        val option = selected ?: return
        val modelFile: File
        val mmprojFile: File?
        when (option) {
            is ModelOption.Catalog -> {
                val m = option.model
                if (!downloader.isDownloaded(m)) {
                    // Download first (only what is missing), then start automatically.
                    startWhenDownloaded = true
                    if (downloadStates[m.id] !is DownloadState.Downloading) startDownload(m)
                    renderSelection()
                    renderServerState(false, TelegramLlamaService.lastStatusMessage)
                    return
                }
                modelFile = downloader.modelFile(m)!!
                mmprojFile = if (m.hasVision && switchVision.isChecked) downloader.mmprojFile(m) else null
            }
            is ModelOption.Local -> {
                modelFile = option.file
                mmprojFile = if (switchVision.isChecked) selectedMmproj else null
            }
        }

        prefs.edit()
            .putString(TelegramLlamaService.PREF_MODEL_PATH, modelFile.absolutePath)
            .putString(TelegramLlamaService.PREF_MMPROJ_PATH, mmprojFile?.absolutePath)
            .apply()

        val serviceIntent = Intent(this, TelegramLlamaService::class.java).apply {
            putExtra("BOT_TOKEN", token)
            putExtra("CHAT_ID", chatId)
            putExtra("MODE", connMode())
            putExtra("MODEL_PATH", modelFile.absolutePath)
            if (mmprojFile != null) putExtra("MMPROJ_PATH", mmprojFile.absolutePath)
        }
        renderServerState(true, tr("⏳ Loading ${option.title} into memory…", "⏳ Cargando ${option.title} en memoria…"))
        startForegroundService(serviceIntent)
    }

    private fun onDownloadButton() {
        val m = (selected as? ModelOption.Catalog)?.model ?: return
        if (downloadStates[m.id] is DownloadState.Downloading) {
            downloader.cancel(m)
            startWhenDownloaded = false
            downloadStates[m.id] = DownloadState.NotDownloaded
            modelAdapter.notifyDataSetChanged()
            renderSelection()
            renderServerState(TelegramLlamaService.isRunning, TelegramLlamaService.lastStatusMessage)
        } else {
            startDownload(m)
        }
    }

    private fun startDownload(m: CatalogModel) {
        failures.remove(m.id)
        val dir = downloader.modelsDir
        val neededBytes = (m.approxSizeGb * 1.05 * 1024 * 1024 * 1024).toLong() - downloader.downloadedSizeBytes(m)
        if (dir == null) {
            failures[m.id] = tr("Storage not available.", "Almacenamiento no disponible.")
            renderSelection()
            return
        }
        if (dir.usableSpace < neededBytes) {
            failures[m.id] = tr("Not enough space: you need ≈ ${ModelManager.formatSize(neededBytes)} free.", "Espacio insuficiente: necesitas ≈ ${ModelManager.formatSize(neededBytes)} libres.")
            startWhenDownloaded = false
            renderSelection()
            return
        }

        btnDownload.isEnabled = false
        tvModelInfo.text = tr("${m.description}\n🔎 Looking for files on Hugging Face…", "${m.description}\n🔎 Buscando archivos en Hugging Face…")
        lifecycleScope.launch {
            val result = downloader.start(m)
            btnDownload.isEnabled = true
            result.onFailure { err ->
                failures[m.id] = err.message ?: tr("The download could not be started.", "No se pudo iniciar la descarga.")
                startWhenDownloaded = false
                renderServerState(TelegramLlamaService.isRunning, TelegramLlamaService.lastStatusMessage)
            }
            pollDownloads()
            renderSelection()
        }
    }

    private fun onDeleteButton() {
        val option = selected ?: return
        if (TelegramLlamaService.isRunning) {
            Toast.makeText(this, tr("Stop the server before deleting a model.", "Detén el servidor antes de eliminar un modelo."), Toast.LENGTH_SHORT).show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Delete ${option.title}?", "¿Eliminar ${option.title}?"))
            .setMessage(tr("The space will be freed. You can download it again whenever you want.", "Se liberará el espacio. Podrás volver a descargarlo cuando quieras."))
            .setNegativeButton(tr("Cancel", "Cancelar"), null)
            .setPositiveButton(tr("Delete", "Eliminar")) { _, _ ->
                when (option) {
                    is ModelOption.Catalog -> downloader.delete(option.model)
                    is ModelOption.Local -> option.file.delete()
                }
                reloadOptions(if (option is ModelOption.Catalog) option.key else null)
            }
            .show()
    }

    /** Files of models that were taken out of the app (licence): they stay on the phone until deleted, so they are marked in the list. */
    private val retiredModelFiles = mapOf(
        "image-sd-turbo.gguf" to tr("SD-Turbo (retired)", "SD-Turbo (retirado)"),
        "image-sd15-npu" to tr("SD 1.5 NPU (retired)", "SD 1.5 NPU (retirado)"),
        "image-sd21-npu" to tr("SD 2.1 NPU (retired)", "SD 2.1 NPU (retirado)"),
        "image-taesd.safetensors" to tr("SD-Turbo decoder (retired)", "decodificador de SD-Turbo (retirado)"),
        "image-sdxl-turbo.gguf" to tr("SDXL-Turbo (retired)", "SDXL-Turbo (retirado)"),
        "lfm2.5-8b-a1b.gguf" to tr("LFM2.5 8B-A1B (retired)", "LFM2.5 8B-A1B (retirado)")
    )

    private fun sizeOf(f: File): Long = if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length()

    /** Lists every model file and folder (NPU models are folders) the app holds; the system file manager cannot see them. */
    private fun showModelFiles() {
        val dirs = (listOf(File(filesDir, "models")) + SharedModels.searchDirs(this)).distinct()
        val files = dirs.flatMap { d -> d.listFiles()?.toList().orEmpty() }
            .sortedWith(compareByDescending<File> { it.name in retiredModelFiles }.thenBy { it.name.lowercase() })
        if (files.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("Model files", "Archivos de modelos"))
                .setMessage(tr("No files.\n\n", "No hay archivos.\n\n") + dirs.joinToString("\n") { it.absolutePath })
                .setPositiveButton(tr("Close", "Cerrar"), null)
                .show()
            return
        }
        val labels = files.map { f ->
            val retired = retiredModelFiles[f.name]?.let { tr("🗑 Model retired from the app: $it\n", "🗑 Modelo retirado de la app: $it\n") }.orEmpty()
            "$retired${f.name}${if (f.isDirectory) "/" else ""}\n${ModelManager.formatSize(sizeOf(f))} · ${f.parentFile?.absolutePath}"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Model files (tap one to delete it)", "Archivos de modelos (toca uno para eliminarlo)"))
            .setItems(labels) { _, index ->
                val file = files[index]
                if (TelegramLlamaService.isRunning) {
                    Toast.makeText(this, tr("Stop the server before deleting files.", "Detén el servidor antes de eliminar archivos."), Toast.LENGTH_SHORT).show()
                    return@setItems
                }
                MaterialAlertDialogBuilder(this)
                    .setTitle(tr("Delete ${file.name}?", "¿Eliminar ${file.name}?"))
                    .setNegativeButton(tr("Cancel", "Cancelar"), null)
                    .setPositiveButton(tr("Delete", "Eliminar")) { _, _ ->
                        file.deleteRecursively()
                        reloadOptions(selected?.key)
                        showModelFiles()   // show the list again, without it
                    }
                    .show()
            }
            .setPositiveButton(tr("Close", "Cerrar"), null)
            .show()
    }

    /** Legal notices: LATAS's own, third-party code, and Qualcomm's (shipped in the APK assets under licenses/qnn). */
    private fun showLicences() {
        val text = "LATAS by Jorge González Núñez (joglezn)\nhttps://github.com/joglezn/LATAS\n" +
            "Copyright (C) 2026 Jorge González Núñez. Free software under the GNU Affero General Public License v3.0 " +
            "(AGPL-3.0), with the attribution terms of the NOTICE file in the repository. It comes WITHOUT ANY WARRANTY. " +
            "Source code: https://github.com/joglezn/LATAS\n" +
            "Closed commercial use: contact the author first (COMMERCIAL.md in the repository).\n\n" +
            "Third-party code (each keeps its own licence): llama.cpp, whisper.cpp and stable-diffusion.cpp (MIT, " +
            "The ggml authors / leejet), and inside them cpp-httplib, nlohmann/json, miniz, miniaudio, subprocess.h, stb, xxHash, " +
            "oniguruma (BSD-2-Clause), utf8proc (MIT, Unicode data), darts-clone (BSD-3-Clause), zip; OpenCL Headers and ICD " +
            "Loader (Apache-2.0, Khronos); TinyASR, the voice engine packaged in the app (Telegram, Apache-2.0; its models were trained mainly on YODAS v3, CC BY 3.0, and use Silero VAD, MIT, and a language identifier derived from OpenAI Whisper, MIT); the optional Whisper model (OpenAI, MIT; downloaded only on request); " +
            "AndroidX, Material Components, Kotlin coroutines, Room and OkHttp (Apache-2.0). Full list in the NOTICE file of the repository; " +
            "the licence texts are in the app's assets (licenses/third-party/) and in the licenses/ folder of the repository.\n\n" +
            "Upscaler model packaged in the app (NPU images): Real-ESRGAN-General-x4v3, BSD 3-Clause, Copyright (c) 2021 Xintao Wang, " +
            "exported by Qualcomm AI Hub (BSD-3-Clause, Copyright 2025 Qualcomm Technologies, Inc. and/or its subsidiaries). " +
            "Provided \"AS IS\", without warranties; the names of the copyright holders are not used to endorse this app.\n\n" +
            "NPU plugin for text (only if you download it): published by the llama.cpp project (MIT), built by that project with Qualcomm's " +
            "Hexagon SDK; it is not part of LATAS and its terms are those of its authors (see the NOTICE).\n\n" +
            "Qualcomm: this app includes the Qualcomm AI Engine Direct (QNN) runtime, provided by Qualcomm Technologies, Inc. " +
            "under its AI Stack License and incorporated here in object code only. Copyright (c) Qualcomm Technologies, Inc. " +
            "and/or its subsidiaries. All rights reserved. Qualcomm, Snapdragon and Hexagon are trademarks of Qualcomm " +
            "Incorporated, registered in the United States and other countries; all Qualcomm Incorporated trademarks " +
            "are used with permission. Other products and brand names may be trademarks of their respective owners. " +
            "The Qualcomm runtime is not covered by the AGPL and is not a contribution to any open source project.\n\n" +
            "The author does not export this app and does not authorise any use contrary to Qualcomm's restrictions on its components " +
            "(high-risk applications, export-control end uses); see the notice \"Export & restricted uses\". " +
            "LATAS is independent of Telegram: it is not affiliated with, endorsed or sponsored by Telegram.\n\n" +
            "AI models are downloaded from their original sources and keep their own licences.\n\n" +
            "Models published by the author (CreativeML Open RAIL-M / Open RAIL++-M, derived from Stable Diffusion 1.5, SDXL and DreamShaper):\n" +
            "• DreamShaper 8 for the NPU: https://huggingface.co/jaygensi/dreamshaper-8-npu\n" +
            "• DreamShaper XL v2 Turbo for the NPU: https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu\n" +
            "• DreamShaper XL + \"nice hands\" LoRA (MIT, ntc-ai) for the NPU: https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-hands-npu\n" +
            "• NPU VAE encoder (photos as input): https://huggingface.co/jaygensi/sd-vae-encoder-npu"
        // Links are tappable (and the text can be selected).
        val tv = TextView(this).apply {
            this.text = text
            textSize = 14f
            autoLinkMask = android.text.util.Linkify.WEB_URLS
            setTextIsSelectable(true)
            setPadding(48, 24, 48, 8)
        }
        android.text.util.Linkify.addLinks(tv, android.text.util.Linkify.WEB_URLS)
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Licences and notices", "Licencias y avisos"))
            .setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton(tr("Close", "Cerrar"), null)
            .setNeutralButton(tr("Full Qualcomm notice", "Aviso completo de Qualcomm")) { _, _ -> showQualcommNotice() }
            .setNegativeButton(tr("Export & restricted uses", "Exportación y usos restringidos")) { _, _ -> showNoticeFile() }
            .show()
    }

    /** The repository's NOTICE file (shipped as an asset): third-party code, Qualcomm notices, export control and restricted uses. */
    private fun showNoticeFile() {
        val notice = try {
            assets.open("licenses/NOTICE.txt").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            "NOTICE: https://github.com/joglezn/LATAS/blob/main/NOTICE"
        }
        val tv = TextView(this).apply {
            this.text = notice
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(48, 24, 48, 8)
        }
        android.text.util.Linkify.addLinks(tv, android.text.util.Linkify.WEB_URLS)
        MaterialAlertDialogBuilder(this)
            .setTitle("NOTICE")
            .setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton(tr("Close", "Cerrar"), null)
            .show()
    }

    private fun showQualcommNotice() {
        val notice = try {
            assets.open("licenses/qnn/NOTICE.txt").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            tr("The Qualcomm notices file (licenses/qnn/NOTICE.txt) is not in this build: the Qualcomm runtime was not included.", "El archivo de avisos de Qualcomm (licenses/qnn/NOTICE.txt) no está en esta compilación: no se incluyó el runtime de Qualcomm.")
        }
        val tv = TextView(this).apply {
            text = notice
            textSize = 10f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(32, 16, 32, 16)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Qualcomm: NOTICE.txt")
            .setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton(tr("Close", "Cerrar"), null)
            .show()
    }

    private fun showLog() {
        val text = AppLog.readTail(this, 30_000)
        val tv = TextView(this).apply {
            this.text = text
            textSize = 10f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(32, 16, 32, 16)
        }
        val scroll = android.widget.ScrollView(this).apply {
            addView(tv)
            post { fullScroll(View.FOCUS_DOWN) }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("App log", "Log de la app"))
            .setView(scroll)
            .setPositiveButton(tr("Share file", "Compartir archivo")) { _, _ -> shareLog() }
            .setNeutralButton(tr("Copy", "Copiar")) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("LATAS log", text))
                Toast.makeText(this, tr("Log copied", "Log copiado"), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(tr("Close", "Cerrar"), null)
            .show()
    }

    private fun shareLog() {
        try {
            val file = AppLog.exportForShare(this)
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, tr("Share log", "Compartir log")))
        } catch (e: Exception) {
            Toast.makeText(this, tr("Could not share: ${e.message}", "No se pudo compartir: ${e.message}"), Toast.LENGTH_LONG).show()
        }
    }

    private fun importModel(uri: Uri) {
        if (importing) return
        importing = true
        btnImportModel.isEnabled = false
        btnImportModel.text = tr("Copying file…", "Copiando archivo…")
        lifecycleScope.launch {
            val result = modelManager.importModelFromUri(this@MainActivity, uri)
            importing = false
            btnImportModel.isEnabled = true
            btnImportModel.text = tr("Import your own .gguf", "Importar un .gguf propio")
            result.onSuccess { file ->
                val isMmproj = file.name.contains("mmproj", true)
                if (isMmproj) prefs.edit().putString(PREF_LOCAL_MMPROJ, file.name).apply()
                reloadOptions(if (isMmproj) selected?.key else "local:${file.name}")
                Toast.makeText(this@MainActivity, tr("Imported: ${file.name}", "Importado: ${file.name}"), Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, tr("Import error: ${err.message}", "Error importando: ${err.message}"), Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Button in Settings → Models and tools: downloads (after asking) llama.cpp's Hexagon plugin and this chip's NPU kernels, which the text model needs
     * for the NPU; pressed when they are installed it deletes them.
     */
    private fun setupNpuKernelsTest() {
        val visible = NpuSupport.textChipSupported()
        btnNpuKernelsTest.isVisible = visible
        tvNpuKernelsTest.isVisible = visible
        if (!visible) return
        fun refresh() {
            btnNpuKernelsTest.text = if (com.localai.latas.llama.NpuKernels.isInstalled(this))
                tr("NPU plugin installed (tap to remove)", "Complemento del NPU instalado (toca para quitarlo)")
            else getString(R.string.npu_kernels_test)
        }
        refresh()
        btnNpuKernelsTest.setOnClickListener {
            if (com.localai.latas.llama.NpuKernels.isInstalled(this)) {
                com.localai.latas.llama.NpuKernels.remove(this)
                prefs.edit().putBoolean(TelegramLlamaService.PREF_NPU_TEXT, false).apply()
                recreate()
                return@setOnClickListener
            }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(tr("Download the NPU plugin?", "¿Descargar el complemento del NPU?"))
                .setMessage(tr(
                    "The NPU support of the text model is not part of LATAS. It is a plugin that the llama.cpp project publishes (github.com/ggml-org/llama.cpp, releases); about 66 MB are downloaded, checked, and kept in the app's data folder. LICENCE: the NPU files were built by that project with Qualcomm's Hexagon SDK. LATAS did not build them, does not redistribute them and has found no licence text for that SDK that says what may be done with them. By downloading you accept the terms of those files and of their authors, and you are responsible for how you use them, including Qualcomm's export-control and restricted-use rules (see \"Licences and notices\"). LATAS and its author accept no liability for this.",
                    "El soporte de NPU del modelo de texto no forma parte de LATAS. Es un complemento que publica el proyecto llama.cpp (github.com/ggml-org/llama.cpp, releases); se descargan unos 66 MB, se comprueban y se guardan en la carpeta de datos de la app. LICENCIA: los archivos del NPU los compiló ese proyecto con el Hexagon SDK de Qualcomm. LATAS no los compiló, no los redistribuye y no ha encontrado un texto de licencia de ese SDK que diga qué se puede hacer con ellos. Al descargarlos aceptas las condiciones de esos archivos y de sus autores y eres responsable del uso que hagas, incluidas las normas de exportación y de usos restringidos de Qualcomm (ver \"Licencias y avisos\"). LATAS y su autor no asumen ninguna responsabilidad por ello."))
                .setNegativeButton(tr("Cancel", "Cancelar"), null)
                .setPositiveButton(tr("Download", "Descargar")) { _, _ -> downloadNpuPlugin(::refresh) }
                .show()
        }
    }

    /**
     * Content filters (see ContentGuard). In the Play edition they are always on and cannot be changed; in the GitHub edition the box is on by default and
     * turning it off asks first. In BOTH editions the protection against sexual content involving minors stays on whatever the box says.
     */
    private fun setupContentFilters() {
        com.localai.latas.bot.ContentGuard.configure(prefs)
        if (!com.localai.latas.bot.ContentGuard.userCanDisable) {
            switchContentFilters.isChecked = true
            switchContentFilters.isEnabled = false
            return
        }
        switchContentFilters.isChecked = com.localai.latas.bot.ContentGuard.enabled
        switchContentFilters.setOnCheckedChangeListener { button, checked ->
            if (checked) {
                prefs.edit().putBoolean(com.localai.latas.bot.ContentGuard.PREF_FILTERS, true).apply()
                com.localai.latas.bot.ContentGuard.configure(prefs)
                return@setOnCheckedChangeListener
            }
            // Undo the tap until it is confirmed.
            button.setOnCheckedChangeListener(null)
            button.isChecked = true
            button.setOnCheckedChangeListener { _, _ -> setupContentFilters() }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(tr("Turn off the content filters?", "¿Desactivar los filtros de contenido?"))
                .setMessage(tr(
                    "The protection against sexual content involving minors (and the check of photos for children) stays ON: it cannot be turned off. Without them LATAS no longer blocks requests for sexual content, graphic violence, hate content or fake pictures of real people, and the models are not told to refuse them. What you make is your responsibility: you must follow the law that applies to you, the licences of the models you use and Telegram's terms. Sexual content involving minors is illegal and must never be requested. Do you want to turn them off?",
                    "La protección contra el contenido sexual con menores (y la revisión de fotos para detectar niños) SIGUE activada: no se puede desactivar. Sin ellos LATAS deja de bloquear peticiones de contenido sexual, violencia gráfica, contenido de odio o imágenes falsas de personas reales, y a los modelos no se les indica que las rechacen. Lo que crees es responsabilidad tuya: debes cumplir la ley que te aplique, las licencias de los modelos que uses y las condiciones de Telegram. El contenido sexual con menores es ilegal y nunca debe pedirse. ¿Quieres desactivarlos?"))
                .setNegativeButton(tr("Keep them on", "Mantenerlos activados")) { _, _ -> setupContentFilters() }
                .setPositiveButton(tr("Turn off", "Desactivar")) { _, _ ->
                    prefs.edit().putBoolean(com.localai.latas.bot.ContentGuard.PREF_FILTERS, false).apply()
                    com.localai.latas.bot.ContentGuard.configure(prefs)
                    setupContentFilters()
                }
                .setCancelable(false)
                .show()
        }
    }

    /** Reports of AI content (made with /report in Telegram, kept only on the phone) and the privacy policy (shipped inside the app). */
    /** The image model chosen last time, never an NPU one in the Play edition (which has none); DreamShaper XL when there is none. */
    private fun lastImageVariant(): ImageVariant =
        ImageVariant.values().firstOrNull { it.key == prefs.getString(PREF_LAST_IMAGE, null) && !(com.localai.latas.BuildConfig.EDITION_PLAY && it.npu) } ?: ImageVariant.DSXL

    private fun setupReportsAndPrivacy() {
        val store = com.localai.latas.bot.ReportStore(File(filesDir, "reports"))
        fun refreshLabel() { btnReports.text = getString(R.string.reports) + " (" + store.count() + ")" }
        refreshLabel()
        btnReports.setOnClickListener { showReports(store) { refreshLabel() } }
        btnPrivacy.setOnClickListener { showPrivacyPolicy() }
    }

    private fun showReports(store: com.localai.latas.bot.ReportStore, changed: () -> Unit) {
        val list = store.list()
        if (list.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(tr("Reports", "Denuncias"))
                .setMessage(tr("No reports. In the Telegram chat, send /report right after an answer, picture or video you want to report. The report stays on this phone until you send it or delete it.",
                    "No hay denuncias. En el chat de Telegram, envía /report justo después de la respuesta, imagen o vídeo que quieras denunciar. La denuncia se queda en este teléfono hasta que la envíes o la borres."))
                .setPositiveButton(tr("Close", "Cerrar"), null)
                .show()
            return
        }
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
        val labels = list.map { "${fmt.format(java.util.Date(it.time))} · ${it.kind} · ${it.request.replace('\n', ' ').take(50)}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Reports", "Denuncias"))
            .setItems(labels) { _, i -> showReport(store, list[i], changed) }
            .setNeutralButton(tr("Delete all", "Borrar todas")) { _, _ -> store.clear(); changed() }
            .setPositiveButton(tr("Close", "Cerrar"), null)
            .show()
    }

    private fun showReport(store: com.localai.latas.bot.ReportStore, r: com.localai.latas.bot.ReportStore.Report, changed: () -> Unit) {
        val tv = TextView(this).apply {
            text = tr("Kind: ${r.kind}\nRequest: ${r.request}\n\n${if (r.kind == "text") "Answer" else "Prompt drawn"}: ${r.content}\n\nNote: ${r.note.ifBlank { "-" }}\n\n",
                "Tipo: ${r.kind}\nPetición: ${r.request}\n\n${if (r.kind == "text") "Respuesta" else "Prompt dibujado"}: ${r.content}\n\nNota: ${r.note.ifBlank { "-" }}\n\n") +
                (if (com.localai.latas.bot.ReportSender.configured)
                    tr("\"Send to the developer\" asks what you want to send and then sends this report to the developer's form from inside the app. Nothing is sent before you confirm.",
                        "«Enviar al desarrollador» te pregunta qué quieres enviar y envía esta denuncia al formulario del desarrollador desde dentro de la app. No se envía nada antes de que confirmes.")
                else
                    tr("\"Send to the developer\" opens a prefilled GitHub issue in your browser: you read it and decide whether to send it. Nothing is sent by the app.",
                        "«Enviar al desarrollador» abre en el navegador una incidencia de GitHub ya rellenada: tú la lees y decides si la envías. La app no envía nada por sí misma.")) + "\n\n" +
                tr("Contact: ${com.localai.latas.bot.ReportSender.SUPPORT_EMAIL}", "Contacto: ${com.localai.latas.bot.ReportSender.SUPPORT_EMAIL}")
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(48, 24, 48, 8)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Report", "Denuncia"))
            .setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton(tr("Send to the developer", "Enviar al desarrollador")) { _, _ ->
                if (com.localai.latas.bot.ReportSender.configured) ReportUi.showSend(this, store, r, changed) else openUrl(com.localai.latas.bot.ReportStore.issueUrl(r))
            }
            .setNegativeButton(tr("Delete", "Borrar")) { _, _ -> store.delete(r.id); changed() }
            .setNeutralButton(tr("Close", "Cerrar"), null)
            .show()
    }

    /** The privacy policy (PRIVACY.md of the repository, shipped in the APK) and a link to the same text online. */
    private fun showPrivacyPolicy() {
        val text = try {
            assets.open("licenses/PRIVACY.txt").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            tr("The policy is online: https://gist.github.com/joglezn/7917232e4b2f97acfb2302b47ecb33c8", "La política está en línea: https://gist.github.com/joglezn/7917232e4b2f97acfb2302b47ecb33c8")
        }
        val tv = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(48, 24, 48, 8)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(tr("Privacy policy", "Política de privacidad"))
            .setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton(tr("Close", "Cerrar"), null)
            .setNeutralButton(tr("Open online", "Abrir en línea")) { _, _ -> openUrl("https://gist.github.com/joglezn/7917232e4b2f97acfb2302b47ecb33c8") }
            .show()
    }

    private fun downloadNpuPlugin(refresh: () -> Unit) {
        btnNpuKernelsTest.isEnabled = false
        lifecycleScope.launch {
            val result = com.localai.latas.llama.NpuKernels.install(this@MainActivity) { done, total ->
                runOnUiThread {
                    tvNpuKernelsTest.text = tr("Downloading… ${done / 1_000_000} of ${if (total > 0) total / 1_000_000 else "?"} MB", "Descargando… ${done / 1_000_000} de ${if (total > 0) total / 1_000_000 else "?"} MB")
                }
            }
            btnNpuKernelsTest.isEnabled = true
            result.onSuccess { recreate() }.onFailure { e ->
                tvNpuKernelsTest.text = tr("Failed: ${e.message}", "Falló: ${e.message}")
                refresh()
            }
        }
    }

    private fun openUrl(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    // --------------------------------------------------------------- adapter

    private fun badgeAndSubtitle(option: ModelOption): Pair<String, String> = when (option) {
        is ModelOption.Catalog -> {
            val m = option.model
            when (val state = downloadStates[m.id]) {
                is DownloadState.Downloaded ->
                    "✅" to tr("Downloaded · ${ModelManager.formatSize(downloader.downloadedSizeBytes(m))}", "Descargado · ${ModelManager.formatSize(downloader.downloadedSizeBytes(m))}")
                is DownloadState.Downloading ->
                    "⏳" to tr("Downloading", "Descargando") + (if (state.percent >= 0) " ${state.percent} %" else "…")
                else -> "⬇️" to tr("≈ ${m.approxSizeGb} GB · ${m.description}", "≈ ${m.approxSizeGb} GB · ${m.description}")
            }
        }
        is ModelOption.Local -> "📁" to tr("Imported · ${ModelManager.formatSize(option.file.length())}", "Importado · ${ModelManager.formatSize(option.file.length())}")
    }

    private inner class ModelOptionAdapter :
        ArrayAdapter<ModelOption>(this@MainActivity, R.layout.item_model_option) {

        override fun getCount(): Int = options.size
        override fun getItem(position: Int): ModelOption = options[position]

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_model_option, parent, false)
            val option = options[position]
            val (badge, subtitle) = badgeAndSubtitle(option)
            view.findViewById<TextView>(R.id.tvBadge).text = badge
            view.findViewById<TextView>(R.id.tvTitle).text = option.title
            view.findViewById<TextView>(R.id.tvSubtitle).text = subtitle
            return view
        }

        override fun getFilter(): Filter = NoFilter(this)
    }

    private class NoFilterArrayAdapter(context: Context, items: List<String>) :
        ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, items) {
        override fun getFilter(): Filter = NoFilter(this)
    }

    /**
     * The dropdowns are pick-only: never filter the list by the field text.
     * The count must be the full size, or AutoCompleteTextView closes the popup.
     */
    private class NoFilter(private val adapter: ArrayAdapter<*>) : Filter() {
        override fun performFiltering(constraint: CharSequence?) = FilterResults().apply {
            count = adapter.count
        }
        override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
            adapter.notifyDataSetChanged()
        }
    }

    private data class Quad(val title: String, val container: Int, val onContainer: Int, val dot: Int)

    companion object {
        private const val PREF_SELECTED = "SELECTED_OPTION"
        private const val PREF_VISION = "VISION_ENABLED"
        private const val PREF_LAST_IMAGE = "LAST_IMAGE_MODEL"
        private const val PREF_BATTERY_ASKED = "BATTERY_UNRESTRICTED_ASKED"
        private const val PREF_CONN_MODE = "CONNECTION_MODE"
        private const val MODE_TELEGRAM = "telegram"
        private const val MODE_INAPP = "inapp"
        private const val MODE_SERVER = "server"   // API for computers (OpenAI / Anthropic style)
        private const val MODE_HOST = "host"       // phone host: another phone with LATAS is the screen
        private const val MODE_REMOTE = "remote"
        private const val PREF_TAB = "MAIN_TAB"
        private const val PREF_SETTINGS_OPEN = "SETTINGS_OPEN_GROUP"
        private const val PREF_LOCAL_MMPROJ = "LOCAL_MMPROJ"
        private const val NO_IMAGE_STATE = "image-off"
    }
}
