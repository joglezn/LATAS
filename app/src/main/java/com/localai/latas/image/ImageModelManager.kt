// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

package com.localai.latas.image

import com.localai.latas.Integrity
import com.localai.latas.tr
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import com.localai.latas.llama.DownloadState
import java.io.File

/** The text-to-image checkpoints the user can choose from (besides "off"). */
enum class ImageVariant(
    val key: String,
    val label: String,
    val fileName: String,
    val url: String,
    val approxGb: Double,
    /** Sampling steps: both models are distilled for very few steps. */
    val steps: Int,
    /**
     * Tiny autoencoder (TAESD, ~10 MB) that replaces the full VAE for decoding: the VAE
     * decode took 240 s and 1.6 GB on the phone, TAESD takes a second or two.
     */
    val decoderFileName: String,
    val decoderUrl: String,
    /**
     * Runs on the Snapdragon NPU (QNN) instead of stable-diffusion.cpp on the CPU. The
     * "file" is then a directory with the model's context binaries, and the download URL
     * depends on the phone's chip (see NpuSupport).
     */
    val npu: Boolean = false,
    /** Classifier-free guidance; 1 = off (the Turbo models are distilled without it). */
    val guidance: Float = 1.0f,
    /** Stable Diffusion generation of an NPU model: 1 = SD 1.5, 2 = SD 2.1 (other text encoder and sampler). */
    val sdVersion: Int = 1,
    /** Picture size in pixels (CPU models). */
    val size: Int = 512,
    /** stable-diffusion.cpp sampler and schedule (CPU models). */
    val sampler: String = "euler_a",
    /** "" = the model's own default schedule. */
    val scheduler: String = "sgm_uniform",
    /** Steps allowed with /img --steps. */
    val stepRange: IntRange = 1..6,
    /**
     * Extra files for models split in parts (Z-Image: text encoder and VAE), downloaded next
     * to the main file: (file name, URL). Empty for single-file checkpoints.
     */
    val textEncoder: Pair<String, String>? = null,
    val vae: Pair<String, String>? = null,
    /** An older text-encoder file still accepted when it is already on the phone (no new download). */
    val legacyTextEncoder: String? = null,
    /** Step cache by default (diffusion transformers); /img --nocache turns it off. */
    val stepCache: Boolean = false,
    /**
     * Draws on the GPU unless /img --cpu says otherwise. Measured on the phone: Z-Image's CPU step took
     * 492 s and the GPU step 68 s. The SD UNets are not here: they were slower on the GPU.
     */
    val gpuByDefault: Boolean = false,
    /**
     * NPU models built by LATAS (not Qualcomm's): download URL with "{soc}" in place of the chip family, so each
     * phone downloads only the build for its own NPU (see NpuSupport.modelUrl). Empty = Qualcomm AI Hub's model.
     */
    val npuUrl: String = "",
    /** Licence the user has to accept, shown before the download (empty = none shown). */
    val licence: String = "",
    /** NPU models: the context binaries the engine needs in the model folder (SDXL has six, see docs/npu-sdxl.md). */
    val modelFiles: List<String> = listOf("text_encoder.bin", "unet.bin", "vae.bin"),
    /**
     * Folders (under the models directory) of earlier builds of this model, replaced by [fileName] when the files
     * change (a folder with all [modelFiles] counts as installed, so a new build needs a new folder name to be
     * downloaded). Deleted once the new build is installed, and with the model.
     */
    val legacyFileNames: List<String> = emptyList(),
    /** For LATAS's own NPU builds: the SoC families (sm8550, sm8650, sm8750, sm8850) this model has a zip for; empty = all of them. */
    val npuSocs: Set<String> = emptySet()
) {
    // DreamShaper XL v2 Turbo (Lykon, openrail++: commercial use allowed), GGUF converted with stable-diffusion.cpp. A fine-tune with much
    // better anatomy and faces than base SDXL-Turbo, but trained at 1024 px: below ~768 it
    // degrades, so it is drawn at 768 (2.25x the pixels of 512). Settings from its model card
    // (DPM++ SDE Karras, CFG 2, 4-8 steps): guidance 2 makes the negative prompt (extra limbs,
    // bad hands…) count, at two UNet passes per step. `--cfg 1 --steps 4` is the fast mode.
    DSXL(
        key = "dsxl",
        label = "DreamShaper XL Turbo",
        fileName = "image-dreamshaper-xl-turbo.gguf",
        url = "https://huggingface.co/off-grid-ai/dreamshaper-xl-v2-turbo-GGUF/resolve/main/dreamshaper-xl-v2-turbo-Q8_0.gguf?download=true",
        approxGb = 4.2,
        steps = 6,   // 4 is clean too; 6 gives crisper fingers/faces for +40 % time (grid in docs/modelos.md)
        stepRange = 2..10,
        decoderFileName = "image-taesdxl.safetensors",
        decoderUrl = "https://huggingface.co/madebyollin/taesdxl/resolve/main/diffusion_pytorch_model.safetensors?download=true",
        guidance = 2.0f,
        size = 768,
        // stable-diffusion.cpp has no "DPM++ SDE"; DPM++ 2M SDE is the closest. The schedule is sgm_uniform (evenly spaced
        // timesteps, what few-step distilled models are run with), NOT Karras: at 4 steps Karras reaches sigma 0.03 by the
        // fourth step (timesteps 999, 687, 146, 0) and the picture comes out with neon halos and a filtered look at
        // guidance 2. Measured on the same prompt and seed (fp32, 768 px, 4 steps): Karras = halos, sgm_uniform = clean,
        // same time per picture; Karras only comes out clean from about 8 steps. See docs/modelos.md.
        sampler = "dpm++2m_sde",
        scheduler = "sgm_uniform"
    ),
    // RealVisXL V5.0 Lightning (SG161222, openrail++: commercial use allowed): SDXL aimed at photorealism, much better
    // faces and people than DreamShaper XL or the NPU models (which lean towards illustration). A Lightning model: 4-6 steps,
    // guidance 1-2 (its model card: 5 steps, DPM++ SDE Karras, CFG 1-2), so the same settings as DreamShaper XL; 1.5 makes
    // the negative prompt (bad teeth, extra fingers...) count at twice the time per step (`--cfg 1` is the fast mode).
    // GGUF Q8_0 from off-grid-ai, converted with stable-diffusion.cpp. No NPU build yet (it could go through the NPU XL pipeline,
    // docs/npu-sdxl.md, once NPU XL is known to load on a phone: docs/npu-cyberrealistic.md).
    RVXL(
        key = "rvxl",
        label = "RealVisXL Lightning",
        fileName = "image-realvisxl-lightning.gguf",
        url = "https://huggingface.co/off-grid-ai/realvisxl-v5.0-lightning-GGUF/resolve/main/realvisxl-v5.0-lightning-Q8_0.gguf?download=true",
        approxGb = 4.2,
        steps = 5,
        decoderFileName = "image-taesdxl.safetensors",
        decoderUrl = "https://huggingface.co/madebyollin/taesdxl/resolve/main/diffusion_pytorch_model.safetensors?download=true",
        guidance = 1.5f,
        size = 768,
        stepRange = 2..10,
        // sgm_uniform, not Karras: at 5 steps Karras gave colour fringes and an over-sharpened face on the same prompts and
        // seed (fp32, 768 px); uniform is natural at the same time per picture. See docs/modelos.md section 6.
        sampler = "dpm++2m_sde",
        scheduler = "sgm_uniform",
        licence = "CreativeML Open RAIL++-M"
    ),
    // Z-Image-Turbo (Tongyi-MAI, Apache-2.0): a 6B diffusion transformer with the best anatomy of
    // the options, in three parts: the transformer (Q4_0), its text encoder Qwen3-4B (Q4_0) and
    // the Flux VAE. stable-diffusion.cpp loads each part when it is first used, from mapped files
    // (pages the kernel can drop), and the chat model is unloaded while drawing. 8 steps, no
    // guidance, Euler on its flow schedule. Much slower than DreamShaper XL on the CPU.
    ZIMG(
        key = "z",
        label = "Z-Image Turbo",
        fileName = "image-z-image-turbo-q4_0.gguf",
        url = "https://huggingface.co/leejet/Z-Image-Turbo-GGUF/resolve/main/z_image_turbo-Q4_0.gguf?download=true",
        approxGb = 6.2,
        // 4 instead of the model's 8: the time goes down almost in proportion, the Turbo model holds
        // up well and the step cache covers part of the rest; /img --steps 8 for the full quality.
        steps = 5,
        // TAEF1 (MIT): tiny decoder for Flux-family latents, which Z-Image uses; the full Flux VAE
        // decoded in tiles on the CPU took much longer.
        decoderFileName = "image-taef1.safetensors",
        decoderUrl = "https://huggingface.co/madebyollin/taef1/resolve/main/diffusion_pytorch_model.safetensors?download=true",
        stepCache = true,
        gpuByDefault = true,
        sampler = "euler",
        scheduler = "",
        stepRange = 2..12,
        // Q3_K_M (2.08 GB) instead of Q4_0 (2.38 GB): it only encodes the prompt once, so the smaller
        // file mostly saves loading time and RAM. Its per-token states stay close to Q5_K_M's
        // (cosine 0.980 vs 0.989 for Q4_0, measured on the PC). An existing Q4_0 copy is still used.
        textEncoder = "image-z-qwen3-4b-q3_k_m.gguf" to
            "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q3_K_M.gguf?download=true",
        legacyTextEncoder = "image-z-qwen3-4b-q4_0.gguf",
        vae = "image-z-flux-ae.safetensors" to
            "https://huggingface.co/Comfy-Org/z_image_turbo/resolve/main/split_files/vae/ae.safetensors?download=true"
    ),
    // DreamShaper 8 (Lykon's fine-tune of SD 1.5: better faces, hands and anatomy) converted by LATAS for the
    // NPU (tools/npu_finetune, docs/npu-finetune.md): its own text encoder, UNet and VAE, w8a16, one zip per
    // NPU generation. Same engine and contract as NPU (SD 1.5). Its model card suggests ~25-30 steps, CFG 7.
    NPUDS(
        key = "npuds",
        label = "DreamShaper 8 · NPU",
        fileName = "image-dreamshaper8-npu",
        url = "",
        approxGb = 0.9,
        steps = 30,
        decoderFileName = "",
        decoderUrl = "",
        npu = true,
        guidance = 7.0f,
        npuUrl = "https://huggingface.co/jaygensi/dreamshaper-8-npu/resolve/574ec4a0be156747263c43f2d8d0db3edf60e16b/dreamshaper8-npu-{soc}.zip",
        npuSocs = setOf("sm8550", "sm8650", "sm8750", "sm8850", "sm8845"),   // sm8845 (8 Gen 5): experimental, compiled for soc 97, not run on a device
        licence = "CreativeML OpenRAIL-M"
    ),
    // CyberRealistic v9 (Cyberdelia's photorealistic fine-tune of SD 1.5) converted by LATAS for the NPU (docs/npu-cyberrealistic.md):
    // its own text encoder (clip skip 1), UNet and VAE decoder, w8a16, one zip per NPU generation, hosted at
    // jaygensi/cyberrealistic-npu. Same engine, contract and size as NPUDS (895.8 MB unet.bin at v73). 28 steps, CFG 6.5: the settings the
    // conversion was calibrated and compared with (DPM++ 2M Karras, CFG 6.5). Not run on a phone yet.
    NPUCY(
        key = "npucy",
        label = "CyberRealistic · NPU",
        fileName = "image-cyberrealistic-npu",
        url = "",
        approxGb = 0.95,
        steps = 28,
        decoderFileName = "",
        decoderUrl = "",
        npu = true,
        guidance = 6.5f,
        npuUrl = "https://huggingface.co/jaygensi/cyberrealistic-npu/resolve/ba31331a2c1e0856b41396771205e5165f0dd388/cyberrealistic-npu-{soc}.zip",
        npuSocs = setOf("sm8550", "sm8650", "sm8750", "sm8850", "sm8845"),   // sm8845 (8 Gen 5): experimental, compiled for soc 97, not run on a device
        licence = "CreativeML OpenRAIL-M"
    ),
    // DreamShaper XL v2 Turbo (SDXL, openrail++) converted by LATAS for the NPU (docs/npu-sdxl.md): 768 px, 4 steps,
    // CFG 2 (so the negative prompt counts), DPM++ 2M SDE Karras. Six binaries: two text encoders, the UNet in three
    // parts and the VAE (~3.7 GB, one zip per NPU generation). Engine: sdVersion = 3.
    NPUXL(
        key = "npuxl",
        label = "DreamShaper XL · NPU",
        fileName = "image-dreamshaper-xl-npu-v4",
        legacyFileNames = listOf("image-dreamshaper-xl-npu"),   // v1-v3 binaries (Karras-calibrated)
        url = "",
        approxGb = 3.7,
        steps = 6,   // 4 is clean too; 6 gave crisper fingers/faces on the CPU grid (docs/modelos.md section 6). Speed on the NPU not measured.
        decoderFileName = "",
        decoderUrl = "",
        npu = true,
        guidance = 2.0f,
        sdVersion = 3,
        size = 768,
        // v4 binaries: activations calibrated on the evenly spaced schedule at 4, 6 and 8 steps; up to 16 allowed (denser
        // timesteps inside the calibrated range, not separately checked beyond the held-out timesteps in docs/npu-sdxl.md).
        stepRange = 2..16,
        // Pinned to the Hugging Face commit that holds the v4 zips (2026-11-25; the four original zips are unchanged since, 75168e4 only adds sm8845), so this app version always downloads the
        // binaries calibrated for the evenly spaced schedule its engine uses, whatever is uploaded to the repository later.
        npuUrl = "https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu/resolve/75168e401898af63708f5a4571e99aa862d819ae/dreamshaper-xl-npu-{soc}.zip",
        npuSocs = setOf("sm8550", "sm8650", "sm8750", "sm8850", "sm8845"),   // sm8845 (8 Gen 5): experimental, rebuilt 2026-12-23 for soc 97, not run on a device
        licence = "CreativeML Open RAIL++-M",
        modelFiles = listOf("text_encoder.bin", "text_encoder_2.bin", "unet_1.bin", "unet_2.bin", "unet_3.bin", "vae.bin")
    ),
    // The same model with the "nice hands" slider LoRA (ntc-ai, MIT) merged into the UNet at strength 2.0 (fixed, cannot be
    // switched off). On the fp32 model it reduced tangled arms/extra hands in some hug pictures and made no consistent
    // difference elsewhere (docs/modelos.md, docs/npu-sdxl.md); text encoders and VAE are the plain model's. Own repository.
    NPUXLH(
        key = "npuxlh",
        label = "DreamShaper XL + hands LoRA · NPU",
        fileName = "image-dreamshaper-xl-hands-npu",
        url = "",
        approxGb = 3.7,
        steps = 6,
        decoderFileName = "",
        decoderUrl = "",
        npu = true,
        guidance = 2.0f,
        sdVersion = 3,
        size = 768,
        stepRange = 2..16,
        // Pinned to the Hugging Face commit that holds these zips (2026-11-25).
        npuUrl = "https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-hands-npu/resolve/d236d78b1420d07ac68c9b3f140dbf00c8f72289/dreamshaper-xl-hands-npu-{soc}.zip",
        npuSocs = setOf("sm8550", "sm8650", "sm8750", "sm8850", "sm8845"),   // sm8845 (8 Gen 5): experimental, rebuilt 2026-12-24 for soc 97, not run on a device
        licence = "CreativeML Open RAIL++-M (the nice-hands LoRA: MIT)",
        modelFiles = listOf("text_encoder.bin", "text_encoder_2.bin", "unet_1.bin", "unet_2.bin", "unet_3.bin", "vae.bin")
    ),
    // EXPERIMENTAL 1024 px build of the nice-hands variant (same weights, graphs compiled for a 128x128 latent). Only the Snapdragon 8 Gen 2
    // (sm8550) zip exists; the compiler accepts the graphs, nothing was simulated at this size and nothing was run on a phone: memory and
    // speed are unknown. The engine reads the picture size from the files. See docs/npu-sdxl.md.
    NPUXL1K(
        key = "npuxl1k",
        label = "DreamShaper XL 1024 + hands LoRA · NPU (experimental)",
        fileName = "image-dreamshaper-xl-1024-npu",
        url = "",
        approxGb = 3.9,
        steps = 6,
        decoderFileName = "",
        decoderUrl = "",
        npu = true,
        guidance = 2.0f,
        sdVersion = 3,
        size = 1024,
        stepRange = 2..16,
        npuUrl = "https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-1024-hands-npu/resolve/fa9b50c6a8be12272dedb55d01f471960df3dc0d/dreamshaper-xl-1024-hands-npu-{soc}.zip",
        npuSocs = setOf("sm8550", "sm8650", "sm8750", "sm8850", "sm8845"),   // sm8845 (8 Gen 5): experimental, rebuilt 2026-12-29 for soc 97, not run on a device
        licence = "CreativeML Open RAIL++-M (the nice-hands LoRA: MIT)",
        modelFiles = listOf("text_encoder.bin", "text_encoder_2.bin", "unet_1.bin", "unet_2.bin", "unet_3.bin", "vae.bin")
    ),
    // EXPERIMENTAL: CyberRealistic XL v10 with the SDXL-Lightning 8-step LoRA merged in (SDXL-Lightning: Open RAIL++-M; CyberRealistic XL: CreativeML Open RAIL-M, as its Hugging Face card says; both allow
    // commercial use within their use restrictions). A distilled model: the zip's euler.txt makes the engine run exactly 8 Euler steps with CFG 1 (one UNet pass per step, no negative
    // prompt). Zips for all four chips (sm8550, sm8650, sm8750, sm8850); run on a phone only on the Snapdragon 8 Gen 2 at 1024 px, the other chips are compiled from the same quantized models and not tested (docs/npu-sdxl.md).
    NPUXLL(
        key = "npuxll",
        label = "CyberRealistic XL + Lightning · NPU (experimental)",
        fileName = "image-cyberrealistic-xl-lightning-npu",
        url = "",
        approxGb = 3.7,
        steps = 8,
        decoderFileName = "",
        decoderUrl = "",
        npu = true,
        guidance = 1.0f,
        sdVersion = 3,
        size = 768,
        stepRange = 8..8,
        npuUrl = "https://huggingface.co/jaygensi/cyberrealistic-xl-lightning-npu/resolve/6617d6588a6bdb5e6652f54834d560a534cd3eaf/cyberrealistic-xl-lightning-npu-{soc}.zip",
        npuSocs = setOf("sm8550", "sm8650", "sm8750", "sm8850", "sm8845"),   // sm8845 (8 Gen 5): experimental, compiled for soc 97, not run on a device
        licence = "CreativeML Open RAIL-M (CyberRealistic XL) and Open RAIL++-M (SDXL-Lightning)",
        modelFiles = listOf("text_encoder.bin", "text_encoder_2.bin", "unet_1.bin", "unet_2.bin", "unet_3.bin", "vae.bin")
    ),
    // The same model at 1024 px (SDXL's native size, sharper). Same caveats; nothing simulated or run at this size yet.
    NPUXLL1K(
        key = "npuxll1k",
        label = "CyberRealistic XL + Lightning 1024 · NPU (experimental)",
        fileName = "image-cyberrealistic-xl-lightning-1024-npu",
        url = "",
        approxGb = 3.8,
        steps = 8,
        decoderFileName = "",
        decoderUrl = "",
        npu = true,
        guidance = 1.0f,
        sdVersion = 3,
        size = 1024,
        stepRange = 8..8,
        npuUrl = "https://huggingface.co/jaygensi/cyberrealistic-xl-lightning-npu/resolve/6617d6588a6bdb5e6652f54834d560a534cd3eaf/cyberrealistic-xl-lightning-1024-npu-{soc}.zip",
        npuSocs = setOf("sm8550", "sm8650", "sm8750", "sm8850", "sm8845"),   // sm8845 (8 Gen 5): experimental, compiled for soc 97, not run on a device
        licence = "CreativeML Open RAIL-M (CyberRealistic XL) and Open RAIL++-M (SDXL-Lightning)",
        modelFiles = listOf("text_encoder.bin", "text_encoder_2.bin", "unet_1.bin", "unet_2.bin", "unet_3.bin", "vae.bin")
    )
}

/** The model the bot should draw with right now. */
data class ImageSelection(
    val variant: ImageVariant,
    val file: File,
    /** Tiny decoder, or null while it is not downloaded (the full VAE is used then). */
    val decoder: File? = null,
    /** The model is completely downloaded (and unpacked, for the NPU). */
    val ready: Boolean = file.exists(),
    /** App native library directory, where the NPU runtime lives. */
    val libDir: String = "",
    /** Real-ESRGAN upscaler build for this chip (NPU variants only), or null. */
    val upscaler: File? = null,
    /** Text encoder and VAE of a model in parts (Z-Image), or null. */
    val textEncoder: File? = null,
    val vae: File? = null
)

/**
 * Downloads the text-to-image checkpoints with the system DownloadManager and stores which
 * one is selected. Like ModelDownloader it writes a ".part" file and renames it when
 * finished, so a file that exists is complete.
 */
class ImageModelManager(context: Context) {

    private val appContext = context.applicationContext
    private val dm = appContext.getSystemService(DownloadManager::class.java)
    private val dlPrefs = appContext.getSharedPreferences("latas_downloads", Context.MODE_PRIVATE)
    private val appPrefs = appContext.getSharedPreferences("latas_prefs", Context.MODE_PRIVATE)

    private val modelsDir: File? = appContext.getExternalFilesDir(null)?.let { File(it, "models") }?.apply { mkdirs() }

    fun modelFile(v: ImageVariant): File = File(modelsDir ?: appContext.filesDir, v.fileName)
    private fun partFile(v: ImageVariant) = File(modelFile(v).parentFile, "${v.fileName}.part")

    /** URL to download [v] from on this phone; null for an NPU model on an unsupported chip. */
    fun downloadUrl(v: ImageVariant): String? = if (v.npu) NpuSupport.modelUrl(v.npuUrl, v.npuSocs) else v.url

    /** True while a finished NPU download is being unpacked. */
    fun isExtracting(v: ImageVariant) = v.key in extracting

    /** Selected variant, or null when image generation is switched off. */
    /**
     * The chosen image model. The Google Play edition has no NPU models (it carries no Qualcomm software): an NPU choice saved by another edition
     * of the app on the same phone (same package, same preferences) falls back to DreamShaper XL.
     */
    fun selectedVariant(): ImageVariant? {
        val v = storedVariant()
        return if (com.localai.latas.BuildConfig.EDITION_PLAY && v != null && v.npu) ImageVariant.DSXL else v
    }

    private fun storedVariant(): ImageVariant? = when (appPrefs.getString(PREF_IMAGE_MODEL, "off")) {
        "off" -> null
        "dsxl" -> ImageVariant.DSXL
        "rvxl" -> ImageVariant.RVXL
        "z" -> ImageVariant.ZIMG
        // The Qualcomm SD 1.5 / 2.1 options were removed (see README: Removed models): their users get DreamShaper 8 on the NPU.
        "npu", "npu21" -> if (NpuSupport.hasNpuBuilds()) ImageVariant.NPUDS else ImageVariant.DSXL
        "npuds" -> ImageVariant.NPUDS
        "npucy" -> ImageVariant.NPUCY
        "npuxl" -> ImageVariant.NPUXL
        "npuxlh" -> ImageVariant.NPUXLH
        "npuxl1k" -> ImageVariant.NPUXL1K
        "npuxll", "npuxlc" -> ImageVariant.NPUXLL
        "npuxll1k", "npuxlc1k" -> ImageVariant.NPUXLL1K
        else -> ImageVariant.DSXL   // also the old "lite" / "xl" choices (see README: Removed models)
    }

    fun select(v: ImageVariant?) {
        appPrefs.edit().putString(PREF_IMAGE_MODEL, v?.key ?: "off").apply()
    }

    fun currentSelection(): ImageSelection? = selectedVariant()?.let { v ->
        // The engine runs a distilled (SDXL-Lightning) model with 8 Euler steps and CFG 1 when its folder has euler.txt. Written here too, so that a model
        // unpacked by a version of the app that skipped that file gets it.
        if ((v == ImageVariant.NPUXLL || v == ImageVariant.NPUXLL1K) && isDownloaded(v)) File(modelFile(v), "euler.txt").takeIf { !it.exists() }?.let { runCatching { it.writeText("SDXL-Lightning 8-step: Euler, CFG 1, evenly spaced timesteps\n") } }
        // Photographic Cyber XL models: the x4 upscaler gets the original's pores / grain put back (texture.txt, see add_detail in npu_engine.cpp).
        if ((v == ImageVariant.NPUXLL || v == ImageVariant.NPUXLL1K) && isDownloaded(v)) File(modelFile(v), "texture.txt").let { f -> runCatching { if (!f.exists() || f.readText().trim() != TEXTURE_STRENGTH) f.writeText("$TEXTURE_STRENGTH\n") } }
        if (v.npu) return@let ImageSelection(v, modelFile(v), ready = isDownloaded(v), libDir = NpuSupport.nativeLibDir(appContext),
            upscaler = NpuSupport.upscalerModel(appContext))
        ensureDecoder(v)
        // The CPU models also get the NPU upscaler when this build has the QNN runtime.
        val npuUp = NpuSupport.runtimeInstalled(appContext)
        ensurePartsDownloading(v)
        ImageSelection(
            v, modelFile(v), decoderFile(v).takeIf { isDecoderReady(v) },
            ready = isDownloaded(v),
            libDir = NpuSupport.nativeLibDir(appContext),
            upscaler = if (npuUp) NpuSupport.upscalerModel(appContext) else null,
            textEncoder = textEncoderFile(v),
            vae = v.vae?.let { auxFile(it.first) }
        )
    }

    /**
     * The NPU VAE encoder, for starting a picture from a photo on the NPU models: one small binary per NPU generation,
     * shared by SD 1.5, SD 2.1, DreamShaper 8 (0.13 % difference) and CyberRealistic v9 (bit-identical to SD 1.5's). It is downloaded
     * only the first time a photo is sent with an NPU model, and loaded into the NPU only for that picture.
     */
    fun npuEncoderFile(size: Int = 512): File =
        File(modelsDir ?: appContext.filesDir, if (size == 512) "image-npu-vae-encoder.bin" else "image-npu-vae-encoder-xl$size.bin")

    /** The encoder file, downloading it if needed; null if this chip has none or the download failed. */
    suspend fun ensureNpuEncoder(size: Int = 512): File? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val f = npuEncoderFile(size)
        if (f.exists() && f.length() > 1_000_000) return@withContext f
        // The SDXL encoders (768 / 1024 px) and the SD 1.x one (512 px) also exist for the experimental SM8845 (soc id 97).
        val url = (if (size == 512) NpuSupport.modelUrl(NPU_ENCODER_URL, ENCODER_XL_SOCS) else NpuSupport.modelUrl(NPU_ENCODER_XL_URL.replace("{size}", size.toString()), ENCODER_XL_SOCS))
            ?: return@withContext null
        try {
            val part = File(f.path + ".part")
            part.parentFile?.mkdirs()
            part.delete()
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            if (conn.responseCode != 200) { conn.disconnect(); return@withContext null }
            conn.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
            conn.disconnect()
            if (part.length() > 1_000_000 && Integrity.check(part, url) == null && part.renameTo(f)) f else { part.delete(); null }
        } catch (e: Exception) {
            android.util.Log.w("ImageModelManager", "No se pudo descargar el codificador del NPU: ${e.message}")
            null
        }
    }

    fun decoderFile(v: ImageVariant): File = File(modelsDir ?: appContext.filesDir, v.decoderFileName)
    private fun decoderPart(v: ImageVariant) = File(decoderFile(v).parentFile, "${v.decoderFileName}.part")
    fun isDecoderReady(v: ImageVariant) = v.decoderFileName.isNotEmpty() && decoderFile(v).let { it.exists() && it.length() > 1_000_000 }

    // ---- Extra parts (text encoder, VAE) of models split in several files ----

    /** An already downloaded older text encoder counts as the part (no new download for it). */
    private fun legacyTextEncoderReady(v: ImageVariant) = v.legacyTextEncoder?.let { auxReady(it) } == true

    private fun textEncoderFile(v: ImageVariant): File? = when {
        v.textEncoder == null -> null
        !auxReady(v.textEncoder.first) && legacyTextEncoderReady(v) -> auxFile(v.legacyTextEncoder!!)
        else -> auxFile(v.textEncoder.first)
    }

    private fun parts(v: ImageVariant) =
        listOfNotNull(v.textEncoder.takeIf { !legacyTextEncoderReady(v) || auxReady(it?.first ?: "") }, v.vae)
    private fun auxFile(name: String) = File(modelsDir ?: appContext.filesDir, name)
    private fun auxReady(name: String) = auxFile(name).let { it.exists() && it.length() > 1_000_000 }
    private fun auxKey(name: String) = "image_dl_aux_$name"

    /**
     * Starts (or finishes, when the system download is done) every missing part of [v].
     * Returns the bytes done / total of the parts still downloading.
     */
    private fun ensurePartsDownloading(v: ImageVariant): Pair<Long, Long> {
        var done = 0L
        var total = 0L
        if (modelsDir == null) return done to total
        for ((name, url) in parts(v)) {
            if (auxReady(name)) continue
            val part = File(auxFile(name).parentFile, "$name.part")
            val id = dlPrefs.getLong(auxKey(name), -1L)
            var status = -1
            if (id >= 0) {
                try {
                    dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                        if (c.moveToFirst()) {
                            status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                            total += c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)).coerceAtLeast(0)
                            done += c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)).coerceAtLeast(0)
                        }
                    }
                } catch (_: Exception) {
                }
            }
            when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    // Checked against the SHA-256 Hugging Face publishes; a corrupt file is deleted and downloaded again.
                    Integrity.takeFailure(auxFile(name))?.let { android.util.Log.w("ImageModelManager", "$name: $it") }
                    val verifying = Integrity.isVerifying(auxFile(name)) ||
                        (part.exists() && Integrity.finishDownload(part, auxFile(name), url))
                    if (!verifying) dlPrefs.edit().remove(auxKey(name)).apply()
                }
                DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED -> Unit
                else -> try {
                    // Not started, failed or gone: (re)start it.
                    dlPrefs.edit().remove(auxKey(name)).apply()
                    part.delete()
                    val request = DownloadManager.Request(Uri.parse(url))
                        .setTitle("LATAS · ${v.label} (parte)")
                        .setDescription(name)
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                        .setDestinationInExternalFilesDir(appContext, null, "models/$name.part")
                        .setAllowedOverMetered(true)
                    dlPrefs.edit().putLong(auxKey(name), dm.enqueue(request)).apply()
                } catch (e: Exception) {
                    android.util.Log.w("ImageModelManager", "No se pudo descargar $name: ${e.message}")
                }
            }
        }
        return done to total
    }

    /**
     * Makes sure the tiny decoder is downloaded or downloading, and finalizes it when done.
     * Separate from the main download so models fetched before it existed also get it.
     */
    fun ensureDecoder(v: ImageVariant) {
        if (v.npu || v.decoderFileName.isEmpty() || isDecoderReady(v) || modelsDir == null) return
        val id = dlPrefs.getLong(decoderKey(v), -1L)
        if (id >= 0) {
            var status = -1
            try {
                dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
                    if (c.moveToFirst()) status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                }
            } catch (_: Exception) {
            }
            when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val part = decoderPart(v)
                    Integrity.takeFailure(decoderFile(v))?.let { android.util.Log.w("ImageModelManager", "${v.decoderFileName}: $it") }
                    val verifying = Integrity.isVerifying(decoderFile(v)) ||
                        (part.exists() && Integrity.finishDownload(part, decoderFile(v), v.decoderUrl))
                    if (!verifying) dlPrefs.edit().remove(decoderKey(v)).apply()
                    return
                }
                DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED -> return
                else -> dlPrefs.edit().remove(decoderKey(v)).apply()  // failed or gone: retry below
            }
        }
        try {
            decoderPart(v).delete()
            val request = DownloadManager.Request(Uri.parse(v.decoderUrl))
                .setTitle(tr("LATAS · fast decoder", "LATAS · decodificador rápido"))
                .setDescription(v.decoderFileName)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_HIDDEN)
                .setDestinationInExternalFilesDir(appContext, null, "models/${v.decoderFileName}.part")
                .setAllowedOverMetered(true)
            dlPrefs.edit().putLong(decoderKey(v), dm.enqueue(request)).apply()
        } catch (e: Exception) {
            android.util.Log.w("ImageModelManager", "No se pudo descargar el decodificador: ${e.message}")
        }
    }

    /**
     * Makes sure the tiny decoder is on the phone before a picture is drawn, downloading it right now
     * (≈ 10 MB) when it is not. Without it the full VAE decodes in tiles on the CPU: a phone log
     * showed 196 s per tile, 9 tiles, ≈ 30 minutes for one Z-Image picture. Returns true when ready.
     */
    suspend fun ensureDecoderNow(v: ImageVariant): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (v.npu || v.decoderFileName.isEmpty()) return@withContext true
        if (isDecoderReady(v)) return@withContext true
        try {
            // The system download (if one is pending) is replaced by a direct one.
            dlPrefs.getLong(decoderKey(v), -1L).takeIf { it >= 0 }?.let { dm.remove(it) }
            dlPrefs.edit().remove(decoderKey(v)).apply()
            val part = decoderPart(v)
            part.parentFile?.mkdirs()
            part.delete()
            val conn = java.net.URL(v.decoderUrl).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.inputStream.use { input -> part.outputStream().use { input.copyTo(it) } }
            conn.disconnect()
            if (part.length() > 1_000_000 && Integrity.check(part, v.decoderUrl) == null && part.renameTo(decoderFile(v))) true else { part.delete(); false }
        } catch (e: Exception) {
            android.util.Log.w("ImageModelManager", "No se pudo descargar el decodificador: ${e.message}")
            false
        }
    }

    private fun decoderKey(v: ImageVariant) = "image_dl_dec_${v.key}"

    fun isDownloaded(v: ImageVariant): Boolean = if (v.npu) {
        v.modelFiles.all { File(modelFile(v), it).let { f -> f.exists() && f.length() > 1_000_000 } }
    } else {
        modelFile(v).let { it.exists() && it.length() > 1_000_000 } && parts(v).all { auxReady(it.first) }
    }

    fun start(v: ImageVariant): Result<Unit> {
        return try {
            if (modelsDir == null) return Result.failure(IllegalStateException(tr("Storage not available.", "Almacenamiento no disponible.")))
            if (activeId(v) != null) return Result.success(Unit)
            val url = downloadUrl(v)
                ?: return Result.failure(IllegalStateException(NpuSupport.unsupportedReason(appContext) ?: tr("Model not available for this phone.", "Modelo no disponible para este teléfono.")))
            // NPU models come as a zip that is then unpacked: both copies exist at once (NPU XL: ~3.7 GB + ~3.7 GB), and a
            // phone short of space would only fail halfway through unpacking.
            if (v.npu) {
                val needed = (v.approxGb * 2.1 * 1_000_000_000).toLong()
                if ((modelsDir?.usableSpace ?: Long.MAX_VALUE) < needed) {
                    return Result.failure(IllegalStateException(
                        tr("Not enough space: you need ≈ ${"%.1f".format(java.util.Locale.US, needed / 1e9)} GB free " +
                            "(the zip and the unpacked model).", "Espacio insuficiente: necesitas ≈ ${"%.1f".format(java.util.Locale.US, needed / 1e9)} GB libres " +
                            "(el zip y el modelo descomprimido).")))
                }
            }
            partFile(v).delete()
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("LATAS · ${v.label}")
                .setDescription(v.fileName)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(appContext, null, "models/${v.fileName}.part")
                .setAllowedOverMetered(true)
            dlPrefs.edit().putLong(key(v), dm.enqueue(request)).apply()
            ensureDecoder(v)
            ensurePartsDownloading(v)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun state(v: ImageVariant): DownloadState {
        val id = activeId(v) ?: return when {
            isDownloaded(v) -> DownloadState.Downloaded
            // Main file there, parts still coming: report their progress.
            parts(v).isNotEmpty() && modelFile(v).exists() -> {
                val (d, t) = ensurePartsDownloading(v)
                if (isDownloaded(v)) DownloadState.Downloaded else DownloadState.Downloading(d, t)
            }
            else -> DownloadState.NotDownloaded
        }
        var done = 0L
        var total = 0L
        var failure: String? = null
        var running = false
        dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
            if (c.moveToFirst()) {
                total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)).coerceAtLeast(0)
                done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)).coerceAtLeast(0)
                when (c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                    DownloadManager.STATUS_SUCCESSFUL ->
                        if (v.npu) return finalizeNpu(v, total) else {
                            val (verifying, error) = finalizePart(v)
                            if (error != null) failure = error else if (verifying) running = true
                        }
                    DownloadManager.STATUS_FAILED ->
                        failure = tr("Download error (code ${c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))})", "Error de descarga (código ${c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))})")
                    else -> running = true
                }
            }
        }
        val fail = failure
        return when {
            fail != null -> { clear(v); DownloadState.Failed(fail) }
            running -> DownloadState.Downloading(done, total)
            else -> {
                clear(v)
                when {
                    isDownloaded(v) -> DownloadState.Downloaded
                    parts(v).isNotEmpty() && modelFile(v).exists() ->
                        ensurePartsDownloading(v).let { (d, t) -> DownloadState.Downloading(d, t) }
                    else -> DownloadState.Failed("Descarga incompleta")
                }
            }
        }
    }

    fun cancel(v: ImageVariant) {
        activeId(v)?.let { dm.remove(it) }
        clear(v)
        partFile(v).delete()
    }

    fun delete(v: ImageVariant) {
        cancel(v)
        modelFile(v).deleteRecursively()
        v.legacyFileNames.forEach { File(modelFile(v).parentFile, it).deleteRecursively() }
        if (v.npu) return  // no separate decoder file
        for ((name, _) in parts(v)) {
            dlPrefs.getLong(auxKey(name), -1L).takeIf { it >= 0 }?.let { dm.remove(it) }
            dlPrefs.edit().remove(auxKey(name)).apply()
            File(auxFile(name).parentFile, "$name.part").delete()
            auxFile(name).delete()
        }
        v.legacyTextEncoder?.let { auxFile(it).delete() }
        dlPrefs.getLong(decoderKey(v), -1L).takeIf { it >= 0 }?.let { dm.remove(it) }
        dlPrefs.edit().remove(decoderKey(v)).apply()
        decoderPart(v).delete()
        decoderFile(v).delete()
    }

    /** (still verifying its SHA-256, error): see [Integrity.finishDownload]. */
    private fun finalizePart(v: ImageVariant): Pair<Boolean, String?> {
        val part = partFile(v)
        val target = modelFile(v)
        if (Integrity.isVerifying(target)) return true to null
        Integrity.takeFailure(target)?.let { return false to it }
        if (part.exists() && !target.exists()) return Integrity.finishDownload(part, target, v.url) to null
        return false to null
    }

    /**
     * The NPU model arrives as a zip of QNN context binaries. Unpacking ~1.1 GB takes a
     * while, so it runs on a background thread; until it is done the download keeps its id
     * and reports progress as complete. Shared state lives in the companion because several
     * ImageModelManager instances (app screen, bot) may poll at the same time.
     */
    private fun finalizeNpu(v: ImageVariant, total: Long): DownloadState {
        val part = partFile(v)
        if (isDownloaded(v)) {
            clear(v)
            part.delete()
            return DownloadState.Downloaded
        }
        extractErrors.remove(v.key)?.let { err ->
            clear(v)
            part.delete()
            return DownloadState.Failed(err)
        }
        if (extracting.add(v.key)) {
            val target = modelFile(v)
            Thread {
                try {
                    downloadUrl(v)?.let { url -> Integrity.check(part, url)?.let { throw IllegalStateException(it) } }
                    unzipModel(part, target, v)
                    part.delete()
                } catch (e: Exception) {
                    android.util.Log.e("ImageModelManager", "No se pudo descomprimir el modelo NPU", e)
                    extractErrors[v.key] = tr("Could not unpack: ${e.message}", "No se pudo descomprimir: ${e.message}")
                } finally {
                    extracting.remove(v.key)
                }
            }.apply { name = "latas-npu-unzip" }.start()
        }
        val size = total.coerceAtLeast(1)
        return DownloadState.Downloading(size, size)
    }

    /** Extracts the model files (flattening the zip's top folder) into [target], atomically. */
    private fun unzipModel(zip: File, target: File, v: ImageVariant) {
        val tmp = File(target.parentFile, "${target.name}.tmp").apply { deleteRecursively(); mkdirs() }
        java.util.zip.ZipInputStream(zip.inputStream().buffered(1 shl 20)).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                val name = entry.name.substringAfterLast('/')
                if (entry.isDirectory || (!name.endsWith(".bin") && name != "metadata.json" && name != "lcm.txt" && name != "euler.txt")) continue
                File(tmp, name).outputStream().buffered(1 shl 20).use { zin.copyTo(it, 1 shl 20) }
            }
        }
        val missing = v.modelFiles.filterNot { File(tmp, it).length() > 1_000_000 }
        if (missing.isNotEmpty()) {
            tmp.deleteRecursively()
            throw IllegalStateException(tr("${missing.joinToString()} missing in the zip", "faltan ${missing.joinToString()} en el zip"))
        }
        target.deleteRecursively()
        if (!tmp.renameTo(target)) throw IllegalStateException(tr("could not move ${tmp.name}", "no se pudo mover ${tmp.name}"))
        // The new build is in place: drop the folders of the builds it replaces (≈ 3.7 GB each).
        v.legacyFileNames.forEach { File(target.parentFile, it).deleteRecursively() }
    }

    private fun key(v: ImageVariant) = "image_dl_${v.key}"
    private fun activeId(v: ImageVariant): Long? = dlPrefs.getLong(key(v), -1L).takeIf { it >= 0 }
    private fun clear(v: ImageVariant) = dlPrefs.edit().remove(key(v)).apply()

    companion object {
        const val PREF_IMAGE_MODEL = "IMAGE_MODEL"

        /** NPU VAE encoder per chip ("{soc}" = sm8550, sm8650, sm8750, sm8850), hosted next to the other NPU builds. */
        const val NPU_ENCODER_URL = "https://huggingface.co/jaygensi/sd-vae-encoder-npu/resolve/529b1131904a5ce41632aec57a638a406b4e072e/vae-encoder-{soc}.bin"
        /** Chips with an SDXL VAE encoder build: the four original ones and the experimental SM8845. */
        private val ENCODER_XL_SOCS = setOf("sm8550", "sm8650", "sm8750", "sm8850", "sm8845")
        /** The SDXL VAE encoders (NPU XL photos): one per picture size (768 / 1024 px) and per NPU generation. */
        const val NPU_ENCODER_XL_URL = "https://huggingface.co/jaygensi/dreamshaper-xl-vae-encoder-npu/resolve/4d1def090a91f5bac726fa5f60834f0da834b053/vae-encoder-{size}-{soc}.bin"

        /** Strength of the fine-texture restoration after the x4 upscaler for the Cyber XL models (see add_detail in npu_engine.cpp). 1.3 looked closest to the original on a PC crop. */
        private const val TEXTURE_STRENGTH = "1.3"
        private val extracting: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        private val extractErrors = java.util.concurrent.ConcurrentHashMap<String, String>()
    }
}
