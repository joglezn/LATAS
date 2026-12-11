// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.util.concurrent.Executors

/** QR codes for pairing two phones: [bitmap] draws one, [QrScanActivity] reads one with the camera. Nothing is recorded or sent. */
object Qr {
    /** The QR code of [text] as a black-on-white bitmap with a quiet zone, [size] pixels wide. */
    fun bitmap(text: String, size: Int = 720): Bitmap {
        val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 2, EncodeHintType.CHARACTER_SET to "UTF-8")
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        val px = IntArray(m.width * m.height) { i -> if (m.get(i % m.width, i / m.width)) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
    }
}

/** Opens the camera, finds a QR code and returns its text in the result ([EXTRA_TEXT]). */
class QrScanActivity : AppCompatActivity() {
    companion object { const val EXTRA_TEXT = "text" }

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var preview: PreviewView
    @Volatile private var done = false
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else { toast(tr("Without the camera the code cannot be scanned. You can paste it instead.", "Sin la cámara no se puede escanear el código. Puedes pegarlo en su lugar.")); finish() }
    }

    private fun toast(t: String) = android.widget.Toast.makeText(this, t, android.widget.Toast.LENGTH_LONG).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = tr("Scan the QR code", "Escanear el código QR")
        preview = PreviewView(this)
        val hint = TextView(this).apply {
            text = tr("Point the camera at the QR code shown on the host phone (Network → Pair a phone).", "Apunta la cámara al código QR que muestra el teléfono anfitrión (Red → Emparejar un teléfono).")
            setTextColor(Color.WHITE); setBackgroundColor(0xAA000000.toInt()); textSize = 16f; gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        val root = FrameLayout(this).apply {
            addView(preview, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        setContentView(root)
        // The camera does not stay on forever: after a minute without a code it closes.
        handler.postDelayed({ if (!done) { toast(tr("No QR code found. Try again, or paste the code as text.", "No se encontró ningún código QR. Inténtalo de nuevo, o pega el código como texto.")); finish() } }, 60_000)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else askCamera.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = try { future.get() } catch (e: Exception) { toast(tr("The camera is not available.", "La cámara no está disponible.")); finish(); return@addListener }
            val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
            val reader = QRCodeReader()
            val hints = mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
            analysis.setAnalyzer(executor) { img ->
                try {
                    if (done) return@setAnalyzer
                    // Only the brightness plane (Y) is needed to read a QR code.
                    val plane = img.planes[0]
                    val w = img.width; val h = img.height; val stride = plane.rowStride
                    val data = ByteArray(plane.buffer.remaining()).also { plane.buffer.get(it) }
                    val result = try {
                        reader.decode(BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(data, stride, h, 0, 0, w, h, false))), hints)
                    } catch (_: Exception) { null } finally { reader.reset() }
                    val text = result?.text
                    if (text != null && !done) {
                        done = true
                        analysis.clearAnalyzer()
                        runOnUiThread { setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text)); finish() }
                    }
                } finally { img.close() }
            }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, analysis)
            } catch (e: Exception) { toast(tr("The camera could not start.", "No se pudo iniciar la cámara.")); finish() }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() { super.onDestroy(); handler.removeCallbacksAndMessages(null); executor.shutdown() }
}
