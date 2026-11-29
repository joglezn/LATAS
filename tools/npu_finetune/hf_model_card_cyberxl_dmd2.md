---
license: cc-by-nc-4.0
base_model: cyberdelia/CyberRealisticXL
tags:
- stable-diffusion-xl
- qualcomm
- qnn
- snapdragon
- npu
- lora-merged
- dmd2
pipeline_tag: text-to-image
---

# CyberRealistic XL + DMD2 (4 steps) for the Snapdragon NPU (QNN context binaries, w8a16, 768 px)

[CyberRealistic XL](https://huggingface.co/cyberdelia/CyberRealisticXL) v10 by Cyberdelia, a photorealistic fine-tune of
[Stable Diffusion XL base 1.0](https://huggingface.co/stabilityai/stable-diffusion-xl-base-1.0), with the 4-step distillation LoRA
[DMD2](https://huggingface.co/tianweiy/DMD2) (`dmd2_sdxl_4step_lora_fp16.safetensors`, Yin et al.) merged into the UNet, converted to QNN
context binaries for the Hexagon NPU of recent Snapdragon chips. Made for the "NPU XL" image options of the LATAS Android app, which
loads the six binaries with its own engine (`npu_engine.cpp`, `sd_version = 3`); any program that runs QNN context binaries and follows
the contract below can run them the same way.

> **NON-COMMERCIAL USE ONLY.** The DMD2 weights are licensed **CC BY-NC 4.0**, so these files are too (see "Licence" below). This is
> different from the other LATAS NPU models, which are CreativeML Open RAIL++-M and allow commercial use.

**This is a distilled model: it runs with CFG 1 (one UNet pass per step) and the LCM sampler, 4 to 8 steps.** In the zip, the file
`lcm.txt` tells the LATAS engine to do that. **v73 only for now, EXPERIMENTAL: not run on a phone, and no complete picture was made with
the quantized binaries** (see "Changes made" for what was measured).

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
| `unet_1.bin` | `latent` `[1, 96, 96, 4]`, `timestep` `[1, 1]`, `text_emb` `[1, 77, 2048]`, `text_embeds` `[1, 1280]`, `time_ids` `[1, 6]` | `emb`, `h1`, `r0` ... `r8` |
| `unet_2.bin` | `h1`, `emb`, `text_emb`, `r8` | `h2` |
| `unet_3.bin` | `h2`, `emb`, `text_emb`, `r7` ... `r0` | `noise_pred` `[1, 96, 96, 4]` (epsilon) |
| `vae.bin` | `latent` `[1, 96, 96, 4]` (the graph divides by 0.13025) | `image` `[1, 768, 768, 3]`, RGB in [0, 1] |

All inputs and outputs are 16-bit fixed point (uint16 with scale and offset), except the token ids.

- **Tokens**: both encoders take 77 ids: BOS 49406, the text, EOS 49407, padded. `text_encoder` pads with **49407**,
  `text_encoder_2` pads with **0** (`!`). The UNet attends to all 77 positions, so this must match exactly.
- `text_emb` = concat(`text_embedding` of both encoders) -> `[1, 77, 2048]`; `text_embeds` = `pooled_all[:, eos]` of the
  second encoder, `eos` = position of the first 49407 token. `time_ids` = `[768, 768, 0, 0, 768, 768]`.
- `latent` is the sample times 1/sqrt(sigma^2 + 1); `timestep` is the raw model timestep (fractional, 0-999).
- Recommended: 4 to 8 steps, **CFG 1** (one UNet pass per step, the negative prompt is not used), LCM sampling over the SD sigma
  table (scaled-linear betas 0.00085 to 0.012): `x0 = x - sigma * eps`, then fresh noise up to the next sigma (`x = x0 + sigma_next * noise`),
  the last step returns `x0`. Timesteps evenly spaced from 999 (4 steps: 999, 749, 499, 249; 8 steps: 999, 874, ... 124).
  The activations were calibrated on exactly those timesteps (4, 6, 4 and 8 steps).   768 x 768 only.

## Changes made to the original model (notice required by the licence)

These files are **modified** versions of CyberRealistic XL v10 (UNet, both text encoders and the VAE decoder):

- the DMD2 4-step LoRA (tianweiy, fp16 file) was **merged into the UNet** of CyberRealistic XL v10 (fp16 checkpoint) with diffusers' `fuse_lora`
  at strength 1.0, and everything below (calibration data, GPTQ, quantization) was done on the merged weights;
- exported from the diffusers weights to ONNX, the UNet in three parts (NHWC at the cuts; the time embedding and the
  text-time embedding are inside part 1; the VAE wrapper divides by the latent scaling factor and maps the output to
  [0, 1]); the OpenCLIP bigG graph is written out by hand with plain operations over the model's own layers and a
  constant causal mask (-100) instead of the library module (checked against it to 3e-5);
- **quantized** with Qualcomm's QAIRT 2.51 tools: 8-bit weights (per output channel, also for the linear layers),
  16-bit activations, min-max calibration on the merged model's own outputs (LCM, CFG 1; 4, 6, 4 and 8 steps); in the UNet the weights of
  most layers were rounded with GPTQ and the 30 most sensitive convolutions kept at 16 bits; in the VAE the 12 most
  sensitive convolutions are 16-bit; in the text encoders the embedding tables are 16-bit;
- compiled into HTP context binaries (see the table above).

The outputs therefore differ from the original fp32 model. On Qualcomm's x86 HTP simulator (Snapdragon 8 Gen 2 build), on inputs not used
for calibration: the three UNet graphs chained differ from fp32 by a relative error of **0.8 / 2.2 / 4.4 / 4.2 %** at timesteps
999 / 749 / 499 / 249 (4 held-out calls of one 4-step run, mean 2.9 %, cosine 0.9995). That is about five times the error of the DreamShaper XL
builds, and it matters more here because every step of a distilled model returns the image estimate directly. Putting those measured errors on
the fp32 run's last step gives a picture 41 dB PSNR from fp32 (visually the same); adding the errors of all four steps without any correction by the
following steps (a worst case that does not happen like that) gives 26 dB with colour fringes on edges. The truth is in between and **has not been
measured**: no complete picture was run through the quantized binaries, and the text encoders and the VAE were built (the VAE with the DreamShaper
sensitivity list for its 16-bit layers) but **not checked against fp32 on the simulator**. The fp32 model with the same LoRA, run on a PC with 4 and 6 steps, makes
good photographic pictures (portrait, hands holding a cup, a hug, a man with a guitar). One prompt and one seed do not make a benchmark.

The scripts that made them are in the LATAS repository (`tools/npu_finetune/`, guide in `docs/npu-sdxl.md`).

## Licence

**Non-commercial. Creative Commons Attribution-NonCommercial 4.0 International (CC BY-NC 4.0)** (copy in `LICENSE-CC-BY-NC-4.0.txt`) applies to
these files because they contain the DMD2 LoRA weights (Tianwei Yin et al., [tianweiy/DMD2](https://huggingface.co/tianweiy/DMD2), CC BY-NC 4.0),
changed as described above. On top of that, the CyberRealistic XL part and the Stable Diffusion XL part are **CreativeML Open RAIL++-M** (copy in
`LICENSE.txt`), so **the use-based restrictions of paragraph 5 and Attachment A of that licence also apply** and must be passed on to anyone you give
the files to. You may share and adapt these files for non-commercial purposes, with attribution (below), a link to the licences, and an indication that
they were changed. You may not use them commercially, including by selling pictures made with them as a service. The authors of the other models claim
no rights in the pictures you generate; the DMD2 authors' licence covers the model weights, and you are accountable for what you do with the pictures.
Whether the CC BY-NC terms reach the pictures themselves is not settled here: if that matters to you, ask the DMD2 authors.

The licence stated on CyberRealistic XL's model page is the CreativeML Open RAIL++-M licence (the Hugging Face repository's metadata says
`creativeml-openrail-m`); the Civitai page could not be read when this was prepared.

Attribution and third-party notices (kept as the licences require):

- Stable Diffusion XL: Stability AI (Podell et al.), CreativeML Open RAIL++-M.
- CyberRealistic XL v10: Cyberdelia (<https://civitai.com/user/Cyberdelia>), CreativeML Open RAIL++-M.
- DMD2 (4-step LoRA): Tianwei Yin, Michael Gharbi, Taesung Park, Richard Zhang, Eli Shechtman, Fredo Durand, William T. Freeman,
  "Improved Distribution Matching Distillation for Fast Image Synthesis" (2024), CC BY-NC 4.0. Merged into `unet_1.bin`, `unet_2.bin`, `unet_3.bin`.
- `text_encoder.bin` derives from OpenAI's CLIP ViT-L/14, MIT licence, copyright notice in `LICENSE-CLIP.txt`.
- `text_encoder_2.bin` derives from OpenCLIP ViT-bigG/14 (LAION-2B), MIT licence, copyright notice in `LICENSE-OPENCLIP.txt`.

This is not an official release of any of the above, and nothing here implies endorsement by their authors.

The files were compiled with Qualcomm's QAIRT SDK; no Qualcomm file is included, and running them needs Qualcomm's
QNN runtime, which has its own licence and is not included here.

## Which licence applies to what

| what | licence |
|---|---|
| the six `.bin` files and the zips in this repository | **CC BY-NC 4.0** (`LICENSE-CC-BY-NC-4.0.txt`) **and** CreativeML Open RAIL++-M (`LICENSE.txt`), with the MIT notices above: non-commercial, with the use restrictions |
| LATAS: the Android app and engine that load these files, and the scripts that built them (`tools/npu_finetune/`), at <https://github.com/joglezn/LATAS> | **GNU AGPL v3** plus the attribution terms of its NOTICE: full text in `LICENSE-LATAS-AGPL-3.0.txt`, the notice in `NOTICE-LATAS.txt`. A commercial licence for the **software** is available from the LATAS author (`COMMERCIAL.md`); it does **not** cover these model files |
| Qualcomm's QNN runtime, needed to run the files | Qualcomm's own licence; not included here, not covered by either licence above |

The AGPL does not apply to the model files and LATAS's commercial licence does not lift the non-commercial terms of DMD2. Running LATAS
unmodified for yourself needs nothing beyond these licences. This is not legal advice.
