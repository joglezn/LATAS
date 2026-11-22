#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Old against new NPU negative prompt (app/.../image/NegativePrompt.kt), fp32 on the PC, same seeds. The `old` negative is what the app
used to send (default list, then the always / realistic layers, then the user's text) and CLIP/the engine cut it at 75 tokens; `new` is
NegativePrompt.build (user part first, short default, whole tags by priority), re-implemented below with the same constants.

    python compare_negative.py --model work/cyber --out work/negcmp
"""
import argparse, math, os
import torch
from diffusers import DPMSolverMultistepScheduler, StableDiffusionPipeline
from PIL import Image

WINDOW, USER_BUDGET = 90, 45
OLD_DEFAULT = ("lowres, bad anatomy, bad hands, mutated hands, poorly drawn hands, extra fingers, fused fingers, extra arms, extra legs, third arm, "
               "third leg, duplicate limbs, multiple heads, conjoined, missing fingers, too many fingers, extra limbs, extra arms, extra legs, "
               "malformed limbs, deformed, disfigured, poorly drawn face, ugly face, asymmetrical eyes, cross-eyed, bad proportions, long neck, "
               "cropped, out of frame, worst quality, low quality, jpeg artifacts, blurry, text, watermark, signature")
NEW_DEFAULT = ("lowres, worst quality, low quality, blurry, bad anatomy, bad hands, extra fingers, missing fingers, extra limbs, deformed, "
               "disfigured, poorly drawn face, text, watermark, jpeg artifacts, fused fingers")
ALWAYS = ("extra objects, random objects, invented objects, floating objects, duplicate, cloned, extra people, extra animals, "
          "inconsistent proportions, malformed anatomy")
REAL = "unrealistic proportions, distorted proportions, oversized hands, giant head, tiny head"
PHOTO = "anime, cartoon, illustration, 3d render, painting, drawing, sketch, cgi, semi-realistic"


def tags(t): return [x.strip() for x in (t or "").split(",") if x.strip()]
def est(t): return math.ceil(len(t.strip().split()) * 1.5) + 1


def dedupe(l, seen):
    o = []
    for x in l:
        if x.lower() not in seen:
            seen.add(x.lower()); o.append(x)
    return o


def fit(l, b):
    used, o = 0, []
    for t in l:
        if used + est(t) <= b:
            o.append(t); used += est(t)
    return o


def new_negative(user):
    seen = set()
    u = fit(dedupe(tags(user), seen), USER_BUDGET)
    rest = dedupe(tags(NEW_DEFAULT) + tags(ALWAYS) + tags(REAL), seen)
    return ", ".join(u + fit(rest, WINDOW - sum(est(x) for x in u)))


def old_negative(user): return ", ".join([OLD_DEFAULT, ALWAYS, REAL] + ([user] if user else []))


CASES = [  # (prompt, the user's negative as the app builds it: their own, then the photo layer)
    ("a young woman smiling, sitting in a cafe, photo", PHOTO),
    ("a beach at sunset, calm sea, wide shot, photo", "people, boats, " + PHOTO),
    ("a man in a suit shaking hands with a woman, office, photo", PHOTO),
    ("a narrow street in an old european town, morning light, photo", "cars, people, " + PHOTO),   # the user's negative has something to avoid here
]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--steps", type=int, default=20)
    ap.add_argument("--guidance", type=float, default=6.5)
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    os.makedirs(a.out, exist_ok=True)
    pipe = StableDiffusionPipeline.from_pretrained(a.model, torch_dtype=torch.float32, safety_checker=None)
    pipe.scheduler = DPMSolverMultistepScheduler.from_config(pipe.scheduler.config, use_karras_sigmas=True,
                                                             algorithm_type="dpmsolver++", solver_order=2)
    for n, (p, user) in enumerate(CASES):
        for tag, neg in (("old", old_negative(user)), ("new", new_negative(user))):
            f = os.path.join(a.out, f"{n}_{tag}.png")
            if os.path.exists(f):
                continue
            print(tag, n, flush=True)
            pipe(p, negative_prompt=neg, num_inference_steps=a.steps, guidance_scale=a.guidance, height=512, width=512,
                 generator=torch.Generator().manual_seed(6000 + n)).images[0].save(f)
    W = Image.new("RGB", (2 * 384, 384 * len(CASES)))
    for r in range(len(CASES)):
        for c, tag in enumerate(("old", "new")):
            W.paste(Image.open(os.path.join(a.out, f"{r}_{tag}.png")).convert("RGB").resize((384, 384)), (384 * c, 384 * r))
    W.save(os.path.join(a.out, "pairs.jpg"), quality=88)


if __name__ == "__main__":
    main()
