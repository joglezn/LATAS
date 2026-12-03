#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Exports DreamShaper XL Turbo's own VAE decoder at 768 px to ONNX for the NPU, with calibration / evaluation data.

    latent  float32 [1, 96, 96, 4]     NHWC, the sampler's final latent (the graph divides by scaling_factor 0.13025)
  ->
    image   float32 [1, 768, 768, 3]   NHWC RGB in [0, 1] (clamped in the graph)

Calibration latents without running the UNet again: every UNet call recorded by make_calibration_sdxl.py gives, with
its CFG partner, a denoised estimate  x0 = x - sigma * eps_cfg  (x = the recorded scaled input * sqrt(sigma^2 + 1),
eps_cfg = eps_uncond + cfg * (eps_cond - eps_uncond), sigma from the timestep as the scheduler does): latents of
four noise levels per prompt, the last one being what the sampler outputs. fp32 decoded images are the references.

    python export_sdxl_vae.py --out work/sdxl/vae/vae.onnx --calib work/sdxl/vae/calib --from work/sdxl/calib \
        --eval work/sdxl/vae/eval --eval-from work/sdxl/heldout
then  NAME=vae QUANT_EXTRA=--use_per_row_quantization bash convert_quantize_compile.sh work/sdxl/vae/vae.onnx \
        work/sdxl/vae/calib/input_list.txt work/sdxl/vae_out
"""
import argparse, os
import numpy as np
import torch


class Wrapper(torch.nn.Module):
    def __init__(self, vae):
        super().__init__()
        self.vae = vae
        self.scale = float(vae.config.scaling_factor)

    def forward(self, latent):
        z = latent.permute(0, 3, 1, 2) / self.scale
        x = self.vae.decode(z, return_dict=False)[0]
        return ((x + 1) / 2).clamp(0, 1).permute(0, 2, 3, 1)


def sigma_of(t, alphas_cumprod):
    sig = ((1 - alphas_cumprod) / alphas_cumprod) ** 0.5
    return float(np.exp(np.interp(t, np.arange(len(sig)), np.log(sig))))


def denoised_latents(folder, cfg, ac, res, lcm=False):
    """x0 estimates (NHWC float32 [1, n, n, 4]) from the recorded calls of one folder (pairs: uncond, cond)."""
    n = res // 8
    calls = sorted({int(f[:3]) for f in os.listdir(folder) if f.endswith("_ref.raw")})
    out = []
    for k in (calls if lcm else calls[::2]):
        rd = lambda j, name: np.fromfile(os.path.join(folder, f"{j:03d}_{name}.raw"), np.float32)
        x_s, t = rd(k, "latent"), float(rd(k, "timestep")[0])
        s = sigma_of(t, ac)
        if lcm:      # one call per step, no CFG partner (DMD2 / LCM, CFG 1)
            out.append((x_s * (s * s + 1) ** 0.5 - s * rd(k, "ref")).reshape(1, n, n, 4).astype(np.float32))
            continue
        eu, ec = rd(k, "ref"), rd(k + 1, "ref")
        x0 = x_s * (s * s + 1) ** 0.5 - s * (eu + cfg * (ec - eu))
        out.append(x0.reshape(1, n, n, 4).astype(np.float32))
    return out


def main():
    from diffusers import AutoencoderKL, DPMSolverMultistepScheduler
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-xl-v2-turbo")
    ap.add_argument("--out", required=True)
    ap.add_argument("--res", type=int, default=768)
    ap.add_argument("--cfg", type=float, default=2.0)
    ap.add_argument("--calib"); ap.add_argument("--from", dest="src", help="calibration folder of make_calibration_sdxl.py")
    ap.add_argument("--eval"); ap.add_argument("--eval-from")
    ap.add_argument("--lcm", action="store_true", help="calibration folders recorded with --lcm (one call per step)")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    vae = AutoencoderKL.from_pretrained(a.model, subfolder="vae", torch_dtype=torch.float16).float().eval()
    model = Wrapper(vae).eval()
    n = a.res // 8
    torch.onnx.export(model, (torch.randn(1, n, n, 4),), a.out, input_names=["latent"], output_names=["image"],
                      opset_version=17, do_constant_folding=True, dynamo=False)
    print("wrote", a.out, flush=True)
    ac = DPMSolverMultistepScheduler.from_pretrained(a.model, subfolder="scheduler").alphas_cumprod.numpy()
    for dst, src in ((a.calib, a.src), (a.eval, a.eval_from)):
        if not dst:
            continue
        os.makedirs(dst, exist_ok=True)
        lines = []
        for i, lat in enumerate(denoised_latents(src, a.cfg, ac, a.res, a.lcm)):
            lp = os.path.abspath(os.path.join(dst, f"{i:03d}_latent.raw"))
            lat.tofile(lp)
            model(torch.from_numpy(lat)).numpy().astype(np.float32).tofile(os.path.join(dst, f"{i:03d}_ref.raw"))
            lines.append(f"latent:={lp}")
            print(f"  {dst}: {i + 1} (latent range {lat.min():.2f} .. {lat.max():.2f})", flush=True)
        open(os.path.join(dst, "input_list.txt"), "w").write("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
