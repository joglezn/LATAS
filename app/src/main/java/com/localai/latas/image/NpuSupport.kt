// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.image

import com.localai.latas.BuildConfig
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
        // Hexagon V81 (Snapdragon 8 Gen 5, SM8845; QNN soc id 97). EXPERIMENTAL and for the TEXT model only: llama.cpp's Hexagon backend picks its kernels by the
        // DSP's architecture (v81) and reads the VTCM size from the hardware. It is deliberately NOT in SOC_FAMILY: LATAS's image builds are QNN context binaries
        // compiled per SoC and none exists for SM8845 (a binary for SM8850 is rejected by the DSP on it: google-ai-edge/LiteRT#7516). docs/pending.md.
        "SM8845" to "snapdragon_8_gen5",
        "SM8845P" to "snapdragon_8_gen5",   // what the Honor MagicPad 4 (YLE-W09) reports in Build.SOC_MODEL
    )

    /** Files the native engine needs in the model directory. */
    val MODEL_FILES = listOf("text_encoder.bin", "unet.bin", "vae.bin")

    /**
     * Only Snapdragon phones (Adreno GPU, Hexagon NPU) can use the GPU and NPU options: the GPU path is built and tested for Adreno and the NPU
     * paths are Qualcomm's. On anything else (MediaTek, Google Tensor, Exynos, Unisoc...) those options are switched off and LATAS runs on the CPU.
     */
    fun isSnapdragon(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val maker = Build.SOC_MANUFACTURER.lowercase()
            if (maker == "qti" || maker.contains("qualcomm")) return true
            val model = Build.SOC_MODEL.uppercase()
            if (Regex("^(SM|SDM|SXR|QCS|QCM|SD)\\d").containsMatchIn(model)) return true
        }
        return Build.HARDWARE.lowercase().let { it == "qcom" || it.startsWith("qcom") }
    }

    /** Null when the GPU / NPU options can be used, otherwise why not (shown next to the switches). */
    fun accelUnsupportedReason(): String? = if (isSnapdragon()) null else {
        val chip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            listOf(Build.SOC_MANUFACTURER, Build.SOC_MODEL).filter { it.isNotBlank() && !it.equals("unknown", true) }.joinToString(" ") else ""
        tr("This phone does not have a Snapdragon chip${if (chip.isNotBlank()) " ($chip)" else ""}: the GPU and the NPU are not supported yet, LATAS runs on the CPU.",
            "Este teléfono no tiene un chip Snapdragon${if (chip.isNotBlank()) " ($chip)" else ""}: la GPU y el NPU todavía no están soportados, LATAS funciona con la CPU.")
    }

    /**
     * The CPU features that matter for the text model's speed, from /proc/cpuinfo: dot product, int8 matrix multiply (i8mm), bf16, SVE and the
     * SME family (sme, sme2...). Read from the kernel, so it says what the phone really has, not what the app was built for.
     */
    fun cpuFeatures(): String = try {
        val line = File("/proc/cpuinfo").useLines { ls -> ls.firstOrNull { it.startsWith("Features") } }
        if (line == null) "?" else {
            val f = line.substringAfter(":").trim().split(Regex("\\s+")).toSet()
            val shown = buildList {
                if ("asimddp" in f) add("dotprod")
                if ("i8mm" in f) add("i8mm")
                if ("bf16" in f) add("bf16")
                if ("sve" in f) add("sve")
                if ("sve2" in f) add("sve2")
                addAll(f.filter { it.startsWith("sme") }.sorted())
            }
            if (shown.isEmpty()) "none of dotprod/i8mm/sve/sme" else shown.joinToString(" ") + if (f.any { it.startsWith("sme") }) "" else " (no SME)"
        }
    } catch (_: Throwable) { "?" }

    /**
     * Share (%) of the NPU memory estimate the text planner may use before any crash has lowered it. 100 everywhere except the Snapdragon 8 Gen 5 (SM8845),
     * where a 9B model loaded whole was killed by Honor's memory manager and 60 % (parts of the layers on the CPU) loaded but made the tablet very slow, so 45 %; the 4B model should still fit whole.
     */
    fun defaultNpuBudgetPct(): Int = if (soc()?.startsWith("SM8845") == true) 45 else 100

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

    /** LATAS publishes NPU builds for this phone's chip (a Snapdragon 8 Gen 2 / 8 Gen 3 / 8 Elite / 8 Elite Gen 5). */
    fun hasNpuBuilds(): Boolean = !BuildConfig.EDITION_PLAY && soc()?.let { CHIPSETS[it] }?.let { SOC_FAMILY.containsKey(it) } == true

    /**
     * EXPERIMENTAL families: chips that only some image models have a build for. A model offers them only when it lists the family in its `npuSocs` (ImageVariant), so the
     * DreamShaper models never get a download link for a chip they have no zip for. SM8845 (8 Gen 5): the Cyber XL (SDXL-Lightning) zips compiled for QNN soc id 97, not yet
     * run on a device (docs/pending.md).
     */
    private val EXPERIMENTAL_FAMILY = mapOf("snapdragon_8_gen5" to "sm8845")

    /** The phone's chip has an image build of at least one model (a [SOC_FAMILY] chip, or an experimental one). */
    fun hasAnyImageBuilds(): Boolean = soc()?.let { CHIPSETS[it] }?.let { SOC_FAMILY.containsKey(it) || EXPERIMENTAL_FAMILY.containsKey(it) } == true

    /** Download URL of LATAS's own build for this phone's NPU: [template] is a URL containing "{soc}"; null if there is none. */
    fun modelUrl(template: String, only: Set<String> = emptySet()): String? {
        if (BuildConfig.EDITION_PLAY) return null // the Play edition has no QNN runtime, so no NPU image models are offered
        val chipset = soc()?.let { CHIPSETS[it] } ?: return null
        // `only`: the SoC families this model has a build for (empty = all four); another chip gets no URL, so no download is offered.
        val family = SOC_FAMILY[chipset] ?: EXPERIMENTAL_FAMILY[chipset]?.takeIf { it in only }   // experimental chips: only for models that list them
        return family?.takeIf { only.isEmpty() || it in only }?.let { template.replace("{soc}", it) }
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
        "snapdragon_8_gen5" to "v81",
    )

    /** Chips whose Real-ESRGAN binary is compiled for their own SoC (soc id 97 for SM8845). Only reached when [hasAnyImageBuilds]. */
    private val UPSCALER_OWN_ASSET = mapOf("snapdragon_8_gen5" to "esrgan_sm8845.bin")

    /**
     * Real-ESRGAN-General-x4v3 compiled for this chip's NPU (bundled in the APK, see assets/upscaler),
     * copied out of the APK once so the native code can map it. Null if there is no build for this chip.
     */
    fun upscalerModel(context: Context): File? {
        if (BuildConfig.EDITION_PLAY) return null   // the Play edition has no NPU image models, so no upscaler for them
        // The bundled Real-ESRGAN binaries are compiled per SoC (esrgan_v81.bin is for the 8 Elite Gen 5, esrgan_sm8845.bin for the 8 Gen 5): a chip with only the text NPU gets none.
        if (!hasAnyImageBuilds()) return null
        val chipset = CHIPSETS[soc()] ?: return null
        val arch = HEXAGON_ARCH[chipset] ?: return null
        // One binary per Hexagon generation, except where the chip needs its own: SM8845 (8 Gen 5) shares v81 with the SM8850 but a context binary carries its SoC model.
        val name = UPSCALER_OWN_ASSET[chipset] ?: "esrgan_$arch.bin"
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
        !hasAnyImageBuilds() && textChipSupported() -> tr("There are no NPU image builds for this phone's chip (${soc() ?: "unknown SoC"}) yet; the NPU can still be used for the text model.", "Todavía no hay modelos de imagen para el NPU de este chip (${soc() ?: "SoC desconocido"}); el NPU sí se puede usar para el modelo de texto.")
        !hasAnyImageBuilds() -> tr("This phone (${soc() ?: "unknown SoC"}) has no compatible Snapdragon NPU.", "Este teléfono (${soc() ?: "SoC desconocido"}) no tiene un NPU Snapdragon compatible.")
        !runtimeInstalled(context) -> tr("This build of LATAS does not include the NPU engine (it is built with Qualcomm's QAIRT SDK).", "Esta compilación de LATAS no incluye el motor NPU (se compila con el SDK QAIRT de Qualcomm).")
        else -> null
    }

    fun isSupported(context: Context): Boolean = unsupportedReason(context) == null

    /** Hexagon generation of this phone's chip ("v73", "v75", "v79", "v81"), or null. */
    fun hexagonArch(): String? = CHIPSETS[soc()]?.let { HEXAGON_ARCH[it] }

    /** The phone's chip has an NPU generation that llama.cpp's Hexagon backend supports. */
    fun textChipSupported(): Boolean = !com.localai.latas.BuildConfig.EDITION_PLAY && CHIPSETS.containsKey(soc())

    /** llama.cpp's Hexagon plugin and this chip's NPU kernels were downloaded (see com.localai.latas.llama.NpuKernels). */
    fun textPluginInstalled(context: Context): Boolean = com.localai.latas.llama.NpuKernels.isInstalled(context)

    /** Null when the text model can use the NPU, otherwise why not (shown in the app). */
    fun textUnsupportedReason(context: Context): String? = when {
        !textChipSupported() -> tr("This phone (${soc() ?: "unknown SoC"}) has no compatible Snapdragon NPU.", "Este teléfono (${soc() ?: "SoC desconocido"}) no tiene un NPU Snapdragon compatible.")
        !textPluginInstalled(context) ->
            tr("The NPU plugin for text is not installed. Download it with the button in Advanced (it is published by the llama.cpp project).", "El complemento del NPU para texto no está instalado. Descárgalo con el botón de Avanzado (lo publica el proyecto llama.cpp).")
        else -> null
    }
}
