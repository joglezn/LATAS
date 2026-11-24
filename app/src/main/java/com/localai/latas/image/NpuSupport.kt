// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.image

import com.localai.latas.tr
import android.content.Context
import android.os.Build
import java.io.File

/**
 * Snapdragon NPU (Hexagon HTP) support for image generation.
 *
 * The models are Qualcomm AI Hub's Stable Diffusion 1.5 (w8a16) compiled as QNN context
 * binaries, one build per NPU generation. The QNN runtime ships inside the APK only when
 * the app was built with the Qualcomm AI Runtime SDK (see README).
 */
object NpuSupport {

    /** SoC model (Build.SOC_MODEL) -> Qualcomm AI Hub chipset name of the matching model build. */
    private val CHIPSETS = mapOf(
        // Hexagon V73 (Snapdragon 8 Gen 2). QCS8550 is the IoT version of the same chip.
        "SM8550" to "qcs8550_proxy",
        "SM8550P" to "qcs8550_proxy",
        "QCS8550" to "qcs8550_proxy",
        "QCM8550" to "qcs8550_proxy",
        // Hexagon V75 (Snapdragon 8 Gen 3)
        "SM8650" to "snapdragon_8gen3",
        "SM8650P" to "snapdragon_8gen3",
        // Hexagon V79 (Snapdragon 8 Elite)
        "SM8750" to "snapdragon_8_elite_for_galaxy",
        "SM8750P" to "snapdragon_8_elite_for_galaxy",
        // Hexagon V81 (Snapdragon 8 Elite Gen 5)
        "SM8850" to "snapdragon_8_elite_gen5_for_galaxy",
        "SM8850P" to "snapdragon_8_elite_gen5_for_galaxy",
    )

    private const val MODELS_BASE = "https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/"

    /** Files the native engine needs in the model directory. */
    val MODEL_FILES = listOf("text_encoder.bin", "unet.bin", "vae.bin")

    fun soc(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.uppercase().takeIf { it.isNotBlank() } else null

    /**
     * LATAS's own NPU builds (e.g. DreamShaper 8 on Hugging Face) are named after the SoC family, one zip per
     * NPU generation: a context binary only loads on the Hexagon version it was compiled for.
     */
    private val SOC_FAMILY = mapOf(
        "qcs8550_proxy" to "sm8550",
        "snapdragon_8gen3" to "sm8650",
        "snapdragon_8_elite_for_galaxy" to "sm8750",
        "snapdragon_8_elite_gen5_for_galaxy" to "sm8850",
    )

    /**
     * Download URL of the model built for this phone's NPU, or null if there is none. With a [template]
     * (a URL containing "{soc}") it is one of LATAS's own builds; otherwise Qualcomm AI Hub's SD 1.5 / 2.1.
     */
    fun modelUrl(sdVersion: Int = 1, template: String = ""): String? {
        val chipset = soc()?.let { CHIPSETS[it] } ?: return null
        if (template.isNotEmpty()) return SOC_FAMILY[chipset]?.let { template.replace("{soc}", it) }
        val model = if (sdVersion == 2) "stable_diffusion_v2_1" else "stable_diffusion_v1_5"
        return "$MODELS_BASE$model/releases/v0.66.0/$model-qnn_context_binary-w8a16-qualcomm_$chipset.zip"
    }

    /**
     * Virtual NPU sessions llama.cpp's Hexagon backend can use. It forces a single one on
     * Hexagon V73 (Snapdragon 8 Gen 2, "SoCs archs lower than v75"); newer chips can split a
     * model by layers over several.
     */
    fun npuSessions(): Int = if (CHIPSETS[soc()] == "qcs8550_proxy") 1 else 4

    /** Hexagon generation of this phone's chip, for the Real-ESRGAN upscaler build that matches it. */
    private val HEXAGON_ARCH = mapOf(
        "qcs8550_proxy" to "v73",
        "snapdragon_8gen3" to "v75",
        "snapdragon_8_elite_for_galaxy" to "v79",
        "snapdragon_8_elite_gen5_for_galaxy" to "v81",
    )

    /**
     * Real-ESRGAN-General-x4v3 compiled for this chip's NPU (bundled in the APK, see assets/upscaler),
     * copied out of the APK once so the native code can map it. Null if there is no build for this chip.
     */
    fun upscalerModel(context: Context): File? {
        val arch = CHIPSETS[soc()]?.let { HEXAGON_ARCH[it] } ?: return null
        val name = "esrgan_$arch.bin"
        val dest = File(File(context.filesDir, "upscaler").apply { mkdirs() }, name)
        return try {
            val size = context.assets.openFd("upscaler/$name").use { it.length }
            if (!dest.exists() || dest.length() != size) {
                context.assets.open("upscaler/$name").use { input ->
                    val tmp = File(dest.parentFile, "$name.part")
                    tmp.outputStream().use { input.copyTo(it) }
                    tmp.renameTo(dest)
                }
            }
            dest.takeIf { it.exists() }
        } catch (_: Exception) {
            null
        }
    }

    fun nativeLibDir(context: Context): String = context.applicationInfo.nativeLibraryDir

    /** The QNN runtime libraries were packaged (the app was built with the QAIRT SDK). */
    fun runtimeInstalled(context: Context): Boolean =
        File(nativeLibDir(context), "libQnnHtp.so").exists() && ImageGenerator.npuCompiledIn()

    /** Null when the NPU can be used, otherwise why not (shown in the app). */
    fun unsupportedReason(context: Context): String? = when {
        modelUrl() == null -> tr("This phone (${soc() ?: "unknown SoC"}) has no compatible Snapdragon NPU.", "Este teléfono (${soc() ?: "SoC desconocido"}) no tiene un NPU Snapdragon compatible.")
        !runtimeInstalled(context) -> tr("This build of LATAS does not include the NPU engine (it is built with Qualcomm's QAIRT SDK).", "Esta compilación de LATAS no incluye el motor NPU (se compila con el SDK QAIRT de Qualcomm).")
        else -> null
    }

    fun isSupported(context: Context): Boolean = unsupportedReason(context) == null

    /** The phone's chip has an NPU generation that llama.cpp's Hexagon backend supports. */
    fun textChipSupported(): Boolean = CHIPSETS.containsKey(soc())

    /**
     * The build packaged llama.cpp's Hexagon NPU kernels (libggml-htp-v*.so, built with the
     * Hexagon SDK; see README). Without them the text model cannot use the NPU.
     */
    fun textKernelsPackaged(context: Context): Boolean =
        File(nativeLibDir(context)).listFiles { f -> f.name.startsWith("libggml-htp-v") && f.name.endsWith(".so") }
            ?.isNotEmpty() == true

    /** Null when the text model can use the NPU, otherwise why not (shown in the app). */
    fun textUnsupportedReason(context: Context): String? = when {
        !textChipSupported() -> tr("This phone (${soc() ?: "unknown SoC"}) has no compatible Snapdragon NPU.", "Este teléfono (${soc() ?: "SoC desconocido"}) no tiene un NPU Snapdragon compatible.")
        !textKernelsPackaged(context) ->
            tr("This build does not include the NPU kernels for text (they are built with the Hexagon SDK; see the README).", "Esta compilación no incluye los kernels del NPU para texto (se compilan con el Hexagon SDK; ver README).")
        else -> null
    }
}
