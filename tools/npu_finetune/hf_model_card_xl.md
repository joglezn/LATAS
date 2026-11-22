---
license: openrail++
base_model: Lykon/dreamshaper-xl-v2-turbo
tags:
- stable-diffusion-xl
- qualcomm
- qnn
- snapdragon
- npu
pipeline_tag: text-to-image
---

# DreamShaper XL v2 Turbo for the Snapdragon NPU (QNN context binaries, w8a16, 768 px)

[DreamShaper XL v2 Turbo](https://huggingface.co/Lykon/dreamshaper-xl-v2-turbo) by Lykon, a fine-tune of
[Stable Diffusion XL base 1.0](https://huggingface.co/stabilityai/stable-diffusion-xl-base-1.0), converted to QNN
context binaries for the Hexagon NPU of recent Snapdragon chips. Made for the "NPU XL" image option of the LATAS
Android app, which loads the six binaries with its own engine (`npu_engine.cpp`, `sd_version = 3`); any program that
runs QNN context binaries and follows the contract below can run them the same way.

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
- Recommended (the model's own): 4 steps, CFG 2 (the UNet runs twice per step, prompt and negative prompt),
  DPM++ 2M SDE with Karras sigmas over the SD sigma table (scaled-linear betas 0.00085 to 0.012). 768 x 768 only.

## Changes made to the original model (notice required by the licence)

These files are **modified** versions of DreamShaper XL v2 Turbo (UNet, both text encoders and the VAE decoder):

- exported from the diffusers weights to ONNX, the UNet in three parts (NHWC at the cuts; the time embedding and the
  text-time embedding are inside part 1; the VAE wrapper divides by the latent scaling factor and maps the output to
  [0, 1]); the OpenCLIP bigG graph is written out by hand with plain operations over the model's own layers and a
  constant causal mask (-100) instead of the library module (checked against it to 3e-5);
- **quantized** with Qualcomm's QAIRT 2.51 tools: 8-bit weights (per output channel, also for the linear layers),
  16-bit activations, min-max calibration on DreamShaper XL's own outputs (4 steps, CFG 2); in the UNet the weights of
  most layers were rounded with GPTQ and the 30 most sensitive convolutions kept at 16 bits; in the VAE the 12 most
  sensitive convolutions are 16-bit; in the text encoders the embedding tables are 16-bit;
- compiled into HTP context binaries (see the table above).

The outputs therefore differ from the original fp32 model. On Qualcomm's x86 HTP simulator (Snapdragon 8 Gen 2
build), on inputs not used for calibration: the three UNet graphs chained differ from fp32 by a relative error of
0.11 / 0.29 / 0.70 / 1.07 % at timesteps 999 / 687 / 146 / 0; CLIP-L's mean cosine similarity is 0.996 (relative
error 1.4 %), bigG's 0.9997 (2.1 %); the VAE decoder's picture is 42.6 dB PSNR from the fp32 decoder (one image).
End to end (one prompt, one seed, same noise): the NPU picture is **the same image** as the fp32 one (same
composition, face, clothing, light) with small differences (eye colour, fine texture), PSNR 21 dB: expect "the same
picture with small differences", not pixel equality. One prompt and one seed do not make a benchmark.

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
- `text_encoder.bin` derives from OpenAI's CLIP ViT-L/14, MIT licence, copyright notice in `LICENSE-CLIP.txt`.
- `text_encoder_2.bin` derives from OpenCLIP ViT-bigG/14 (LAION-2B), MIT licence, copyright notice in
  `LICENSE-OPENCLIP.txt`.

This is not an official release of any of the above, and nothing here implies endorsement by their authors.

The files were compiled with Qualcomm's QAIRT SDK; no Qualcomm file is included, and running them needs Qualcomm's
QNN runtime, which has its own licence and is not included here.
