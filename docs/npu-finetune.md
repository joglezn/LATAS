# A fine-tuned Stable Diffusion 1.5 for the Snapdragon NPU

Goal: run a fine-tune of SD 1.5 (first candidate: **DreamShaper 8**, which draws better faces, hands and
anatomy than the base model) on the phone's NPU, as a new "NPU DreamShaper" option next to "NPU 1.5". Qualcomm
only publishes the base model, so the UNet has to be converted, quantized and compiled for the NPU ourselves.

This file is the hand-over for a separate working session. Read all of it before starting.

## What is already known and what is not

**Checked** (on the machine where this was written, Ubuntu 24.04, Python 3.12, 15 GB RAM):
- The QAIRT 2.51 tools run there: `qairt-converter` (ONNX → DLC), `qairt-quantizer` (w8a16, with calibration
  data) and `qnn-context-binary-generator` (DLC → HTP context binary for Hexagon v73). The generator was
  also used for real to make the Real-ESRGAN upscaler binaries that ship in the app.
- A **random tiny UNet** with the right inputs and output went through the whole chain with the scripts in
  `tools/npu_finetune/`: export → convert (fp16) → quantize (w8a16, per-channel, 4 calibration samples) →
  compile (v73) → a 6 MB `unet.bin`.

**Not checked** (this is the work):
- The full-size UNet (860 M parameters) through the same chain: memory and time of the quantizer and of the
  HTP compiler, and whether it fits in RAM (the compiler may need 32 GB or more).
- **Quality of the quantized model.** Qualcomm's own w8a16 export uses AIMET with hand-tuned settings; the
  SDK's post-training quantizer may leave artifacts. This is the real risk: only a picture shows it.
- That the produced `.bin` loads in the app (`npu_engine.cpp`) and runs on the NPU. Nothing can be tested
  without the phone.
- Whether DreamShaper's text encoder matters (see "Text encoder and clip skip").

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

Linux x86-64, **Ubuntu 24.04 recommended** (the SDK supports Python 3.10 on 22.04 and 3.12 on 24.04), **32 GB RAM
or more** if you can, ~40 GB of disk free, a few hours. No GPU needed. The conversion does not need the phone.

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
- For the export step you also need a PyTorch environment: `pip install torch diffusers transformers
  safetensors onnx==1.18.0 onnxscript` (CPU torch is enough). Keep it separate from `qenv`.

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
  the axes and reshapes the timestep, so a big error means the export went wrong.
- DreamShaper 8: `Lykon/dreamshaper-8`, licence CreativeML OpenRAIL-M (commercial use allowed with its
  use restrictions; keep the licence text with anything you distribute).

## Step 2: calibration data

Post-training quantization needs real inputs. This records every UNet call of DreamShaper's own pipeline
(DPM++ 2M Karras, CFG 7.5, like the app):

```bash
python tools/npu_finetune/make_calibration.py --model Lykon/dreamshaper-8 --out work/calib --steps 20 --max-samples 64
```

- About an hour on 4 CPU cores. It writes raw float32 files, the fp32 reference output of each call
  (`*_ref.raw`) and `input_list.txt`. Use `--prompts-file` with 20-40 varied prompts of your own (portraits,
  landscapes, anime, interiors, text-free); samples from more timesteps and more content make the 16-bit
  ranges more reliable. Include prompts like the ones people send the bot.
- The calibration embeddings come from DreamShaper's own text encoder, while the app will use Qualcomm's
  base text encoder: close but not identical (see below).

## Step 3: convert, quantize, compile

```bash
bash tools/npu_finetune/convert_quantize_compile.sh work/unet.onnx work/calib/input_list.txt work/out
```

It runs `qairt-converter` (fp16 weights), `qairt-quantizer` (8-bit per-channel weights, 16-bit activations,
percentile calibration) and `qnn-context-binary-generator` for soc 43 / v73. Set `SOC_ID=57 ARCH=v75` (8 Gen 3)
or `SOC_ID=69 ARCH=v79` (8 Elite) for other chips; the app's supported chip list is in `NpuSupport.kt`.

Things that can go wrong:
- **Graph name.** The generator needs the graph name in `htp.json`; the script assumes `unet`. If it says the
  graph is not found, read the real name from the converter's log or with `qnn-context-binary-utility`.
- **Memory / time of the quantizer.** It runs the calibration set on the QAIRT CPU backend. If it is too slow
  or runs out of memory, use fewer samples (`--max-samples 24`).
- **Memory of the HTP compiler.** Compiling a whole UNet can need far more than 15 GB. Try `"O": 2` instead of
  3 in `htp.json`, or a machine with 64 GB. Qualcomm's cloud compiles it, so the work is feasible, only heavy.
- The line `unexpected GraphHtpSettings option 66` is harmless; the binary is written anyway.

## Step 4: quantization quality (the part that decides everything)

Check the numbers **before** touching the phone. Run the quantized DLC on the x86 CPU backend over the
calibration samples (`qnn-net-run` with `libQnnCpu.so`; `fetch_qairt_tools.py` downloads both. This comparison is not
scripted or tested yet: write it, it is short) and compare each output with the
`*_ref.raw` file: cosine similarity and relative error, per timestep. Rough targets (not measured): cosine
> 0.99 on every sample; look at the worst timesteps (very high and very low noise).

If the error is high or the pictures show artifacts (colour casts, noise, burnt highlights, blotches):
1. More and better calibration data (Step 2), `--act_quantizer_calibration` `percentile` vs `min-max`,
   `--percentile_calibration_value` 99.99-99.9999.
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
  (clip skip 1). Many fine-tunes were also trained with their own text encoder, and some recommend clip skip 2.
  Read the model card of the fine-tune. With the base encoder the pictures can differ slightly from what the
  checkpoint's authors show, usually not much.
- If the fine-tune needs clip skip 2 or its own encoder, the text encoder must be converted too (a CLIP
  text transformer: input `[1, 77]` int32 token ids, output `[1, 77, 768]`). That is the same chain with a
  smaller model; its quantization is easier (Qualcomm quantizes it as w8a16 as well). Check the shapes the
  engine checks in `npu_engine.cpp` (`te.inputs[0]->elements == 77`, output `77 * dim`).

## Packaging

The app downloads a zip, unpacks the `.bin` files it finds (folders are flattened) into
`image-<variant>-npu/` and requires `text_encoder.bin`, `unet.bin` and `vae.bin`, each over 1 MB
(`ImageModelManager.unzipModel`). So:

```bash
# Qualcomm's SD 1.5 for this chip, for text_encoder.bin and vae.bin
curl -LO https://qaihub-public-assets.s3.us-west-2.amazonaws.com/qai-hub-models/models/stable_diffusion_v1_5/releases/v0.66.0/stable_diffusion_v1_5-qnn_context_binary-w8a16-qualcomm_qcs8550_proxy.zip
unzip stable_diffusion_v1_5-qnn_context_binary-w8a16-qualcomm_qcs8550_proxy.zip -d base
mkdir pkg && cp base/*/text_encoder.bin base/*/vae.bin pkg/ && cp work/out/unet.bin pkg/ && (cd pkg && zip -r ../dreamshaper8-qcs8550.zip .)
```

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
