---
license: openrail++
base_model: cyberdelia/CyberRealisticXL
tags:
- stable-diffusion-xl
- qualcomm
- qnn
- snapdragon
- npu
- lora-merged
- sdxl-lightning
pipeline_tag: text-to-image
---

# CyberRealistic XL + SDXL-Lightning (8 steps) for the Snapdragon NPU (QNN context binaries, w8a16, 1024 px)

[CyberRealistic XL](https://huggingface.co/cyberdelia/CyberRealisticXL) v10 by Cyberdelia, a photorealistic fine-tune of
[Stable Diffusion XL base 1.0](https://huggingface.co/stabilityai/stable-diffusion-xl-base-1.0), with ByteDance's 8-step distillation LoRA
[SDXL-Lightning](https://huggingface.co/ByteDance/SDXL-Lightning) (`sdxl_lightning_8step_lora.safetensors`, Lin et al., CreativeML Open RAIL++-M) merged
into the UNet, converted to QNN context binaries for the Hexagon NPU of recent Snapdragon chips. Made for the "NPU XL" image options of the LATAS
Android app, which loads the six binaries with its own engine (`npu_engine.cpp`, `sd_version = 3`); any program that runs QNN context binaries and
follows the contract below can run them the same way. **All the licences involved are open (Open RAIL++-M, Open RAIL-M and MIT): commercial use is allowed within
the use restrictions of the two Open RAIL licences.**

**This is a distilled model: it must run with exactly 8 steps, CFG 1 (one UNet pass per step, no negative prompt) and plain Euler sampling.** In the zip,
the file `euler.txt` tells the LATAS engine to do that. **EXPERIMENTAL (SM8550 / v73 is the chip it was tested on; SM8650, SM8750 and SM8850 are compiled from the same quantized models, not run; SM8845, the Snapdragon 8 Gen 5, is compiled for its own soc id 97, not run): pictures from the 1024 px build were made on a Galaxy Z Fold 5
(see "Phone test" in the repository card); nothing was simulated on x86 for these binaries** (see "Changes made" for what was measured).

A context binary only loads on the NPU generation it was compiled for, so there is **one zip per chip**:

@@CHIPS@@

Each zip holds the six `.bin` files below, the licence files and this card (~3.7 GB).
**None of them has been run on a phone yet**; the checks listed here were done on Qualcomm's x86 HTP simulator.

## Files and contract

The SDXL UNet (2.6 B parameters) is cut into three graphs at block boundaries, so that each is the size of an SD 1.5
UNet. Tensors that cross a cut have fixed names and are passed from one graph to the next **by name** (all 4-D
tensors NHWC); the scale and offset of every input and output are stored in the binaries, and the encodings of the
cut tensors differ between graphs, so a runtime must dequantize and requantize them.

| file | inputs | outputs |
|---|---|---|
| `text_encoder.bin` (CLIP ViT-L/14) | `tokens` int32 `[1, 77]` | `text_embedding` `[1, 77, 768]` = hidden_states[-2] |
| `text_encoder_2.bin` (OpenCLIP ViT-bigG/14) | `tokens` int32 `[1, 77]` | `text_embedding` `[1, 77, 1280]` = hidden_states[-2]; `pooled_all` `[1, 77, 1280]` = text_projection(final layer norm) at every position |
| `unet_1.bin` | `latent` `[1, 128, 128, 4]`, `timestep` `[1, 1]`, `text_emb` `[1, 77, 2048]`, `text_embeds` `[1, 1280]`, `time_ids` `[1, 6]` | `emb`, `h1`, `r0` ... `r8` |
| `unet_2.bin` | `h1`, `emb`, `text_emb`, `r8` | `h2` |
| `unet_3.bin` | `h2`, `emb`, `text_emb`, `r7` ... `r0` | `noise_pred` `[1, 128, 128, 4]` (epsilon) |
| `vae.bin` | `latent` `[1, 128, 128, 4]` (the graph divides by 0.13025) | `image` `[1, 1024, 1024, 3]`, RGB in [0, 1] |

All inputs and outputs are 16-bit fixed point (uint16 with scale and offset), except the token ids.

- **Tokens**: both encoders take 77 ids: BOS 49406, the text, EOS 49407, padded. `text_encoder` pads with **49407**,
  `text_encoder_2` pads with **0** (`!`). The UNet attends to all 77 positions, so this must match exactly.
- `text_emb` = concat(`text_embedding` of both encoders) -> `[1, 77, 2048]`; `text_embeds` = `pooled_all[:, eos]` of the
  second encoder, `eos` = position of the first 49407 token. `time_ids` = `[1024, 1024, 0, 0, 1024, 1024]`.
- `latent` is the sample times 1/sqrt(sigma^2 + 1); `timestep` is the raw model timestep (fractional, 0-999).
- **8 steps, CFG 1, Euler** over the SD sigma table (scaled-linear betas 0.00085 to 0.012), "trailing" timesteps 999, 874, 749, 624, 499, 374, 249, 124:
  `x0 = x - sigma * eps` and `x_next = x0 + sigma_next * eps` (no fresh noise); the last step returns `x0`. The LoRA was distilled for exactly 8 steps:
  other counts give worse pictures. The negative prompt is not used. The activations were calibrated on exactly those timesteps.
  1024 x 1024 only (SDXL's native size).

## Changes made to the original model (notice required by the licence)

These files are **modified** versions of CyberRealistic XL v10 (UNet, both text encoders and the VAE decoder):

- the SDXL-Lightning 8-step LoRA (ByteDance, fp16 file) was **merged into the UNet** of CyberRealistic XL v10 (fp16 checkpoint) with diffusers'
  `fuse_lora` at strength 1.0, and everything below (calibration data, GPTQ, quantization) was done on the merged weights;
- exported from the diffusers weights to ONNX, the UNet in three parts (NHWC at the cuts; the time embedding and the
  text-time embedding are inside part 1; the VAE wrapper divides by the latent scaling factor and maps the output to
  [0, 1]); the OpenCLIP bigG graph is written out by hand with plain operations over the model's own layers and a
  constant causal mask (-100) instead of the library module (checked against it to 3e-5);
- **quantized** with Qualcomm's QAIRT 2.51 tools: 8-bit weights (per output channel, also for the linear layers),
  16-bit activations, min-max calibration on the merged model's own outputs (Euler, CFG 1, 8 steps); in the UNet the weights of
  most layers were rounded with GPTQ and the 30 most sensitive convolutions kept at 16 bits; in the VAE the 12 most
  sensitive convolutions are 16-bit; in the text encoders the embedding tables are 16-bit;
- compiled into HTP context binaries (see the table above).

The outputs therefore differ from the original fp32 model. **Nothing was simulated on x86 for these binaries; the 1024 px build was run on a phone (see the repository card).** The text encoders are the ones
checked for an earlier build of the same model with a different distillation LoRA (simulator: CLIP-L mean cosine 0.9986, bigG 0.9997; the LoRA does not touch them). For that earlier build of the same
UNet at 768 px the simulator gave a relative error against fp32 of 0.8 / 2.2 / 4.4 / 4.2 % at timesteps 999 / 749 / 499 / 249 (mean 2.9 %) and the VAE decoder
43.8 dB PSNR; expect something similar here, not better. The fp32 model with this LoRA, run on a PC with 8 steps, makes natural photographic pictures
(portrait, hands holding a cup, a hug, a woman in a forest). One prompt and one seed do not make a benchmark.

The scripts that made them are in the LATAS repository (`tools/npu_finetune/`, guide in `docs/npu-sdxl.md`).

## Licence

**Two open licences of the CreativeML Open RAIL family apply.** **Open RAIL++-M** (copy in `LICENSE.txt`) is the licence of Stable Diffusion XL and of SDXL-Lightning;
**CreativeML Open RAIL-M** (the 2022 version, copy in `LICENSE-CreativeML-OpenRAIL-M.txt`) is the one CyberRealistic XL declares on its Hugging Face model card.
These files are Derivatives of those models under those licences. **Use of these files is subject to the use-based restrictions of both licences** (paragraph 5 and
Attachment A of Open RAIL++-M, and the equivalent attachment of Open RAIL-M; the lists are alike) (for example: no use that violates the law, exploits or harms minors, spreads verifiably false information to harm others, harasses,
or discriminates), anyone you distribute them to must be told so and bound by the same restrictions, and must receive a copy of both licences. Commercial use is
allowed within those terms; the licensors claim no rights in the pictures you generate, and you are accountable for them.

Attribution and third-party notices (kept as the licences require):

- Stable Diffusion XL: Stability AI (Podell et al.), CreativeML Open RAIL++-M.
- CyberRealistic XL v10: Cyberdelia (<https://civitai.com/user/Cyberdelia>), CreativeML Open RAIL-M as declared on its Hugging Face card. Civitai's model API (read on 2026-11-30) lists for CyberRealistic XL: `allowNoCredit: true`,
  `allowCommercialUse: ["Image","RentCivit","Rent","Sell","SellMerge"]`, `allowDerivatives: true`, `allowDifferentLicense: true`: every permission Civitai offers is on, including
  sharing merges under another licence. These are Civitai's permission flags, not a licence text; the licence text is the Open RAIL-M named on the Hugging Face card.
- SDXL-Lightning (8-step LoRA): Shanchuan Lin, Anran Wang, Xiao Yang (ByteDance), "SDXL-Lightning: Progressive Adversarial Diffusion Distillation" (2024),
  CreativeML Open RAIL++-M. Merged into `unet_1.bin`, `unet_2.bin`, `unet_3.bin`.
- `text_encoder.bin` derives from OpenAI's CLIP ViT-L/14, MIT licence, copyright notice in `LICENSE-CLIP.txt`.
- `text_encoder_2.bin` derives from OpenCLIP ViT-bigG/14 (LAION-2B), MIT licence, copyright notice in `LICENSE-OPENCLIP.txt`.

This is not an official release of any of the above, and nothing here implies endorsement by their authors.

The files were compiled with Qualcomm's QAIRT SDK; no Qualcomm file is included, and running them needs Qualcomm's
QNN runtime, which has its own licence and is not included here.

## Which licence applies to what

| what | licence |
|---|---|
| the six `.bin` files and the zips in this repository | **CreativeML Open RAIL++-M** (`LICENSE.txt`) and **CreativeML Open RAIL-M** (`LICENSE-CreativeML-OpenRAIL-M.txt`), with the MIT notices above |
| LATAS: the Android app and engine that load these files, and the scripts that built them (`tools/npu_finetune/`), at <https://github.com/joglezn/LATAS> | **GNU AGPL v3** plus the attribution terms of its NOTICE: full text in `LICENSE-LATAS-AGPL-3.0.txt`, the notice in `NOTICE-LATAS.txt`. A commercial licence (no obligation to release your source) is available from the LATAS author for the software: see `COMMERCIAL.md` in that repository |
| Qualcomm's QNN runtime, needed to run the files | Qualcomm's own licence; not included here, not covered by either licence above |

What that means:

- **The AGPL does not apply to the model files**, and neither does LATAS's commercial licence. The `.bin` files are
  Derivatives of CyberRealistic XL, SDXL-Lightning and Stable Diffusion XL, so their use is governed by Open RAIL++-M and Open RAIL-M: commercial
  use is allowed within their use restrictions, there is no obligation to publish source, and the use restrictions must be
  passed on to anyone you give the files to. The two licences are kept apart on purpose: the AGPL does not allow adding
  restrictions to the work it covers, and Open RAIL's use restrictions are exactly that, so they cannot govern the same files.
- **Using the files in your own program:** only the Open RAIL conditions above apply to the files. The AGPL comes in
  only if you also use LATAS's code (the engine, the conversion scripts) in that program.
- **Running LATAS** unmodified, for yourself, needs nothing beyond these licences. If you modify LATAS and distribute it or
  let users reach it over a network (a Telegram bot counts), the AGPL requires you to offer the source of your version and to
  keep the attribution in `NOTICE-LATAS.txt`; to keep your changes closed, contact the author first.
- **The pictures you generate:** the licensors claim no rights in them; you are accountable for what you do with them.

This is not legal advice.
