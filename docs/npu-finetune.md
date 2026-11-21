# A fine-tuned Stable Diffusion 1.5 for the Snapdragon NPU

Goal: run a fine-tune of SD 1.5 (first candidate: **DreamShaper 8**, which draws better faces, hands and
anatomy than the base model) on the phone's NPU, as a new "NPU DreamShaper" option next to "NPU 1.5". Qualcomm
only publishes the base model, so the UNet has to be converted, quantized and compiled for the NPU ourselves.

This file started as the hand-over for a separate working session; it now also records what that session found.
Read all of it before starting.

## Status (first full run, 2026-11-19)

Machine: Ubuntu 24.04, Python 3.12, 4 cores, **15 GB RAM + a 24 GB swap file**, ~20 GB of disk used.

**Done and checked:**
- **Full-size DreamShaper 8 UNet through the whole chain** → `unet.bin` of 874 MB (v1; Qualcomm's base one:
  880 MB), then **v2** (896 MB, 2.3-2.5× less error: see "Second iteration" in Step 4).
  Same inputs and output as Qualcomm's binary: three `UFIXED_POINT_16` inputs (`[1,64,64,4]`, `[1,1]`,
  `[1,77,768]`), one `UFIXED_POINT_16` output `[1,64,64,4]` (dumped with `qnn-context-binary-utility`).
- **DreamShaper's own text encoder** converted too → `text_encoder.bin` of 163 MB (`int32 [1,77]` in,
  `UFIXED_POINT_16 [1,77,768]` out, like Qualcomm's). It is needed: see "Text encoder and clip skip".
- **Quality on the x86 HTP simulator** (`compare_quantized.py`, which runs the real context binary), against
  the fp32 model on real calibration inputs, with Qualcomm's own binaries against base SD 1.5 fp32 as the
  yardstick. Numbers in "Step 4".
- **DreamShaper's own VAE decoder** converted (`vae.bin`, 65 MB): Qualcomm's may not be redistributed on its own, and
  it is not DreamShaper's VAE anyway (see "Packaging").
- The package `dreamshaper8-npu-sm8550.zip` (919 MB: our `text_encoder.bin`, v2 `unet.bin` and `vae.bin`, plus the
  licence and a model card).

| step | time | peak RAM |
|---|---|---|
| export UNet (dynamo, 3.4 GB ONNX + external data) | 3.5 min (+ download) | ~8 GB |
| calibration, 16 prompts × 15 steps = 480 UNet calls, 64 kept | 19 min (4.4 s per step) | ~6 GB |
| `qairt-converter` (UNet) | 3 min | ~3 GB |
| `qairt-quantizer` (UNet, 64 samples, ~25 s each on the CPU backend) | 29-35 min | **13.9 GB + 1.4-3 GB swap** |
| `qnn-context-binary-generator` (UNet, O3) | ~1 min | small |
| text encoder: export + convert + quantize + compile | ~2 min | small |
| HTP simulator, one UNet call | ~10 min alone, ~25 min with two in parallel | ~1 GB |
| v2: `weight_sensitivity.py --per-layer` (282 layers × 2 samples) | ~15 min | ~6 GB |
| v2: `gptq_unet.py` (32 samples, 9 passes) | 18 min | ~10 GB |
| v2: `qairt-quantizer` with 96 samples and per-row | 51 min (with the simulator running alongside) | 13.7 GB + swap |

The quantizer was OOM-killed once at 14 GB with another 4 GB process running; alone, with swap, it passed.
**Without a swap file, 16 GB of RAM is not enough**: `fallocate -l 24G /swapfile && chmod 600 /swapfile &&
mkswap /swapfile && swapon /swapfile`. The HTP compiler, feared to be the heavy step, was the light one.

**Not done** (needs the phone or an account):
- Loading the binaries in the app and running them on the NPU; pictures. The simulator numbers are good, but
  only a picture on the phone settles it (see "Testing on the phone").
- Hosting the zip (Hugging Face) and the app variant ("Wiring it into the app").
- Other chips: only soc 43 / v73 (Snapdragon 8 Gen 2) was built. Others are one more compile each
  (`SOC_ID`/`ARCH`) per model.

## What the app needs (the contract)

`app/src/main/cpp/sd_subproject/npu_engine.cpp` loads three QNN context binaries from one folder:
`text_encoder.bin`, `unet.bin`, `vae.bin`. It finds the UNet inputs **by shape**, so names and order do not
matter, but these must hold (the engine refuses the model otherwise, with a message in the log, tag
`LATAS_NPU`):

| | shape | type |
|---|---|---|
| input: latent | `[1, 64, 64, 4]` (NHWC) | 16-bit quantized (uint16 with scale/offset) |
| input: timestep | `[1, 1]` | 16-bit quantized; the **raw model timestep**, fractional, 0..999 |
| input: text embeddings | `[1, 77, 768]` | 16-bit quantized |
| output: epsilon | one tensor, 64·64·4 elements (`[1, 64, 64, 4]`) | 16-bit quantized |

- The latent given to the UNet is already multiplied by `1/sqrt(sigma² + 1)` (k-diffusion scaling, the same
  as diffusers' `scale_model_input`). The output is the noise prediction (epsilon, not v).
- The app quantizes the three inputs and dequantizes the output itself, using the scale and offset stored in
  the binary. So the quantized model must have **quantized (uint16) inputs and output**: do not pass
  `--preserve_io_datatype` to the quantizer.
- The sinusoidal time embedding must be inside the graph (the wrapper in `export_unet_onnx.py` does it by
  passing the timestep through the UNet as diffusers does).
- Guidance is done by the app: it runs the UNet twice per step (prompt and negative prompt).
- `text_encoder.bin` and `vae.bin` could be Qualcomm's for a first test, but the fine-tune's own are better and
  are the only ones that may be published (see "Text encoder and clip skip" and "Packaging").
- Compare the structure with a known-good binary: download Qualcomm's SD 1.5 zip for this chip (URL below),
  dump both `unet.bin` files with `qnn-context-binary-utility` (in the SDK, `bin/x86_64-linux-clang`) and
  compare tensor shapes, data types and encodings.

## Machine

Linux x86-64, **Ubuntu 24.04 recommended** (the SDK supports Python 3.10 on 22.04 and 3.12 on 24.04), **16 GB RAM
plus a swap file of ~24 GB** (or 32 GB of RAM), ~40 GB of disk free, a few hours. No GPU needed. The conversion
does not need the phone.

## Step 0: tools (about 15 minutes)

```bash
git clone <repo> && cd LATAS && git checkout ccr-8cc00fe2-t2kzts   # or main once merged
bash tools/npu_finetune/setup_env.sh ~/qairt ~/qenv      # apt libs, Python 3.12 venv, ~250 MB from Qualcomm
source tools/npu_finetune/env.sh ~/qairt ~/qenv
```

- `setup_env.sh` downloads only what is needed out of Qualcomm's free Community SDK zip (≈ 3 GB whole),
  reading single files by HTTP range. The SDK's licence applies; do not commit or redistribute it.
- Pinned versions that matter: `numpy==1.26.4`, `onnx==1.18.0` (onnx 1.23 crashes the converter:
  `module 'onnx' has no attribute 'version'`), Python 3.12.
- For the export step you also need a PyTorch environment: `python3.12 -m venv ~/tenv && ~/tenv/bin/pip install
  torch diffusers transformers safetensors accelerate onnx==1.18.0 onnxscript onnxruntime` (CPU torch is enough;
  if download.pytorch.org is not reachable, the PyPI wheel works too, it only brings unused CUDA libraries).
  Keep it separate from `qenv`.
- If Hugging Face downloads fail with `CAS Client Error ... cas-server.xethub.hf.co`, set `HF_HUB_DISABLE_XET=1`.

## Step 1: export the UNet to ONNX

```bash
python tools/npu_finetune/export_unet_onnx.py --model Lykon/dreamshaper-8 --out work/unet.onnx
```

- Test first with `--tiny` (a few seconds): it only checks the pipeline.
- A fp32 UNet is 3.4 GB, over the protobuf limit of 2 GB, so the default route is the **dynamo exporter**
  (writes external data next to the `.onnx`). If it fails: `--fp16` (1.7 GB, fits in one file), or `--legacy`
  on a machine where the TorchScript exporter handles big models. Keep the ONNX opset ≥ 17.
- Check the result before going on: `python -c "import onnx; m = onnx.load('work/unet.onnx', load_external_data=False); print([(i.name, [d.dim_value for d in i.type.tensor_type.shape.dim]) for i in m.graph.input])"`
  must show `latent [1,64,64,4]`, `timestep [1,1]`, `text_emb [1,77,768]`.
- Compare with the PyTorch model on a random input (max abs error ~1e-4 in fp32). The wrapper only permutes
  the axes and reshapes the timestep, so a big error means the export went wrong. First run: the default
  (dynamo) route worked, opset 18, max abs error 1.4e-6 against PyTorch (onnxruntime).
- DreamShaper 8: `Lykon/dreamshaper-8`, licence CreativeML OpenRAIL-M (commercial use allowed with its
  use restrictions; keep the licence text with anything you distribute).

## Step 2: calibration data

Post-training quantization needs real inputs. This records every UNet call of DreamShaper's own pipeline
(DPM++ 2M Karras, CFG 7.5, like the app):

```bash
python tools/npu_finetune/make_calibration.py --model Lykon/dreamshaper-8 --out work/calib --steps 15 --max-samples 64 --prompts-file tools/npu_finetune/prompts.txt
# v2 also added 32 samples with other prompts (the negative prompt is now the app's by default):
python tools/npu_finetune/make_calibration.py --out work/calib_app --steps 15 --max-samples 32 --prompts-file tools/npu_finetune/prompts_app.txt --seed 2000
```

(The first run's 64 samples used a short negative prompt, "lowres, bad anatomy, bad hands, blurry", the
option's default then.)

- 4.4 s per step on 4 cores (both CFG calls), so 16 prompts × 15 steps took 19 min. It writes raw float32
  files, the fp32 reference output of each call (`*_ref.raw`) and `input_list.txt`. Use `--prompts-file` with
  varied prompts (the first run used 16: portraits, hands, people, animals, anime, cartoon, interiors,
  landscapes, cyberpunk, fantasy, food, painting); more timesteps and more content make the 16-bit ranges more
  reliable. The 64 kept samples covered timesteps 0 to 999.
- The calibration embeddings come from DreamShaper's own text encoder, which is also the one to ship (see
  "Text encoder and clip skip").

## Step 3: convert, quantize, compile

```bash
bash tools/npu_finetune/convert_quantize_compile.sh work/unet.onnx work/calib/input_list.txt work/out
```

It runs `qairt-converter` (fp16 weights), `qairt-quantizer` (8-bit per-channel weights, 16-bit activations,
**min-max** calibration) and `qnn-context-binary-generator` for soc 43 / v73. Set `SOC_ID=57 ARCH=v75` (8 Gen 3)
or `SOC_ID=69 ARCH=v79` (8 Elite) for other chips; the app's supported chip list is in `NpuSupport.kt`.
Settings: `NAME` (graph and file name, default `unet`), `CONV_EXTRA` (extra converter flags, e.g.
`--quantization_overrides x.json`), `ACT_CALIB` (`min-max` by default; `percentile` plus
`ACT_CALIB_EXTRA="--percentile_calibration_value 99.999"` for the old setting), `QUANT_EXTRA`. A step whose
output is newer than its input is skipped, so a run can be resumed after a failure.

Things that can go wrong:
- **Memory of the quantizer** is the limit: 13.9 GB peak with 64 samples. Use a swap file (see "Status") or
  fewer samples. The HTP compiler only needed about a minute and little memory.
- **Disk.** The swap file counts against the disk allowance: with 24 GB of swap, ~20 GB of models and the HF
  cache, the run hit "No space left on device". Delete what is no longer needed (intermediate fp16 DLCs,
  old variants) as you go.
- **Graph name.** The generator needs the graph name in `htp.json`; the script uses `$NAME`, and the converter
  names the graph after the output file, so it matched in the first run.
- **Overrides go to the converter**, not the quantizer (`qairt-quantizer` refuses `--quantization_overrides`).
- **Input files are read as float32.** `qairt-quantizer` and `qnn-net-run` read every `.raw` input as float32
  and convert it to the tensor's type, unless `--use_native_input_files` is given. Integer inputs (the text
  encoder's token ids) must be written as float32, or the tools silently read garbage.
- The line `unexpected GraphHtpSettings option 66` is harmless; the binary is written anyway.

## Step 4: quantization quality (the part that decides everything)

Check the numbers **before** touching the phone:

```bash
python3 tools/npu_finetune/compare_quantized.py work/out/unet.bin work/calib --samples 0,10,30,3
```

It runs the compiled context binary on the **x86 HTP simulator** (`qnn-net-run` with `libQnnHtp.so`; the CPU
backend cannot run a quantized DLC: "createGraphsFromIrGraph failed") and compares each output with the
`*_ref.raw` file: cosine similarity, relative error `‖q − ref‖ / ‖ref‖`, max abs error, per timestep. The
simulator is slow: ~10 min per full UNet call, so pick a few samples spread over the timesteps.

**The yardstick.** Run Qualcomm's own `unet.bin` and `text_encoder.bin` the same way against base SD 1.5 fp32
on the same inputs: that is what "NPU 1.5" already delivers, so ours should be in the same range.

**Results of the first run** (relative error; lower is better):

UNet, one calibration sample per timestep (same latents and embeddings for both rows; each binary against its
own fp32 model):

| timestep | 999 | 823 | 655 | 427 | 299 | 180 | 37 |
|---|---|---|---|---|---|---|---|
| ours (DreamShaper 8, **min-max**) | **0.39 %** | | | | **2.2 %** | **2.3 %** | **3.8 %** |
| ours, percentile 99.999 | 0.67 % | | | | | | |
| Qualcomm's base `unet.bin` vs base SD 1.5 | 0.42 % | 0.54 % | 0.83 % | 1.5 % | 2.8 % | 2.8 % | 5.5 % |

Cosine: ours 0.99999 / 0.9998 / 0.9997 / 0.9993 at 999 / 299 / 180 / 37; Qualcomm's 0.99999 … 0.9985. So
the SDK's post-training quantizer with min-max calibration matches or beats Qualcomm's AIMET export on these
samples. The error grows at low noise for both (small epsilon, the same absolute error weighs more), where it
affects fine detail more than composition.

Text encoder, 10 prompts (cosine / relative error, mean and worst):

| | mean cosine | worst cosine | relative error |
|---|---|---|---|
| ours, **min-max** calibration | 0.991 | 0.986 | 0.09-0.17 |
| ours, percentile 99.999 | 0.858 | 0.755 | 0.43-0.70 |
| Qualcomm's base `text_encoder.bin` vs base CLIP | 0.983 | 0.962 | 0.15-0.28 |

Percentile calibration clipped CLIP's few huge outlier channels in the residual stream and wrecked the text
encoder; with 16-bit activations the full min-max range costs little resolution, so min-max is now the default.

### Second iteration: where the error comes from, and what removes it (v2)

`weight_sensitivity.py` fake-quantizes only the weights in PyTorch (activations in fp32), the way the
quantizer does. Its result for the first-run settings, **2.17 % / 3.72 %** at t = 299 / 37, is practically the
error the simulator measured for the whole binary (2.2 % / 3.8 %): **almost all of the error was the 8-bit
weights**, not the 16-bit activations. Two causes, and the fixes:

1. **The linear layers were quantized per tensor.** In the exported UNet they are `MatMul`s, and
   `--use_per_channel_quantization` only covers convolutions: every attention / feed-forward matrix had one
   scale (asymmetric, 255 steps). `--use_per_row_quantization` gives them one scale per output channel
   (symmetric, `max|w| / 127`); it compiles for v73 at the same size.
2. **Round-to-nearest.** `gptq_unet.py` chooses the rounding of each layer's weights so that its output on
   real inputs changes least (GPTQ: the same goal as AdaRound, but in closed form, 18 min on 4 cores instead of
   the days AdaRound's iterations would take on a CPU). The result is baked onto the quantizer's own grid,
   with the largest weight of each row left untouched so the quantizer finds the same scale. Checked: the
   quantizer's own rounding then gives back exactly those weights (zero change after fp16 storage). Layers
   with too little data (time embeddings, 1 token per call; the 8×8 and 16×16 levels with 32 samples) stay
   round-to-nearest. **Requires `--use_per_row_quantization`** (the bake assumes per-row scales).
3. **The most sensitive layers at 16 bits.** `weight_sensitivity.py --per-layer` ranks the layers by the error
   they cause alone at 8 bits. At the top: the decoder's skip connections (`up_blocks.2-3` `conv_shortcut` /
   `conv1`, which take the encoder's features concatenated to the decoder's) and `conv_in` / `conv_out`. The
   12 worst (all convolutions, 22 M parameters, +22 MB) get 16-bit weights through a converter override
   (`keep12_overrides.json`, legacy format `{"param_encodings": {name: [{"bitwidth": 16, ...}]}}`). Note: on the
   tiny test model any override made the converter crash (segfault in `quantize_cpp_graph`); on the real,
   dynamo-exported UNet it works.

Weight-only error on calibration samples GPTQ did not see:

| t | per-tensor linear (v1) | per-row | + GPTQ | + 12 layers at 16 bits (v2) | + 30 at 16 bits |
|---|---|---|---|---|---|
| 823 | – | 0.35 % | 0.19 % | 0.11 % | 0.10 % |
| 37 | ~3.7 % | 2.65 % | 1.72 % | **1.21 %** | 0.99 % |
| 12 | – | 2.90 % | 1.93 % | **1.38 %** | 1.15 % |

v2 is also calibrated with 32 more samples that use the app's real negative prompt (the first run used a
short one; half of the UNet calls use the negative prompt).

**Result on the HTP simulator** (the real compiled binaries), on a **held-out set**: 6 new prompts, new seeds,
the app's negative prompt, none of it used for calibration or GPTQ (`make_calibration.py --out work/heldout
--prompts-file tools/npu_finetune/heldout_prompts.txt --seed 5000`). Relative error against DreamShaper fp32:

| timestep | 299 | 37 | 3 |
|---|---|---|---|
| v1 (per-tensor linear, round-to-nearest) | 2.16 % | 3.48 % | 6.20 % |
| **v2** (per-row + GPTQ + 12 layers at 16 bits) | **0.88 %** | **1.42 %** | **2.66 %** |

2.3-2.5 times less error at every timestep, and well under Qualcomm's own SD 1.5 binary against base SD 1.5
(2.8 % at t = 299 and 180, 5.5 % at t = 37, on the first set). `unet.bin` grows from 874 to 896 MB. Speed on
the NPU is untested; the 16-bit layers are 2.6 % of the weights, so it should change little.

Left at 8 bits per tensor: only the normalization scales (GroupNorm / LayerNorm gamma, 109 vectors). The
weight-only estimate, which leaves them in fp32, matched the hardware, so they cost little; they could go to
16 bits with the same override if needed.

Build v2:

```bash
python tools/npu_finetune/weight_sensitivity.py --calib work/calib --samples 10,3 --per-layer --layers-out work/sensitive_layers.json
python tools/npu_finetune/gptq_unet.py --calib work/calib --samples even --out work/gptq_keep12_unet.safetensors \
    --keep16 work/sensitive_layers.json --top 12 --overrides-out work/keep12_overrides.json
python tools/npu_finetune/export_unet_onnx.py --unet-weights work/gptq_keep12_unet.safetensors --out work/full_v2/unet.onnx
cat work/calib/input_list.txt work/calib_app/input_list.txt > work/calib_merged.txt
CONV_EXTRA="--quantization_overrides $PWD/work/keep12_overrides.json" QUANT_EXTRA="--use_per_row_quantization" \
    bash tools/npu_finetune/convert_quantize_compile.sh work/full_v2/unet.onnx work/calib_merged.txt work/out_v2
```

Other things to try if pictures still show artifacts:
1. More of the sensitive layers at 16 bits (30: table above), at a cost in size and speed.
2. GPTQ for the low-resolution layers too, with more calibration samples (they need more than 32 to have
   enough positions).
3. A pure fp16 UNet (no quantization: `qnn-context-binary-generator` on the converter's DLC) checks that the
   rest of the chain is right: bigger (1.7 GB) and slower on the NPU, but without quantization.

## Text encoder and clip skip

- Qualcomm's `text_encoder.bin` is the **base** SD 1.5 CLIP text encoder with the last layer's output
  (clip skip 1). **DreamShaper 8 has its own**: its weights differ from base CLIP by under 1 % per tensor, but
  its output differs a lot (per-token cosine 0.86-0.96, relative error 27-52 % on five prompts, fp32, BOS
  token left out). Using the base encoder would condition the UNet differently from how it was trained, a
  bigger error than the whole quantization. So ship the fine-tune's own encoder. Clip skip 1 was kept (the
  diffusers default, and what the calibration used).
- `export_text_encoder.py` does it, calibration included:

  ```bash
  python tools/npu_finetune/export_text_encoder.py --model Lykon/dreamshaper-8 --out work/te/text_encoder.onnx \
      --calib work/te_calib --prompts-file tools/npu_finetune/prompts.txt
  NAME=text_encoder CONV_EXTRA="--quantization_overrides $PWD/work/te/text_encoder.overrides.json" \
      bash tools/npu_finetune/convert_quantize_compile.sh work/te/text_encoder.onnx work/te_calib/input_list.txt work/te_out
  ```

  Three problems it works around, found in the first run:
  1. The converter has no `Trilu` (CLIP's causal mask). The mask depends only on the fixed shape, so
     onnxruntime's basic optimizer folds it into constants.
  2. The HTP compiler refuses the mask's −3.4e38 ("Output def has a bad scale"). Masked entries are set to −100
     instead: real attention logits stay within about [−13, 16], so e^−100 is still zero after the softmax.
  3. With an 8-bit token-embedding table the quantizer's own validation refuses the embedding `Add`. The
     token and position tables are set to 16 bits through a converter override; that is also why
     Qualcomm's encoder is 163 MB, the same size as ours.
- Token ids are written as **float32** in the calibration files (see Step 3).

## Packaging

The app downloads a zip, unpacks the `.bin` files it finds (folders are flattened) into
`image-<variant>-npu/` and requires `text_encoder.bin`, `unet.bin` and `vae.bin`, each over 1 MB
(`ImageModelManager.unzipModel`).

**All three files are ours, Qualcomm's `vae.bin` is not used.** Qualcomm's licence lets their compiled files
be distributed only inside an app, never on their own, so a public model repo cannot carry their `vae.bin`.
`export_vae_onnx.py` exports DreamShaper's own VAE decoder (same contract: raw latent NHWC in, the graph
divides by 0.18215; `[1,512,512,3]` RGB in [0, 1] out) and writes calibration latents (final latents of 25
pictures) with the fp32 decoded image of each:

```bash
python tools/npu_finetune/export_vae_onnx.py --out work/vae/vae.onnx --calib work/vae_calib --prompts-file tools/npu_finetune/vae_prompts.txt
NAME=vae QUANT_EXTRA=--use_per_row_quantization bash tools/npu_finetune/convert_quantize_compile.sh \
    work/vae/vae.onnx work/vae_calib/input_list.txt work/vae_out
```

(`vae_prompts.txt` = `prompts.txt` + `prompts_app.txt`: 30 min for the latents, 15 min for the chain, 4 GB.)
On two held-out pictures in the simulator our `vae.bin` gives PSNR 55.8 and 53.2 dB against DreamShaper's fp32
VAE (mean error 0.27-0.30 / 255); Qualcomm's gives 30.9 and 27.7 dB (4.3-4.6 / 255, up to 255 / 255): DreamShaper's VAE is not the base
one, so ours is also the right one for quality, visibly so (more contrast and saturation with Qualcomm's).

The zip also carries `LICENSE.txt` (the CreativeML OpenRAIL-M text, from
`huggingface.co/spaces/CompVis/stable-diffusion-license`) and `README.md`, the model card
(`tools/npu_finetune/hf_model_card.md`): attribution, the notice of the changes made to the files and the
use restrictions, the licence's conditions for redistributing a derivative.

```bash
mkdir hf && cp work/te_out/text_encoder.bin work/out_v2/unet.bin work/vae_out/vae.bin hf/
cp tools/npu_finetune/hf_model_card.md hf/README.md && cp <licence text> hf/LICENSE.txt
(cd hf && zip -r dreamshaper8-npu-sm8550.zip text_encoder.bin unet.bin vae.bin LICENSE.txt README.md)
```

Built (soc 43 / v73): `dreamshaper8-npu-sm8550.zip`, 919 MB. SHA-256 of the binaries:
- `text_encoder.bin` (163 033 088 bytes): `32e82db4be9e5e440df41d9171014e9fda9820964c1af344d46a0487fb7bead3`
- `unet.bin` (895 827 968 bytes, v2): `97f9427feffdd04754b581b7f63cc267e7deda1a3551498d50dbd9be87833c68`
- `vae.bin` (64 630 784 bytes): `c56ed6f2a3c143854079630f7e146e5849b049d51be4c3023592d09dc1e5a5b1`

(v1's `unet.bin`, 873 877 504 bytes: `f34a2ce097b58078fab621ecdab61f65a6cf9b698876fc6c0a8def692ed04c59`.)
The binaries are for the Snapdragon 8 Gen 2 only: one zip per chip.

**Hosted** (2026-11-20): **https://huggingface.co/jaygensi/dreamshaper-8-npu** (public, CreativeML
OpenRAIL-M; renamed from `dreamshaper-8-npu-sm8550`, whose URLs redirect here). One zip per chip, each with the three `.bin` files,
`LICENSE.txt`, `LICENSE-CLIP.txt` and the model card. Download URL:
`https://huggingface.co/jaygensi/dreamshaper-8-npu/resolve/main/<zip>`

| zip | chip | bytes | SHA-256 |
|---|---|---|---|
| `dreamshaper8-npu-sm8550.zip` | 8 Gen 2, v73 | 919 256 781 | `2227b96c3f727de9661b011900f7f5cc70a5bdafe0e919088e5c19fecf257ab5` |
| `dreamshaper8-npu-sm8650.zip` | 8 Gen 3, v75 | 919 783 533 | `ef77da62f40b03d33fd8154d07391467ffac9c8dbaa602a445e0c8b6be0ff258` |
| `dreamshaper8-npu-sm8750.zip` | 8 Elite, v79 | 920 188 427 | `10675152f4aa96af911b7d68b9b734807df59f2873bebcf6b910f4b81d073dfa` |
| `dreamshaper8-npu-sm8850.zip` | 8 Elite Gen 5, v81 | 920 852 352 | `28cf1008bbe50a70794a38768dd199ec06b87ea1646a148aba80133cd7c7890c` |

(Hashes as computed before the upload; Hugging Face reports the same ones.) In the app the chip → zip map follows
`NpuSupport.CHIPSETS` (SM8550 / SM8650 / SM8750 / SM8850 and their P variants).

**Licences checked for the upload** (not legal advice): DreamShaper 8 and SD 1.5 on Hugging Face: CreativeML
OpenRAIL-M, no extra terms in DreamShaper's card (its Civitai page has its own permission flags; Civitai is not
reachable from the build machine, so they were not read; the weights came from Hugging Face). The text encoder
derives from OpenAI CLIP ViT-L/14, MIT (`LICENSE-CLIP.txt`, from github.com/openai/CLIP). No Qualcomm file in
the zips.

**Hosting, in general.** Too big for the repository (100 MB per file). A public **Hugging Face model repo** with the five
files plus the zip (the app downloads the zip: `https://huggingface.co/<user>/<repo>/resolve/main/dreamshaper8-npu-sm8550.zip`).
Uploading needs a Hugging Face token with write access (`huggingface-cli upload` or `HfApi.upload_folder`).

**Qualcomm's SDK licence and our binaries** (QAIRT 2.51 `LICENSE.pdf`, read 2026-11-20, not legal advice): it
governs "the Software" (the SDK) and forbids distributing *that* on its own; the files the tools produce are
treated as the user's "outputs" (§2.c: You are responsible for "inputs, prompts or outputs ... created by or
used with such Software"), and it claims no rights over them. Our `.bin` files are such outputs, compiled from
DreamShaper's weights, which is why they are published, while Qualcomm's own compiled `vae.bin` (their asset,
under their model licence) is not. The grey area: a context binary may embed compiled HTP code of the runtime;
Qualcomm and community repos (e.g. `xororz/sd-qnn`) publish context binaries the same way.

**Other chips.** The quantized DLCs do not depend on the chip: only the last step is repeated, ~2.5 min per chip
for the three models (generator with `soc_id` / `dsp_arch` 57 / v75 for the 8 Gen 3, 69 / v79 for the 8 Elite,
87 / v81 for the 8 Elite Gen 5, the same ids as the upscaler binaries). All three compiled (sizes within 0.5 %
of the v73 ones, same inputs and outputs). The x86 simulator runs them: the text encoder gives exactly the same
numbers on v75 / v79 / v81 as on v73; the UNet and VAE were not simulated per chip. Not tested on any phone.

**The app's side of the licence:** OpenRAIL-M requires that whoever distributes the model passes the use
restrictions on to its users. LATAS already says so in its README for "NPU 1.5"; when the DreamShaper option
goes in, show the same notice where the model is downloaded.

## Wiring it into the app (done)

The app has the option **"NPU DS"** (`ImageVariant.NPUDS`, key `npuds`, folder
`Android/data/com.localai.latas/files/models/image-dreamshaper8-npu/`): SD 1.5 contract, 30 steps, CFG 7 (the
model card suggests ~25-30 steps), ≈ 0.9 GB.

- **Only the build for this phone's chip is downloaded.** `ImageVariant.npuUrl` is a URL template with `{soc}`;
  `NpuSupport.modelUrl(sdVersion, template)` reads `Build.SOC_MODEL`, maps it to its NPU generation with the
  same `CHIPSETS` table as Qualcomm's models, and that to the zip's family name (`SOC_FAMILY`: sm8550 / sm8650 /
  sm8750 / sm8850). A phone without a build gets no URL: the chip is hidden, as for NPU 1.5 / 2.1.
- The zip's `README.md` and licence files are skipped when unpacking (only `.bin` files are kept).
- Before the download the status line says that only this chip's version is downloaded and shows the model's
  licence (`ImageVariant.licence`, also set for NPU 1.5 and 2.1) with a short summary of its use restrictions:
  the licence requires passing them on to users.
- The engine is unchanged (same contract as Qualcomm's SD 1.5).

## Testing on the phone

1. Copy the three `.bin` files into the variant's folder (adb push), select the variant, and draw with
   `/img … --seed 42`. The log (tag `LATAS_NPU`) prints the graph name and every tensor's shape, data type
   and scale for the three models, and `NPU timing (SD 1.5): …` with seconds per step. Compare with "NPU 1.5"
   on the same prompt and seed: the speed should be the same (same architecture and bit widths).
2. Test faces, hands, a landscape and text-free anime prompts. Compare against the same prompts with the
   fine-tune in PyTorch fp32 on the PC (same seed, same scheduler): the NPU picture should look like a
   slightly noisier version of it, not a different image.
3. Refine pass (`--refine`) and the upscaler work on top; nothing to change.

## What to report back

When you have a result, record in the PR description: the exact commands and flags that worked, the machine
(RAM, time of each step), the cosine similarity table, the size of `unet.bin`, the Hugging Face URL, and
sample pictures next to the base model's. If the quality is not acceptable after the steps in "Quantization
quality", say so with the numbers: a negative result is useful too.

## VAE encoder (photos as input on the NPU models)

`tools/npu_finetune/export_vae_encoder.py` exports the SD 1.x VAE encoder (input `image` `[1,512,512,3]` NHWC in [0,1], output `latent`
`[1,64,64,4]` NHWC = latent mean × 0.18215); the usual `convert_quantize_compile.sh` (`NAME=vae_encoder`, `QUANT_EXTRA=--use_per_row_quantization`)
turns it into one context binary per chip. One encoder serves SD 1.5, SD 2.1 (byte-identical encoder) and DreamShaper 8 (0.13 % latent
difference, 66 dB once decoded). 2026-11-21 run: 32 calibration samples (14 DreamShaper 8 pictures + 2 Qualcomm demos, mirrored), ~8 min to
quantize, 42-43 MB per chip; simulator (3 samples, v73): cosine 1.0000, relative error 0.8-1.1 %; the engine reads it in
`npu_engine.cpp` (`init_encoder_model`), runs it before the other networks are loaded and frees it at once. Not run on a phone.
