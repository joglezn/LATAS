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

(check `ImageGenerator.NPU_NEGATIVE_PROMPT` in the code; note: the photo layer `RealismGuard.NEGATIVE_PHOTO` mentioned below was REMOVED from the app on 2026-11-22 at the owner's request, the app only adds anatomy and unrequested-object negatives; the calibration is unaffected because CLIP never saw that layer, and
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

## Part B: the app (done in the follow-up PR, unbuilt; see the end of this file)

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

## Results (Part A done, 2026-11-22)

**Status: converted, checked on the x86 HTP simulator, hosted. Nothing has run on a phone.** Every quality number below comes from Qualcomm's
simulator (or from PyTorch on the PC); no speed was measured. Hugging Face: **https://huggingface.co/jaygensi/cyberrealistic-npu** (public,
CreativeML OpenRAIL-M, commit `414003e`). The app's URL pattern from Part B works as written:
`https://huggingface.co/jaygensi/cyberrealistic-npu/resolve/main/cyberrealistic-npu-{sm8550|sm8650|sm8750|sm8850}.zip`.

### Machine and time

Ubuntu 24.04 container, 4 cores, 15 GB RAM + a 14 GB swap file, disk allowance 56 GB free at the start (the swap file counts); about 41 GB were in use at the
peak, so ~16 GB stayed free. Python 3.12 (QAIRT 2.51 tools, `numpy 1.26.4`, `onnx 1.18.0`) and a separate torch environment (PyPI torch with its CUDA
libraries: the CPU wheel index `download.pytorch.org` is blocked by the proxy; deleting the CUDA libraries breaks the import, so they stay, 5.6 GB).
Wall-clock times, several steps ran at the same time and slowed each other down where noted:

| step | time | notes |
|---|---|---|
| tools (`setup_env.sh`, torch env, swap) | ~15 min | |
| checkpoint download + diffusers copy (fp16, 2.0 GB) | 2.4 min | |
| clip skip 1 and 2 pictures (6 prompts each, 20 steps) | 13 + 13 min | |
| calibration: 64 + 32 + 12 samples | 49 min | 4.4-7 s per step |
| `weight_sensitivity.py --per-layer` | 31 min | |
| `gptq_unet.py` (32 samples, 9 passes) | 22 min | |
| UNet ONNX export (dynamo, 3.4 GB) | 47 s | |
| convert + quantize (96 samples, per-row, 12 layers at 16 bits) + compile | 45.5 min | RAM full (13-14 GB) with 1-2 GB of swap |
| text encoder: export + convert + quantize + compile | 2 min | |
| VAE: 25 calibration latents + convert + quantize + compile | 80 min | latents slowed by simulator runs in parallel |
| simulator: UNet (one sample) | 18 min alone, 33 min with other jobs | |
| simulator: text encoder (10 samples) | 3.4 min | |
| simulator: VAE (one picture) | ~25 min alone, 36 min with other jobs | |
| other chips: compile of UNet + text encoder + VAE | ~2-3 min per chip | |
| zips + upload (3.7 GB) | 1 min | |

### Deviations from the plan (honest list)

1. **`compare_photoreal.py` needed a fix** for clip skip 2: the installed `transformers` has no `CLIPTextModel.text_model`, which diffusers' own
   `clip_skip` path uses. The script now computes the hidden state `clip_skip` layers from the end, applies the final layer norm (as diffusers does) and passes `prompt_embeds`.
2. **Top-12 sensitive layers contained one linear layer** (`up_blocks.1.attentions.1...attn2.to_v`, rank 10). `gptq_unet.py` refuses it (the converter
   override can name only convolutions). I kept the **12 most sensitive convolutions** (`work/sensitive_conv_layers.json`: the list filtered to `Conv2d`),
   21.9 M parameters (DreamShaper: 22 M). The first GPTQ attempt on the unfiltered list stopped at once with that message; the sensitivity ranking was reused, not rerun.
3. **I skipped the plain full-weights UNet export** (`work/unet.onnx`, 7 GB of disk): only the GPTQ-weighted export is used. The `--tiny` pipeline check was run.
4. **Clip skip pictures: 6 prompts per setting** (`head -6`), not 16.
5. **`make_calibration.py` `APP_NEGATIVE`** now holds the plan's string. CLIP keeps 77 tokens and the string has 134 (the old constant: 167), so the 77-token
   prefix, which is what the UNet sees, is the same as before. See "Finding for Part B" below.
6. VAE PSNR was measured on two **new** latents (held-out prompts 1 and 4 of `heldout_prompts.txt`, seed 9000), not in the calibration set. The text encoder numbers use calibration prompts
   (as for DreamShaper 8): they are a sanity check of the conversion, not a generalisation test.

### Clip skip: decision is **1** (kept)

6 prompts of `prompts_people.txt`, fp32, same seeds, DPM++ 2M Karras, 20 steps, CFG 6.5. Top row clip skip 1, bottom row clip skip 2
(`docs/npu-cyberrealistic-clipskip.jpg`):

![clip skip 1 above, 2 below](npu-cyberrealistic-clipskip.jpg)

Both are good photographs. Clip skip 2 followed "freckles and green eyes" more naturally (clip skip 1 drew a macro of the eye) and gave a more relaxed café
picture; clip skip 1 followed "with a beard" and the elderly woman's "wrinkles" more literally and is a bit more contrasty. **Neither is clearly better**, six pictures are a
small subjective sample, so per the plan: the engine reads the last layer (clip skip 1) and `export_text_encoder.py` is unchanged. If someone wants clip skip 2,
it needs the penultimate hidden state plus the final layer norm in the export and a new calibration.

### Encoders against base SD 1.5 (`compare_base_encoders.py`, fp32)

- **Text encoder differs from base:** per-token cosine 0.947 mean (worst prompt 0.920), relative error 0.31 (max 0.39), 16 prompts, BOS left out. The weights are not
  identical, so the fine-tune's own encoder is shipped (the normal case).
- **VAE encoder is bit-identical to SD 1.5's** (relative weight difference 0 in every tensor; latent difference 0.000 %, decoded PSNR 99 dB cap on 6 pictures). The shared
  `sd-vae-encoder-npu` is correct for CyberRealistic: **no per-model encoder needed**, Part B item 5 does not apply. The decoder is different (it is the checkpoint's own
  and is the one shipped).

### UNet (simulator, v73, held-out samples never used for calibration or GPTQ)

Relative error against the fp32 model (`compare_quantized.py work/out_v2/unet.bin work/heldout --samples 1,7,9`):

| timestep | 299 | 37 | 3 |
|---|---|---|---|
| **CyberRealistic v9, v2 recipe** | **0.99 %** | **1.59 %** | **2.73 %** |
| acceptance in the plan | ≤ 1.5 % | ≤ 2.5 % | ≤ 4 % |
| DreamShaper 8 v2 (for reference) | 0.88 % | 1.42 % | 2.66 % |

Cosine 1.0000 / 0.9999 / 0.9996 (≥ 0.999: passes); max abs error 0.109 / 0.073 / 0.055. One sample per timestep: a small sample, same size as DreamShaper's. The fallbacks of
step 4 (30 layers at 16 bits, more people samples) were **not needed**. Weight-only estimate before GPTQ (per-row round-to-nearest, no layers at 16 bits): 1.86 % / 2.68 % at t = 299 / 37.

### Text encoder (simulator)

10 prompts of `prompts_people.txt` (calibration prompts): mean cosine **0.9937**, worst 0.9881, relative error 0.09-0.15 (plan: ≥ 0.99; DreamShaper 8: 0.991, worst 0.986).
On v75 / v79 / v81 (4 prompts each): the same numbers as v73 (mean 0.9928, worst 0.9881 for those 4), as for DreamShaper.

### VAE decoder (simulator, v73)

PSNR against the fp32 decoder: **52.7 dB** (mean error 0.36/255, max 17/255) and **59.4 dB** (0.18/255, max 8.7/255) on two held-out pictures (plan: ≥ 50 dB;
DreamShaper 8: 55.8 and 53.2). Qualcomm's `vae.bin` was not used.

### Looking at the result (step 7)

No tool chains the three binaries, so this is the weight-quantization part only, in PyTorch (`tools/npu_finetune/compare_fakequant.py`): the fp32 UNet against the UNet
with the GPTQ-baked weights (the 8-bit grid of 201 layers; the 12 kept layers and the 69 layers GPTQ skips stay fp32; activations fp32, where the binary uses 16 bits), three held-out prompts, app negative
prompt, same seeds, 20 steps, CFG 6.5. Left fp32, right quantized weights (`docs/npu-cyberrealistic-fp32-vs-q.jpg`):

![fp32 left, quantized weights right](npu-cyberrealistic-fp32-vs-q.jpg)

Same pictures, same composition, small changes in fine detail (textures, a few edges): mean absolute pixel difference 19.5 / 11.6 / 11.5 out of 255 for the grandmother, the piano
hands and the corgi. Not a different image. This approximates the binary; it is not the binary, and nothing says how it looks on the phone.

### Files, sizes and SHA-256 (v73 binaries are the build that was simulated)

| file | bytes | SHA-256 |
|---|---|---|
| `CyberRealistic_V9_FP16.safetensors` (source, from `cyberdelia/CyberRealistic`) | 2 132 651 162 | `22c789604729ed346f745497b99eb62df116e7b50f671e4edf4058d382b0a235` |
| sm8550 `text_encoder.bin` | 163 033 088 | `0f6f519e373c890a6c337011da4d6c5414f68b69d8bc4e0494e71fc128827e6f` |
| sm8550 `unet.bin` | 895 795 200 | `ffb5505b815af3c7e10d17aaaea4b3d1acee5f0dc564ff0e9476f234ff3e0311` |
| sm8550 `vae.bin` | 64 626 688 | `db68c7640d79e3615fcb4f135661f6ed002c9ff7cd8bc148722faf5f002fc8e9` |
| sm8650 `text_encoder.bin` | 163 033 088 | `505b2d219563f360293f9de5840d9ef65dcc32350bb9312ac74c5ebe64fb98b3` |
| sm8650 `unet.bin` | 898 048 000 | `a432dac064422cfdcf1ac2e605efc20afd64bd9369a8d86af748b06df061cdad` |
| sm8650 `vae.bin` | 64 552 960 | `3bb5153f9ea9a24ad4b12cbce65e9ff6c4effedfc1959dade045b22615134539` |
| sm8750 `text_encoder.bin` | 163 065 856 | `8101e9464b61965210313389c0cc115deebab8564886f1f2569c29bb194f315a` |
| sm8750 `unet.bin` | 898 142 208 | `36f081cdd81056cee6f3d945e14bfa6a8e6cbdf774e136102742ca9c828ac159` |
| sm8750 `vae.bin` | 64 114 688 | `497e00c81ba85c51ada1575c09e8153b0c057f8721df554371e3f6ca2a11ef68` |
| sm8850 `text_encoder.bin` | 163 078 144 | `b3098f8cbe50b1bedc2a04013eb4c917af7a7cbd8763205dd0010ce13b447f32` |
| sm8850 `unet.bin` | 898 924 544 | `c34803658d182c5601e03ed595c205b9eb5ece00ce4d9ccdcb3a570f2360e9b9` |
| sm8850 `vae.bin` | 65 097 728 | `50d03fc4216b394249d1f1f3af66adebd504a0b4b73a7b0b1c822104c16a0782` |

| zip on Hugging Face | chip | bytes | SHA-256 |
|---|---|---|---|
| `cyberrealistic-npu-sm8550.zip` | 8 Gen 2, v73 | 919 227 654 | `38c6c75df4f3dac7978cc3e0c17af54c1996e0b778f9fe8b20771b9ddc5d6145` |
| `cyberrealistic-npu-sm8650.zip` | 8 Gen 3, v75 | 919 787 115 | `30cbb978ff0d32ea4c5a0b10c7f96e85e676fc0e1e8c7e091456504935fd56ba` |
| `cyberrealistic-npu-sm8750.zip` | 8 Elite, v79 | 920 169 098 | `88fe2b04d1aed245a7a54c97afac2f0cc66ee7fe1563ea9734153cebefa310cb` |
| `cyberrealistic-npu-sm8850.zip` | 8 Elite Gen 5, v81 | 920 848 806 | `2cd0258f237540f93e7dccb352f264b3ee570d345c57d284828e89b0100d2023` |

Each zip: the three `.bin`, `LICENSE.txt`, `LICENSE-CLIP.txt` (both copied from `jaygensi/dreamshaper-8-npu`) and `README.md` (the card,
`tools/npu_finetune/hf_model_card_cyberrealistic.md`). The repo also holds the card, the two licence files, and the LATAS licence/notice files the card refers to. The upload listing sizes
(`list_repo_tree`) match these byte counts; downloads were not re-hashed. The repo's `README.md` was updated afterwards (commit `0920350`: settings it was checked with, negative-prompt length); the `README.md`
*inside* the four zips is the earlier version, so the zip hashes above did not change. UNet sizes are within 0.5 % of DreamShaper's (895.8 MB at v73).
`unet.bin` input/output tensors were not dumped with `qnn-context-binary-utility` this time; the graph comes from the same export wrapper, converter and flags as DreamShaper 8's.

### Commands that worked (all from the repository root, `source tools/npu_finetune/env.sh ~/qairt ~/qenv`, `HF_TOKEN=<dummy>`)

```bash
bash tools/npu_finetune/setup_env.sh ~/qairt ~/qenv; python3.12 -m venv ~/tenv && ~/tenv/bin/pip install torch diffusers transformers safetensors accelerate onnx==1.18.0 onnxscript onnxruntime pillow huggingface_hub
fallocate -l 14G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
# step 1 as in the plan, saved as fp16 (torch_dtype=torch.float16): every script reloads it with torch_dtype=float32, which is lossless
python tools/npu_finetune/compare_photoreal.py --out work/clip1 --models cyber=work/cyber --prompts-file work/people6.txt          # 6 first prompts
python tools/npu_finetune/compare_photoreal.py --out work/clip2 --models cyber=work/cyber --prompts-file work/people6.txt --clip-skip 2
python tools/npu_finetune/compare_base_encoders.py --model work/cyber --images work/clip1
python tools/npu_finetune/make_calibration.py ...   # the three commands of step 3, unchanged
python tools/npu_finetune/weight_sensitivity.py --model work/cyber --calib work/calib --samples 10,3 --per-layer --layers-out work/sensitive_layers.json
# filter work/sensitive_layers.json to Conv2d modules -> work/sensitive_conv_layers.json (see deviation 2), then:
python tools/npu_finetune/gptq_unet.py --model work/cyber --calib work/calib --samples even --out work/gptq_keep12_unet.safetensors \
    --keep16 work/sensitive_conv_layers.json --top 12 --overrides-out work/keep12_overrides.json
python tools/npu_finetune/export_unet_onnx.py --model work/cyber --unet-weights work/gptq_keep12_unet.safetensors --out work/full_v2/unet.onnx
CONV_EXTRA="--quantization_overrides $PWD/work/keep12_overrides.json" QUANT_EXTRA="--use_per_row_quantization" \
    bash tools/npu_finetune/convert_quantize_compile.sh work/full_v2/unet.onnx work/calib_merged.txt work/out_v2
# text encoder, VAE: as steps 5 and 6.  Other chips: bash tools/npu_finetune/compile_chip.sh <x>_q.dlc <graph> <soc> <arch> work/chips/<chip>
python3 tools/npu_finetune/compare_quantized.py work/out_v2/unet.bin work/heldout --samples 1,7,9     # (run 1,7 and 9 as two processes)
python tools/npu_finetune/compare_fakequant.py --model work/cyber --weights work/gptq_keep12_unet.safetensors --out work/fq \
    --prompts-file tools/npu_finetune/heldout_prompts.txt --only 0,3,4
```

Pitfall met: a background wait loop is stopped after 30 minutes by the tool, but the job started with `nohup` keeps running; poll the result files instead.

### Finding for Part B (not fixed here)

The app builds the NPU negative prompt as `NPU_NEGATIVE_PROMPT, NEGATIVE_ALWAYS, NEGATIVE_REALISTIC, <user's negative incl. NEGATIVE_PHOTO>`. CLIP reads 77 tokens
and `NPU_NEGATIVE_PROMPT` alone is about 110 tokens, so **the photo layer (`anime, cartoon, illustration, ...`) added to photo requests never reaches the model**
(unless the engine tokenises differently: not checked in `npu_engine.cpp`). For photo requests the photo layer would have to go first, or the default be shortened. The
calibration here used the same 77-token prefix the app sends, so the quantization is not affected.

### What is not known

- Whether the binaries load and run on any phone, their speed (should equal DreamShaper 8's: same graphs, 895.8 MB `unet.bin`) and how the pictures look.
- UNet and VAE on v75 / v79 / v81 were compiled but not simulated.
- The quality numbers rest on 3 UNet samples, 2 VAE pictures and 10 text-encoder prompts.
- The licence wording discrepancy of the source repo (metadata `creativeml-openrail-m`, text "OpenRAIL++-M") is stated in the card; not legal advice.

## Part B: what was done in the app (follow-up branch `cyberrealistic-npu-part-b`)

Added, mirroring NPU DS: `ImageVariant.NPUCY` (key `npucy`, "CyberRealistic · NPU", folder `image-cyberrealistic-npu`, ≈ 0.95 GB, 28 steps, CFG 6.5, OpenRAIL-M, `npuUrl` with the
`{soc}` pattern) and its `selectedVariant()` mapping; the chip "NPU Cyber" (`btnImgNpuCy`) in `activity_main.xml` with its visibility, selection, `chipFor` and status-text entries in
`MainActivity.kt`; the three prompt-style choices in `TelegramBotEngine.kt` (`/imagen`, `/video`, slides) use a new `ImagePromptStyle.PHOTO` (tag list, photographic by default, suffix "best quality, highly detailed",
no medium word so a drawing request is not contradicted); README and `docs/modelos.md`. Unchanged on purpose: `NpuSupport` (same `SOC_FAMILY` mapping), the engine, the shared VAE encoder (identical to
CyberRealistic's), the licence notice before the download (it reads `ImageVariant.licence`).

**Not built, not run.** The Android SDK does not fit the build machine's disk, so none of this was compiled; the edits are small and copy the NPU DS ones one to one. First thing to do: build, then on a phone
compare against NPU DS with the same prompt and seed: `NPU timing` in the log (tag `LATAS_NPU`) and people.

## NPU negative prompt: order and length (follow-up commit)

**The problem, measured.** The engine keeps BOS + 75 tokens (`clip_tokens` in `npu_engine.cpp`). The app's old negative was `NPU_NEGATIVE_PROMPT` (116 tokens by itself), then the "always" layer (31), the
"realistic" layer (16), then the user's text (with the photo layer, 21 tokens, appended to it). With CLIP's own tokenizer: the model saw only up to `…poorly drawn face`. **Never reached the model:** the rest of the default
(`ugly face … worst quality, low quality, jpeg artifacts, blurry, text, watermark, signature`), both layers, the photo layer, and **the user's own negatives** (`--neg`, the text model's "sin gente"). (An earlier note in this file said
the cut fell a few tags later; the measured cut is at token 75, "poorly drawn face".)

**The change** (`image/NegativePrompt.kt`, used by `ImageGenerator`'s NPU path):
1. the user's part first (their negatives, the text model's, then the photo layer), capped at 45 estimated tokens so it cannot push the default out;
2. then a **short default** of 47 real tokens (was 116), ordered by importance: `lowres, worst quality, low quality, blurry, bad anatomy, bad hands, extra fingers, missing fingers, extra limbs, deformed, disfigured, poorly drawn face, text, watermark, jpeg artifacts, fused fingers`
   (dropped as redundant: the repeated `extra arms, extra legs`, `mutated hands`, `poorly drawn hands`, `third arm/leg`, `duplicate limbs`, `multiple heads`, `conjoined`, `too many fingers`, `malformed limbs`, `ugly face`, `asymmetrical eyes`, `cross-eyed`, `long neck`, `cropped`, `out of frame`, `signature`);
3. then the "always" and "realistic" layers in the room that is left; whole tags only, repeats (case-insensitive) dropped.
Token counts are estimated as `ceil(1.5 × words) + 1` per tag: on 90 typical tags it runs 0.8 above CLIP's real count on average (never more than 2 above or 1 below), and the budget (90 estimated units) comes to 64-71 real tokens in the
cases tried (photo; photo + user negative; non-photo; long user negative; limit 75), all whole tags, with `worst quality`, `blurry`, `text`, `watermark` and the photo layer all inside.
`tools/npu_finetune/compare_negative.py` re-implements it for the PC. The Kotlin was not compiled (no Android SDK here); the Python mirror is what was tested.

**Pictures, honestly.** CyberRealistic fp32, same seeds, old (left) against new (right), four prompts (`docs/npu-negative-old-vs-new.jpg`): no visible regression, hands included (the shorter default has fewer hand terms).
It does **not** show the benefit: in the two cases where the user's negative had something to avoid (`people, boats`; `cars, people`) the old negative did not draw them either. Four pictures are a small sample; the argument
for the change is the token count above, not these images.

![old left, new right](npu-negative-old-vs-new.jpg)

**Caveats.** (1) It changes the negative of **every** NPU model (NPU 1.5, 2.1, DS, Cyber), not only Cyber. (2) The binaries were calibrated with the old 75-token prefix as negative; the new negative's embeddings differ a little
(the UNet's 16-bit activations were calibrated on varied prompts, so a small shift is expected to be harmless, but it was not measured on the simulator). (3) Nothing was run on a phone: compare old and new on the
same prompt and seed there. (4) The positive prompt was never affected (`ImagePrompt.kt` keeps it to about 75 tokens). (5) The non-NPU path (`NEGATIVE_PROMPT`, short) is unchanged.

**Superseded:** the next paragraph (the old "Open, not changed" note) describes the situation before this change.

**Open, not changed:** the photo-negative layer is cut off by the engine's 77-token limit (`npu_engine.cpp`, "truncate like the original tokenizer", confirmed in the code); the app's negative for every NPU model starts with
the default `NPU_NEGATIVE_PROMPT`, so `RealismGuard.NEGATIVE_PHOTO` never reaches the model. Reordering would change all NPU models and could not be tested here.
