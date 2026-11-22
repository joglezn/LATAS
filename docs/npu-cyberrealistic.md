# CyberRealistic v9 on the Snapdragon NPU: plan for a separate session

Goal: add **"NPU CyberRealistic"** next to "NPU DS" (DreamShaper 8): the same Stable Diffusion 1.5 architecture, so the same speed
(a few seconds per picture), but a photorealistic fine-tune that draws people better and does not drift to the anime look.
Read `docs/npu-finetune.md` first: it is the record of how DreamShaper 8 was done, and this plan reuses every script. The SDXL
alternative (RealVisXL) is discussed in "RealVisXL as the alternative"; `docs/npu-sdxl.md` records how NPU XL was done.

Two parts, so that two sessions do not touch the same files:

- **Part A, the model (this plan's job):** convert, quantize, compile, check, package, upload to Hugging Face, document.
- **Part B, the app:** wire the new option. Left to the session that owns the app code (it needs the Android build, which is heavy
  on disk); Part A only has to deliver the URL pattern, the sizes and the numbers. Listed at the end.

## Why CyberRealistic v9

Compared on the PC (fp32, CPU, same seeds, `tools/npu_finetune/compare_photoreal.py`, 2026-11-22; three prompts, one seed each, so a
small, subjective sample): DreamShaper 8, Realistic Vision 5.1 and CyberRealistic v9 with the negative prompt `anime, cartoon,
illustration, 3d render, painting, blurry, deformed, bad anatomy, bad hands, extra fingers, lowres`, 20 steps, CFG 6.5, DPM++ 2M Karras.
CyberRealistic gave the most natural skin and light and the cleanest two-person beach scene (DreamShaper 8 and Realistic Vision tangled
arms). Two caveats: DreamShaper 8 with that negative prompt was already photographic, so part of the anime look on the phone is the
prompt (the app now adds that negative for photo requests); and the quantized NPU model will look a little worse than the fp32 one.

Constraints that make it a good target:

- **Licence**: Hugging Face `cyberdelia/CyberRealistic` declares `creativeml-openrail-m` in its metadata, while its text says
  "CreativeML Open RAIL++-M". Both allow commercial use with use restrictions, the same family as DreamShaper 8. Say so in the model
  card and use the OpenRAIL-M text (copy `LICENSE.txt` from `huggingface.co/jaygensi/dreamshaper-8-npu`). Not legal advice; the
  provenance of the merge's parts cannot be verified from outside, the same assumption as for DreamShaper 8.
- **Speed**: same graphs and shapes as SD 1.5, so the engine is unchanged (`npu_engine.cpp`, contract in `docs/npu-finetune.md`).
- **No SDXL needed**, no new engine path, and it fits the 8 Gen 2's NPU memory (the same size as DreamShaper 8).

## RealVisXL as the alternative (status after PR "NPU XL")

The first version of this plan said that SDXL on the NPU was unfinished. **That is out of date**: another session built
**"NPU XL"** (DreamShaper XL v2 Turbo on the NPU, `docs/npu-sdxl.md`, merged to `main`): three UNet parts, two text encoders, the
engine path `sd_version = 3`, 768 px, 4 steps, hosted for the four chips at `jaygensi/dreamshaper-xl-v2-turbo-npu`. So **RealVisXL V5.0
Lightning** (`SG161222/RealVisXL_V5.0_Lightning`, openrail++, photorealistic, 5 steps, CFG 1-2: the best people model we found) could be
converted with that same pipeline: no engine work, only the compute and a new app option.

What is still unknown, and decides the order of work: **nothing of NPU XL has run on a phone.** The three UNet parts are loaded
together (about 2.7 GB) and "the HTP's limit on mapped context size on v73 is the open question" (`docs/npu-sdxl.md`); the community's SDXL NPU
builds only exist for the 8 Gen 3. Rough speed, an estimate and not a measurement: about 4 times the work of an SD 1.5 pass per UNet pass
(768 px), so about 8-12 s per picture if everything stays loaded.

| | CyberRealistic v9 (this plan) | RealVisXL V5.0 Lightning (same pipeline as NPU XL) |
|---|---|---|
| Needs | the DreamShaper 8 recipe (`docs/npu-finetune.md`) | the NPU XL recipe (`docs/npu-sdxl.md`, `sdxl_parts.py`, `compile_chip.sh`, `package_sdxl.py`) |
| Compute | about 3-5 h | many hours: the three UNet quantizations took 14 / 9 / 19 min, the GPTQ shards (4.8 GB) hours, about 1.2 h to rebuild from the shards |
| Disk | about 35 GB | about 45 GB (keep the six quantized DLCs, 3.7 GB) |
| Fits on the 8 Gen 2? | yes (same size as DreamShaper 8, which runs) | **unknown**: the NPU XL phone test must say |
| People quality | best of the SD 1.5 candidates in our test | expected better (SDXL, 768 px), not tested here |
| Speed | a few seconds | probably 8-12 s if it fits |

**Order of work:** (1) the owner tests "NPU XL" on the phone (does it load, how long, how much RAM). (2) If it loads and the time is acceptable,
RealVisXL Lightning through the NPU XL pipeline is worth the extra hours and gives the best people. (3) If it does not load, or is slow,
CyberRealistic (this plan) is the safe path. The plan below is CyberRealistic's and does not depend on that test; the RealVisXL conversion
would be a separate task following `docs/npu-sdxl.md` with RealVisXL's weights, the calibration at 768 px with its own settings (5 steps,
DPM++ SDE Karras, CFG 1-2) and `RealVisXL`'s own VAE, and a new `ImageVariant` (same six files as `NPUXL`).

## Machine

Linux x86-64, Ubuntu 24.04 (Python 3.12 for the QAIRT tools), **15 GB of RAM plus 12-24 GB of swap** (the UNet quantizer peaks at
about 14 GB), 4 cores. **Check `df -h /` first.** The disk allowance counts the swap file, and it was the limit last time
(`docs/npu-finetune.md`, "Status"): **about 35 GB free are needed**, so do not install the Android SDK, NDK, Gradle or the Hexagon
SDK in this session, and delete intermediates as you go. Rough budget:

| item | size |
|---|---|
| `CyberRealistic_V9_FP16.safetensors` + the diffusers copy (save it as fp16: 2 GB) | 4 GB |
| UNet ONNX (fp32, dynamo, with external data) | 3.5-7 GB, delete after conversion |
| fp16 DLC, quantized DLC, context binary | ≈ 4 GB, keep only `*_q.dlc` and the `.bin` |
| calibration samples (96) and their fp32 references | < 1 GB |
| HF cache for the PyTorch environment (torch, diffusers) | 3-4 GB |
| swap | 12-24 GB |
| four zips for the upload | 3.7 GB |

If the disk is not enough, stop and report it instead of cutting steps; say exactly what was missing.

## Steps

All paths relative to the repository root; work in `work/`. Use branch rules of the session (do not push to `main`).

### 0. Tools (about 15 min)

```bash
git clone https://github.com/joglezn/LATAS && cd LATAS && git checkout <the branch with this file>
python3 tools/npu_finetune/fetch_qairt_tools.py ~/qairt        # only the QAIRT tools, ~260 MB download (needs softwarecenter.qualcomm.com)
#   or: bash tools/npu_finetune/setup_env.sh ~/qairt ~/qenv     # also makes the Python 3.12 venv with numpy 1.26.4 and onnx 1.18.0
python3.12 -m venv ~/tenv && ~/tenv/bin/pip install torch diffusers transformers safetensors accelerate onnx==1.18.0 onnxscript onnxruntime pillow
source tools/npu_finetune/env.sh ~/qairt ~/qenv
export HF_HUB_DISABLE_XET=1                                      # if downloads fail with "cas-server.xethub.hf.co"
fallocate -l 16G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
```

Pinned versions that matter: `numpy==1.26.4`, `onnx==1.18.0` (onnx 1.23 crashes the converter), Python 3.12 for the converter.
The environment may carry a Hugging Face write token as a network secret for `huggingface.co`: use `HF_TOKEN=<any dummy value>` with
`huggingface_hub`, the proxy replaces it (check with `HfApi().whoami()`; it must say `jaygensi`).

### 1. Get the model and make a diffusers copy

The scripts load `from_pretrained(model, subfolder=...)`, and CyberRealistic is a single checkpoint, so convert it once:

```bash
python - <<'PY'
from huggingface_hub import hf_hub_download
from diffusers import StableDiffusionPipeline
import torch
p = hf_hub_download("cyberdelia/CyberRealistic", "CyberRealistic_V9_FP16.safetensors", local_dir="work/dl")
pipe = StableDiffusionPipeline.from_single_file(p, torch_dtype=torch.float32, safety_checker=None)
pipe.save_pretrained("work/cyber", safe_serialization=True)       # fp32 diffusers folder, ~4 GB; pass --model work/cyber below
PY
```

Then pass `--model work/cyber` to every script that has `--model`. Record the file's SHA-256 in the model card. If
`CyberRealistic_V9` is gone, take the newest `*_FP16.safetensors` of the repo and say which.

### 2. Decide clip skip and check the encoders (30 min)

- **Clip skip.** Civitai (the usual source of the recommended settings) is not reachable from the build machine. Generate the same
  prompts with clip skip 1 and 2 and look:

  ```bash
  python tools/npu_finetune/compare_photoreal.py --out work/clip1 --models cyber=work/cyber --prompts-file tools/npu_finetune/prompts_people.txt
  python tools/npu_finetune/compare_photoreal.py --out work/clip2 --models cyber=work/cyber --prompts-file tools/npu_finetune/prompts_people.txt --clip-skip 2
  ```

  (the `name=spec` form takes a local diffusers folder; 16 pictures take about 30 min per setting, use `head -6` of the prompts file
  if short of time). The engine reads the **last** layer (clip skip 1). If clip skip 2 is clearly better, `export_text_encoder.py`
  must export the penultimate layer's output (with the final layer norm applied, as diffusers does for `clip_skip`): check the
  script and change it, or keep clip skip 1 and say so. Do not silently pick one.
- **Text encoder differs from base?** As for DreamShaper 8 (`docs/npu-finetune.md`, "Text encoder and clip skip"): compare per-token
  cosine and relative error against base SD 1.5's CLIP. If it differs, ship the fine-tune's own (this is the normal case).
- **VAE.** The checkpoint has a baked VAE. Its **decoder** is exported and shipped (step 6). Its **encoder** is what
  "photos as input" uses: the app has one shared encoder (`sd-vae-encoder-npu`, SD 1.5's, 0.13 % latent difference for DreamShaper 8).
  Measure it for CyberRealistic against `stable-diffusion-v1-5` (encode a few pictures with both, relative latent difference and PSNR
  after decoding: see `tools/npu_finetune/export_vae_encoder.py` and the check described in its header). Under about 0.5 % keep the
  shared one; above that, export its own with `export_vae_encoder.py --model work/cyber` and report it (the app would then need a
  per-model encoder: Part B).

### 3. Calibration data (about 25 min each set)

The negative prompt matters: half of the UNet calls use it. Use the **app's current NPU negative prompt**, now with the photo layer,
and CFG 6.5-7 (the app will use about 6.5):

```
lowres, bad anatomy, bad hands, mutated hands, poorly drawn hands, extra fingers, fused fingers, extra arms, extra legs, third arm, third leg, duplicate limbs, multiple heads, conjoined, missing fingers, too many fingers, extra limbs, malformed limbs, deformed, disfigured, poorly drawn face, ugly face, asymmetrical eyes, cross-eyed, bad proportions, long neck, cropped, out of frame, worst quality, low quality, jpeg artifacts, blurry, text, watermark, signature, anime, cartoon, illustration, 3d render, painting, drawing, sketch, cgi, semi-realistic
```

(check `ImageGenerator.NPU_NEGATIVE_PROMPT` and `RealismGuard.NEGATIVE_PHOTO` in the code; they are the source of truth and
`make_calibration.py` takes the negative prompt from its `APP_NEGATIVE`: update that constant to match.)

```bash
python tools/npu_finetune/make_calibration.py --model work/cyber --out work/calib --steps 15 --max-samples 64 --prompts-file tools/npu_finetune/prompts_people.txt
python tools/npu_finetune/make_calibration.py --model work/cyber --out work/calib_app --steps 15 --max-samples 32 --prompts-file tools/npu_finetune/prompts_app.txt --seed 2000
python tools/npu_finetune/make_calibration.py --model work/cyber --out work/heldout --steps 15 --max-samples 12 --prompts-file tools/npu_finetune/heldout_prompts.txt --seed 5000
```

`prompts_people.txt` (16 prompts: portraits, groups, hands, families, night, sport) is new and people-heavy on purpose; `prompts_app.txt`
keeps landscapes and objects in the ranges. 4.4 s per step on 4 cores. The held-out set is never used for calibration or GPTQ.

### 4. UNet: export, GPTQ, 16-bit layers, quantize, compile (about 3 h)

The v2 recipe of `docs/npu-finetune.md` ("Second iteration"), with `--model work/cyber`:

```bash
python tools/npu_finetune/export_unet_onnx.py --model work/cyber --out work/unet.onnx --tiny   # pipeline check first (seconds)
python tools/npu_finetune/export_unet_onnx.py --model work/cyber --out work/unet.onnx          # 3.5 min, ~8 GB RAM
python tools/npu_finetune/weight_sensitivity.py --model work/cyber --calib work/calib --samples 10,3 --per-layer --layers-out work/sensitive_layers.json
python tools/npu_finetune/gptq_unet.py --model work/cyber --calib work/calib --samples even --out work/gptq_keep12_unet.safetensors \
    --keep16 work/sensitive_layers.json --top 12 --overrides-out work/keep12_overrides.json
python tools/npu_finetune/export_unet_onnx.py --model work/cyber --unet-weights work/gptq_keep12_unet.safetensors --out work/full_v2/unet.onnx
cat work/calib/input_list.txt work/calib_app/input_list.txt > work/calib_merged.txt
CONV_EXTRA="--quantization_overrides $PWD/work/keep12_overrides.json" QUANT_EXTRA="--use_per_row_quantization" \
    bash tools/npu_finetune/convert_quantize_compile.sh work/full_v2/unet.onnx work/calib_merged.txt work/out_v2
```

(check each script's `--help`: some take `--model`, some read a constant; make them all use the local folder.) Quantizer: ≈ 14 GB peak and
30-50 min; the compile takes about a minute. Delete `work/unet.onnx*` and the fp16 DLC when `unet_q.dlc` exists.

**Acceptance for the UNet** (`compare_quantized.py` on the HTP simulator, held-out samples at timesteps about 299, 37 and 3, about 10 min per
call, run two in parallel): relative error against fp32 at most **about 1.5 % / 2.5 % / 4 %** (DreamShaper 8 v2 got 0.88 / 1.42 / 2.66 %).
Cosine ≥ 0.999. If worse: 30 layers at 16 bits instead of 12 (`--top 30`), more calibration samples with people, then report.

### 5. Text encoder (about 15 min)

```bash
python tools/npu_finetune/export_text_encoder.py --model work/cyber --out work/te/text_encoder.onnx --calib work/te_calib --prompts-file tools/npu_finetune/prompts_people.txt
NAME=text_encoder CONV_EXTRA="--quantization_overrides $PWD/work/te/text_encoder.overrides.json" \
    bash tools/npu_finetune/convert_quantize_compile.sh work/te/text_encoder.onnx work/te_calib/input_list.txt work/te_out
```

Acceptance: mean per-token cosine ≥ 0.99 on the simulator (DreamShaper 8: 0.991). Token ids are written as **float32**.

### 6. VAE decoder (about 45 min)

```bash
python tools/npu_finetune/export_vae_onnx.py --model work/cyber --out work/vae/vae.onnx --calib work/vae_calib --prompts-file tools/npu_finetune/vae_prompts.txt
NAME=vae QUANT_EXTRA=--use_per_row_quantization bash tools/npu_finetune/convert_quantize_compile.sh work/vae/vae.onnx work/vae_calib/input_list.txt work/vae_out
```

Acceptance: PSNR ≥ 50 dB against the fp32 decoder on two held-out pictures (DreamShaper 8: 55.8 and 53.2 dB). Qualcomm's own `vae.bin` must
**not** be used or shipped (their licence), and it is the wrong VAE for this model anyway.

### 7. Look at the result (the check that matters)

No tool chains the three binaries end to end (about 10 min per UNet call on the simulator: hours per picture). So, besides the numbers:
generate the held-out prompts in PyTorch with the fp32 model **and** with the UNet's fake-quantized weights (`weight_sensitivity.py` /
`gptq_unet.py` can write them) and compare the pictures; the quantized one should look like a slightly noisier version of the fp32 one, not
a different image. Put two or three pairs in the PR.

### 8. Other chips (about 3 min each)

The quantized DLCs do not depend on the chip: repeat only the compile (step 3 of `convert_quantize_compile.sh`) with
`SOC_ID=43 ARCH=v73` (8 Gen 2, `sm8550`), `57 v75` (8 Gen 3, `sm8650`), `69 v79` (8 Elite, `sm8750`), `87 v81` (8 Elite Gen 5, `sm8850`) for the UNet,
the text encoder and the VAE. Copy `*_q.dlc` into one folder per chip and run the script's last step (the output-newer-than-input rule
skips conversion and quantization). The simulator can run the text encoder on every chip; the UNet and VAE per chip were not simulated for
DreamShaper 8 either.

### 9. Package, model card, upload

One zip per chip, **named `cyberrealistic-npu-<sm8550|sm8650|sm8750|sm8850>.zip`** (the app will build the URL from that pattern):

```bash
mkdir -p hf && cp work/te_out/text_encoder.bin work/out_v2/unet.bin work/vae_out/vae.bin hf/    # per chip, from that chip's build
cp tools/npu_finetune/hf_model_card_cyberrealistic.md hf/README.md                              # write it first (below)
python -c "from huggingface_hub import hf_hub_download as d; [d('jaygensi/dreamshaper-8-npu', f, local_dir='hf') for f in ('LICENSE.txt','LICENSE-CLIP.txt')]"   # the two licence texts
(cd hf && zip -r ../cyberrealistic-npu-sm8550.zip text_encoder.bin unet.bin vae.bin LICENSE.txt LICENSE-CLIP.txt README.md)
```

Write `tools/npu_finetune/hf_model_card_cyberrealistic.md` from `hf_model_card.md` (DreamShaper 8's): base model
`cyberdelia/CyberRealistic` (and its V9 file name), the table of chips/zips, the contract (inputs and outputs, identical to the DreamShaper 8 one),
**the notice of the changes made** (ONNX export, w8a16 quantization with per-row weights, GPTQ, N layers at 16 bits, calibration set, compiled for
v73/v75/v79/v81), **the measured quality numbers** with the "simulator, not a phone" caveat, the licence section (OpenRAIL-M, with the card's
OpenRAIL++-M mention explained, use restrictions apply to whoever receives the files), attribution (Cyberdelia, Stable Diffusion's authors, OpenAI CLIP
MIT). Say "none of them has been run on a phone" unless someone did.

Upload to a new public repo **`jaygensi/cyberrealistic-npu`**:

```python
from huggingface_hub import HfApi, CommitOperationAdd
api = HfApi()   # HF_TOKEN=<dummy>; the proxy puts the real token
api.create_repo("jaygensi/cyberrealistic-npu", repo_type="model", exist_ok=True)
api.create_commit("jaygensi/cyberrealistic-npu", [CommitOperationAdd(path_in_repo=f, path_or_fileobj=f) for f in (
    "cyberrealistic-npu-sm8550.zip", "cyberrealistic-npu-sm8650.zip", "cyberrealistic-npu-sm8750.zip", "cyberrealistic-npu-sm8850.zip",
    "README.md", "LICENSE.txt", "LICENSE-CLIP.txt")], commit_message="Add CyberRealistic v9 for the Snapdragon NPU")
```

Verify with `HfApi().list_repo_tree` that sizes match the local files (downloads from the build machine may be blocked by its proxy; the listing is
enough). Record the SHA-256 of every file in the doc.

### 10. Document and hand back

- Fill a "Results" section at the end of this file: commands that worked, machine, time of each step, numbers (UNet table, text encoder cosine,
  VAE PSNR), sizes and SHA-256 of the binaries, the clip-skip decision and why, the VAE-encoder comparison, the Hugging Face URL, sample pictures next to
  DreamShaper 8's.
- Add the model to `docs/modelos.md` (sections 1 and 2) and to `tools/npu_finetune/README`-style notes if they exist.
- Open a pull request to `main` with the scripts, prompts, card and docs (no binaries: they live on Hugging Face). A negative result is useful too:
  if quality is not acceptable after the fallbacks in step 4, say so with the numbers.

## Part B: the app (not for the model session)

For whoever owns the app code, once the repository exists (the URL pattern is `https://huggingface.co/jaygensi/cyberrealistic-npu/resolve/main/cyberrealistic-npu-{soc}.zip`):

1. `ImageModelManager.kt`: new `ImageVariant.NPUCY` (key `npucy`, label "CyberRealistic · NPU", `fileName = "image-cyberrealistic-npu"`, `npu = true`, `npuUrl`
   with the pattern above, `approxGb ≈ 0.95`, `steps ≈ 28`, `guidance ≈ 6.5`, `licence = "CreativeML OpenRAIL-M"`) and its `selectedVariant()` mapping.
2. `NpuSupport`: nothing (same `SOC_FAMILY` mapping).
3. `activity_main.xml` + `MainActivity.kt`: a chip "NPU Cyber" (visible when the chip has a build), the `when` mappings, the status text.
4. `TelegramBotEngine.kt`: the three `when (sel.variant)` that choose the prompt style (`/imagen`, `/videop`, `/video`): `NPUCY` -> `ImagePromptStyle.DREAMSHAPER`
   (or a new photographic style: suffix `photo, soft light, highly detailed`). Check that the photo-request negative and `photo` tag logic applies.
5. If the VAE-encoder comparison in step 2 says CyberRealistic needs its own: per-variant encoder file and URL.
6. `/help`, README, `docs/modelos.md`; build, sign, and test on the phone: same prompt and seed as NPU DS, compare speed (`NPU timing` in the log) and people.

## Risks, in order

1. **Quantization quality** of a model with a different weight distribution than DreamShaper 8: the numbers in the acceptance lines tell; the fallbacks are in step 4.
2. **Clip skip**: a wrong choice costs more than the quantization (see `docs/npu-finetune.md`).
3. **Disk and RAM**: the quantizer needs the swap; stop and report if the allowance is too small.
4. **Licence wording**: keep the card's discrepancy explicit.
5. Nothing of this runs on a phone yet; say so wherever numbers from the simulator are quoted.

## Report back

In the PR: the commands that worked and the flags, the machine (RAM, swap, disk used), time of each step, the quality table (UNet at three timesteps, text encoder,
VAE PSNR), clip skip decision, encoder comparison, sizes and SHA-256 of the files, the Hugging Face URL, and the picture pairs. If something blocks
(a tool, a quota, a licence doubt), stop and say what, instead of working around it.
