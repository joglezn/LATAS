package com.localai.latas.llama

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
    val hasVision: Boolean = true
) {
    val repoUrl: String get() = "https://huggingface.co/$repo"
}

object ModelCatalog {

    val models: List<CatalogModel> = listOf(
        CatalogModel(
            id = "qwen3-vl-8b-instruct",
            displayName = "Qwen3-VL 8B",
            description = "Equilibrado. Texto + visión, muy bueno en español.",
            repo = "Qwen/Qwen3-VL-8B-Instruct-GGUF",
            approxSizeGb = 6.1
        ),
        CatalogModel(
            id = "qwen3-vl-4b-instruct",
            displayName = "Qwen3-VL 4B",
            description = "Ligero y rápido. Texto + visión.",
            repo = "Qwen/Qwen3-VL-4B-Instruct-GGUF",
            approxSizeGb = 3.3
        ),
        CatalogModel(
            id = "qwen3-vl-2b-instruct",
            displayName = "Qwen3-VL 2B",
            description = "Mínimo. Respuestas casi instantáneas.",
            repo = "ggml-org/Qwen3-VL-2B-Instruct-GGUF",
            approxSizeGb = 1.9
        ),
        CatalogModel(
            id = "gemma-4-12b-it",
            displayName = "Gemma 4 12B",
            description = "El más capaz para 12 GB de RAM. Texto + visión.",
            repo = "ggml-org/gemma-4-12B-it-GGUF",
            approxSizeGb = 8.0
        ),
        CatalogModel(
            id = "gemma-4-e2b-it",
            displayName = "Gemma 4 E2B",
            description = "Gemma 4 compacto y rápido. Texto + visión.",
            repo = "ggml-org/gemma-4-E2B-it-GGUF",
            approxSizeGb = 3.5
        )
    )

    fun byId(id: String): CatalogModel? = models.firstOrNull { it.id == id }
}
