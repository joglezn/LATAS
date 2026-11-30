#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Calibration data for the three SDXL UNet parts (sdxl_parts.py).

Runs DreamShaper XL Turbo's own pipeline in fp32 on the CPU the way the app does (768 px, 4 steps, CFG 2,
DPM++ 2M SDE Karras, the app's negative prompt) and records every UNet call. Each call is run through the
parts (sdxl_parts.run_parts, exactly equal to the full forward), and every tensor crossing a cut is written as
raw float32 (NHWC), plus the fp32 `noise_pred` as NNN_ref.raw. Writes part1_list.txt, part2_list.txt and
part3_list.txt (the quantizer's input list format) and, for the simulator check, chain_list.txt (part 1's inputs).

    python make_calibration_sdxl.py --out work/sdxl/calib --prompts-file prompts.txt --max-prompts 6
    python make_calibration_sdxl.py --out work/sdxl/heldout --prompts-file heldout_prompts.txt --max-prompts 2 --seed 5000

RAM: the two text encoders are used first and freed, then the fp32 UNet (10 GB) alone.
"""
import argparse, gc, os, sys
import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from sdxl_parts import Part1, Part2, Part3, run_parts  # noqa: E402
from make_calibration import APP_NEGATIVE  # noqa: E402


def main():
    from diffusers import DPMSolverMultistepScheduler, StableDiffusionXLPipeline, UNet2DConditionModel
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-xl-v2-turbo")
    ap.add_argument("--out", required=True)
    ap.add_argument("--res", type=int, default=768)
    ap.add_argument("--steps", default="4", help="steps per prompt; a comma list (e.g. 4,8,12) is cycled over the prompts, so "
                    "the recorded timesteps cover several step counts")
    ap.add_argument("--schedule", choices=["karras", "uniform"], default="karras",
                    help="uniform = evenly spaced ('trailing') timesteps 999, 749, 499, 249 for 4 steps: what the app uses since the "
                    "sgm_uniform fix; karras = the old schedule (999, 687, 146, 0)")
    ap.add_argument("--cfg", type=float, default=2.0)
    ap.add_argument("--euler", action="store_true", help="Euler sampler with trailing timesteps (SDXL-Lightning; use with --cfg 0)")
    ap.add_argument("--lcm", action="store_true", help="LCM sampler (DMD2-distilled models; use with --cfg 1)")
    ap.add_argument("--prompts-file", required=True)
    ap.add_argument("--max-prompts", type=int, default=6)
    ap.add_argument("--seed", type=int, default=1000)
    ap.add_argument("--negative-prompt", default=APP_NEGATIVE)
    ap.add_argument("--loras", nargs="*", default=[], help="path.safetensors:scale merged into the UNet first (lora_merge.py)")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    prompts = [l.strip() for l in open(a.prompts_file) if l.strip()]
    prompts = [prompts[i] for i in np.linspace(0, len(prompts) - 1, min(a.max_prompts, len(prompts))).astype(int)]

    # 1) prompt embeddings with the two text encoders, then free them
    pipe = StableDiffusionXLPipeline.from_pretrained(a.model, unet=None, vae=None, torch_dtype=torch.float32,
                                                     variant="fp16")
    embs = []
    for p in prompts:
        e, ne, pe, npe = pipe.encode_prompt(p, negative_prompt=a.negative_prompt, device="cpu",
                                            num_images_per_prompt=1, do_classifier_free_guidance=True)
        embs.append((e, ne, pe, npe))
    scheduler_cfg = pipe.scheduler.config
    del pipe
    gc.collect()

    # 2) the fp32 UNet alone
    unet = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", variant="fp16").float().eval()
    if a.loras:
        from lora_merge import merge_loras, parse_specs
        merge_loras(unet, parse_specs(a.loras))
    pipe = StableDiffusionXLPipeline.from_pretrained(a.model, unet=unet, vae=None, text_encoder=None,
                                                     text_encoder_2=None, torch_dtype=torch.float32)
    if a.euler:     # SDXL-Lightning: Euler, "trailing" timesteps, CFG 0 (one UNet call per step)
        from diffusers import EulerDiscreteScheduler
        pipe.scheduler = EulerDiscreteScheduler.from_config(scheduler_cfg, timestep_spacing="trailing")
    elif a.lcm:       # DMD2 / LCM distilled model: LCM sampler, CFG 1 (one UNet call per step)
        from diffusers import LCMScheduler
        pipe.scheduler = LCMScheduler.from_config(scheduler_cfg, original_inference_steps=1000)
    elif a.schedule == "karras":
        pipe.scheduler = DPMSolverMultistepScheduler.from_config(scheduler_cfg, use_karras_sigmas=True,
                                                                 algorithm_type="sde-dpmsolver++", solver_order=2)
    else:
        pipe.scheduler = DPMSolverMultistepScheduler.from_config(scheduler_cfg, use_karras_sigmas=False,
                                                                 timestep_spacing="trailing",
                                                                 algorithm_type="sde-dpmsolver++", solver_order=2)
    steps_list = [int(x) for x in a.steps.split(",")]
    os.makedirs(a.out, exist_ok=True)
    lists = {1: [], 2: [], 3: []}
    count = [0]

    def spy(sample, timestep, encoder_hidden_states, *args, added_cond_kwargs=None, **kw):
        t = timestep.reshape(-1)[0].float().reshape(1, 1)
        outs = []
        for b in range(sample.shape[0]):      # CFG batch [uncond, cond]: one call per row
            lat = sample[b:b + 1].permute(0, 2, 3, 1).contiguous()
            eps, T = run_parts(unet, lat, t, encoder_hidden_states[b:b + 1],
                               added_cond_kwargs["text_embeds"][b:b + 1], added_cond_kwargs["time_ids"][b:b + 1])
            T = dict(T, ref=eps)
            n = count[0]
            count[0] += 1
            paths = {}
            for name, arr in T.items():
                paths[name] = os.path.join(a.out, f"{n:03d}_{name}.raw")
                arr.float().contiguous().numpy().tofile(paths[name])
            for k, P in ((1, Part1), (2, Part2), (3, Part3)):
                lists[k].append(" ".join(f"{nm}:={paths[nm]}" for nm in P.in_names))
            outs.append(eps.permute(0, 3, 1, 2))
            print(f"  call {n}: t={float(t):.1f}", flush=True)
        return (torch.cat(outs),)
    unet.forward = spy

    for i, (p, (e, ne, pe, npe)) in enumerate(zip(prompts, embs)):
        n_steps = steps_list[i % len(steps_list)]
        print(f"[{i + 1}/{len(prompts)}] {n_steps} steps, {a.schedule}: {p}", flush=True)
        pipe(prompt_embeds=e, negative_prompt_embeds=ne, pooled_prompt_embeds=pe, negative_pooled_prompt_embeds=npe,
             num_inference_steps=n_steps, guidance_scale=a.cfg, height=a.res, width=a.res, output_type="latent",
             generator=torch.Generator().manual_seed(a.seed + i))
    for k in lists:
        open(os.path.join(a.out, f"part{k}_list.txt"), "w").write("\n".join(lists[k]) + "\n")
    print(f"{count[0]} UNet calls -> {a.out}/part{{1,2,3}}_list.txt")


if __name__ == "__main__":
    main()
