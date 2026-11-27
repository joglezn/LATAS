---
license: openrail++
base_model: Lykon/dreamshaper-xl-v2-turbo
tags:
- stable-diffusion-xl
- qualcomm
- qnn
- snapdragon
- npu
- lora-merged
pipeline_tag: text-to-image
---

# DreamShaper XL v2 Turbo + "nice hands" LoRA for the Snapdragon NPU, **1024 px** (QNN context binaries, w8a16) - experimental

[DreamShaper XL v2 Turbo](https://huggingface.co/Lykon/dreamshaper-xl-v2-turbo) by Lykon, a fine-tune of
[Stable Diffusion XL base 1.0](https://huggingface.co/stabilityai/stable-diffusion-xl-base-1.0), converted to QNN
context binaries for the Hexagon NPU of recent Snapdragon chips. Made for the "NPU XL" image option of the LATAS
Android app, which loads the six binaries with its own engine (`npu_engine.cpp`, `sd_version = 3`); any program that
runs QNN context binaries and follows the contract below can run them the same way.

**This is the experimental 1024 px build.** The 768 px builds are
[`jaygensi/dreamshaper-xl-v2-turbo-npu`](https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu) (plain) and
[`jaygensi/dreamshaper-xl-v2-turbo-hands-npu`](https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-hands-npu) (with the LoRA). The same weights and
quantization recipe as the 768 px hands build, with the graphs compiled for a 128x128 latent (a 1024 x 1024 picture). **Compiler check, plus one picture generated on a phone**: Qualcomm's compiler accepts all four graphs for the Snapdragon 8 Gen 2 (Hexagon v73), and one 1024 x 1024 picture was generated with this build on a Galaxy Z Fold 5 (NPU: model load 3 s, 6 steps 15 s = 2.4 s per step with CFG 2, decode 3 s). It was not simulated at this size, no 768 px timing was taken for comparison, and memory use was not measured (attention has about 3 times more work per step than at 768 px). The other chips (v75, v79, v81) have the same build compiled for them; none of those was simulated or run on a phone.

**This is the variant with a LoRA merged in.** The UNet has the SDXL slider LoRA
[`ntc-ai/SDXL-LoRA-slider.nice-hands`](https://huggingface.co/ntc-ai/SDXL-LoRA-slider.nice-hands) (MIT licence) merged into its
weights at strength 2.0 before conversion, so it cannot be switched off. The plain model, without the LoRA, is
[`jaygensi/dreamshaper-xl-v2-turbo-npu`](https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu); text encoders and VAE are the same.
What the LoRA did, on the fp32 model with the same seeds (not on these binaries): in hug pictures it reduced tangled arms and
extra hands in 2 of 4 seeds (and in one of them the woman's face got worse); on tango, handshake, tennis, football, selfie and
mother-with-baby prompts and on other seeds there was no consistent difference. Hands stay the weak point of SDXL at 768 px: do
not expect them to be fixed.

A context binary only loads on the NPU generation it was compiled for, so there is **one zip per chip**:

@@CHIPS@@

Each zip holds the six `.bin` files below, the licence files and this card (~3.7 GB).
**This 1024 px build was not simulated; it was run on a phone once** (one picture, Snapdragon 8 Gen 2, about 21 s in total), and the compiler accepts the graphs for this chip.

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
- Recommended: 4 to 8 steps (the app uses 6), CFG 2 (the UNet runs twice per step, prompt and negative prompt),
  DPM++ 2M SDE over the SD sigma table (scaled-linear betas 0.00085 to 0.012) with the **Align Your Steps** (AYS, NVIDIA)
  schedule for SDXL: its published 10-step timesteps 999, 845, 730, 587, 443, 310, 193, 116, 53, 13, resampled in log-sigma
  for another step count (6 steps: 999, 754, 502, 260, 100, 13). Chosen in a blind comparison against evenly spaced timesteps
  (`t = 999 * (steps - i) / steps`: 999, 749, 499, 249 for 4 steps; "trailing" / `sgm_uniform`), which is the fallback and
  also fine. **Not** Karras: at few steps it ends at sigma 0.03 and gives neon halos. The activations were calibrated on
  evenly spaced timesteps down to t ~ 125 at 4, 6 and 6 steps (1024 px); AYS goes down to t = 13, where the UNet's error against fp32 is
  1.9 % (1.0 % at t = 53 and 116, one latent, simulator; measured on the 768 px build, not on this one). More steps (up to 16 in the app) were not checked separately.
  1024 x 1024 only (the engine reads the size from the files, so the same engine runs 768 px and 1024 px builds).

## Changes made to the original model (notice required by the licence)

These files are **modified** versions of DreamShaper XL v2 Turbo (UNet, both text encoders and the VAE decoder):

- the LoRA `nice hands` (ntc-ai, rank 4, 346 layers) was **merged into the UNet** at strength 2.0 (W += 2.0 * alpha / rank * up @ down,
  computed in fp32), and everything below (calibration data, GPTQ, quantization) was done on the merged weights;
- exported from the diffusers weights to ONNX, the UNet in three parts (NHWC at the cuts; the time embedding and the
  text-time embedding are inside part 1; the VAE wrapper divides by the latent scaling factor and maps the output to
  [0, 1]); the OpenCLIP bigG graph is written out by hand with plain operations over the model's own layers and a
  constant causal mask (-100) instead of the library module (checked against it to 3e-5);
- **quantized** with Qualcomm's QAIRT 2.51 tools: 8-bit weights (per output channel, also for the linear layers),
  16-bit activations, min-max calibration on DreamShaper XL's own outputs (evenly spaced timesteps; 4, 6 and 6 steps at 1024 px, CFG 2; 32 UNet calls); in the UNet the weights of
  most layers were rounded with GPTQ and the 30 most sensitive convolutions kept at 16 bits; in the VAE the 12 most
  sensitive convolutions are 16-bit; in the text encoders the embedding tables are 16-bit;
- compiled into HTP context binaries (see the table above).

The outputs differ from the original fp32 model (8-bit weights, 16-bit activations). **No systematic quality check was made on these 1024 px binaries (only one picture was looked at, by eye)**: the simulator is about
3 times slower at this size than at 768 px and no complete picture was made. For orientation only, the 768 px hands build (same weights) differs from fp32 by a relative error of
0.10 / 0.29 / 0.82 / 1.21 % at timesteps 999 / 749 / 499 / 249 on the simulator (4 held-out calls); at 1024 px the UNet activations were calibrated on 32 calls and the VAE decoder
(its 12 most sensitive convolutions at 16 bits, as at 768 px) on latents taken from the same 1024 px calls. The text encoders are the ones of the 768 px builds.
Refine passes (extra low-noise steps) are supported by the engine, but their benefit has not been checked yet at either size, so treat them as an experiment.

The scripts that made them are in the LATAS repository (`tools/npu_finetune/`, guide in `docs/npu-sdxl.md`).

## Licence

**CreativeML Open RAIL++-M** (copy in `LICENSE.txt`), the licence of Stable Diffusion XL and of DreamShaper XL v2
Turbo. These files are Derivatives of the Model under that licence. **Use of these files is subject to the use-based
restrictions of paragraph 5 and Attachment A of the licence** (for example: no use that violates the law, exploits
or harms minors, spreads verifiably false information to harm others, harasses, or discriminates), anyone you
distribute them to must be told so and bound by the same restrictions, and must receive a copy of the licence.
Commercial use is allowed within those terms; the licensors claim no rights in the pictures you generate, and you
are accountable for them.

Attribution and third-party notices (kept as the licences require):

- Stable Diffusion XL: Stability AI (Podell et al.), CreativeML Open RAIL++-M; its UNet and VAE are the starting
  point of DreamShaper XL.
- DreamShaper XL v2 Turbo: Lykon, CreativeML Open RAIL++-M.
- The `nice hands` slider LoRA, merged into `unet_1.bin`, `unet_2.bin` and `unet_3.bin`: ntc-ai (ntcai.xyz),
  MIT licence as declared on its model card, notice in `LICENSE-NTC-NICE-HANDS.txt`.
- `text_encoder.bin` derives from OpenAI's CLIP ViT-L/14, MIT licence, copyright notice in `LICENSE-CLIP.txt`.
- `text_encoder_2.bin` derives from OpenCLIP ViT-bigG/14 (LAION-2B), MIT licence, copyright notice in
  `LICENSE-OPENCLIP.txt`.

This is not an official release of any of the above, and nothing here implies endorsement by their authors.

The files were compiled with Qualcomm's QAIRT SDK; no Qualcomm file is included, and running them needs Qualcomm's
QNN runtime, which has its own licence and is not included here.

## Which licence applies to what

| what | licence |
|---|---|
| the six `.bin` files and the zips in this repository | **CreativeML Open RAIL++-M** only (`LICENSE.txt`), with the MIT notices above |
| LATAS: the Android app and engine that load these files, and the scripts that built them (`tools/npu_finetune/`), at <https://github.com/joglezn/LATAS> | **GNU AGPL v3** plus the attribution terms of its NOTICE: full text in `LICENSE-LATAS-AGPL-3.0.txt`, the notice in `NOTICE-LATAS.txt`. A commercial licence (no obligation to release your source) is available from the LATAS author for the software: see `COMMERCIAL.md` in that repository |
| Qualcomm's QNN runtime, needed to run the files | Qualcomm's own licence; not included here, not covered by either licence above |

What that means:

- **The AGPL does not apply to the model files**, and neither does LATAS's commercial licence. The `.bin` files are
  Derivatives of DreamShaper XL v2 Turbo and Stable Diffusion XL, so their use is governed by Open RAIL++-M: commercial
  use is allowed within its use restrictions, there is no obligation to publish source, and the use restrictions must be
  passed on to anyone you give the files to. The two licences are kept apart on purpose: the AGPL does not allow adding
  restrictions to the work it covers, and Open RAIL's use restrictions are exactly that, so they cannot govern the same files.
- **Using the files in your own program:** only the Open RAIL++-M conditions above apply to the files. The AGPL comes in
  only if you also use LATAS's code (the engine, the conversion scripts) in that program.
- **Running LATAS** unmodified, for yourself, needs nothing beyond these licences. If you modify LATAS and distribute it or
  let users reach it over a network (a Telegram bot counts), the AGPL requires you to offer the source of your version and to
  keep the attribution in `NOTICE-LATAS.txt`; to keep your changes closed, contact the author first.
- **The pictures you generate:** the licensors claim no rights in them; you are accountable for what you do with them.

This is not legal advice.
