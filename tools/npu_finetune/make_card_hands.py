#!/usr/bin/env python3
"""Writes hf_model_card_xl_hands.md (the card of the LoRA variant) from hf_model_card_xl.md: same contract, plus the
'nice hands' slider LoRA merged into the UNet, its own numbers and its MIT notice."""
import os
here = os.path.dirname(os.path.abspath(__file__))
s = open(os.path.join(here, "hf_model_card_xl.md")).read()


def sub(old, new):
    global s
    assert s.count(old) == 1, old[:70]
    s = s.replace(old, new)


sub("- npu\npipeline_tag", "- npu\n- lora-merged\npipeline_tag")
sub("# DreamShaper XL v2 Turbo for the Snapdragon NPU (QNN context binaries, w8a16, 768 px)",
    "# DreamShaper XL v2 Turbo + \"nice hands\" LoRA for the Snapdragon NPU (QNN context binaries, w8a16, 768 px)")
sub("""Android app, which loads the six binaries with its own engine (`npu_engine.cpp`, `sd_version = 3`); any program that
runs QNN context binaries and follows the contract below can run them the same way.
""", """Android app, which loads the six binaries with its own engine (`npu_engine.cpp`, `sd_version = 3`); any program that
runs QNN context binaries and follows the contract below can run them the same way.

**This is the variant with a LoRA merged in.** The UNet has the SDXL slider LoRA
[`ntc-ai/SDXL-LoRA-slider.nice-hands`](https://huggingface.co/ntc-ai/SDXL-LoRA-slider.nice-hands) (MIT licence) merged into its
weights at strength 2.0 before conversion, so it cannot be switched off. The plain model, without the LoRA, is
[`jaygensi/dreamshaper-xl-v2-turbo-npu`](https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu); text encoders and VAE are the same.
What the LoRA did, on the fp32 model with the same seeds (not on these binaries): in hug pictures it reduced tangled arms and
extra hands in 2 of 4 seeds (and in one of them the woman's face got worse); on tango, handshake, tennis, football, selfie and
mother-with-baby prompts and on other seeds there was no consistent difference. Hands stay the weak point of SDXL at 768 px: do
not expect them to be fixed.
""")
sub("""- exported from the diffusers weights to ONNX, the UNet in three parts""",
    """- the LoRA `nice hands` (ntc-ai, rank 4, 346 layers) was **merged into the UNet** at strength 2.0 (W += 2.0 * alpha / rank * up @ down,
  computed in fp32), and everything below (calibration data, GPTQ, quantization) was done on the merged weights;
- exported from the diffusers weights to ONNX, the UNet in three parts""")
sub("0.10 / 0.28 / 0.84 / 1.05 % at timesteps 999 / 749 / 499 / 249 (the 4-step schedule; 4 held-out calls);",
    "0.10 / 0.29 / 0.82 / 1.21 % at timesteps 999 / 749 / 499 / 249 (the 4-step schedule; 4 held-out calls; the reference is the fp32 model with the LoRA merged);")
sub("""End to end, an earlier build of the same graphs (calibrated for the Karras schedule, 4 steps; one prompt, one seed, same
noise) gave **the same image** as fp32 (same composition, face, clothing, light) with small differences (eye colour, fine
texture), PSNR 21 dB. That picture check was **not repeated** for this build: expect "the same picture with small
differences", not pixel equality. One prompt and one seed do not make a benchmark.""",
    """No complete picture was made with this build (the base repository's card describes a picture check of an earlier build of the plain
model: the same image as fp32 with small differences). Expect "the same picture with small differences", not pixel equality.
One prompt and one seed do not make a benchmark.""")
sub("""- DreamShaper XL v2 Turbo: Lykon, CreativeML Open RAIL++-M.
""", """- DreamShaper XL v2 Turbo: Lykon, CreativeML Open RAIL++-M.
- The `nice hands` slider LoRA, merged into `unet_1.bin`, `unet_2.bin` and `unet_3.bin`: ntc-ai (ntcai.xyz),
  MIT licence as declared on its model card, notice in `LICENSE-NTC-NICE-HANDS.txt`.
""")
open(os.path.join(here, "hf_model_card_xl_hands.md"), "w").write(s)
print("hf_model_card_xl_hands.md written,", len(s), "chars")
