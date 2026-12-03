---
license: creativeml-openrail-m
base_model: Lykon/dreamshaper-8
tags:
- stable-diffusion
- qualcomm
- qnn
- snapdragon
- npu
pipeline_tag: text-to-image
---

# DreamShaper 8 for the Snapdragon NPU (QNN context binaries, w8a16)

[DreamShaper 8](https://huggingface.co/Lykon/dreamshaper-8) by Lykon, a fine-tune of Stable Diffusion 1.5,
converted to QNN context binaries for the Hexagon NPU of recent Snapdragon chips. Made for the
"NPU DreamShaper" image option of the LATAS Android app, which loads the three binaries with its own engine;
any QNN runtime that can run Qualcomm's own SD 1.5 export can run them the same way.

A context binary only loads on the NPU generation it was compiled for, so there is **one zip per chip**:

| zip | chip | Hexagon | QNN soc id | status |
|---|---|---|---|---|
| `dreamshaper8-npu-sm8550.zip` | Snapdragon 8 Gen 2 (SM8550) | v73 | 43 | quality checked on Qualcomm's x86 HTP simulator |
| `dreamshaper8-npu-sm8650.zip` | Snapdragon 8 Gen 3 (SM8650) | v75 | 57 | compiled from the same quantized model; text encoder checked on the simulator |
| `dreamshaper8-npu-sm8750.zip` | Snapdragon 8 Elite (SM8750) | v79 | 69 | same as above |
| `dreamshaper8-npu-sm8850.zip` | Snapdragon 8 Elite Gen 5 (SM8850) | v81 | 87 | same as above |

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

## Changes made to the original model (notice required by the licence)

These files are **modified** versions of DreamShaper 8 (UNet, CLIP text encoder and VAE decoder):

- exported from the diffusers weights to ONNX (NHWC inputs and outputs; the VAE wrapper divides by the
  latent scaling factor and maps the output to [0, 1]; CLIP's causal mask is folded into constants of -100);
- **quantized** with Qualcomm's QAIRT 2.51 tools: 8-bit weights (per output channel), 16-bit activations,
  min-max calibration on DreamShaper's own outputs; in the UNet the weights were rounded with GPTQ and the 12
  most sensitive convolutions kept at 16 bits; in the text encoder the embedding tables are 16-bit;
- compiled into HTP context binaries for Hexagon v73, v75, v79 and v81.

The outputs therefore differ slightly from the original fp32 model. On Qualcomm's x86 HTP simulator, on
prompts not used for calibration, the UNet's relative error against fp32 is 0.9-2.7 % depending on the
timestep, the text encoder's mean cosine similarity is 0.991, and the VAE decoder's pictures are within
53-56 dB PSNR of the fp32 decoder (mean error 0.3 / 255).

The scripts that made them are in the LATAS repository (`tools/npu_finetune/`, guide in `docs/npu-finetune.md`).

## Licence

**CreativeML Open RAIL-M** (copy in `LICENSE.txt`), the licence of Stable Diffusion 1.5 and of DreamShaper 8.
These files are Derivatives of the Model under that licence. **Use of these files is subject to the use-based
restrictions of paragraph 5 and Attachment A of the licence**, and anyone you distribute them to must be
bound by the same restrictions. Commercial use is allowed within those terms.

Attribution: Stable Diffusion by Robin Rombach, Patrick Esser and contributors (CompVis, Stability AI,
Runway); DreamShaper 8 by Lykon. The text encoder derives from OpenAI's CLIP ViT-L/14 (MIT licence, copyright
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
  Derivatives of DreamShaper 8 and Stable Diffusion 1.5, so their use is governed by CreativeML Open RAIL-M: commercial use is allowed within its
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
