---
license: openrail++
base_model: Lykon/dreamshaper-xl-v2-turbo
tags:
- stable-diffusion-xl
- qualcomm
- qnn
- snapdragon
- npu
- vae
pipeline_tag: image-to-image
---

# DreamShaper XL VAE encoder for the Snapdragon NPU (QNN context binaries, w8a16), 768 px and 1024 px

The **encoder** half of the VAE of [DreamShaper XL v2 Turbo](https://huggingface.co/Lykon/dreamshaper-xl-v2-turbo) (an SDXL
`AutoencoderKL`), converted to QNN context binaries for the Hexagon NPU of recent Snapdragon chips. It lets the LATAS Android
app start a picture from a photo (image to image) on its **NPU XL** models (768 px and 1024 px builds). The app downloads the
file for its chip and picture size only the first time a photo is sent with an NPU XL model, and loads it into the NPU only
for that picture. The SD 1.x encoder cannot be used for this: SDXL has another VAE, another latent scale and larger latents.
Its decoder counterpart is part of each NPU XL zip (`vae.bin`).

A context binary only loads on the NPU generation it was compiled for, and each graph has a fixed picture size, so there
is **one file per chip and size** (8 files):

| file | picture size | chip | Hexagon | QNN soc id | bytes | SHA-256 |
|---|---|---|---|---|---|---|
| `vae-encoder-768-sm8550.bin` | 768 x 768 | Snapdragon 8 Gen 2 (SM8550) | v73 | 43 | 55,611,392 | `5c5beb8794bf4003c658783094b77a9b4bccb79b7537d77109dc7808442181f1` |
| `vae-encoder-768-sm8650.bin` | 768 x 768 | Snapdragon 8 Gen 3 (SM8650) | v75 | 57 | 55,611,392 | `8a258e0136e94fcb7a5ce57721f5b9b79dbe6bdfdae6caf4af6ac39663c250b3` |
| `vae-encoder-768-sm8750.bin` | 768 x 768 | Snapdragon 8 Elite (SM8750) | v79 | 69 | 57,204,736 | `5160c5d21014ee8ec3e0b904cb8d62803e9d1e559a28caf9aaec5c1a0f346f6b` |
| `vae-encoder-768-sm8850.bin` | 768 x 768 | Snapdragon 8 Elite Gen 5 (SM8850) | v81 | 87 | 56,725,504 | `20b7331138f1bbeaccfd07b19b19080bedc257d4c90dbc7dccda831b16b5d298` |
| `vae-encoder-1024-sm8550.bin` | 1024 x 1024 | Snapdragon 8 Gen 2 (SM8550) | v73 | 43 | 78,340,096 | `aed31609f15162775b083b6b6282ed232fcf3b7437b54592dfd81aa59f038954` |
| `vae-encoder-1024-sm8650.bin` | 1024 x 1024 | Snapdragon 8 Gen 3 (SM8650) | v75 | 57 | 76,943,360 | `9f3758d9d8773b63d837f7d59fb9882852b6586d37102375c16dcb69f1939dc2` |
| `vae-encoder-1024-sm8750.bin` | 1024 x 1024 | Snapdragon 8 Elite (SM8750) | v79 | 69 | 78,557,184 | `15bad9fb4cec262a2e25c5426d967e7705755c40c7eb960cdb8ed939a7152b47` |
| `vae-encoder-1024-sm8850.bin` | 1024 x 1024 | Snapdragon 8 Elite Gen 5 (SM8850) | v81 | 87 | 80,125,952 | `c1316d6b3d33b92ebfb004ef27b3554e09208743771e1c261dfa01b9c68c84c1` |

**None of them has been run on a phone yet** (see "Quality").

## Interface

| | shape | type |
|---|---|---|
| input `image` | `[1, S, S, 3]` NHWC RGB in [0, 1] (the graph maps it to [-1, 1]), S = 768 or 1024 | uint16 fixed point (scale 1/65535) |
| output `latent` | `[1, S/8, S/8, 4]` NHWC: the **mean** of the latent distribution, already multiplied by 0.13025 (the scale the UNet works in) | uint16 fixed point |

One square size per file. The encoder returns the mean (deterministic), not a sample.

## Changes made to the original model (notice required by the licence)

These files are **modified** versions of the DreamShaper XL v2 Turbo VAE encoder:
- exported from the diffusers weights to ONNX (fp32) with an NHWC wrapper (image mapped to [-1, 1], latent mean times the scaling factor);
- **quantized** with Qualcomm's QAIRT 2.51 tools: 8-bit weights (per row), 16-bit activations, min-max calibration on 37 pictures
  at 768 px and 13 at 1024 px (pictures made by the NPU XL builds, centre-cropped and scaled);
- compiled into HTP context binaries for Hexagon v73, v75, v79 and v81.

## Quality

Measured on Qualcomm's x86 HTP simulator (not on a phone) with the Hexagon v73, 768 px binary against the fp32 encoder, on 2
held-out pictures (not in the calibration set): cosine similarity 0.9991 and 0.9991, relative error 4.0 % and 4.2 %, max
absolute error 1.0 and 1.3. That is a larger error than the SD 1.x encoder's (about 1 %); it is small next to the noise image
to image adds before sampling (the app starts at a noise level of several times the latent's size), but it was judged by these
two numbers, not by looking at pictures made from them. **The 1024 px binaries were not run on the simulator** (about an hour
per picture) and the v75, v79 and v81 binaries are compiled from the same quantized models and were not run at all.
The calibration pictures are the model's own illustrations; photographs were not part of the calibration.

The scripts that made them are in the LATAS repository (`tools/npu_finetune/export_vae_encoder.py` with `--size 768` / `--size 1024`,
then `convert_quantize_compile.sh` and `compile_chip.sh`, guide in `docs/npu-sdxl.md`).

## Licence

**CreativeML Open RAIL++-M** (copy in `LICENSE.txt`), the licence of DreamShaper XL v2 Turbo and of Stable Diffusion XL. These files
are Derivatives of the Model under that licence. **Use of these files is subject to the use-based restrictions of the licence
(its Attachment A)**, and anyone you distribute them to must be bound by the same restrictions. Commercial use is allowed
within those terms.

Attribution: DreamShaper XL v2 Turbo by Lykon, based on Stable Diffusion XL by Stability AI. The files were compiled with
Qualcomm's QAIRT SDK; running them needs Qualcomm's QNN runtime, which has its own licence and is not included here.

## Which licence applies to what

| what | licence |
|---|---|
| the `.bin` files in this repository | **CreativeML Open RAIL++-M** only (`LICENSE.txt`) |
| LATAS: the Android app and engine that load these files, and the scripts that built them (`tools/npu_finetune/`), at <https://github.com/joglezn/LATAS> | **GNU AGPL v3** plus the attribution terms of its NOTICE: full text in `LICENSE-LATAS-AGPL-3.0.txt` and `NOTICE-LATAS.txt` |
| Qualcomm's QNN runtime, needed to run the files | Qualcomm's own licence; not included here, not covered by either licence above |

The AGPL does not apply to the model files, and the Open RAIL use restrictions do not apply to LATAS's code: the two licences
are kept apart on purpose (the AGPL does not allow adding restrictions to the work it covers). If you modify LATAS and distribute
it or let users reach it over a network (a Telegram bot counts), the AGPL requires you to offer the source of your version and
to keep the attribution in `NOTICE-LATAS.txt`. The pictures you generate: the licensors claim no rights in them; you are
accountable for what you do with them.

This is not legal advice.
