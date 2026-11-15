package com.localai.latas

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import com.localai.latas.llama.ModelManager
import com.localai.latas.service.TelegramLlamaService
import com.localai.latas.voice.WhisperModelInstaller
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var etBotToken: TextInputEditText
    private lateinit var etChatId: TextInputEditText
    private lateinit var spinnerModels: Spinner
    private lateinit var spinnerMmproj: Spinner
    private lateinit var btnImportModel: Button
    private lateinit var btnDeleteModel: Button
    private lateinit var btnImportMmproj: Button
    private lateinit var btnDeleteMmproj: Button
    private lateinit var btnLinkQwenVl: Button
    private lateinit var btnLinkQwenVl4b: Button
    private lateinit var btnLinkQwenOrg: Button
    private lateinit var btnLinkGemma4: Button
    private lateinit var btnLinkGemma4Mmproj: Button
    private lateinit var btnLinkGemma4E4b: Button
    private lateinit var btnToggleServer: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvWhisperStatus: TextView
    private lateinit var btnDownloadWhisper: Button

    private lateinit var modelManager: ModelManager
    private lateinit var whisperInstaller: WhisperModelInstaller
    private var baseModels: List<File> = emptyList()
    private var mmprojModels: List<File> = emptyList()

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val statusMsg = intent?.getStringExtra("STATUS_MSG") ?: return
            val running = intent.getBooleanExtra("IS_RUNNING", false)
            syncUiState(running, statusMsg)
        }
    }

    private val pickModelLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            tvStatus.text = "⏳ Copiando archivo al almacenamiento interno de LATAS..."
            setImportButtonsEnabled(false)
            lifecycleScope.launch {
                val result = modelManager.importModelFromUri(this@MainActivity, uri)
                setImportButtonsEnabled(true)
                result.onSuccess { file ->
                    val isMmproj = file.name.contains("mmproj", true)
                    refreshModelsSpinners(
                        selectBaseName = if (!isMmproj && !file.extension.equals("bin", true)) file.name else null,
                        selectMmprojName = if (isMmproj) file.name else null
                    )
                    tvStatus.text = "✅ Archivo importado: ${file.name}"
                }.onFailure { err ->
                    tvStatus.text = "❌ Error importando archivo: ${err.message}"
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        etBotToken = findViewById(R.id.etBotToken)
        etChatId = findViewById(R.id.etChatId)
        spinnerModels = findViewById(R.id.spinnerModels)
        spinnerMmproj = findViewById(R.id.spinnerMmproj)
        btnImportModel = findViewById(R.id.btnImportModel)
        btnDeleteModel = findViewById(R.id.btnDeleteModel)
        btnImportMmproj = findViewById(R.id.btnImportMmproj)
        btnDeleteMmproj = findViewById(R.id.btnDeleteMmproj)
        btnLinkQwenVl = findViewById(R.id.btnLinkQwenVl)
        btnLinkQwenVl4b = findViewById(R.id.btnLinkQwenVl4b)
        btnLinkQwenOrg = findViewById(R.id.btnLinkQwenOrg)
        btnLinkGemma4 = findViewById(R.id.btnLinkGemma4)
        btnLinkGemma4Mmproj = findViewById(R.id.btnLinkGemma4Mmproj)
        btnLinkGemma4E4b = findViewById(R.id.btnLinkGemma4E4b)
        btnToggleServer = findViewById(R.id.btnToggleServer)
        tvStatus = findViewById(R.id.tvStatus)
        tvWhisperStatus = findViewById(R.id.tvWhisperStatus)
        btnDownloadWhisper = findViewById(R.id.btnDownloadWhisper)

        modelManager = ModelManager(File(filesDir, "models"))
        whisperInstaller = WhisperModelInstaller(File(filesDir, "models"))
        refreshWhisperUi()

        val prefs = getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)
        etBotToken.setText(prefs.getString("BOT_TOKEN", ""))
        val savedChatId = prefs.getLong("CHAT_ID", 0L)
        if (savedChatId != 0L) etChatId.setText(savedChatId.toString())

        refreshModelsSpinners(
            selectBaseName = prefs.getString("SELECTED_MODEL", null),
            selectMmprojName = prefs.getString("SELECTED_MMPROJ", null)
        )

        btnLinkQwenVl.setOnClickListener { openUrl(ModelManager.URL_QWEN3_VL) }
        btnLinkQwenVl4b.setOnClickListener { openUrl(ModelManager.URL_QWEN3_VL_4B) }
        btnLinkQwenOrg.setOnClickListener { openUrl(ModelManager.URL_QWEN_ORG) }
        btnLinkGemma4.setOnClickListener { openUrl(ModelManager.URL_GEMMA4_12B) }
        btnLinkGemma4Mmproj.setOnClickListener { openUrl(ModelManager.URL_GEMMA4_12B_QAT) }
        btnLinkGemma4E4b.setOnClickListener { openUrl(ModelManager.URL_GEMMA4_E4B_QAT) }

        btnImportModel.setOnClickListener { pickModelLauncher.launch(arrayOf("*/*")) }
        btnImportMmproj.setOnClickListener { pickModelLauncher.launch(arrayOf("*/*")) }

        btnDownloadWhisper.setOnClickListener {
            btnDownloadWhisper.isEnabled = false
            lifecycleScope.launch {
                val result = whisperInstaller.ensureInstalled { percent ->
                    tvWhisperStatus.text = "⏳ Descargando Whisper: $percent%"
                }
                result.onSuccess { file ->
                    tvStatus.text = "✅ Whisper instalado: ${file.name}"
                }.onFailure { err ->
                    tvStatus.text = "❌ No se pudo descargar Whisper: ${err.message}"
                }
                refreshWhisperUi()
            }
        }

        btnDeleteModel.setOnClickListener {
            val idx = spinnerModels.selectedItemPosition
            if (idx in baseModels.indices) {
                tvStatus.text = modelManager.deleteModel(baseModels[idx].name)
                refreshModelsSpinners()
            }
        }

        btnDeleteMmproj.setOnClickListener {
            val idx = spinnerMmproj.selectedItemPosition - 1
            if (idx in mmprojModels.indices) {
                tvStatus.text = modelManager.deleteModel(mmprojModels[idx].name)
                refreshModelsSpinners()
            }
        }

        btnToggleServer.setOnClickListener {
            if (!TelegramLlamaService.isRunning) {
                val token = etBotToken.text.toString().trim()
                val chatId = etChatId.text.toString().trim().toLongOrNull() ?: 0L

                if (token.isEmpty() || chatId == 0L) {
                    tvStatus.text = "⚠️ Introduce tu Bot Token y tu Chat ID numérico."
                    return@setOnClickListener
                }

                val selectedIdx = spinnerModels.selectedItemPosition
                if (selectedIdx !in baseModels.indices) {
                    tvStatus.text = "⚠️ Descarga e importa un modelo .gguf antes de iniciar."
                    return@setOnClickListener
                }

                val selectedModel = baseModels[selectedIdx]
                val mmprojIdx = spinnerMmproj.selectedItemPosition - 1
                val selectedMmproj = if (mmprojIdx in mmprojModels.indices) mmprojModels[mmprojIdx] else null

                prefs.edit().apply {
                    putString("BOT_TOKEN", token)
                    putLong("CHAT_ID", chatId)
                    putString("SELECTED_MODEL", selectedModel.name)
                    putString("SELECTED_MMPROJ", selectedMmproj?.name)
                    apply()
                }

                val serviceIntent = Intent(this, TelegramLlamaService::class.java).apply {
                    putExtra("BOT_TOKEN", token)
                    putExtra("CHAT_ID", chatId)
                    putExtra("MODEL_PATH", selectedModel.absolutePath)
                    if (selectedMmproj != null) putExtra("MMPROJ_PATH", selectedMmproj.absolutePath)
                }

                syncUiState(true, "⏳ Cargando ${selectedModel.name} en RAM...")
                startForegroundService(serviceIntent)
            } else {
                stopService(Intent(this, TelegramLlamaService::class.java))
                syncUiState(false, "Estado: Apagado")
            }
        }
    }

    override fun onStart() {
        super.onStart()
        syncUiState(TelegramLlamaService.isRunning, TelegramLlamaService.lastStatusMessage)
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

    private fun syncUiState(running: Boolean, message: String) {
        tvStatus.text = message
        btnToggleServer.text = if (running) "Detener Servidor IA" else "Iniciar Servidor IA"
    }

    private fun refreshWhisperUi() {
        val installed = whisperInstaller.findInstalledModel()
        if (installed != null) {
            val mb = String.format("%.0f", installed.length() / (1024.0 * 1024.0))
            tvWhisperStatus.text = "✅ Instalado: ${installed.name} ($mb MB)"
            btnDownloadWhisper.isEnabled = false
            btnDownloadWhisper.text = "Whisper instalado"
        } else {
            tvWhisperStatus.text = "No instalado — se descargará automáticamente al iniciar el servidor."
            btnDownloadWhisper.isEnabled = true
            btnDownloadWhisper.text = "Descargar Whisper (${WhisperModelInstaller.WHISPER_TINY_SIZE_MB} MB)"
        }
    }

    private fun setImportButtonsEnabled(enabled: Boolean) {
        btnImportModel.isEnabled = enabled
        btnImportMmproj.isEnabled = enabled
    }

    private fun openUrl(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun refreshModelsSpinners(
        selectBaseName: String? = null,
        selectMmprojName: String? = null
    ) {
        baseModels = modelManager.getAvailableBaseModels()
        val baseLabels = if (baseModels.isEmpty()) {
            listOf("Sin modelos (.gguf) - Descarga e importa uno")
        } else {
            baseModels.map { file ->
                val gb = String.format("%.2f", file.length() / (1024.0 * 1024.0 * 1024.0))
                "${file.name} ($gb GB)"
            }
        }
        val baseAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, baseLabels)
        baseAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerModels.adapter = baseAdapter
        if (selectBaseName != null) {
            val idx = baseModels.indexOfFirst { it.name == selectBaseName }
            if (idx >= 0) spinnerModels.setSelection(idx)
        }

        mmprojModels = modelManager.getAvailableMmprojModels()
        val mmprojLabels = mutableListOf("Ninguno (Solo texto)")
        mmprojModels.forEach { file ->
            val mb = String.format("%.0f", file.length() / (1024.0 * 1024.0))
            mmprojLabels.add("${file.name} ($mb MB)")
        }
        val mmprojAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, mmprojLabels)
        mmprojAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerMmproj.adapter = mmprojAdapter
        if (selectMmprojName != null) {
            val idx = mmprojModels.indexOfFirst { it.name == selectMmprojName }
            if (idx >= 0) spinnerMmproj.setSelection(idx + 1)
        }
    }
}
