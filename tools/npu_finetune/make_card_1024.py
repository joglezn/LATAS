#!/usr/bin/env python3
"""Writes hf_model_card_xl_1024.md (card of the 1024 px + nice-hands LoRA build) from hf_model_card_xl_hands.md: 1024 px shapes and an honest status."""
import os, re
here = os.path.dirname(os.path.abspath(__file__))
s = open(os.path.join(here, "hf_model_card_xl_hands.md")).read()


def sub(old, new, count=1):
    global s
    assert s.count(old) == count, (old[:70], s.count(old))
    s = s.replace(old, new)


sub("# DreamShaper XL v2 Turbo + \"nice hands\" LoRA for the Snapdragon NPU (QNN context binaries, w8a16, 768 px)",
    "# DreamShaper XL v2 Turbo + \"nice hands\" LoRA for the Snapdragon NPU, **1024 px** (QNN context binaries, w8a16) - experimental")
sub("""**This is the variant with a LoRA merged in.**""", """**This is the experimental 1024 px build.** The 768 px builds are
[`jaygensi/dreamshaper-xl-v2-turbo-npu`](https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu) (plain) and
[`jaygensi/dreamshaper-xl-v2-turbo-hands-npu`](https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-hands-npu) (with the LoRA). The same weights and
quantization recipe as the 768 px hands build, with the graphs compiled for a 128x128 latent (a 1024 x 1024 picture). **Compiler check, plus one picture generated on a phone**: Qualcomm's compiler accepts all four graphs for the Snapdragon 8 Gen 2 (Hexagon v73), and one 1024 x 1024 picture was generated with this build on a Galaxy Z Fold 5 (NPU: model load 3 s, 6 steps 15 s = 2.4 s per step with CFG 2, decode 3 s). It was not simulated at this size, no 768 px timing was taken for comparison, and memory use was not measured (attention has about 3 times more work per step than at 768 px). The other chips (v75, v79, v81) have the same build compiled for them; none of those was simulated or run on a phone.

**This is the variant with a LoRA merged in.**""")
sub("**None of them has been run on a phone yet**; the checks listed here were done on Qualcomm's x86 HTP simulator.",
    "**This 1024 px build was not simulated; it was run on a phone once** (one picture, Snapdragon 8 Gen 2, about 21 s in total), and the compiler accepts the graphs for this chip.")
sub("[1, 96, 96, 4]", "[1, 128, 128, 4]", 3)
sub("[1, 768, 768, 3]", "[1, 1024, 1024, 3]")
sub("`[768, 768, 0, 0, 768, 768]`", "`[1024, 1024, 0, 0, 1024, 1024]`")
sub("768 x 768 only.", "1024 x 1024 only (the engine reads the size from the files, so the same engine runs 768 px and 1024 px builds).")
sub("4, 6 and 8 steps, CFG 2)", "4, 6 and 6 steps at 1024 px, CFG 2; 32 UNet calls)")
sub("at 4, 6 and 8 steps; AYS", "at 4, 6 and 6 steps (1024 px); AYS")
sub("(1.0 % at t = 53 and 116, one latent, simulator)", "(1.0 % at t = 53 and 116, one latent, simulator; measured on the 768 px build, not on this one)")
m = re.search(r"The outputs therefore differ from the original fp32 model\..*?One prompt and one seed do not make a benchmark\.", s, re.S)
assert m
s = s[:m.start()] + """The outputs differ from the original fp32 model (8-bit weights, 16-bit activations). **No systematic quality check was made on these 1024 px binaries (only one picture was looked at, by eye)**: the simulator is about
3 times slower at this size than at 768 px and no complete picture was made. For orientation only, the 768 px hands build (same weights) differs from fp32 by a relative error of
0.10 / 0.29 / 0.82 / 1.21 % at timesteps 999 / 749 / 499 / 249 on the simulator (4 held-out calls); at 1024 px the UNet activations were calibrated on 32 calls and the VAE decoder
(its 12 most sensitive convolutions at 16 bits, as at 768 px) on latents taken from the same 1024 px calls. The text encoders are the ones of the 768 px builds.
Refine passes (extra low-noise steps) are supported by the engine, but their benefit has not been checked yet at either size, so treat them as an experiment.""" + s[m.end():]
open(os.path.join(here, "hf_model_card_xl_1024.md"), "w").write(s)
print("hf_model_card_xl_1024.md written,", len(s), "chars")
