// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.llama

import com.localai.latas.tr

/**
 * Curated models offered in the model dropdown. The exact file names are
 * resolved at download time through the Hugging Face API, so the catalog only
 * needs the repository and the preferred quantizations.
 */
data class CatalogModel(
    val id: String,
    val displayName: String,
    val description: String,
    val repo: String,
    /** Approximate download size (model + mmproj), only for display before resolving. */
    val approxSizeGb: Double,
    val quantPreference: List<String> = listOf("Q4_K_M", "Q4_0", "Q8_0"),
    val mmprojPreference: List<String> = listOf("Q8_0", "F16", "BF16", "F32"),
    val hasVision: Boolean = true,
    /**
     * Quantized with a type the Adreno OpenCL backend runs fast (Q4_0). Only these are
     * listed while GPU acceleration is on; the download fails rather than falling back
     * to another quantization, which would silently run on the CPU.
     */
    val gpuOptimized: Boolean = false,
    /** Folder of the repository that holds the model file (the mmproj stays in the root). */
    val modelSubdir: String? = null,
    /** Ending of the model file in the repository; some repositories use ".gguf_file" so that tools do not mix two layouts. */
    val modelExtension: String = ".gguf"
) {
    val repoUrl: String get() = "https://huggingface.co/$repo"
}

object ModelCatalog {

    // A getter, not a stored list: the descriptions use tr(), and a list built once would keep the language of the first moment.
    val models: List<CatalogModel> get() = listOf(
        CatalogModel(
            id = "qwen3-vl-8b-instruct",
            displayName = "Qwen3-VL 8B",
            description = tr("Balanced. Text + vision, very good in Spanish.", "Equilibrado. Texto + visión, muy bueno en español."),
            repo = "Qwen/Qwen3-VL-8B-Instruct-GGUF",
            approxSizeGb = 6.1
        ),
        CatalogModel(
            id = "qwen3-vl-4b-instruct",
            displayName = "Qwen3-VL 4B",
            description = tr("Light and fast. Text + vision.", "Ligero y rápido. Texto + visión."),
            repo = "Qwen/Qwen3-VL-4B-Instruct-GGUF",
            approxSizeGb = 3.3
        ),
        CatalogModel(
            id = "qwen3-vl-2b-instruct",
            displayName = "Qwen3-VL 2B",
            description = tr("Minimal. Almost instant answers.", "Mínimo. Respuestas casi instantáneas."),
            repo = "ggml-org/Qwen3-VL-2B-Instruct-GGUF",
            approxSizeGb = 1.9
        ),
        CatalogModel(
            id = "gemma-4-12b-it",
            displayName = "Gemma 4 12B",
            description = tr("The most capable for 12 GB of RAM. Text + vision. Google's QAT version (Q4_0 trained for 4 bits).", "El más capaz para 12 GB de RAM. Texto + visión. Versión QAT de Google (Q4_0 entrenado para 4 bits)."),
            repo = "google/gemma-4-12B-it-qat-q4_0-gguf",
            approxSizeGb = 7.2,
            quantPreference = listOf("Q4_0")
        ),
        CatalogModel(
            id = "gemma-4-e2b-it",
            displayName = "Gemma 4 E2B",
            description = tr("Compact, fast Gemma 4. Text + vision. Google's QAT version (Q4_0 trained for 4 bits).", "Gemma 4 compacto y rápido. Texto + visión. Versión QAT de Google (Q4_0 entrenado para 4 bits)."),
            repo = "google/gemma-4-E2B-it-qat-q4_0-gguf",
            approxSizeGb = 4.3,
            quantPreference = listOf("q4_0")
        ),
        // Newer small models (2026), all under 5 GB.
        CatalogModel(
            id = "qwen3.5-4b",
            displayName = "Qwen3.5 4B",
            description = tr("Successor of Qwen3-VL 4B (2026): smarter, also at code. Text + vision. Fits in RAM with vision.", "Sucesor de Qwen3-VL 4B (2026): más listo, también en código. Texto + visión. Cabe en RAM con visión."),
            // The MTP build (May 2026): same weights plus multi-token-prediction layers (unused here,
            // they gave no speed-up on the CPU), Q4_0 so the CPU repacks it for its int8 kernels.
            repo = "unsloth/Qwen3.5-4B-MTP-GGUF",
            approxSizeGb = 3.3,
            quantPreference = listOf("Q4_0", "Q4_K_M"),
            mmprojPreference = listOf("F16", "BF16", "F32")
        ),
        CatalogModel(
            id = "qwen3.5-9b",
            displayName = "Qwen3.5 9B",
            description = tr("The 4B's bigger sibling: smarter and better at code and languages (Qwen's figures: MMLU-Pro 82.5 vs 79.1), ", "El hermano grande del 4B: más listo y mejor en código e idiomas (cifras de Qwen: MMLU-Pro 82,5 frente a 79,1), ") +
                tr("but half the speed. Text + vision. About 6.3 GB with vision: with little free RAM, better without vision.", "pero va a la mitad de velocidad. Texto + visión. Ocupa unos 6,3 GB con visión: con poca RAM libre, mejor sin visión."),
            // Q4_0 (5.4 GB): the CPU repacks it for its int8 kernels, like the 4B; Q4_K_M (5.7 GB) if it is missing.
            repo = "unsloth/Qwen3.5-9B-GGUF",
            approxSizeGb = 6.3,
            quantPreference = listOf("Q4_0", "Q4_K_M"),
            mmprojPreference = listOf("F16", "BF16", "F32")
        ),
        CatalogModel(
            id = "gemma-4-e4b-it",
            displayName = "Gemma 4 E4B",
            description = tr("Mid-size Gemma 4: good Spanish and natural conversation. Text + vision. Google's QAT version.", "Gemma 4 mediano: buen español y conversación natural. Texto + visión. Versión QAT de Google."),
            repo = "google/gemma-4-E4B-it-qat-q4_0-gguf",
            approxSizeGb = 6.1,
            quantPreference = listOf("q4_0")
        ),
        // 26B-parameter mixture of experts (3.4B active per token). Needs llama.cpp b12611 or newer. The
        // 1-bit quant (7.8 GB) is the only one that has a chance on a 12 GB phone; the weights are mapped
        // from the file, so the part that does not fit stays on storage and is read when needed.
        CatalogModel(
            id = "inkling-2-mini-iq1_s",
            displayName = "Inkling 2 Mini (IQ1_S)",
            description = tr("Thinking Machines' 26B mixture of experts (3.4B active), 1-bit quantization: much slower and less exact than the others, experimental. Text + vision. Needs about 8.5 GB of free storage and RAM that is mostly mapped from the file.", "MoE de 26B de Thinking Machines (3,4B activos), cuantización de 1 bit: mucho más lento y menos exacto que los demás, experimental. Texto + visión. Ocupa unos 8,5 GB de almacenamiento y la RAM se carga mapeada desde el archivo."),
            repo = "unsloth/Inkling-2-Mini-GGUF",
            approxSizeGb = 8.4,
            quantPreference = listOf("IQ1_S"),
            mmprojPreference = listOf("F16", "BF16", "F32"),
            modelSubdir = "Mainline_Support",
            modelExtension = ".gguf_file"
        ),
        // GPU builds (Q4_0). The Adreno OpenCL kernels are tuned for Q4_0; K-quants (the
        // Q4_K_M files above) are no faster there than on the CPU. The vision projector
        // stays on the CPU, so its format does not matter. 8B and larger do not fit next to
        // the GPU's compute buffers on a 12 GB phone, so they are not offered here.
        CatalogModel(
            id = "qwen3-vl-4b-instruct-q4_0",
            displayName = "Qwen3-VL 4B · GPU",
            description = tr("Q4_0 version for GPU acceleration (Adreno). Text + vision.", "Versión Q4_0 para la aceleración por GPU (Adreno). Texto + visión."),
            repo = "unsloth/Qwen3-VL-4B-Instruct-GGUF",
            approxSizeGb = 3.2,
            quantPreference = listOf("Q4_0"),
            mmprojPreference = listOf("F16", "BF16", "F32"),
            gpuOptimized = true
        ),
        CatalogModel(
            id = "qwen3-vl-2b-instruct-q4_0",
            displayName = "Qwen3-VL 2B · GPU",
            description = tr("Minimal Q4_0 version for the GPU. Almost instant answers.", "Versión Q4_0 mínima para GPU. Respuestas casi instantáneas."),
            repo = "unsloth/Qwen3-VL-2B-Instruct-GGUF",
            approxSizeGb = 1.9,
            quantPreference = listOf("Q4_0"),
            mmprojPreference = listOf("F16", "BF16", "F32"),
            gpuOptimized = true
        )
    )

    fun byId(id: String): CatalogModel? = models.firstOrNull { it.id == id }

    /** The models offered for the current GPU setting: Q4_0 builds with GPU on, the rest with it off. */
    fun forGpu(gpuEnabled: Boolean): List<CatalogModel> = models.filter { it.gpuOptimized == gpuEnabled }
}
