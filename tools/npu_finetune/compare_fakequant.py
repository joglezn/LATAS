#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Step 7 of docs/npu-cyberrealistic.md: the same prompts and seeds with the fp32 UNet and with the UNet whose weights were baked by
gptq_unet.py (every weight of the 8-bit layers is already rounded onto the quantizer's per-row grid; the 12 layers kept at 16 bits and the
layers GPTQ skips stay fp32). Activations stay fp32 (the real binary uses 16 bits, which cost almost nothing). Writes <out>/<n>_fp32.png,
<out>/<n>_q.png and a side-by-side <out>/pairs.jpg; prints the mean absolute pixel difference.

    python compare_fakequant.py --model work/cyber --weights work/gptq_keep12_unet.safetensors --out work/fq \
        --prompts-file tools/npu_finetune/heldout_prompts.txt --only 0,3,4
"""
import argparse, os, sys
import numpy as np
import torch
from diffusers import DPMSolverMultistepScheduler, StableDiffusionPipeline
from safetensors.torch import load_file
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from make_calibration import APP_NEGATIVE


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--weights", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--prompts-file", required=True)
    ap.add_argument("--only", help="comma-separated prompt numbers")
    ap.add_argument("--steps", type=int, default=20)
    ap.add_argument("--guidance", type=float, default=6.5)
    ap.add_argument("--seed", type=int, default=4000)
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    os.makedirs(a.out, exist_ok=True)
    prompts = [l.strip() for l in open(a.prompts_file) if l.strip()]
    pick = [int(x) for x in a.only.split(",")] if a.only else range(len(prompts))
    pipe = StableDiffusionPipeline.from_pretrained(a.model, torch_dtype=torch.float32, safety_checker=None)
    pipe.scheduler = DPMSolverMultistepScheduler.from_config(pipe.scheduler.config, use_karras_sigmas=True,
                                                             algorithm_type="dpmsolver++", solver_order=2)
    q = load_file(a.weights)
    fp = {k: v.clone() for k, v in pipe.unet.state_dict().items()}
    for tag, sd in (("fp32", fp), ("q", q)):
        pipe.unet.load_state_dict(sd)
        for n in pick:
            f = os.path.join(a.out, f"{n}_{tag}.png")
            if os.path.exists(f):
                continue
            print(tag, n, flush=True)
            pipe(prompts[n], negative_prompt=APP_NEGATIVE, num_inference_steps=a.steps, guidance_scale=a.guidance, height=512, width=512,
                 generator=torch.Generator().manual_seed(a.seed + n)).images[0].save(f)
    W = Image.new("RGB", (2 * 384, 384 * len(list(pick))))
    for r, n in enumerate(pick):
        x = [Image.open(os.path.join(a.out, f"{n}_{t}.png")).convert("RGB") for t in ("fp32", "q")]
        d = np.abs(np.asarray(x[0], dtype=np.float32) - np.asarray(x[1], dtype=np.float32)).mean()
        print(f"prompt {n}: mean absolute pixel difference {d:.2f}/255 -- {prompts[n]}")
        for c, im in enumerate(x):
            W.paste(im.resize((384, 384)), (384 * c, 384 * r))
    W.save(os.path.join(a.out, "pairs.jpg"), quality=88)


if __name__ == "__main__":
    main()
