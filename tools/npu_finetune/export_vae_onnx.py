#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Exports the fine-tune's own VAE decoder to ONNX with the input and output npu_engine.cpp expects (the same
as Qualcomm's vae.bin), and writes calibration data: final latents of real pictures and the fp32 decoded image
of each, to compare the quantized model with.

    latent  float32 [1, 64, 64, 4]     NHWC, the sampler's final latent (the graph divides by 0.18215 itself)
  ->
    image   float32 [1, 512, 512, 3]   NHWC RGB in [0, 1] (clamped in the graph)

Why our own: Qualcomm's compiled vae.bin may only be redistributed inside an app, so a public model repo
cannot carry it.

    python export_vae_onnx.py --model Lykon/dreamshaper-8 --out work/vae/vae.onnx \\
        --calib work/vae_calib --prompts-file tools/npu_finetune/prompts.txt --steps 15
then
    NAME=vae QUANT_EXTRA=--use_per_row_quantization \\
        bash convert_quantize_compile.sh work/vae/vae.onnx work/vae_calib/input_list.txt work/vae_out
"""
import argparse, os
import numpy as np
import torch
from diffusers import AutoencoderKL, DPMSolverMultistepScheduler, StableDiffusionPipeline


class Wrapper(torch.nn.Module):
    def __init__(self, vae):
        super().__init__()
        self.vae = vae
        self.scale = float(vae.config.scaling_factor)

    def forward(self, latent):
        z = latent.permute(0, 3, 1, 2) / self.scale                     # NHWC -> NCHW, undo SD's latent scaling
        x = self.vae.decode(z, return_dict=False)[0]                     # [-1, 1]
        return ((x + 1) / 2).clamp(0, 1).permute(0, 2, 3, 1)            # NHWC in [0, 1]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-8")
    ap.add_argument("--out", default="vae.onnx")
    ap.add_argument("--calib", help="folder for calibration data (final latents + fp32 decoded images)")
    ap.add_argument("--prompts-file")
    ap.add_argument("--steps", type=int, default=15)
    ap.add_argument("--seed", type=int, default=3000)
    ap.add_argument("--negative-prompt", default=None, help="default: make_calibration.APP_NEGATIVE")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    vae = AutoencoderKL.from_pretrained(a.model, subfolder="vae", torch_dtype=torch.float32).eval()
    model = Wrapper(vae).eval()
    torch.onnx.export(model, (torch.randn(1, 64, 64, 4),), a.out, input_names=["latent"], output_names=["image"],
                      opset_version=17, do_constant_folding=True, dynamo=False)
    print("wrote", a.out)

    if a.calib:
        import sys
        sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
        from make_calibration import APP_NEGATIVE
        prompts = [l.strip() for l in open(a.prompts_file) if l.strip()]
        pipe = StableDiffusionPipeline.from_pretrained(a.model, torch_dtype=torch.float32, safety_checker=None)
        pipe.scheduler = DPMSolverMultistepScheduler.from_config(pipe.scheduler.config, use_karras_sigmas=True,
                                                                 algorithm_type="dpmsolver++", solver_order=2)
        os.makedirs(a.calib, exist_ok=True)
        lines = []
        for n, p in enumerate(prompts):
            lp = os.path.abspath(os.path.join(a.calib, f"{n:03d}_latent.raw"))
            if os.path.exists(lp) and os.path.exists(os.path.join(a.calib, f"{n:03d}_ref.raw")):
                lines.append(f"latent:={lp}")                   # already there (resumed run)
                continue
            print(f"[{n + 1}/{len(prompts)}] {p}", flush=True)
            lat = pipe(p, negative_prompt=a.negative_prompt or APP_NEGATIVE, num_inference_steps=a.steps,
                       guidance_scale=7.5, height=512, width=512, output_type="latent",
                       generator=torch.Generator().manual_seed(a.seed + n)).images     # [1, 4, 64, 64], scaled
            lat_nhwc = lat.permute(0, 2, 3, 1).contiguous()
            img = model(lat_nhwc)
            lat_nhwc.numpy().astype(np.float32).tofile(lp)
            img.numpy().astype(np.float32).tofile(os.path.join(a.calib, f"{n:03d}_ref.raw"))   # written last
            lines.append(f"latent:={lp}")
        open(os.path.join(a.calib, "input_list.txt"), "w").write("\n".join(lines) + "\n")
        print(len(lines), "calibration latents ->", os.path.join(a.calib, "input_list.txt"))


if __name__ == "__main__":
    main()
