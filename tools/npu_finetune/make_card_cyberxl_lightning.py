#!/usr/bin/env python3
"""Writes hf_model_card_cyberxl_lightning.md (768 px) and _1024.md (CyberRealistic XL + SDXL-Lightning 8-step, NPU) from hf_model_card_xl_hands.md."""
import os
here = os.path.dirname(os.path.abspath(__file__))
base = open(os.path.join(here, "hf_model_card_xl_hands.md")).read()


def make(size):
    s = base
    lat = size // 8

    def sub(old, new, count=1):
        nonlocal s
        assert s.count(old) == count, (old[:70], s.count(old))
        s = s.replace(old, new)

    sub("base_model: Lykon/dreamshaper-xl-v2-turbo", "base_model: cyberdelia/CyberRealisticXL")
    sub("- lora-merged\n", "- lora-merged\n- sdxl-lightning\n")
    sub('# DreamShaper XL v2 Turbo + "nice hands" LoRA for the Snapdragon NPU (QNN context binaries, w8a16, 768 px)',
        f"# CyberRealistic XL + SDXL-Lightning (8 steps) for the Snapdragon NPU (QNN context binaries, w8a16, {size} px)")
    a, b = s.index("[DreamShaper XL v2 Turbo]("), s.index("A context binary only loads")
    s = s[:a] + f"""[CyberRealistic XL](https://huggingface.co/cyberdelia/CyberRealisticXL) v10 by Cyberdelia, a photorealistic fine-tune of
[Stable Diffusion XL base 1.0](https://huggingface.co/stabilityai/stable-diffusion-xl-base-1.0), with ByteDance's 8-step distillation LoRA
[SDXL-Lightning](https://huggingface.co/ByteDance/SDXL-Lightning) (`sdxl_lightning_8step_lora.safetensors`, Lin et al., CreativeML Open RAIL++-M) merged
into the UNet, converted to QNN context binaries for the Hexagon NPU of recent Snapdragon chips. Made for the "NPU XL" image options of the LATAS
Android app, which loads the six binaries with its own engine (`npu_engine.cpp`, `sd_version = 3`); any program that runs QNN context binaries and
follows the contract below can run them the same way. **All the licences involved are open (Open RAIL++-M, Open RAIL-M and MIT): commercial use is allowed within
the use restrictions of the two Open RAIL licences.**

**This is a distilled model: it must run with exactly 8 steps, CFG 1 (one UNet pass per step, no negative prompt) and plain Euler sampling.** In the zip,
the file `euler.txt` tells the LATAS engine to do that. **EXPERIMENTAL (SM8550 / v73 is the chip it was tested on; SM8650, SM8750 and SM8850 are compiled from the same quantized models, not run; SM8845, the Snapdragon 8 Gen 5, is compiled for its own soc id 97, not run): pictures from the 1024 px build were made on a Galaxy Z Fold 5
(see "Phone test" in the repository card); nothing was simulated on x86 for these binaries** (see "Changes made" for what was measured).

""" + s[b:]
    sub("""- Recommended: 4 to 8 steps (the app uses 6), CFG 2 (the UNet runs twice per step, prompt and negative prompt),""", "@@SAMPLER@@")
    a, b = s.index("@@SAMPLER@@"), s.index("  768 x 768 only.")
    s = s[:a] + f"""- **8 steps, CFG 1, Euler** over the SD sigma table (scaled-linear betas 0.00085 to 0.012), "trailing" timesteps 999, 874, 749, 624, 499, 374, 249, 124:
  `x0 = x - sigma * eps` and `x_next = x0 + sigma_next * eps` (no fresh noise); the last step returns `x0`. The LoRA was distilled for exactly 8 steps:
  other counts give worse pictures. The negative prompt is not used. The activations were calibrated on exactly those timesteps.
  {size} x {size} only{" (SDXL's native size)" if size == 1024 else ""}.""" + s[b + len("  768 x 768 only."):]
    sub("""- the LoRA `nice hands` (ntc-ai, rank 4, 346 layers) was **merged into the UNet** at strength 2.0 (W += 2.0 * alpha / rank * up @ down,
  computed in fp32), and everything below (calibration data, GPTQ, quantization) was done on the merged weights;""",
        """- the SDXL-Lightning 8-step LoRA (ByteDance, fp16 file) was **merged into the UNet** of CyberRealistic XL v10 (fp16 checkpoint) with diffusers'
  `fuse_lora` at strength 1.0, and everything below (calibration data, GPTQ, quantization) was done on the merged weights;""")
    sub("DreamShaper XL's own outputs (evenly spaced timesteps; 4, 6 and 8 steps, CFG 2)", "the merged model's own outputs (Euler, CFG 1, 8 steps)")
    sub("These files are **modified** versions of DreamShaper XL v2 Turbo", "These files are **modified** versions of CyberRealistic XL v10")
    a, b = s.index("The outputs therefore differ"), s.index("The scripts that made them")
    s = s[:a] + f"""The outputs therefore differ from the original fp32 model. **Nothing was simulated on x86 for these binaries; the 1024 px build was run on a phone (see the repository card).** The text encoders are the ones
checked for an earlier build of the same model with a different distillation LoRA (simulator: CLIP-L mean cosine 0.9986, bigG 0.9997; the LoRA does not touch them). For that earlier build of the same
UNet at 768 px the simulator gave a relative error against fp32 of 0.8 / 2.2 / 4.4 / 4.2 % at timesteps 999 / 749 / 499 / 249 (mean 2.9 %) and the VAE decoder
43.8 dB PSNR; expect something similar here, not better. The fp32 model with this LoRA, run on a PC with 8 steps, makes natural photographic pictures
(portrait, hands holding a cup, a hug, a woman in a forest). One prompt and one seed do not make a benchmark.

""" + s[b:]
    a = s.index("## Licence")
    b = s.index("This is not an official release")
    s = s[:a] + """## Licence

**Two open licences of the CreativeML Open RAIL family apply.** **Open RAIL++-M** (copy in `LICENSE.txt`) is the licence of Stable Diffusion XL and of SDXL-Lightning;
**CreativeML Open RAIL-M** (the 2022 version, copy in `LICENSE-CreativeML-OpenRAIL-M.txt`) is the one CyberRealistic XL declares on its Hugging Face model card.
These files are Derivatives of those models under those licences. **Use of these files is subject to the use-based restrictions of both licences** (paragraph 5 and
Attachment A of Open RAIL++-M, and the equivalent attachment of Open RAIL-M; the lists are alike) (for example: no use that violates the law, exploits or harms minors, spreads verifiably false information to harm others, harasses,
or discriminates), anyone you distribute them to must be told so and bound by the same restrictions, and must receive a copy of both licences. Commercial use is
allowed within those terms; the licensors claim no rights in the pictures you generate, and you are accountable for them.

Attribution and third-party notices (kept as the licences require):

- Stable Diffusion XL: Stability AI (Podell et al.), CreativeML Open RAIL++-M.
- CyberRealistic XL v10: Cyberdelia (<https://civitai.com/user/Cyberdelia>), CreativeML Open RAIL-M as declared on its Hugging Face card. Civitai's model API (read on 2026-11-30) lists for CyberRealistic XL: `allowNoCredit: true`,
  `allowCommercialUse: ["Image","RentCivit","Rent","Sell","SellMerge"]`, `allowDerivatives: true`, `allowDifferentLicense: true`: every permission Civitai offers is on, including
  sharing merges under another licence. These are Civitai's permission flags, not a licence text; the licence text is the Open RAIL-M named on the Hugging Face card.
- SDXL-Lightning (8-step LoRA): Shanchuan Lin, Anran Wang, Xiao Yang (ByteDance), "SDXL-Lightning: Progressive Adversarial Diffusion Distillation" (2024),
  CreativeML Open RAIL++-M. Merged into `unet_1.bin`, `unet_2.bin`, `unet_3.bin`.
- `text_encoder.bin` derives from OpenAI's CLIP ViT-L/14, MIT licence, copyright notice in `LICENSE-CLIP.txt`.
- `text_encoder_2.bin` derives from OpenCLIP ViT-bigG/14 (LAION-2B), MIT licence, copyright notice in `LICENSE-OPENCLIP.txt`.

""" + s[b:]
    s = s.replace("Derivatives of DreamShaper XL v2 Turbo and Stable Diffusion XL", "Derivatives of CyberRealistic XL, SDXL-Lightning and Stable Diffusion XL")
    if size != 768:
        s = s.replace("`[1, 96, 96, 4]`", f"`[1, {lat}, {lat}, 4]`").replace("`[1, 768, 768, 3]`", f"`[1, {size}, {size}, 3]`")
        s = s.replace("`[768, 768, 0, 0, 768, 768]`", f"`[{size}, {size}, 0, 0, {size}, {size}]`")
    # the "Which licence applies" table is the base one (Open RAIL++-M + MIT notices): only the nice-hands row mentions need removing
    s = s.replace(" (the nice-hands LoRA: MIT)", "")
    for old, new in (
        ("**CreativeML Open RAIL++-M** only (`LICENSE.txt`), with the MIT notices above", "**CreativeML Open RAIL++-M** (`LICENSE.txt`) and **CreativeML Open RAIL-M** (`LICENSE-CreativeML-OpenRAIL-M.txt`), with the MIT notices above"),
        ("so their use is governed by Open RAIL++-M: commercial\n  use is allowed within its use restrictions,", "so their use is governed by Open RAIL++-M and Open RAIL-M: commercial\n  use is allowed within their use restrictions,"),
        ("only the Open RAIL++-M conditions above apply", "only the Open RAIL conditions above apply"),
    ):
        s = s.replace(old, new)
    return s


for size, name in ((768, "hf_model_card_cyberxl_lightning.md"), (1024, "hf_model_card_cyberxl_lightning_1024.md")):
    open(os.path.join(here, name), "w").write(make(size))
