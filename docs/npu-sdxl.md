# SDXL (DreamShaper XL v2 Turbo) on the Snapdragon NPU — hand-over

Goal: an "NPU XL" image option that runs **DreamShaper XL v2 Turbo** (`Lykon/dreamshaper-xl-v2-turbo`,
openrail++) on the NPU, first for the **Snapdragon 8 Gen 2 (v73, Galaxy Z Fold 5, 12 GB RAM)**, then the
other chips. Why: "NPU DS" (DreamShaper 8, SD 1.5) on the phone is only a bit better than SD 2.1; on the PC
the fp32 DreamShaper 8 gives the same pictures, so the limit is SD 1.5 at 512 px, not the conversion. SDXL is
the next class up. Read `docs/npu-finetune.md` first: same tools, same lessons.

## Done (2026-11-20)

- `tools/npu_finetune/sdxl_parts.py`: the SDXL UNet (2.57 B parameters) split into **three graphs** at block
  boundaries, so that each is the size of an SD 1.5 UNet (the quantizer needs ~14 GB of RAM for that, and one
  2.6 GB context binary is risky on v73):

  | part | contents | params |
  |---|---|---|
  | 1 | time + text-time embeddings, `conv_in`, `down_blocks` 0-2 | 829 M |
  | 2 | `mid_block`, `up_blocks.0` resnet+attention 0 | ~815 M |
  | 3 | rest of `up_blocks.0`, `up_blocks` 1-2, `conv_out` | ~925 M |

  Tensors crossing a cut have fixed names (`emb`, `h1`, `r0`…`r8`, `h2`), all 4-D ones NHWC. Running the file
  checks, on a small random SDXL-shaped UNet, that the chained parts equal the diffusers forward: **error 0.0**.
- `tools/npu_finetune/export_sdxl_parts.py`: ONNX export of the parts (`--tiny` for the small model, `--fp16`,
  `--res`, `--parts`).
- Tool chain checked on the tiny model: export → `qairt-converter` → `qairt-quantizer` (w8a16, per-row,
  min-max) → `qnn-context-binary-generator` v73 for all three parts. **Names and NHWC shapes of every input and
  output survive** (dumped with `qnn-context-binary-utility`), and the three compiled parts **chained on the HTP
  simulator** (each part's dequantized outputs fed to the next by name, as the engine will do) match fp32:
  cosine 0.99994.

## Not done — next steps

The build machine of the first session ran out of disk (the swap file counts against the allowance). Start on a
fresh machine: ≥ 40 GB free disk, 15 GB RAM + a 12-16 GB swap file (`fallocate -l 16G /swapfile && chmod 600
/swapfile && mkswap /swapfile && swapon /swapfile`).

1. Tools: `bash tools/npu_finetune/setup_env.sh ~/qairt ~/qenv` and the PyTorch venv (`docs/npu-finetune.md`
   Step 0; `HF_HUB_DISABLE_XET=1` if Hugging Face downloads fail).
2. **Resolution: 768 px first** (latent 96×96; the app's CPU "DS" draws DreamShaper XL Turbo at 768).
   `python tools/npu_finetune/export_sdxl_parts.py --res 768 --fp16 --out work/sdxl/onnx` (fp16 ONNX: ~5 GB).
3. **Calibration** (to write, `make_calibration.py` is the model): DreamShaper XL Turbo's own pipeline in fp32 on
   the CPU, 768 px, **4 steps, CFG 2, DPM++ 2M SDE Karras** (what the app uses on the CPU, see
   `ImageVariant.DSXL`), the app's negative prompt. To fit in RAM, compute the prompt embeddings first
   (`pipe.encode_prompt`), free the two text encoders, then run the UNet with `prompt_embeds` /
   `pooled_prompt_embeds`. Record every UNet call's inputs, run `sdxl_parts.run_parts` on them to get each
   part's inputs (`r0`…`r8`, `h1`, `h2`) and the fp32 `noise_pred`, and write one input list per part (raw
   float32, NHWC). Part 3's inputs are ~58 MB per sample at 768 px: 32-48 samples.
4. Per part: `NAME=partN QUANT_EXTRA=--use_per_row_quantization bash convert_quantize_compile.sh …` (min-max is
   the default). **Watch:** whether `qnn-context-binary-generator` accepts ~0.9 GB graphs for v73, and the
   quantizer's peak RAM.
5. Quality on the simulator: chain the three compiled parts as in the tiny check (the code is in the session
   notes: write each part's input list from the previous part's `qnn-net-run` outputs) and compare
   `noise_pred` with fp32 on held-out samples. Expect ~10 min or more per UNet call on the simulator. If the
   error is high: `weight_sensitivity.py` / `gptq_unet.py` are written for SD 1.5 but work on any
   `UNet2DConditionModel` with small changes (per-row linear layers were the big win there).
6. Text encoders (CLIP-L 123 M + OpenCLIP bigG 695 M; outputs: penultimate hidden states concatenated to
   `[1,77,2048]` and the pooled `[1,1280]` of bigG) and the VAE decoder at 768 px: same approach as
   `export_text_encoder.py` / `export_vae_onnx.py` (SDXL's VAE overflows in fp16; keep it fp32 in the export,
   activations are 16-bit anyway).
7. Engine (`npu_engine.cpp`): a new path for SDXL. Three UNet graphs run in sequence per call, tensors passed by
   name (dequantize → requantize with the next graph's encoding); two text encoders; `time_ids` =
   `[768, 768, 0, 0, 768, 768]`; the SDE sampler of the CPU path. Memory: ~2.6 GB of UNet + ~0.8 GB of text
   encoders + VAE on a 12 GB phone, with the text model unloaded.
8. Package per chip like DreamShaper 8 (`docs/npu-finetune.md`, "Packaging"), host next to it
   (https://huggingface.co/jaygensi), add `ImageVariant.NPUXL`.

Rough expectation (not measured): the SDXL UNet at 768 px is ~4-5× the work of SD 1.5 at 512, so ~0.5 s per
call on the 8 Gen 2 NPU, 4 steps × 2 calls ≈ 4 s per picture, if it fits.

## Result of the first 768 px UNet run (2026-11-20, v73, simulator only)

Machine: 4 cores, 15 GB RAM + 16 GB swap file, 56 GB disk (ended at 6 GB free: delete each part's `.dlc` / `_q.dlc`
and ONNX data as you go). Commands: `export_sdxl_parts.py --res 768 --fp16`, `make_calibration_sdxl.py` (5 prompts
of `prompts.txt` x 4 steps x 2 = **40 samples**; held-out: 2 prompts of `heldout_prompts.txt`, seed 5000, 16 calls),
then per part `NAME=partN QUANT_EXTRA=--use_per_row_quantization convert_quantize_compile.sh` (min-max, no GPTQ, no
16-bit layers), then `compare_sdxl_chain.py work/sdxl/out work/sdxl/heldout --samples 0,3,4,7`.

| part | `.bin` | quantizer | simulator, 4 samples |
|---|---|---|---|
| 1 | 848 728 064 | ~17 min | 61 min |
| 2 | 827 310 080 | ~10 min | 41 min |
| 3 | 945 246 208 | ~22 min | 77 min |

All three compile for v73 and **fit** (2.62 GB together); the quantizer peaked near 13 GB RAM, swap unused.

Chained parts vs the fp32 UNet on held-out calls (4 samples, 2 prompts; cosine / relative error / max abs):

| timestep | 999 | 687 | 146 | 0 |
|---|---|---|---|---|
| cosine | 0.99999 | 0.99998 | 0.99988 | 0.99919 |
| rel. error | 0.45 % | 0.67 % | 1.57 % | **4.04 %** |

For scale (SD 1.5, `docs/npu-finetune.md`): Qualcomm's base binary 2.8 % at t=299, 5.5 % at t=37; our DreamShaper 8
v1 (same recipe as here) 3.5 % at t=37, 6.2 % at t=3; v2 (GPTQ + 16-bit layers) 1.4 % / 2.7 %. So this is v1-level:
as good as what "NPU 1.5" already delivers, not yet v2-level. The weak spot is the last step (t=0, 4 %), which
matters most with only 4 steps. **Not shown:** pictures, speed or memory on the phone, other timesteps/prompts
(4 samples only). Next: `weight_sensitivity.py` / `gptq_unet.py` on the parts (per-row + GPTQ + 12-30 layers at
16 bits gave 2.3-2.5x less error for SD 1.5), then the text encoders, VAE and engine (steps 6-8 above).

## v2: GPTQ + 16-bit convolutions (2026-11-20/21, v73, simulator only)

Same 4 held-out calls, same chain check, relative error against the fp32 UNet:

| timestep | 999 | 687 | 146 | 0 |
|---|---|---|---|---|
| v1 (per-row, round-to-nearest) | 0.45 % | 0.67 % | 1.57 % | 4.04 % |
| **v2** (per-row + GPTQ + 16 convs at 16 bits) | **0.11 %** | **0.30 %** | **0.73 %** | **1.11 %** |

Cosine 0.99994 at worst (v1: 0.99919); mean relative error 0.56 % (v1: 1.68 %). 2.2x to 4.1x less error, the
largest gain at the last step, which matters most with 4 steps. Better than the SD 1.5 v2 builds (0.88 / 1.42 /
2.66 %). `.bin` sizes: 852 426 752 + 827 305 984 + 956 825 600 = 2.64 GB (v1: 2.62 GB). 4 samples, 2 prompts,
simulator only: no pictures, no speed or memory on the phone.

Recipe (scripts in `tools/npu_finetune/`):
1. `weight_sensitivity_sdxl.py --calib work/sdxl/calib --samples 6,13 --layers-out work/sdxl/sensitive_layers.json`
   (convolutions only, 51 of them, 15 min; the up_blocks.2 convs, down_blocks.0 convs, conv_in/out lead the ranking,
   as in SD 1.5; all 51 at 8 bits alone give 4.6 % / 1.2 % at t = 0 / 146, about the whole simulator error).
2. `gptq_sdxl.py --calib work/sdxl/calib --samples even --out work/sdxl/gptq --keep16 work/sdxl/sensitive_layers.json
   --top 16 --onnx-dir work/sdxl/onnx --overrides-prefix work/sdxl/keep16` (20 samples, 16 passes, 71 min; 604 of
   778 layers baked, 16 convs / 15.5 M parameters kept at 16 bits: 5 in part 1, 0 in part 2, 11 in part 3). Left to
   the quantizer's rounding (174): time embeddings and the cross-attention `to_k` / `to_v` (only 77 text tokens per
   call) and the 3x3 convolutions at the lowest resolutions (too few positions for 20 samples): more calibration
   samples would let GPTQ cover them too.
3. `export_sdxl_parts.py --res 768 --fp16 --baked work/sdxl/gptq --out work/sdxl/onnx_v2`, then per part
   `convert_quantize_compile.sh` with `QUANT_EXTRA=--use_per_row_quantization` and, for parts 1 and 3,
   `CONV_EXTRA="--quantization_overrides work/sdxl/keep16_partN.json"` (the converter accepted them on the real model).
4. `compare_sdxl_chain.py work/sdxl/out_v2 work/sdxl/heldout --samples 0,3,4,7 --work work/sdxl/heldout/chain_out_v2`
   (55 + 35 + 69 min on the simulator).

Memory notes: the container's cgroup limit is ~14 GB and the swap file does not count toward it, but the
**quantizer of part 3 needs the swap**: it was OOM-killed three times (with and without overrides, with 28 or 1
samples) after a machine restart had switched the swap file off, and passed once `swapon /swapfile` was run again.
Check `swapon --show` after any restart. GPTQ on the fp32 UNet (10 GB) was also killed at 13.9 GB; `gptq_sdxl.py`
keeps the conv / linear weights in fp16 (the checkpoint's own precision) and upcasts per layer, and writes one shard per pass.

## v3: 30 convolutions at 16 bits + GPTQ on the layers that lacked data (2026-11-21, simulator only)

Both levers at once: 40 more calibration samples (`make_calibration_sdxl.py --out work/sdxl/calib2
--prompts-file prompts_app.txt --max-prompts 5 --seed 2000`), GPTQ again with all 80 samples but only on the 174
layers v2 had skipped (`gptq_sdxl.py --calib work/sdxl/calib,work/sdxl/calib2 --samples all --max-samples 40 --out
work/sdxl/gptq2 --skip-from work/sdxl/gptq --keep16 work/sdxl/sensitive_layers.json --top 30 ...`, 8 passes, 112 min:
153 baked, only the 21 time-embedding linears stay round-to-nearest), and the top 30 instead of 16 convolutions at 16
bits (76 M parameters: 9 in part 1, 0 in part 2, 21 in part 3; `export_sdxl_parts.py --baked gptq,gptq2 --keep16
... --top 30` leaves their original weights instead of an 8-bit grid value). The quantizer's calibration stayed at
the original 40 samples. `.bin`: 859 086 848 + 827 310 080 + 1 011 208 192 = 2.70 GB (v2: 2.64 GB).

Relative error against the fp32 UNet, same 4 held-out calls:

| timestep | 999 | 687 | 146 | 0 |
|---|---|---|---|---|
| v1 | 0.45 % | 0.67 % | 1.57 % | 4.04 % |
| v2 | 0.11 % | 0.30 % | 0.73 % | 1.11 % |
| **v3** | 0.11 % | 0.29 % | 0.70 % | **1.07 %** |

Mean relative error 0.54 % (v2 0.56 %). A gain of about 3-4 %, as the weight-only estimate predicted (the 174 layers
caused ~6 % of v2's error energy, at 8 bits alone: 0.03 / 0.07 / 0.08 / 0.28 %). **Diminishing returns: v3 costs
+54 MB and ~2.5 h more than v2 for ~0.05 points at the last step.** The remaining ~1 % at t = 0 does not come from
8-bit weights; the next suspects are the 16-bit activations (all intermediate tensors), fp16 storage of the baked
weights, and the activation ranges from 40 calibration samples. Either build is a reasonable base for the engine;
the next step with the most to learn is a real picture, not more quantization work.

Practical notes: the container restarted twice during this work and switched the swap file off each time
(`swapon /swapfile` before any quantizer run); disk was the other constraint (the pipeline ran one part at a time:
export, convert/quantize/compile, delete the DLCs and ONNX data, next part). `work/sdxl/calib2/*.raw` was deleted to
make room: regenerate with the command above (same seed) if GPTQ has to be repeated.

## Text encoders and VAE decoder (2026-11-21, v73, simulator only)

Contracts for the engine (all inputs/outputs 16-bit quantized by the quantizer, as for the UNet):

| binary | input | output(s) | size |
|---|---|---|---|
| `text_encoder.bin` (CLIP-L) | `tokens` int32 `[1,77]` | `text_embedding` `[1,77,768]` = hidden_states[-2] | 155 914 240 |
| `text_encoder_2.bin` (bigG) | `tokens` int32 `[1,77]` | `text_embedding` `[1,77,1280]` = hidden_states[-2]; `pooled_all` `[1,77,1280]` = text_projection(final layer norm) at every position | 766 750 720 |
| `vae.bin` | `latent` `[1,96,96,4]` NHWC (the graph divides by 0.13025) | `image` `[1,768,768,3]` RGB in [0,1] | 91 021 312 |

Engine side: UNet `text_emb` = concat(`text_embedding` of both) -> `[1,77,2048]`; `text_embeds` = `pooled_all[:, eos]` of
the second encoder, `eos` = index of the first 49407 token (what CLIPTextModelWithProjection does with argmax).
**Tokenization must match exactly** (the UNet attends to all 77 positions): both: BOS 49406, text, EOS 49407,
padded to 77; `text_encoder` pads with 49407, **`text_encoder_2` pads with 0** ("!"). Token ids are written as
float32 in the calibration files (the quantizer reads `.raw` inputs as float32).

Quality on the simulator, against fp32, on the 6 held-out prompts (`heldout_prompts.txt`, not used for calibration):

| | cosine (mean / worst token) | relative error | notes |
|---|---|---|---|
| CLIP-L | 0.9958 / 0.9872 | 1.4 % | SD 1.5's CLIP: 0.991, 9-17 % |
| bigG | 0.9997 / 0.9987 | 2.1 % | pooled at EOS: cosine 0.9999, 1.5 % |
| VAE, 3 held-out images | PSNR 39.4 / 40.0 / 39.6 dB | mean error 1.8-1.9 / 255, max 54-106 | SD 1.5 VAE (ours): 53-56 dB; Qualcomm's: 28-31 dB |

The text-encoder errors are in the range of the UNet's (~1 %), so conditioning is not the weak link. The VAE is the
weakest piece: 39.7 dB is far below our SD 1.5 VAE (55 dB) but visibly lossless at normal size (2 % of pixels off
by more than 8/255, 0.04 % by more than 32/255, on fine texture: rocks, grass, roofs). Candidates if it shows in real
pictures: 16-bit weights for the most sensitive convolutions (the UNet recipe) or more calibration latents (28 here:
the four denoised estimates of each of the 5 + 2 recorded prompts; see `export_sdxl_vae.py`). Simulator time: ~50 min
per 768 px VAE image (3 h for 3), 1 min per text-encoder prompt for CLIP-L, 1 min for bigG.

Recipe: `export_sdxl_text_encoders.py --out work/sdxl/te --calib-prompts-file prompts.txt,prompts_app.txt
--eval-prompts-file heldout_prompts.txt`, then for each encoder `NAME=text_encoder[_2]
CONV_EXTRA="--quantization_overrides work/sdxl/te/<name>.overrides.json" QUANT_EXTRA=--use_per_row_quantization
convert_quantize_compile.sh work/sdxl/te/<name>.onnx work/sdxl/te/calib{1,2}/input_list.txt work/sdxl/te_out`;
`export_sdxl_vae.py --out work/sdxl/vae/vae.onnx --calib work/sdxl/vae/calib --from work/sdxl/calib --eval
work/sdxl/vae/eval --eval-from work/sdxl/heldout`, then `NAME=vae QUANT_EXTRA=--use_per_row_quantization
convert_quantize_compile.sh ... work/sdxl/vae_out`; checks: `compare_sdxl_te.py`, `compare_sdxl_vae.py`.

Pitfalls found (all in the scripts now): (1) bigG in fp32 is 2.8 GB, over the 2 GB protobuf limit: the legacy exporter
then spills a file per tensor into the output folder (and fills the disk); it is exported with fp16 weights, the
checkpoint's own precision. (2) transformers 5 changed the CLIP module layout (`CLIPTextModel` is flat). (3) The HF
module exported through the dynamo exporter (fp16) failed the quantizer's validation of the embedding `Add` whichever
way it was tuned (a constant position table as an operand of the Add gets 8 bits next to a 16-bit tensor; constant 0
cannot be quantized; integer ops fail the CPU validation); **bigG is therefore written out by hand** (`Enc2` in
`export_sdxl_text_encoders.py`: plain ops over the model's layers, token and position embeddings as Gathers of named
tables at 16 bits through the override, constant -100 causal mask, attention scale folded into q_proj; checked
against the HF module to 3e-5), which mirrors CLIP-L's graph that passes. (4) The first simulator run of the 768 px VAE
took 8651 s for 3 images: budget for it.

The whole bundle for the NPU (v3 UNet 2.70 GB + 156 + 767 + 91 MB) is 3.71 GB on disk; its memory use on a 12 GB phone
is untested. **Nothing has run on a phone, and no SDXL picture has been generated through the compiled chain yet.**
Not done: the engine path in `npu_engine.cpp` (three UNet graphs by name, two text encoders, the SDE sampler,
`time_ids` = [768, 768, 0, 0, 768, 768]), packaging per chip, hosting, `ImageVariant.NPUXL`.

## Engine path (2026-11-21): `sd_version = 3` in `npu_engine.cpp`

`latas_npu::generate()` dispatches `sd_version == 3` to `generate_xl()` (the JNI signature is unchanged). Folder with six
binaries, named `text_encoder.bin`, `text_encoder_2.bin`, `unet_1.bin`, `unet_2.bin`, `unet_3.bin` (= `part1..3.bin`
of the build), `vae.bin`. Flow: both text encoders (prompt, and the negative prompt when guidance > 1), freed;
the three UNet parts loaded together (~2.7 GB), 4 steps of DPM++ 2M SDE Karras (`npu_sampler.h`) with CFG,
tensors passed between the parts by name and requantized to each part's encoding (all 13 cross-part tensors have
different encodings, so each costs a float round trip on the CPU), freed; the VAE loaded last. 768 x 768 output;
`--x4` makes a 1536 px picture through the Real-ESRGAN tiler (x4 then one halving). Kotlin: `ImageVariant.NPUXL`
("NPU XL", `sdVersion = 3`, 4 steps, CFG 2, six `modelFiles`), a chip in the image-model selector, steps 2-12 with
`/img --steps`, prompt style as DreamShaper. The download URL points to
`https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu/resolve/main/dreamshaper-xl-npu-{soc}.zip`
(hosted since 2026-11-22, see "Hosting" below). To test without the download, copy the six files into
`Android/data/com.localai.latas/files/models/image-dreamshaper-xl-npu-v4/`.

What was checked on the build machine (no phone, no Android build, no Kotlin compiler):
- `npu_engine.cpp` compiles on the host against the real QNN headers (`g++ -std=c++17 -fsyntax-only -Wall
  -DLATAS_HAS_QNN -I<stub android/log.h> -I<qairt>/include/QNN -I app/src/main/cpp/sd.cpp-src/src npu_engine.cpp`;
  the headers can be fetched with `fetch_qairt_tools.py` and the pattern `/include/QNN/`).
- `engine_tests/test_sampler.cpp` + `gen_sampler_vectors.py`: the C++ sampler gives the Python reference's result
  (`sdxl_reference_pipeline.py`) to 2e-5 for 1, 2, 4 and 8 steps with identical noise; the schedule matches the
  timesteps diffusers recorded (999, 687.15, 145.94, 0).
- `engine_tests/check_contract.py` on the dumps of `qnn-context-binary-utility`: the six binaries have the names,
  shapes and 16-bit quantized types `generate_xl()` requires, and every input of part 2 and 3 is produced by an
  earlier part under the same name.
Not checked: the Kotlin changes (not compiled), running the engine against the real QNN runtime, speed and memory
on the phone (the three UNet parts plus nothing else: the text encoders are freed before they load, the VAE after
they are freed; the HTP's limit on mapped context size on v73 is the open question), the zip packaging.

## VAE variants (2026-11-21/22, simulator, held-out image 0 at 768 px, PSNR against the fp32 decode)

| variant | `vae.bin` | PSNR | mean error | max error |
|---|---|---|---|---|
| baseline: per-row 8-bit weights, min-max activations | 91.0 MB | 39.4 dB | 1.94 / 255 | 54 |
| **A: top 12 convolutions at 16-bit weights** (`weight_sensitivity_vae.py`) | 109.1 MB | **42.6 dB** | 1.47 | 22 |
| B: percentile 99.999 activation calibration | 91.7 MB | 40.4 dB | 1.81 | 44 |
| C: all 36 convolutions at 16-bit weights | 139.2 MB | 42.5 dB | 1.50 | 18 |

Weight-only quantization of every convolution to 8 bits (activations fp32) costs 0.74 % relative image error, about 50 dB:
the baseline's 39.4 dB means most of its error is not the weights. 16-bit weights on the 12 most sensitive layers
recover +3.2 dB; the other 24 add nothing (C); clipping activation outliers adds +1.0 dB alone. **A is the VAE to ship**
(+18 MB). What is left (~43 dB) is probably the 16-bit activations of this decoder (SDXL's VAE is known for huge
activation outliers) and its 8-bit attention matmuls; A + percentile calibration was not tried (one more build and an
hour of simulator per image). The 28 further convolutions in `weight_sensitivity_vae.py`'s ranking belong to the
encoder, which the exported graph does not contain. Memory note: two 768 px VAE quantizers in parallel exceed the
14 GB limit (one was OOM-killed at 6.9 GB RSS plus the other's): run them one at a time.

Builds: `NAME=vae QUANT_EXTRA=--use_per_row_quantization CONV_EXTRA="--quantization_overrides
work/sdxl/vae/vae.overrides.json" convert_quantize_compile.sh work/sdxl/vae/vae.onnx work/sdxl/vae/calib/input_list.txt
work/sdxl/vae_out_16w` (B: `ACT_CALIB=percentile ACT_CALIB_EXTRA="--percentile_calibration_value 99.999"`).

## First picture (fp32 path, 2026-11-21)

`sdxl_reference_pipeline.py --mode fp32 --prompt "portrait of an old fisherman with a weathered face, detailed skin,
dramatic lighting, photo" --seed 7` (my sampler, text assembly, UNet through the three parts, VAE; 4 steps, CFG 2,
the app's negative prompt): a coherent, detailed SDXL portrait (`work/pic/fp32/image.png`); the same algorithm is what
`generate_xl()` implements. The NPU twin (`--mode sim`, same prompt and seed, compiled binaries) takes ~5 hours of
simulator for the four steps.

## The first NPU picture (2026-11-22): compiled binaries on the simulator vs fp32

Same prompt ("portrait of an old fisherman with a weathered face, detailed skin, dramatic lighting, photo"), seed 7, 4 steps,
CFG 2, the app's negative prompt, same noise: `sdxl_reference_pipeline.py --mode fp32` and `--mode sim` (text encoders,
UNet v3 parts chained by name, VAE variant A, all as compiled for v73). Side by side: `docs/npu-sdxl-fp32-vs-npu.jpg`
(left fp32, right NPU).

**It is the same picture**: same composition, face, cap, beard, light and background, from the compiled binaries. Visible
differences: the eyes (blue-grey in fp32, brown on the NPU) and the fine texture of skin and wrinkles. PSNR 21.0 dB,
mean error 13/255, relative L2 0.16. The final latents differ by 34 % (cosine 0.943).

Why 21 dB, and why it is not a defect (measured, not assumed):
- Per step, on the NPU's own inputs, the UNet's guided eps error against fp32 is 0.15 / 0.52 / 0.90 / 1.21 % at t = 999 /
  687 / 146 / 0; at step 0 the text encoders add 0.09 % and the sum is 0.26 % (guidance term (e_c - e_u) is only 3.4 %
  of e_c). Nothing anomalous at any step.
- Injecting *random* noise of those sizes into the fp32 run changes the final latent by 6.8 %: the sampler removes white
  error. The NPU's quantization error is not white (smooth, systematic), so it survives denoising and is multiplied by
  sigma (14.6 at the first step): hence 34 %. A 4-step distilled model has no later steps to correct it.
- So expect "the same image with small differences", not pixel equality; seeds will not reproduce CPU pictures exactly.

Limits: one prompt, one seed, simulator only. Not measured: speed and memory on the phone, whether the three UNet parts
plus nothing else fit the HTP's mapped-memory limit on v73, how often the eyes-type difference appears.

Binaries for the Snapdragon 8 Gen 2 (v73), engine names in parentheses (rename when packaging; `.bin` files only):

| file | bytes | SHA-256 |
|---|---|---|
| `text_encoder.bin` | 155 914 240 | `681a74c4fada08a2b99c3bcc128ae8a4c9c633da0dd8a587405caac54bdd9021` |
| `text_encoder_2.bin` | 766 750 720 | `d754d46b86acaf481dd850a2a1d2c6c96a21a36c3a68b416c4fd3e866cabb5fc` |
| `part1.bin` (`unet_1.bin`) | 859 086 848 | `9c74557ea61c1038e37a5945f57008ab61948482679ec267276742fe89c74aaf` |
| `part2.bin` (`unet_2.bin`) | 827 310 080 | `a1fa86dd3f437527e751e759544373eaefa827ac52d2f716f6e2bdc97ea6ee9f` |
| `part3.bin` (`unet_3.bin`) | 1 011 208 192 | `80d925920d28ed0fff1db462c652aab4bada7e1e4b70fb01ebb2ff7222450be1` |
| `vae.bin` (variant A) | 109 084 672 | `bf5c010f3c184ea19fb821250165a1ef01f25a3f96d1c20fc7d0340af528eeec` |

Not done: running on a phone (see "Hosting" for what each chip's zip was checked with).


## Licences (2026-11-22, not legal advice)

The binaries are Derivatives of DreamShaper XL v2 Turbo, itself a fine-tune of Stable Diffusion XL base 1.0; both are
**CreativeML Open RAIL++-M** (the card of `Lykon/dreamshaper-xl-v2-turbo` declares `openrail++`; the licence text,
dated July 26, 2023, is the `LICENSE.md` of `stabilityai/stable-diffusion-xl-base-1.0`, kept in
`tools/npu_finetune/licences/LICENSE-OpenRAIL++-M.txt`). Its distribution conditions (Section III) and what we do:

| condition | where it is met |
|---|---|
| the use-based restrictions (paragraph 5, Attachment A) must be an enforceable provision of any licence or agreement governing the use or distribution, and users must be told | model card ("Licence"), `LICENSE.txt` in every zip, the notice the app shows before the download |
| every recipient gets a copy of the licence | `LICENSE.txt` in every zip and in the repository root |
| modified files carry prominent notices that they were changed | model card, "Changes made to the original model" (also in every zip) |
| copyright, patent, trademark and attribution notices are kept | card ("Attribution and third-party notices"), `LICENSE-CLIP.txt`, `LICENSE-OPENCLIP.txt` |
| no endorsement, no use of the licensors' marks | card: "not an official release ... no endorsement" |

Text encoders: CLIP ViT-L/14 is OpenAI's (MIT, "Copyright (c) 2021 OpenAI"); OpenCLIP ViT-bigG/14 weights are LAION's,
the code and licence OpenCLIP's (MIT, copyright of the OpenCLIP authors; the weights' card says MIT). Both notices are in the
zips. The VAE is SDXL's (OpenRAIL++-M). The Real-ESRGAN upscaler the app bundles is separate and unchanged.
Qualcomm: no Qualcomm file is in the zips; the compiled context binaries are outputs of the QAIRT tools run on our own
inputs (the same reading as for DreamShaper 8, `docs/npu-finetune.md`, "Qualcomm's SDK licence and our binaries"), and
running them needs Qualcomm's QNN runtime under its own licence. The grey area noted there (a context binary may embed
compiled runtime code) applies here too. Not checked: DreamShaper's Civitai page (not reachable from the build machine; the
weights came from Hugging Face, whose card declares `openrail++` without extra terms).


## Hosting (2026-11-22)

**https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu** (public; next to `jaygensi/dreamshaper-8-npu`, which is
unchanged). One zip per chip, each with the six `.bin` files (engine names), `LICENSE.txt` (CreativeML Open RAIL++-M),
`LICENSE-CLIP.txt`, `LICENSE-OPENCLIP.txt` and a card; the repository root also has the licence files and the card with
the chip table. Download URL: `https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu/resolve/main/dreamshaper-xl-npu-<soc>.zip`
(`NpuSupport.CHIPSETS` / `SOC_FAMILY` give the chip -> `sm8550` / `sm8650` / `sm8750` / `sm8850` map).

| zip | chip | Hexagon | soc id | bytes | SHA-256 |
|---|---|---|---|---|---|
| `dreamshaper-xl-npu-sm8550.zip` | 8 Gen 2 | v73 | 43 | 3 729 456 214 | `c2d943b08af9837877d103f33d6e0f70427cc9d85bb6d680da70a4d484e76bc4` |
| `dreamshaper-xl-npu-sm8650.zip` | 8 Gen 3 | v75 | 57 | 3 729 353 771 | `e1c66aea1f7f14f5f6adf5195766dd32d4c8ddedacfcccc43ddc3eb23d2cccf6` |
| `dreamshaper-xl-npu-sm8750.zip` | 8 Elite | v79 | 69 | 3 719 146 539 | `61a76da3e27c027ee4f576b11d5dd2efe0d63ad4c2c1e1b8a8dfe5bf7ddd612c` |
| `dreamshaper-xl-npu-sm8850.zip` | 8 Elite Gen 5 | v81 | 87 | 3 727 395 883 | `761289106c0c12908b7d4d1fb47308725a4add42203cd9e03e8891726b0f2fed` |

Checks done: the SHA-256 and size Hugging Face reports for each zip equal the local file's; the SM8550 zip was also
downloaded in full from the public URL (the exact pattern the app uses; 3 min 17 s) and its hash and archive test pass
(the SM8850 URL could not be fetched from the build machine's proxy, its API size and hash were checked). Per chip, on the
x86 HTP simulator: **v73** the UNet chained, both text encoders, the VAE and one complete picture (this document);
**v75, v79, v81** both text encoders give the same results as v73 (CLIP-L cosine 0.9958 / bigG 0.9997), UNet and VAE not
simulated. All six quantized models were rebuilt before compiling the other chips (the DLCs had been deleted to save disk)
and recompiling for v73 gave binaries **byte-identical** to the checked ones (SHA-256 equal), so the pipeline is
deterministic: the other chips are the same quantized models, compiled for their Hexagon. File sizes differ by up to 9 %
between chips (the VAE most: 109 / 109 / 100 / 104 MB for v73 / v75 / v79 / v81). Nothing was run on a phone.

Licence files in the repository root (added 2026-11-22, after the zips): `LICENSE.txt` (CreativeML Open RAIL++-M),
`LICENSE-CLIP.txt`, `LICENSE-OPENCLIP.txt`, `LICENSE-LATAS-AGPL-3.0.txt` (LATAS's own licence, from the repository's `LICENSE`),
`NOTICE-LATAS.txt` (the part of the repository's `NOTICE` that concerns the software: copyright and attribution terms) and, in
the card, "Which licence applies to what": the model files are Open RAIL++-M only (the AGPL cannot govern them: it forbids adding
restrictions, Open RAIL's use restrictions are restrictions), the AGPL covers the app, engine and scripts. The zips keep the card
they were built with (it predates that section and does not contradict it); `COMMERCIAL.md` and `CONTRIBUTING.md` are not
copied, the card links to them.

How: `tools/npu_finetune/compile_chip.sh` (compiles a quantized DLC for a chip; soc / arch 43 v73, 57 v75, 69 v79, 87 v81)
and `package_sdxl.py` (the zip with licences and card; the card is `hf_model_card_xl.md`), upload with `huggingface_hub`.
**Keep the six quantized DLCs next time** (about 3.7 GB; the three UNet quantizations take 14 / 9 / 19 min, the GPTQ shards
4.8 GB took hours): rebuilding them from the shards took about 1.2 h.

## v4: evenly spaced timesteps, calibrated for them (2026-11-24, v73 simulator; other chips pending)

**Why:** the v1-v3 binaries were calibrated on the Karras schedule (timesteps 999 / 687 / 146 / 0 at 4 steps), and the engine
used it. Karras at 4 steps ends at sigma 0.03 and gives neon halos and a filtered look (`docs/modelos.md` section 6), the
same fault the CPU DreamShaper XL had. The engine now uses evenly spaced timesteps (`SdeKarras(steps, uniform = true)`: 999 / 749 /
499 / 249 for 4 steps), so the activation ranges of the quantizer had to be calibrated on those timesteps.

**What changed:** only the quantizer's calibration. The GPTQ-baked weights (`work/sdxl/gptq`, `gptq2`) and the 30 16-bit
convolutions (`keep30_part*.json`) are those of v3. New calibration data: `make_calibration_sdxl.py --schedule uniform --steps 4,6,4,8
--max-prompts 4 --seed 3000` (44 UNet calls, prompts from `prompts_app.txt`), held-out `--max-prompts 1 --seed 5000 --steps 4`
(8 calls). Export `export_sdxl_parts.py --baked gptq,gptq2 --keep16 sensitive_layers.json --top 30`, then per part
`convert_quantize_compile.sh` as in v2/v3. `.bin` (v73): 859 078 656 + 827 285 504 + 1 011 208 192 = 2.70 GB.

Relative error against the fp32 UNet on 4 held-out calls (conditional rows of the 4-step uniform schedule), simulator:

| timestep | 999 | 749 | 499 | 249 |
|---|---|---|---|---|
| v4 | 0.10 % | 0.28 % | 0.84 % | 1.05 % |

Mean cosine 0.99998 (worst 0.99994), mean relative error 0.57 %. For reference v3 on its own Karras timesteps (999 / 687 / 146 / 0)
was 0.11 / 0.29 / 0.70 / 1.07 %: **the quality at the new timesteps is the same as v3's was at its own**. v3 was not measured at the
new timesteps, so this does not say v4 is better than v3 there. Simulator time for 4 samples: 56 + 37 + 93 min.

**Steps:** the app now allows 2..16 (default 6). The calibration covers 4, 6 and 8 steps; 12 and 16 steps use timesteps inside the same
range and were not checked separately. **Not done:** an end-to-end v4 picture (a 4-step picture is ~8 UNet calls, ~5.5 h on the simulator),
anything on a phone, and the v75 / v79 / v81 builds and zips (disk allows one chip at a time).

## v4 published (2026-11-25)

The four zips of the hosting table above now hold the **v4** binaries (uniform-schedule calibration, section "v4" above; sizes and
SHA-256 in the table are the new ones, each checked equal to what Hugging Face reports for the uploaded file). v75 / v79 / v81 were compiled
from the same quantized DLCs as v73 (text encoders and VAE: the DLCs of the previous release); only the v73 UNet was simulated.
The previous release (v3, Karras-calibrated) stays in the repository's git history.

The app downloads from a link **pinned to the repository commit** that holds these zips
(`.../resolve/f49173a882c86a2a5b4f592675e8cc471ac57223/dreamshaper-xl-npu-{soc}.zip`), and the model's local folder is now
`image-dreamshaper-xl-npu-v4`: phones that already have the old binaries (folder `image-dreamshaper-xl-npu`) see the model as not installed
and download the new build (3.7 GB); the old folder is deleted when the new one is installed. Needed because the engine now uses the uniform
schedule, which the old binaries were not calibrated for, and because "all six files present" counts as installed.
Upload notes: the xet transfer path fails behind this proxy (`cas-server.xethub.hf.co`), `HF_HUB_DISABLE_XET=1` uploads and verifies fine
(about 3 min per zip).

## LoRA variant: "nice hands" merged into the UNet (2026-11-25)

**What:** the SDXL slider LoRA `ntc-ai/SDXL-LoRA-slider.nice-hands` (MIT per its model card; rank 4, 346 UNet layers, UNet only) merged at
strength 2.0 (`lora_merge.py`: W += 2.0 * alpha / rank * up @ down, in fp32) before everything else, as an **additional** package next to the
plain v4 one. Fixed in the weights: it cannot be switched off.

**Why this one:** it was the only candidate of the open-licence set that looked useful (`symmetrical`, a face slider, fixed one tango and
broke nothing on seed 11 but showed no effect on 3 more seeds, and added stray objects in 2 of 8 prompts; `nice-hands` at 3.0 drifted
more). Evidence, all fp32 DreamShaper XL, 6 steps uniform, CFG 2, 768 px, judged by eye (no metric): 8 harder prompts (hug, soccer, tennis,
kiss, handshake, tango, group selfie, mother with baby) on seed 11, then hug and tango on seeds 21-23. In the hug pictures the plain model had
tangled arms or an extra hand on seeds 11 and 21; `nice-hands` 2.0 did not, but on seed 21 the woman's face got worse; no consistent difference on seeds
22-23 or on the other prompts. One tango (seed 11) had an extra leg in the plain model and in `nice-hands`, not in `symmetrical`: a one-seed
failure, absent in 9 of 9 pictures of seeds 21-23. Small sample; **do not expect hands to be fixed**.

**Build** (same recipe as v4, on the merged weights; `--loras` in `make_calibration_sdxl.py`, `gptq_sdxl.py`, `export_sdxl_parts.py`):
new calibration data (44 + 52 UNet calls, uniform schedule, 4/6/4/8 steps; 8 held-out calls), GPTQ in two stages (stage 1: 590 layers in 57 min; stage 2:
the other 174, 80 samples, 1 h 54 min; the 30 sensitive convolutions at 16 bits are not baked), quantization of the three parts with the quantizer's
calibration on the 44 calls, v73 simulator check, then the other chips from the same quantized DLCs. `.bin` (v73): 859 086 848 + 827 281 408 +
1 011 208 192.

Relative error against the fp32 UNet **with the LoRA merged** (4 held-out calls, simulator, v73):

| timestep | 999 | 749 | 499 | 249 |
|---|---|---|---|---|
| v4 plain | 0.10 % | 0.28 % | 0.84 % | 1.05 % |
| **LoRA variant** | 0.10 % | 0.29 % | 0.82 % | 1.21 % |

Mean cosine 0.99997 (worst 0.99993), mean relative error 0.60 % (v4: 0.57 %): the same quality, a little more error at the last step.

**Hosting:** https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-hands-npu, commit `8c72b7e9955af16d3419720ff9d7347caded2ea2`
(README with the chip table, licence files incl. `LICENSE-NTC-NICE-HANDS.txt`). Each zip's size and SHA-256 equal what Hugging Face reports.

| zip | chip | Hexagon | soc id | bytes | SHA-256 |
|---|---|---|---|---|---|
| `dreamshaper-xl-hands-npu-sm8550.zip` | 8 Gen 2 | v73 | 43 | 3 729 368 930 | `ea733225135aff7c7deb31fe2303e3f2447ae7b585431f229f42043355a7c854` |
| `dreamshaper-xl-hands-npu-sm8650.zip` | 8 Gen 3 | v75 | 57 | 3 729 622 760 | `51a1d86d645cb30c962ca6f07ec1ff3f7dbffd07e716b1f717c35ccd6612c2d6` |
| `dreamshaper-xl-hands-npu-sm8750.zip` | 8 Elite | v79 | 69 | 3 719 165 672 | `f0a4e9d16a2a34cda012c0b75f6598a01186548aaf2d46177bf7692339f7f18c` |
| `dreamshaper-xl-hands-npu-sm8850.zip` | 8 Elite Gen 5 | v81 | 87 | 3 727 402 728 | `dab6877e4311f308001badda9cbc4ae2322cde25937a1ebade6dc0f693d137b6` |

Only the v73 UNet was simulated; no complete picture was made with this build; nothing was run on a phone. Licence: Open RAIL++-M for the
files, MIT notice of the LoRA in each zip (`LICENSE-NTC-NICE-HANDS.txt`) and in the card's third-party list; the app shows the licence before the
download (`ImageVariant.NPUXLH`, chip "NPU XL hands").

## AYS schedule in the engine (2026-11-27)

`generate_xl` uses **Align Your Steps** (NVIDIA, SDXL: 999, 845, 730, 587, 443, 310, 193, 116, 53, 13 for 10 steps, resampled in log-sigma for another
count; 6 steps: 999, 754, 502, 260, 100, 13) with DPM++ 2M SDE, chosen in a blind comparison (`docs/modelos.md`). `npu_sampler.h` implements it
(`SdeKarras(steps, false, 0.0, true)`) and `engine_tests/test_sampler.cpp` checks it against the Python reference: sigmas and timesteps identical,
latents within 2e-5 for 4, 6 and 10 steps (Karras and uniform too, 9 of 9). Refine passes keep the evenly spaced restart schedule.

The binaries were calibrated on evenly spaced timesteps down to t ~ 125, AYS goes down to t = 13. Check on the simulator (v4 plain v73 UNet, three
parts chained, `make_lowt_samples.py`: one clean-latent estimate with noise put back at each timestep, fp32 plain UNet as reference):

| timestep | 116 | 53 | 13 |
|---|---|---|---|
| relative error | 0.95 % | 1.01 % | 1.88 % |
| cosine | 0.99995 | 0.99995 | 0.99982 |

(1.05 % at t = 249, inside the calibrated range.) One latent, three samples, simulator only. The last step's predicted noise is multiplied by sigma (0.11 at t = 13),
so its error reaches the picture scaled down; no recalibration was done. The published v4 and hands binaries are unchanged. Nothing was run on a phone.

### Both schedules selectable: `/img ... --sched ays|uniform` (2026-11-27)

Default is AYS (the blind-comparison winner); `--sched uniform` gives the evenly spaced timesteps the binaries were calibrated on (the earlier default, a more
neutral look). The choice goes `DirectImage.schedule` (0 default, 1 AYS, 2 uniform) -> `ImageGenerator.generateNpu(schedule)` -> JNI -> `generate_npu` -> `latas_npu::generate`
-> `generate_xl` (`SdeKarras(steps, schedule == 2, 0, schedule != 2)`). Only NPU XL (SDXL) reads it; the SD 1.5 / 2.1 NPU models and the CPU models ignore it.
Syntax-checked (`npu_engine.cpp`, `sd_engine.cpp`); the Kotlin and JNI changes were not compiled here; nothing was run on a phone.

### The schedule as a setting: app switch and `/sched` (2026-11-27)

The default schedule is a saved preference (`IMAGE_SCHEDULE`: `ays`, the default, or `uniform`) that the bot reads **at every picture**, so a change applies from the next
one without restarting the server. Three ways to change it: the checkbox "NPU XL: Align Your Steps schedule" in the app's image section (on = AYS), the Telegram command
`/sched ays` / `/sched uniform` (`/sched` alone shows the current one), or, for a single request, `/img ... --sched ays|uniform`, which wins over the setting. The checkbox follows
the preference while the app is open, so a `/sched` from Telegram is reflected at once (`OnSharedPreferenceChangeListener`, registered in `MainActivity`, removed in `onDestroy`).
Same pattern as the image GPU switch (`TelegramLlamaService.PREF_IMAGE_GPU` / `imageGpu`). Kotlin not compiled here; nothing run on a phone.

## 1024 px build, experimental (2026-11-27, all four chips; run on a phone only for the Snapdragon 8 Gen 2)

**What exists:** the same weights as the nice-hands build (GPTQ shards `gptq5`, `gptq5b`, LoRA merged at 2.0) with the three UNet parts and the VAE exported and compiled for a 128 x 128 latent
(a 1024 x 1024 picture), packaged as `dreamshaper-xl-1024-hands-npu-sm8550.zip` (3 789 892 514 bytes, SHA-256 `7a476054d460e7742e7fb97ba3c21af38c3dd4241c868ce4ff85ae6105ba241f`, size and hash
equal to what Hugging Face reports) at https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-1024-hands-npu, commit `e6323748cd3a247b7609773ba1fddfcc775dcdb4` (the app now pins `055057992c447878b74c20f70cf1bf02fa9e6bb3`, which adds the zips for SM8650 / v75, SM8750 / v79 and SM8850 / v81, compiled the same way from the same quantized models and not simulated or run on a phone; the table in the repository README lists every size and hash). The text encoders are those of the 768 px builds.
The engine reads the picture size from the compiled graphs (`generate_xl`), so no engine change is needed per size; `--x4` gives 2048 px (x4 then halved).

**Recipe:** calibration data at 1024 px (`make_calibration_sdxl.py --res 1024 --steps 4,6,6 --max-prompts 3`, 32 UNet calls), `export_sdxl_parts.py --res 1024` with the baked weights and the LoRA, per part
`convert_quantize_compile.sh` (v73; the 30 sensitive convolutions at 16 bits as before), the VAE exported at 1024 px with its 16-bit overrides (`export_sdxl_vae.py --res 1024`). Part builds took 29 / 16 / 35 min,
the VAE 43 min (the quantizer used nearly all 14 GB of RAM). `.bin` sizes: 866 471 936 + 831 348 736 + 1 021 075 456 (UNet), 148 299 776 (VAE; 109 MB at 768 px).

**What was checked:** that the HTP compiler accepts the four graphs for v73, and one picture on a Galaxy Z Fold 5 through the app (NPU: load 3 s, 6 steps 15 s = 2.4 s per step with CFG 2, decode 3 s; quality judged by eye on that one picture) (the 768 px graphs are about the same size on disk: 859 / 827 / 1 011 / 109 MB). **Not checked:** quality beyond that picture (the simulator is
about 3 times slower at this size: never simulated), memory, a 768 px timing for comparison, the other chips (v75 / v79 / v81), the refine pass.
In the app it is a separate chip "NPU XL 1024 (exp.)", shown only where a zip exists (`ImageVariant.npuSocs`); it uses the same `/sched` schedule setting as the other NPU XL builds.


## Photo input (image to image) for NPU XL (2026-11-28)

**What exists:** the encoder half of DreamShaper XL's VAE as QNN binaries, 8 files (768 px and 1024 px for each of the four chips), at
https://huggingface.co/jaygensi/dreamshaper-xl-vae-encoder-npu (commit `ef7687ccfe88afbf85da64c24f5aa7a6c1828056`; sizes and SHA-256 in its README).
`export_vae_encoder.py --model Lykon/dreamshaper-xl-v2-turbo --size 768|1024` (the script gained `--size`; the SD 1.x use is unchanged), then
`convert_quantize_compile.sh` with `NAME=vae_encoder QUANT_EXTRA=--use_per_row_quantization` (v73) and `compile_chip.sh` for v75 / v79 / v81 from the same
quantized DLC. Calibration: 37 pictures at 768 px and 13 at 1024 px (pictures made by the NPU XL builds, unmirrored; the quantizer takes about 38 s per
768 px sample, 85 s at 1024 px).

**Engine** (`generate_xl_many`): after the text encoders are freed the photo (a square RGB file written by `ImageGenerator.prepareInit` at the model's size)
goes through the encoder, which is freed at once; the latent (already times 0.13025) plus noise of the strength's sigma (`sigma_for_strength`) is the
start, and only the tail of the schedule runs: evenly spaced timesteps from that sigma down to 0 (`SdeKarras(steps, uniform, sigma_hi)`), `round(steps x strength)`
steps (6 x 0.6 = 4), which stays inside the timesteps the binaries were calibrated on. The schedule setting (AYS / uniform) does not apply to a photo run.
A photo makes a single picture (`--n` pictures are made one after the other) and the 768 px / 1024 px file must match the model (checked, with an error message).
The app downloads the file for the chip and size on the first photo (`ImageModelManager.ensureNpuEncoder(size)`).

**What was checked:** the 768 px v73 binary on the simulator against fp32 on 2 held-out pictures: cosine 0.9991 / 0.9991, relative error 4.0 / 4.2 %, max abs error 1.0 / 1.3
(the SD 1.x encoder had about 1 %). **Not checked:** the 1024 px binaries (the simulator needs about an hour per picture), the v75 / v79 / v81 binaries, the engine path
(compiled in the app build, never run), a picture made from a photo, and photographs as input (the calibration pictures are illustrations). Not changed: `/video` and
`--base` slides still use no photo with NPU XL.


## Keeping faces in image to image (2026-11-28, NPU models)

A photo with an NPU model used to redraw the faces like everything else (reported with NPU Cyber and NPU DS: facial features not respected). Now, unless the request
talks about the face (`FaceKeep.wanted`: face, eyes, smile, beard, younger, older, ... in English and Spanish) or says `--face free`, the faces of the photo are pinned:
- the app finds them with Android's built-in `FaceDetector` on the photo as given to the encoder and writes a soft ellipse mask (full inside, fading out) on the
  latent grid next to the raw file (`<raw>.mask`, float32);
- the engine (`g_face_keep`, SD 1.x / 2.1 and XL) puts the masked latent positions back after every sampler step to the photo's latent plus the noise of that step's
  sigma (the one initial noise draw), so at the last step the face is exactly the photo's latent and the rest of the picture is built around it (refine passes keep the
  same pin). `--face keep` forces it even if the text mentions the face.
Limits: the detector finds frontal faces only (a face it misses is redrawn as before); the face is pinned as it is, so a restyle (anime, painting) leaves a photographic
face in a redrawn picture, which is what `--face free` is for; the photo's latent roundtrip through the VAE costs some small-face detail. **Not checked:** it was compiled, not run
on a phone or the simulator, and the mask shape was chosen by reasoning, not tuned on photos. CPU/GPU models (stable-diffusion.cpp) are not covered.

**In between (`--face 0.5`):** the pin is held only for that fraction of the steps of each sampling loop (at least one), then released: the face keeps its identity
and composition, and the model adapts its details to the prompt (the same person, a bit different; e.g. a stronger-looking jaw). `--face keep` = 1 (to the end, exactly the
photo's face), `--face free` = 0. The mask file carries the fraction as its first float. Without `--face`, a text such as "make him stronger" does not mention the face, so
the face stays exact and the body changes; add `--face 0.5` to let the face follow a little. Not checked on a phone; the step fraction is a guess to be tuned.


## CyberRealistic XL with a distillation LoRA: DMD2 (dropped) and SDXL-Lightning (2026-11-29/30, v73, 768 and 1024 px)

Goal: a photorealistic SDXL model that is fast on the NPU. CyberRealistic XL v10 (Cyberdelia; CreativeML Open RAIL-M as declared on its Hugging Face card, whose text also says "Open RAIL++-M" and links the 2022 licence; Civitai's
model API, read on 2026-11-30, has every permission on: `allowNoCredit`, `allowCommercialUse` Image / RentCivit / Rent / Sell / SellMerge, `allowDerivatives`, `allowDifferentLicense`) is not distilled, so a few-step distillation LoRA is fused into its UNet before the conversion. The recipe is the one of the other XL builds
(calibration on the model's own runs, GPTQ, the 30 most sensitive convolutions at 16 bits, per-row 8-bit weights, 16-bit activations); the text encoders and the VAE are
Cyber's own (the DreamShaper ones differ), rebuilt the same way. Distilled models run **without CFG**, one UNet pass per step, so the cost per step is half of the DreamShaper builds.

**DMD2 first (dropped from the app).** `tianweiy/DMD2` 4-step LoRA, LCM sampling. Measured: UNet chain vs fp32 on the simulator 0.8 / 2.2 / 4.4 / 4.2 % at timesteps
999 / 749 / 499 / 249 (mean 2.9 %, about five times the DreamShaper builds), text encoders cos 0.9986 / 0.9997, VAE 43.8 dB. Its licence is **CC BY-NC 4.0** (non-commercial),
so the converted files are too; they stay on Hugging Face (`jaygensi/cyberrealistic-xl-dmd2-npu`, 768 and 1024 px) but are not in the app any more.
Lesson: the first phone picture looked like a comic (saturated, outlined). It was **not** quantization: the app skipped `lcm.txt` when unpacking the zip, so the engine
used the DreamShaper defaults (AYS + SDE sampler); the fp32 model with that sampler on the PC reproduces the picture, with LCM it is natural.

**SDXL-Lightning 8-step (in the app).** ByteDance's LoRA (`sdxl_lightning_8step_lora`, CreativeML Open RAIL++-M: commercial use allowed within the use restrictions), fused at
strength 1.0. Exactly 8 steps, CFG 1, plain Euler over the sigma table with "trailing" timesteps 999, 874 ... 124 (`x0 = x - sigma*eps`, `x_next = x0 + sigma_next*eps`); no
negative prompt. The engine switches to this when the model folder has **`euler.txt`** (DMD2 builds: `lcm.txt`, fresh noise at every step); the app extracts those files and writes
`euler.txt` if it is missing, and the variants fix the steps to 8. Chips "NPU Cyber XL" (768 px) and "NPU Cyber XL 1024" (`jaygensi/cyberrealistic-xl-lightning-npu`,
zips for all four chips: sm8550, sm8650, sm8750, sm8850; the last three were compiled from the SM8550 build's quantized DLCs, `compile_chip.sh`, and not simulated or run). Not measured on the simulator: the Lightning binaries (expect about the DMD2 numbers); the text encoders are the checked ones.

**Phone test (Galaxy Z Fold 5):** the 1024 px build made natural photographic pictures (woman with red hair in a forest, same seed, three prompts). With a plain prompt the skin
is smooth ("retouched"); prompts with `visible skin pores, freckles, flyaway hair, fine film grain, natural skin texture, unretouched, RAW photo` fix most of it. Speed and
memory were not recorded. The 768 px Lightning build and the v75 / v79 / v81 chips have not been tried.

**Refine for distilled models.** The generic refine ("restart" from sigma 1.0, evenly spaced steps) left Lightning over-sharp and over-saturated at `--refine x5` (4 passes).
For LCM / Euler models each pass now re-noises to the start of the *tail* of the trained timestep grid and runs its last k steps (k = 4, 3, 2, 1 for successive passes).
Not tuned: the number of passes that looks best is open; one or two is the sensible start.

**Texture after `--x4`.** Real-ESRGAN General x4v3 erases pores and fine skin texture (checked on a 1024 px fp32 picture: pores and fine freckles disappear, brows and lashes get
sharper). For the Cyber XL variants the engine adds the original's fine detail back on top of the upscaled picture: `result += k * (original_up - blur(original_up))`, original_up
= bilinear to the final size, blur sigma = the enlargement (2 px for x2), k = 1.3 (`texture.txt` in the model folder, written by the app; a number in it sets k, up to 3). On a PC
crop k = 1.3 looked closest to the original's texture with the upscaler's sharp edges kept; 1.3 is the strength tried on the phone second (1.0 first). Not run on a phone.

**Hyper-SD** (ByteDance, 8-step SDXL LoRA) was compared on the PC at 1024 px in fp32: more texture (jersey, freckles, hair strands) but more saturated and contrasty, hair very orange.
Its licence file gives the Flux part a non-commercial licence and "other SD-related models" an OpenRAIL-style one, but the repository metadata declares no licence and a discussion
asks about the CFG LoRAs; not used.

**Photo input with the Cyber XL (Lightning) models (2026-11-30).** Reported on the phone: the photo was cut to a centred square (the sides lost) and faces drifted. Changes, not yet
run on a phone: (1) NPU models now *fit* the photo instead of cutting it: scaled so its long side is the model's size, centred on the square, with the empty sides filled by a
blurred, enlarged copy of the photo (`ImageGenerator.loadFit`); the result is cropped back to the photo's shape (`cropToRect`, after the upscaler if any), so the picture keeps
the whole photo; a photo within 3 % of square is cut as before. The face detector sees the fitted square. (2) For distilled models (LCM / Euler) the photo run now starts on their trained
timestep grid: the last k = round(steps x strength) steps, t = 999 k / steps down (strength 0.6 of 8 steps: k = 5, t = 624, 499, 374, 249, 124), instead of evenly spaced timesteps
from the sigma of the strength (about 599, 479 ... 120), which the model never saw. Checked on the PC: encoding with DreamShaper's VAE encoder and decoding with Cyber's decoder
costs nothing measurable (latents differ 2 %, same 32-35 dB round trip as Cyber's own encoder), so the encoder files of the DreamShaper repository serve Cyber too.
Face keeping is unchanged: it needs `FaceDetector` to find a frontal face; with `--face keep` (the default without a face instruction) the face region is pinned to the photo.
A lower `--strength` (0.4-0.5) keeps more of the photo, faces included.
