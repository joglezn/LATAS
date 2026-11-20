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
