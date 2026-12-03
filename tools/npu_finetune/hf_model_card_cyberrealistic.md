---
license: creativeml-openrail-m
base_model: cyberdelia/CyberRealistic
tags:
- stable-diffusion
- qualcomm
- qnn
- snapdragon
- npu
pipeline_tag: text-to-image
---

# CyberRealistic v9 for the Snapdragon NPU (QNN context binaries, w8a16)

[CyberRealistic v9](https://huggingface.co/cyberdelia/CyberRealistic) by Cyberdelia (file `CyberRealistic_V9_FP16.safetensors`, SHA-256
`22c789604729ed346f745497b99eb62df116e7b50f671e4edf4058d382b0a235`), a photorealistic fine-tune of Stable Diffusion 1.5,
converted to QNN context binaries for the Hexagon NPU of recent Snapdragon chips. Made for the
"NPU CyberRealistic" image option of the LATAS Android app, which loads the three binaries with its own engine;
any QNN runtime that can run Qualcomm's own SD 1.5 export can run them the same way.

A context binary only loads on the NPU generation it was compiled for, so there is **one zip per chip**:

| zip | chip | Hexagon | QNN soc id | status |
|---|---|---|---|---|
| `cyberrealistic-npu-sm8550.zip` | Snapdragon 8 Gen 2 (SM8550) | v73 | 43 | quality checked on Qualcomm's x86 HTP simulator |
| `cyberrealistic-npu-sm8650.zip` | Snapdragon 8 Gen 3 (SM8650) | v75 | 57 | compiled from the same quantized models; text encoder checked on the simulator (4 prompts, same numbers as v73), UNet and VAE not simulated |
| `cyberrealistic-npu-sm8750.zip` | Snapdragon 8 Elite (SM8750) | v79 | 69 | same as above |
| `cyberrealistic-npu-sm8850.zip` | Snapdragon 8 Elite Gen 5 (SM8850) | v81 | 87 | same as above |

None of them has been run on a phone yet. Each zip holds `text_encoder.bin`, `unet.bin`, `vae.bin` and the
licence files.

## Files

| file | input | output |
|---|---|---|
| `text_encoder.bin` | `tokens` int32 `[1, 77]` (CLIP ids, padded with 49407) | `text_embedding` uint16 `[1, 77, 768]` |
| `unet.bin` | `latent` uint16 `[1, 64, 64, 4]` (NHWC, already × 1/√(σ²+1)), `timestep` uint16 `[1, 1]` (0-999), `text_emb` uint16 `[1, 77, 768]` | uint16 `[1, 64, 64, 4]`, epsilon |
| `vae.bin` | `latent` uint16 `[1, 64, 64, 4]` (NHWC, the graph divides by 0.18215) | `image` uint16 `[1, 512, 512, 3]`, RGB in [0, 1] |

All inputs and outputs are 16-bit fixed point; the scale and offset of each are stored in the binaries.
Classifier-free guidance runs the UNet twice per step (prompt and negative prompt). 512 × 512 only.

## Settings it was checked with

512 × 512, DPM++ 2M Karras sampler on the epsilon prediction, about 28 steps, guidance (CFG) 6.5, clip skip 1 (the last text-encoder layer, what `text_encoder.bin` outputs).
Prompts as short tag lists work best. CLIP reads only the first 77 tokens (75 of text) of the prompt **and of the negative prompt**: put what matters first and keep the negative
prompt short (about 45-60 tokens of the most important terms, e.g. `lowres, worst quality, low quality, blurry, bad anatomy, bad hands, extra fingers, missing fingers, extra limbs, deformed, disfigured, text, watermark`);
anything past the 75th token is ignored. To avoid an illustrated look add `anime, cartoon, illustration, 3d render, painting` to the negative, near its start.
These settings come from the PC comparison and the calibration, not from tests on a phone.

## Changes made to the original model (notice required by the licence)

These files are **modified** versions of CyberRealistic v9 (UNet, CLIP text encoder and VAE decoder):

- exported from the diffusers weights to ONNX (NHWC inputs and outputs; the VAE wrapper divides by the
  latent scaling factor and maps the output to [0, 1]; CLIP's causal mask is folded into constants of -100);
- **quantized** with Qualcomm's QAIRT 2.51 tools: 8-bit weights (per output channel), 16-bit activations,
  min-max calibration on CyberRealistic's own outputs (96 UNet samples, 64 of them with people prompts, with the app's negative prompt); in the UNet the weights were rounded with GPTQ and the 12
  most sensitive convolutions kept at 16 bits; in the text encoder the embedding tables are 16-bit;
- compiled into HTP context binaries for Hexagon v73, v75, v79 and v81.

The outputs therefore differ slightly from the original fp32 model. **All the numbers below come from Qualcomm's x86 HTP simulator running the
compiled v73 binaries; none of these files has been run on a phone.** UNet, relative error against the fp32 model on held-out samples (new prompts and seeds,
never used for calibration or GPTQ; the app's negative prompt): 0.99 % / 1.59 % / 2.73 % at timesteps 299 / 37 / 3 (cosine 1.0000 / 0.9999 / 0.9996).
Text encoder: mean cosine similarity 0.994 (worst 0.988) on 10 prompts (calibration prompts, as for the other models). VAE decoder: 52.7 and 59.4 dB PSNR against
the fp32 decoder on two held-out pictures. The other chips' binaries are compiled from the same quantized models; only their text encoder was simulated (4 prompts, identical to v73).

Choices worth knowing: the text encoder is CyberRealistic's own (it differs from base SD 1.5's: per-token cosine 0.95 against it) and outputs the last layer
(clip skip 1); the VAE decoder is the checkpoint's own. The checkpoint's VAE *encoder* is bit-identical to SD 1.5's, so image-to-image can use the shared SD 1.5 encoder.

The scripts that made them are in the LATAS repository (`tools/npu_finetune/`, guide in `docs/npu-finetune.md`).

## Licence

**CreativeML Open RAIL-M** (copy in `LICENSE.txt`), the licence of Stable Diffusion 1.5. The Hugging Face metadata of `cyberdelia/CyberRealistic` declares
`creativeml-openrail-m`, while its model text says "CreativeML Open RAIL++-M"; both allow commercial use with use restrictions, the same family, and we
apply the OpenRAIL-M text. The provenance of the parts merged into the checkpoint cannot be verified from outside.
These files are Derivatives of the Model under that licence. **Use of these files is subject to the use-based
restrictions of paragraph 5 and Attachment A of the licence**, and anyone you distribute them to must be
bound by the same restrictions. Commercial use is allowed within those terms.

Attribution: Stable Diffusion by Robin Rombach, Patrick Esser and contributors (CompVis, Stability AI,
Runway); CyberRealistic by Cyberdelia. The text encoder derives from OpenAI's CLIP ViT-L/14 (MIT licence, copyright
notice in `LICENSE-CLIP.txt`).

The files were compiled with Qualcomm's QAIRT SDK; running them needs Qualcomm's QNN runtime, which has its
own licence and is not included here.

## Which licence applies to what

| what | licence |
|---|---|
| the three `.bin` files and the zips in this repository | **CreativeML Open RAIL-M** only (`LICENSE.txt`), with the MIT notice for the CLIP text encoder in `LICENSE-CLIP.txt` |
| LATAS: the Android app and engine that load these files, and the scripts that built them (`tools/npu_finetune/`), at <https://github.com/joglezn/LATAS> | **GNU AGPL v3** plus the attribution terms of its NOTICE: full text in `LICENSE-LATAS-AGPL-3.0.txt`, the notice in `NOTICE-LATAS.txt`. A commercial licence (no obligation to release your source) is available from the LATAS author for the software: see `COMMERCIAL.md` in that repository |
| Qualcomm's QNN runtime, needed to run the files | Qualcomm's own licence; not included here, not covered by either licence above |

What that means:

- **The AGPL does not apply to the model files**, and neither does LATAS's commercial licence. The `.bin` files are
  Derivatives of CyberRealistic v9 and Stable Diffusion 1.5, so their use is governed by CreativeML Open RAIL-M: commercial use is allowed within its
  use restrictions, there is no obligation to publish source, and the use restrictions must be passed on to anyone you give
  the files to. The two licences are kept apart on purpose: the AGPL does not allow adding restrictions to the work it
  covers, and Open RAIL's use restrictions are exactly that, so they cannot govern the same files.
- **Using the files in your own program:** only the CreativeML Open RAIL-M conditions above apply to the files. The AGPL comes in
  only if you also use LATAS's code (the engine, the conversion scripts) in that program.
- **Running LATAS** unmodified, for yourself, needs nothing beyond these licences. If you modify LATAS and distribute it or
  let users reach it over a network (a Telegram bot counts), the AGPL requires you to offer the source of your version and to
  keep the attribution in `NOTICE-LATAS.txt`; to keep your changes closed, contact the author first.
- **The pictures you generate:** the licensors claim no rights in them; you are accountable for what you do with them.

This is not legal advice.
