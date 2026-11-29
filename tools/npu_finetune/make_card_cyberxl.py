#!/usr/bin/env python3
"""Writes hf_model_card_cyberxl_dmd2.md (CyberRealistic XL + DMD2, NPU) from hf_model_card_xl_hands.md."""
import os
here = os.path.dirname(os.path.abspath(__file__))
s = open(os.path.join(here, "hf_model_card_xl_hands.md")).read()


def sub(old, new):
    global s
    assert s.count(old) == 1, old[:70]
    s = s.replace(old, new)


sub("license: openrail++\nbase_model: Lykon/dreamshaper-xl-v2-turbo", "license: cc-by-nc-4.0\nbase_model: cyberdelia/CyberRealisticXL")
sub("- lora-merged\n", "- lora-merged\n- dmd2\n")
sub('# DreamShaper XL v2 Turbo + "nice hands" LoRA for the Snapdragon NPU (QNN context binaries, w8a16, 768 px)',
    "# CyberRealistic XL + DMD2 (4 steps) for the Snapdragon NPU (QNN context binaries, w8a16, 768 px)")
start = s.index("[DreamShaper XL v2 Turbo](")
end = s.index("A context binary only loads")
s = s[:start] + """[CyberRealistic XL](https://huggingface.co/cyberdelia/CyberRealisticXL) v10 by Cyberdelia, a photorealistic fine-tune of
[Stable Diffusion XL base 1.0](https://huggingface.co/stabilityai/stable-diffusion-xl-base-1.0), with the 4-step distillation LoRA
[DMD2](https://huggingface.co/tianweiy/DMD2) (`dmd2_sdxl_4step_lora_fp16.safetensors`, Yin et al.) merged into the UNet, converted to QNN
context binaries for the Hexagon NPU of recent Snapdragon chips. Made for the "NPU XL" image options of the LATAS Android app, which
loads the six binaries with its own engine (`npu_engine.cpp`, `sd_version = 3`); any program that runs QNN context binaries and follows
the contract below can run them the same way.

> **NON-COMMERCIAL USE ONLY.** The DMD2 weights are licensed **CC BY-NC 4.0**, so these files are too (see "Licence" below). This is
> different from the other LATAS NPU models, which are CreativeML Open RAIL++-M and allow commercial use.

**This is a distilled model: it runs with CFG 1 (one UNet pass per step) and the LCM sampler, 4 to 8 steps.** In the zip, the file
`lcm.txt` tells the LATAS engine to do that. **v73 only for now, EXPERIMENTAL: not run on a phone, and no complete picture was made with
the quantized binaries** (see "Changes made" for what was measured).

""" + s[end:]
sub("""- Recommended: 4 to 8 steps (the app uses 6), CFG 2 (the UNet runs twice per step, prompt and negative prompt),""", "@@SAMPLER@@")
a = s.index("@@SAMPLER@@")
b = s.index("  768 x 768 only.")
s = s[:a] + """- Recommended: 4 to 8 steps, **CFG 1** (one UNet pass per step, the negative prompt is not used), LCM sampling over the SD sigma
  table (scaled-linear betas 0.00085 to 0.012): `x0 = x - sigma * eps`, then fresh noise up to the next sigma (`x = x0 + sigma_next * noise`),
  the last step returns `x0`. Timesteps evenly spaced from 999 (4 steps: 999, 749, 499, 249; 8 steps: 999, 874, ... 124).
  The activations were calibrated on exactly those timesteps (4, 6, 4 and 8 steps). """ + s[b:]
sub("""- the LoRA `nice hands` (ntc-ai, rank 4, 346 layers) was **merged into the UNet** at strength 2.0 (W += 2.0 * alpha / rank * up @ down,
  computed in fp32), and everything below (calibration data, GPTQ, quantization) was done on the merged weights;""",
    """- the DMD2 4-step LoRA (tianweiy, fp16 file) was **merged into the UNet** of CyberRealistic XL v10 (fp16 checkpoint) with diffusers' `fuse_lora`
  at strength 1.0, and everything below (calibration data, GPTQ, quantization) was done on the merged weights;""")
sub("DreamShaper XL's own outputs (evenly spaced timesteps; 4, 6 and 8 steps, CFG 2)", "the merged model's own outputs (LCM, CFG 1; 4, 6, 4 and 8 steps)")
sub("These files are **modified** versions of DreamShaper XL v2 Turbo", "These files are **modified** versions of CyberRealistic XL v10")
a = s.index("The outputs therefore differ")
b = s.index("The scripts that made them")
s = s[:a] + """The outputs therefore differ from the original fp32 model. On Qualcomm's x86 HTP simulator (Snapdragon 8 Gen 2 build), on inputs not used
for calibration: the three UNet graphs chained differ from fp32 by a relative error of **0.8 / 2.2 / 4.4 / 4.2 %** at timesteps
999 / 749 / 499 / 249 (4 held-out calls of one 4-step run, mean 2.9 %, cosine 0.9995). That is about five times the error of the DreamShaper XL
builds, and it matters more here because every step of a distilled model returns the image estimate directly. Putting those measured errors on
the fp32 run's last step gives a picture 41 dB PSNR from fp32 (visually the same); adding the errors of all four steps without any correction by the
following steps (a worst case that does not happen like that) gives 26 dB with colour fringes on edges. The truth is in between and **has not been
measured**: no complete picture was run through the quantized binaries, and the text encoders and the VAE were built (the VAE with the DreamShaper
sensitivity list for its 16-bit layers) but **not checked against fp32 on the simulator**. The fp32 model with the same LoRA, run on a PC with 4 and 6 steps, makes
good photographic pictures (portrait, hands holding a cup, a hug, a man with a guitar). One prompt and one seed do not make a benchmark.

""" + s[b:]
a = s.index("## Licence")
b = s.index("This is not an official release")
s = s[:a] + """## Licence

**Non-commercial. Creative Commons Attribution-NonCommercial 4.0 International (CC BY-NC 4.0)** (copy in `LICENSE-CC-BY-NC-4.0.txt`) applies to
these files because they contain the DMD2 LoRA weights (Tianwei Yin et al., [tianweiy/DMD2](https://huggingface.co/tianweiy/DMD2), CC BY-NC 4.0),
changed as described above. On top of that, the CyberRealistic XL part and the Stable Diffusion XL part are **CreativeML Open RAIL++-M** (copy in
`LICENSE.txt`), so **the use-based restrictions of paragraph 5 and Attachment A of that licence also apply** and must be passed on to anyone you give
the files to. You may share and adapt these files for non-commercial purposes, with attribution (below), a link to the licences, and an indication that
they were changed. You may not use them commercially, including by selling pictures made with them as a service. The authors of the other models claim
no rights in the pictures you generate; the DMD2 authors' licence covers the model weights, and you are accountable for what you do with the pictures.
Whether the CC BY-NC terms reach the pictures themselves is not settled here: if that matters to you, ask the DMD2 authors.

The licence stated on CyberRealistic XL's model page is the CreativeML Open RAIL++-M licence (the Hugging Face repository's metadata says
`creativeml-openrail-m`); the Civitai page could not be read when this was prepared.

Attribution and third-party notices (kept as the licences require):

- Stable Diffusion XL: Stability AI (Podell et al.), CreativeML Open RAIL++-M.
- CyberRealistic XL v10: Cyberdelia (<https://civitai.com/user/Cyberdelia>), CreativeML Open RAIL++-M.
- DMD2 (4-step LoRA): Tianwei Yin, Michael Gharbi, Taesung Park, Richard Zhang, Eli Shechtman, Fredo Durand, William T. Freeman,
  "Improved Distribution Matching Distillation for Fast Image Synthesis" (2024), CC BY-NC 4.0. Merged into `unet_1.bin`, `unet_2.bin`, `unet_3.bin`.
- `text_encoder.bin` derives from OpenAI's CLIP ViT-L/14, MIT licence, copyright notice in `LICENSE-CLIP.txt`.
- `text_encoder_2.bin` derives from OpenCLIP ViT-bigG/14 (LAION-2B), MIT licence, copyright notice in `LICENSE-OPENCLIP.txt`.

""" + s[b:]
a = s.index("## Which licence applies to what")
s = s[:a] + """## Which licence applies to what

| what | licence |
|---|---|
| the six `.bin` files and the zips in this repository | **CC BY-NC 4.0** (`LICENSE-CC-BY-NC-4.0.txt`) **and** CreativeML Open RAIL++-M (`LICENSE.txt`), with the MIT notices above: non-commercial, with the use restrictions |
| LATAS: the Android app and engine that load these files, and the scripts that built them (`tools/npu_finetune/`), at <https://github.com/joglezn/LATAS> | **GNU AGPL v3** plus the attribution terms of its NOTICE: full text in `LICENSE-LATAS-AGPL-3.0.txt`, the notice in `NOTICE-LATAS.txt`. A commercial licence for the **software** is available from the LATAS author (`COMMERCIAL.md`); it does **not** cover these model files |
| Qualcomm's QNN runtime, needed to run the files | Qualcomm's own licence; not included here, not covered by either licence above |

The AGPL does not apply to the model files and LATAS's commercial licence does not lift the non-commercial terms of DMD2. Running LATAS
unmodified for yourself needs nothing beyond these licences. This is not legal advice.
"""
open(os.path.join(here, "hf_model_card_cyberxl_dmd2.md"), "w").write(s)

# ---- the 1024 px card, from the 768 px one
t = open(os.path.join(here, "hf_model_card_cyberxl_dmd2.md")).read()


def sub2(old, new, count=1):
    global t
    assert t.count(old) == count, (old[:60], t.count(old))
    t = t.replace(old, new)


sub2("QNN context binaries, w8a16, 768 px)", "QNN context binaries, w8a16, 1024 px)")
sub2("`[1, 96, 96, 4]`", "`[1, 128, 128, 4]`", 3)
sub2("`[1, 768, 768, 3]`", "`[1, 1024, 1024, 3]`")
sub2("`[768, 768, 0, 0, 768, 768]`", "`[1024, 1024, 0, 0, 1024, 1024]`")
sub2("  768 x 768 only.", "  1024 x 1024 only (SDXL's native size; the 768 px build of this model is in the same repository).")
sub2("**v73 only for now, EXPERIMENTAL:", "**v73 only for now, 1024 px, EXPERIMENTAL:")
a = t.index("The outputs therefore differ")
b = t.index("The scripts that made them")
t = t[:a] + """The outputs therefore differ from the original fp32 model. This 1024 px build uses the same GPTQ-rounded weights as the 768 px build
(calibrated on 768 px activations); the activation ranges were calibrated on 16 UNet calls at 1024 px (4, 6 and 6 steps). **Nothing was simulated
or run at 1024 px.** For the 768 px build, on the x86 HTP simulator, the three UNet graphs chained differed from fp32 by a relative error of
0.8 / 2.2 / 4.4 / 4.2 % at timesteps 999 / 749 / 499 / 249 (mean 2.9 %, cosine 0.9995, 4 held-out calls), CLIP-L's mean cosine was 0.9986,
bigG's 0.9997, and the VAE decoder 43.8 dB PSNR from fp32; expect something similar here, not better. On a phone, that 768 px build draws natural
photographic pictures with LCM sampling. The fp32 model with the same LoRA, run on a PC, makes good photographic pictures at 4 and 6 steps.
One prompt and one seed do not make a benchmark.

""" + t[b:]
open(os.path.join(here, "hf_model_card_cyberxl_dmd2_1024.md"), "w").write(t)
