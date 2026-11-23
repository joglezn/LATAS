#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Records real UNet inputs for post-training quantization: it runs the fine-tune's own pipeline on a few
prompts (DPM++ 2M Karras, CFG 7.5, like the app) and saves every UNet call as raw float32 files, plus the
fp32 output to compare the quantized model with. Writes an input list in the format of qairt-quantizer.

    python make_calibration.py --model Lykon/dreamshaper-8 --out calib --steps 20 --max-samples 64

CPU only: about 10 s per UNet call (4 cores), so the default 8 prompts x 20 steps x 2 calls = 320 calls
take ~1 hour; --max-samples keeps an even subset of what was recorded (the run still does all the calls).
Use --prompts-file for your own prompts (one per line). Status: NOT run at full size.
"""
import argparse, os
import numpy as np
import torch
from diffusers import DPMSolverMultistepScheduler, StableDiffusionPipeline

# What the app sends as the negative prompt: ImageGenerator.NPU_NEGATIVE_PROMPT first, then RealismGuard.NEGATIVE_ALWAYS and
# NEGATIVE_REALISTIC, then the user's own (RealismGuard.NEGATIVE_PHOTO, a photo layer that existed for one day, was removed from the app on 2026-11-22). CLIP keeps only the first
# 77 tokens, so what the UNet really sees is the start of NPU_NEGATIVE_PROMPT; the photo layer (about token 110 onwards) is cut off.
# This is the plan's string of docs/npu-cyberrealistic.md (NPU negative + photo layer); its first 77 tokens are the same as the app's.
# Half of the UNet calls use it, so calibrate with it.
APP_NEGATIVE = (
    "lowres, bad anatomy, bad hands, mutated hands, poorly drawn hands, extra fingers, fused fingers, "
    "extra arms, extra legs, third arm, third leg, duplicate limbs, multiple heads, conjoined, "
    "missing fingers, too many fingers, extra limbs, malformed limbs, "
    "deformed, disfigured, poorly drawn face, ugly face, asymmetrical eyes, cross-eyed, bad proportions, "
    "long neck, cropped, out of frame, worst quality, low quality, jpeg artifacts, blurry, "
    "text, watermark, signature, anime, cartoon, illustration, 3d render, painting, drawing, sketch, cgi, semi-realistic")

PROMPTS = [
    "a red fox sitting in the snow, studio photo, soft light",
    "portrait of an old fisherman, detailed face, dramatic lighting",
    "anime girl with long blue hair in a flower field, vibrant colors",
    "a modern kitchen interior, natural light, photorealistic",
    "a dragon flying over a medieval castle at sunset, fantasy art",
    "a bowl of ramen with an egg, macro photo, steam",
    "cyberpunk street at night, neon lights, rain, cinematic",
    "a mountain lake at dawn, mist, ultra detailed landscape",
]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-8")
    ap.add_argument("--out", default="calib")
    ap.add_argument("--steps", type=int, default=20)
    ap.add_argument("--max-samples", type=int, default=64)
    ap.add_argument("--prompts-file")
    ap.add_argument("--negative-prompt", default=APP_NEGATIVE, help="default: the app's own negative prompt")
    ap.add_argument("--seed", type=int, default=1000, help="seed of the first prompt (use another for a held-out set)")
    a = ap.parse_args()
    prompts = [l.strip() for l in open(a.prompts_file) if l.strip()] if a.prompts_file else PROMPTS

    pipe = StableDiffusionPipeline.from_pretrained(a.model, torch_dtype=torch.float32, safety_checker=None)
    pipe.scheduler = DPMSolverMultistepScheduler.from_config(pipe.scheduler.config, use_karras_sigmas=True,
                                                             algorithm_type="dpmsolver++", solver_order=2)
    records = []
    real_forward = pipe.unet.forward

    def spy(sample, timestep, encoder_hidden_states, *args, **kw):
        out = real_forward(sample, timestep, encoder_hidden_states, *args, **kw)
        eps = out[0] if isinstance(out, tuple) else out.sample
        t = float(timestep.reshape(-1)[0]) if torch.is_tensor(timestep) else float(timestep)
        for b in range(sample.shape[0]):      # CFG runs [uncond, cond] as one batch of 2: split it
            records.append((sample[b:b + 1].permute(0, 2, 3, 1).contiguous().numpy(),
                            np.array([[t]], np.float32),
                            encoder_hidden_states[b:b + 1].numpy(),
                            eps[b:b + 1].permute(0, 2, 3, 1).contiguous().numpy()))
        return out
    pipe.unet.forward = spy

    for i, p in enumerate(prompts):
        print(f"[{i + 1}/{len(prompts)}] {p}")
        pipe(p, negative_prompt=a.negative_prompt, num_inference_steps=a.steps,
             guidance_scale=7.5, height=512, width=512, generator=torch.Generator().manual_seed(a.seed + i))

    keep = np.linspace(0, len(records) - 1, min(a.max_samples, len(records))).astype(int)
    os.makedirs(a.out, exist_ok=True)
    lines = []
    for n, k in enumerate(keep):
        lat, t, emb, eps = records[k]
        paths = {}
        for name, arr in (("latent", lat), ("timestep", t), ("text_emb", emb), ("ref", eps)):
            paths[name] = os.path.join(a.out, f"{n:03d}_{name}.raw")
            arr.astype(np.float32).tofile(paths[name])
        lines.append(f"latent:={paths['latent']} timestep:={paths['timestep']} text_emb:={paths['text_emb']}")
    open(os.path.join(a.out, "input_list.txt"), "w").write("\n".join(lines) + "\n")
    print(f"{len(keep)} samples of {len(records)} UNet calls -> {a.out}/input_list.txt")


if __name__ == "__main__":
    main()
