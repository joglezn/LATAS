---
license: creativeml-openrail-m
base_model: stable-diffusion-v1-5/stable-diffusion-v1-5
tags:
- stable-diffusion
- qualcomm
- qnn
- snapdragon
- npu
- vae
pipeline_tag: image-to-image
---

# Stable Diffusion VAE encoder for the Snapdragon NPU (QNN context binary, w8a16)

The **encoder** half of the Stable Diffusion 1.x VAE (`AutoencoderKL`), converted to a QNN context binary for the
Hexagon NPU of recent Snapdragon chips. It lets the LATAS Android app start a picture from a photo (image-to-image) on
its NPU models: SD 1.5, SD 2.1 and DreamShaper 8. The app downloads it only the first time a photo is sent with an NPU
model and loads it into the NPU only for that picture (it is separate from the other networks, so it costs nothing when no
photo is used).

One encoder serves all three models: SD 2.1's VAE encoder is byte-identical to SD 1.5's, and DreamShaper 8's differs by
0.13 % in the latent (measured: 66 dB PSNR once decoded). Its decoder counterpart is part of each model's own zip (`vae.bin`).

A context binary only loads on the NPU generation it was compiled for, so there is **one file per chip**:

| file | chip | Hexagon | QNN soc id |
|---|---|---|---|
| `vae-encoder-sm8550.bin` | Snapdragon 8 Gen 2 (SM8550) | v73 | 43 |
| `vae-encoder-sm8650.bin` | Snapdragon 8 Gen 3 (SM8650) | v75 | 57 |
| `vae-encoder-sm8750.bin` | Snapdragon 8 Elite (SM8750) | v79 | 69 |
| `vae-encoder-sm8850.bin` | Snapdragon 8 Elite Gen 5 (SM8850) | v81 | 87 |

**None of them has been run on a phone yet** (see "Quality").

## Interface

| | shape | type |
|---|---|---|
| input `image` | `[1, 512, 512, 3]` NHWC RGB in [0, 1] (the graph maps it to [-1, 1]) | uint16 fixed point (scale 1/65535) |
| output `latent` | `[1, 64, 64, 4]` NHWC: the **mean** of the latent distribution, already multiplied by 0.18215 (the scale the UNet works in) | uint16 fixed point |

512 × 512 only. The encoder returns the mean (deterministic), not a sample.

## Changes made to the original model (notice required by the licence)

These files are **modified** versions of the Stable Diffusion 1.5 VAE encoder:
- exported from the diffusers weights to ONNX with an NHWC wrapper (image mapped to [-1, 1], latent mean times the scaling factor);
- **quantized** with Qualcomm's QAIRT 2.51 tools: 8-bit weights (per row), 16-bit activations, min-max calibration on 32
  samples (16 pictures, as is and mirrored: 14 made by DreamShaper 8 and 2 Qualcomm demo pictures);
- compiled into HTP context binaries for Hexagon v73, v75, v79 and v81.

## Quality

Measured on Qualcomm's x86 HTP simulator (not on a phone), on 3 of the 32 calibration samples, with the Hexagon v73 binary
against the fp32 encoder: cosine similarity 1.0000, relative error 0.9 %, 1.1 % and 0.8 % (max absolute error 0.2-0.35 on
latents whose standard deviation is about 5). That error is small next to the noise image-to-image adds before sampling.
The v75, v79 and v81 binaries were compiled from the same quantized model and were not run on the simulator. Samples 0, 9
and 20 were calibration pictures themselves, so this is an optimistic check, not a held-out one.

The scripts that made them are in the LATAS repository (`tools/npu_finetune/export_vae_encoder.py`, then
`convert_quantize_compile.sh`, guide in `docs/npu-finetune.md`).

## Licence

**CreativeML Open RAIL-M** (copy in `LICENSE.txt`), the licence of Stable Diffusion 1.5. These files are Derivatives of the
Model under that licence. **Use of these files is subject to the use-based restrictions of paragraph 5 and Attachment A of
the licence**, and anyone you distribute them to must be bound by the same restrictions. Commercial use is allowed within
those terms.

Attribution: Stable Diffusion by Robin Rombach, Patrick Esser and contributors (CompVis, Stability AI, Runway). The files
were compiled with Qualcomm's QAIRT SDK; running them needs Qualcomm's QNN runtime, which has its own licence and is not
included here.

## Which licence applies to what

| what | licence |
|---|---|
| the `.bin` files in this repository | **CreativeML Open RAIL-M** only (`LICENSE.txt`) |
| LATAS: the Android app and engine that load these files, and the scripts that built them (`tools/npu_finetune/`), at <https://github.com/joglezn/LATAS> | **GNU AGPL v3** plus the attribution terms of its NOTICE: full text in `LICENSE-LATAS-AGPL-3.0.txt`, the notice in `NOTICE-LATAS.txt`. A commercial licence (no obligation to release your source) is available from the LATAS author for the software: see `COMMERCIAL.md` in that repository |
| Qualcomm's QNN runtime, needed to run the files | Qualcomm's own licence; not included here, not covered by either licence above |

What that means:

- **The AGPL does not apply to the model files**, and neither does LATAS's commercial licence. The `.bin` files are
  Derivatives of Stable Diffusion 1.5, so their use is governed by CreativeML Open RAIL-M: commercial use is allowed within its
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
