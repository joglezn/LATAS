#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Side-by-side check of Stable Diffusion 1.5 fine-tunes on people (fp32, CPU, same seeds and prompts), to pick or to verify a model
before and after converting it for the NPU. The first comparison (2026-11-22) ran DreamShaper 8, Realistic Vision 5.1 and
CyberRealistic v9 on the three default prompts; see docs/npu-cyberrealistic.md.

    python compare_photoreal.py --out work/cmp --models ds8,cyber                      # the three default prompts, 20 steps
    python compare_photoreal.py --out work/cmp --models cyber --prompts-file tools/npu_finetune/prompts_people.txt --clip-skip 2

A model is `name=<huggingface repo>` (diffusers layout, optionally `@fp16` for the fp16 variant) or `name=<repo>:<file.safetensors>`
(a single checkpoint). Built-in names: ds8, rv51, cyber. 512x512, DPM++ 2M Karras, guidance 6.5, seed 1234 + prompt number.
About 100 s per picture on 4 CPU cores; each model's download is deleted afterwards (the disk allowance is small).
"""
import argparse, gc, os, shutil
import torch
from huggingface_hub import hf_hub_download
from diffusers import DPMSolverMultistepScheduler, StableDiffusionPipeline

DEFAULT_PROMPTS = [
    "portrait of a middle aged man with a beard, natural light, photo",
    "a young woman smiling, sitting in a cafe, photo",
    "two friends laughing at the beach, photo",
]
NEG = "anime, cartoon, illustration, 3d render, painting, blurry, deformed, bad anatomy, bad hands, extra fingers, lowres"
BUILTIN = {
    "ds8": "Lykon/dreamshaper-8@fp16",
    "rv51": "SG161222/Realistic_Vision_V5.1_noVAE:Realistic_Vision_V5.1_fp16-no-ema.safetensors",
    "cyber": "cyberdelia/CyberRealistic:CyberRealistic_V9_FP16.safetensors",
}


def load(spec, tmp):
    if ":" in spec:
        repo, fn = spec.split(":", 1)
        path = hf_hub_download(repo, fn, local_dir=tmp)
        return StableDiffusionPipeline.from_single_file(path, torch_dtype=torch.float32, safety_checker=None)
    variant = None
    if spec.endswith("@fp16"):
        spec, variant = spec[:-5], "fp16"
    return StableDiffusionPipeline.from_pretrained(spec, torch_dtype=torch.float32, variant=variant, safety_checker=None)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--models", default="ds8,rv51,cyber", help="comma-separated names (built-in) or name=spec")
    ap.add_argument("--prompts-file")
    ap.add_argument("--steps", type=int, default=20)
    ap.add_argument("--guidance", type=float, default=6.5)
    ap.add_argument("--clip-skip", type=int, default=None, help="2 = use the penultimate text encoder layer")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    os.makedirs(a.out, exist_ok=True)
    prompts = [l.strip() for l in open(a.prompts_file) if l.strip()] if a.prompts_file else DEFAULT_PROMPTS
    for item in a.models.split(","):
        name, _, spec = item.partition("=")
        spec = spec or BUILTIN[name]
        tmp = os.path.join(a.out, "_dl")
        pipe = load(spec, tmp)
        pipe.scheduler = DPMSolverMultistepScheduler.from_config(pipe.scheduler.config, use_karras_sigmas=True,
                                                                 algorithm_type="dpmsolver++", solver_order=2)
        for i, p in enumerate(prompts):
            f = os.path.join(a.out, f"{name}_{i}.png")
            if os.path.exists(f):
                continue
            print(name, i, flush=True)
            kw = dict(prompt=p, negative_prompt=NEG)
            if a.clip_skip and a.clip_skip > 1:
                # newer transformers has no `text_model`, which diffusers' own clip_skip path uses: do it here (hidden state
                # `clip_skip` layers from the end, then the final layer norm, as diffusers does)
                te = pipe.text_encoder
                def emb(t):
                    ids = pipe.tokenizer(t, padding="max_length", max_length=77, truncation=True, return_tensors="pt").input_ids
                    hs = te(ids, output_hidden_states=True).hidden_states[-a.clip_skip]
                    return te.final_layer_norm(hs)
                kw = dict(prompt_embeds=emb(p), negative_prompt_embeds=emb(NEG))
            pipe(num_inference_steps=a.steps, guidance_scale=a.guidance, height=512, width=512,
                 generator=torch.Generator().manual_seed(1234 + i), **kw).images[0].save(f)
        del pipe
        gc.collect()
        shutil.rmtree(tmp, ignore_errors=True)
        if "/" in spec and ":" not in spec:
            shutil.rmtree(os.path.expanduser("~/.cache/huggingface/hub/models--" + spec.replace("@fp16", "").replace("/", "--")), ignore_errors=True)


if __name__ == "__main__":
    main()
