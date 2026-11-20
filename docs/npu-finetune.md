# A fine-tuned Stable Diffusion 1.5 for the Snapdragon NPU

Goal: run a fine-tune of SD 1.5 (first candidate: **DreamShaper 8**, which draws better faces, hands and
anatomy than the base model) on the phone's NPU, as a new "NPU DreamShaper" option next to "NPU 1.5". Qualcomm
only publishes the base model, so the UNet has to be converted, quantized and compiled for the NPU ourselves.

This file started as the hand-over for a separate working session; it now also records what that session found.
Read all of it before starting.

## Status (first full run, 2026-11-19)

Machine: Ubuntu 24.04, Python 3.12, 4 cores, **15 GB RAM + a 24 GB swap file**, ~20 GB of disk used.

**Done and checked:**
- **Full-size DreamShaper 8 UNet through the whole chain** → `unet.bin` of 874 MB (Qualcomm's base one: 880 MB).
  Same inputs and output as Qualcomm's binary: three `UFIXED_POINT_16` inputs (`[1,64,64,4]`, `[1,1]`,
  `[1,77,768]`), one `UFIXED_POINT_16` output `[1,64,64,4]` (dumped with `qnn-context-binary-utility`).
- **DreamShaper's own text encoder** converted too → `text_encoder.bin` of 163 MB (`int32 [1,77]` in,
  `UFIXED_POINT_16 [1,77,768]` out, like Qualcomm's). It is needed: see "Text encoder and clip skip".
- **Quality on the x86 HTP simulator** (`compare_quantized.py`, which runs the real context binary), against
  the fp32 model on real calibration inputs, with Qualcomm's own binaries against base SD 1.5 fp32 as the
  yardstick. Numbers in "Step 4".
- The package `dreamshaper8-qcs8550.zip` (841 MB: our `text_encoder.bin` and `unet.bin`, Qualcomm's `vae.bin`).

| step | time | peak RAM |
|---|---|---|
| export UNet (dynamo, 3.4 GB ONNX + external data) | 3.5 min (+ download) | ~8 GB |
| calibration, 16 prompts × 15 steps = 480 UNet calls, 64 kept | 19 min (4.4 s per step) | ~6 GB |
| `qairt-converter` (UNet) | 3 min | ~3 GB |
| `qairt-quantizer` (UNet, 64 samples, ~25 s each on the CPU backend) | 29-35 min | **13.9 GB + 1.4-3 GB swap** |
| `qnn-context-binary-generator` (UNet, O3) | ~1 min | small |
| text encoder: export + convert + quantize + compile | ~2 min | small |
| HTP simulator, one UNet call | ~10 min alone, ~25 min with two in parallel | ~1 GB |

The quantizer was OOM-killed once at 14 GB with another 4 GB process running; alone, with swap, it passed.
**Without a swap file, 16 GB of RAM is not enough**: `fallocate -l 24G /swapfile && chmod 600 /swapfile &&
mkswap /swapfile && swapon /swapfile`. The HTP compiler, feared to be the heavy step, was the light one.

**Not done** (needs the phone or an account):
- Loading the binaries in the app and running them on the NPU; pictures. The simulator numbers are good, but
  only a picture on the phone settles it (see "Testing on the phone").
- Hosting the zip (Hugging Face) and the app variant ("Wiring it into the app").
- Other chips: only soc 43 / v73 (Snapdragon 8 Gen 2) was built. Others are one more compile each
  (`SOC_ID`/`ARCH`, plus Qualcomm's `vae.bin` for that chip).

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
- `text_encoder.bin` and `vae.bin` can be Qualcomm's (see "Packaging"). Keep them for the first attempt.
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
python tools/npu_finetune/make_calibration.py --model Lykon/dreamshaper-8 --out work/calib --steps 15 --max-samples 64 --prompts-file work/prompts.txt
```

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

If the error is high or the pictures show artifacts (colour casts, noise, burnt highlights, blotches):
1. More and better calibration data (Step 2), `ACT_CALIB` `min-max` vs `percentile` (with
   `--percentile_calibration_value` 99.99-99.9999).
2. `--act_quantizer_schema` / `--param_quantizer_schema`: try `symmetric`; keep `--use_per_channel_quantization`.
3. Keep the sensitive layers in 16-bit float: `--enable_float_fallback`, or a `--quantization_overrides` JSON that
   leaves the attention softmax, the normalisation layers and the first and last convolutions unquantized.
   Look at `--dump_encoding_json` to see which tensors have a huge range.
4. `--use_aimet_quantizer` and `--apply_algorithms` (see `qairt-quantizer --help`) enable the SDK's AIMET-based
   path and algorithms such as cross-layer equalization; they are what Qualcomm's exports rely on. Untested.
5. A pure fp16 UNet (no quantization: `qnn-context-binary-generator` on the converter's DLC) is a way to check
   that the rest of the chain is right: it is bigger (1.7 GB) and slower on the NPU, but it removes
   quantization from the equation. If fp16 gives good pictures and w8a16 does not, the problem is calibration.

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
      --calib work/te_calib --prompts-file work/prompts.txt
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
(`ImageModelManager.unzipModel`). So:

```bash
# Qualcomm's SD 1.5 for this chip, for vae.bin (DreamShaper 8 uses the standard SD 1.5 VAE)
curl -LO https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/stable_diffusion_v1_5/releases/v0.66.0/stable_diffusion_v1_5-qnn_context_binary-w8a16-qualcomm_qcs8550_proxy.zip
unzip stable_diffusion_v1_5-qnn_context_binary-w8a16-qualcomm_qcs8550_proxy.zip -d base
mkdir pkg && cp base/*/vae.bin pkg/ && cp work/out/unet.bin work/te_out/text_encoder.bin pkg/ && (cd pkg && zip -r ../dreamshaper8-qcs8550.zip .)
```

First run (soc 43 / v73): an 841 MB zip. SHA-256 of its files:
- `text_encoder.bin` (163 033 088 bytes): `32e82db4be9e5e440df41d9171014e9fda9820964c1af344d46a0487fb7bead3`
- `unet.bin` (873 877 504 bytes, min-max): `f34a2ce097b58078fab621ecdab61f65a6cf9b698876fc6c0a8def692ed04c59`
- `vae.bin` (Qualcomm's): `00055ed2854e26e7feb18d0ff191b2fe4cfa8ea69791b635c88aff1920290ae6`

Neither `Lykon/dreamshaper-8` nor `stable-diffusion-v1-5` has a licence file to copy: add the CreativeML
OpenRAIL-M text to the zip and to the hosting repo by hand.

(Qualcomm's binaries are redistributable under the licence shown on their model card; check it before
hosting them. The ones in the zip are for the Snapdragon 8 Gen 2 only: one zip per chip.)

**Hosting.** The model is about 1.1-1.4 GB: too big for the repository (100 MB per file) and for a normal GitHub
commit. Upload the zip to a **Hugging Face model repo** (or a GitHub release asset, up to 2 GB) and use the
direct download URL. Add the DreamShaper licence text next to it.

## Wiring it into the app

(Do this only after a first picture looks right on the phone, using the model files copied by hand into
`Android/data/com.localai.latas/files/models/image-npu-ds/` — the folder name is `ImageVariant.fileName`.)

1. `image/ImageModelManager.kt`: a new `ImageVariant` (e.g. `NPUDS`, key `npuds`, `npu = true`, `sdVersion = 1`,
   steps around 30-40, guidance 7.5, `approxGb ≈ 1.2`), copying `NPU`. `downloadUrl(v)` currently uses
   `NpuSupport.modelUrl(v.sdVersion)` for every NPU variant: give the variant its own per-chip URLs (a map
   chip → URL) instead.
2. `MainActivity.kt` / `activity_main.xml`: one more chip (`btnImgNpuDs`) and its mapping in `chipFor` and
   the listeners; `selectedVariant()` needs the new key.
3. `README.md` and the `/help` text if the options change.
4. The engine needs no change if the contract above holds.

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
