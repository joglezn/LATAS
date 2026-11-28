#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Exports the Stable Diffusion VAE ENCODER to ONNX for the NPU, so the app can start a picture from a photo
(image-to-image) on the NPU models. One encoder serves SD 1.5, SD 2.1 and DreamShaper 8: SD 2.1's encoder
is byte-identical to SD 1.5's, and DreamShaper 8's differs by 0.13 % in the latent (66 dB PSNR once decoded).

    image   float32 [1, S, S, 3]       (S = 512 by default, --size S for SDXL: 768 / 1024) NHWC RGB in [0, 1] (the graph maps it to [-1, 1])
  ->
    latent  float32 [1, S/8, S/8, 4]   NHWC, the MEAN of the latent distribution already multiplied by the VAE's scaling factor (0.18215 for SD 1.x, 0.13025 for SDXL), i.e.
                                       the same scale the UNet works in (the decoder, vae.bin, divides it back)

    python export_vae_encoder.py --model stable-diffusion-v1-5/stable-diffusion-v1-5 --out work/venc/vae_encoder.onnx \\
        --calib work/venc_calib --images work/venc_images
then
    NAME=vae_encoder QUANT_EXTRA=--use_per_row_quantization \\
        bash convert_quantize_compile.sh work/venc/vae_encoder.onnx work/venc_calib/input_list.txt work/venc_out

Calibration pictures: every .png/.jpg in --images (centre-cropped and scaled to 512), each with its fp32 latent next to it
(NNN_ref.raw) to compare the compiled model with (compare_quantized.py). `--generate N` first makes N pictures with the
model's own pipeline from vae_prompts.txt (8 steps), which is slow on a CPU (~45 s each).
"""
import argparse, glob, os
import numpy as np
import torch
from diffusers import AutoencoderKL


class Encoder(torch.nn.Module):
    def __init__(self, vae):
        super().__init__()
        self.vae = vae
        self.scale = float(vae.config.scaling_factor)

    def forward(self, image):
        x = image.permute(0, 3, 1, 2) * 2 - 1                          # NHWC [0,1] -> NCHW [-1,1]
        mean = self.vae.encode(x).latent_dist.mean                      # deterministic: the mean, not a sample
        return (mean * self.scale).permute(0, 2, 3, 1)                  # NHWC, in the UNet's latent scale


def load_square(path, size=512):
    from PIL import Image
    im = Image.open(path).convert("RGB")
    s = min(im.size)
    l, t = (im.width - s) // 2, (im.height - s) // 2
    im = im.crop((l, t, l + s, t + s)).resize((size, size), Image.LANCZOS)
    return np.asarray(im).astype(np.float32) / 255.0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="stable-diffusion-v1-5/stable-diffusion-v1-5")
    ap.add_argument("--out", default="vae_encoder.onnx")
    ap.add_argument("--size", type=int, default=512, help="picture side in pixels (512 for SD 1.x, 768 / 1024 for the SDXL encoders); the latent is size/8")
    ap.add_argument("--calib", help="folder for calibration data (NNN_image.raw, NNN_ref.raw, input_list.txt)")
    ap.add_argument("--images", help="folder of calibration pictures (.png/.jpg)")
    ap.add_argument("--generate", type=int, default=0, help="first generate N pictures into --images with DreamShaper 8")
    ap.add_argument("--gen-model", default="Lykon/dreamshaper-8")
    ap.add_argument("--prompts-file", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "vae_prompts.txt"))
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    vae = AutoencoderKL.from_pretrained(a.model, subfolder="vae", torch_dtype=torch.float32).eval()
    enc = Encoder(vae).eval()

    if a.generate and a.images:
        from diffusers import DPMSolverMultistepScheduler, StableDiffusionPipeline
        os.makedirs(a.images, exist_ok=True)
        prompts = [l.strip() for l in open(a.prompts_file) if l.strip()][: a.generate]
        pipe = StableDiffusionPipeline.from_pretrained(a.gen_model, torch_dtype=torch.float32, safety_checker=None, variant="fp16")   # fp16 files (half the download), computed in fp32
        pipe.scheduler = DPMSolverMultistepScheduler.from_config(pipe.scheduler.config, use_karras_sigmas=True,
                                                                 algorithm_type="dpmsolver++", solver_order=2)
        for n, p in enumerate(prompts):
            f = os.path.join(a.images, f"gen_{n:03d}.png")
            if os.path.exists(f):
                continue
            print(f"[{n + 1}/{len(prompts)}] {p}", flush=True)
            pipe(p, num_inference_steps=8, guidance_scale=7.0, height=512, width=512,
                 generator=torch.Generator().manual_seed(7000 + n)).images[0].save(f)
        del pipe

    torch.onnx.export(enc, (torch.rand(1, a.size, a.size, 3),), a.out, input_names=["image"], output_names=["latent"],
                      opset_version=17, do_constant_folding=True, dynamo=False)
    print("wrote", a.out)

    if a.calib and a.images:
        os.makedirs(a.calib, exist_ok=True)
        files = sorted(sum((glob.glob(os.path.join(a.images, e)) for e in ("*.png", "*.jpg", "*.jpeg")), []))
        lines = []
        for n, f in enumerate(files):
            x = load_square(f, a.size)
            # two variants of each picture (as is, mirrored) so a few pictures give a spread of activations
            for v, arr in enumerate((x, x[:, ::-1].copy())):
                k = n * 2 + v
                t = torch.from_numpy(arr)[None]
                ip = os.path.abspath(os.path.join(a.calib, f"{k:03d}_image.raw"))
                rp = os.path.join(a.calib, f"{k:03d}_ref.raw")
                if not (os.path.exists(ip) and os.path.exists(rp) and os.path.getsize(rp) > 0 and os.path.getmtime(rp) >= os.path.getmtime(ip)):   # resumable
                    arr.astype(np.float32).tofile(ip)
                    enc(t).numpy().astype(np.float32).tofile(rp)
                lines.append(f"image:={ip}")
        open(os.path.join(a.calib, "input_list.txt"), "w").write("\n".join(lines) + "\n")
        print(len(lines), "calibration samples ->", os.path.join(a.calib, "input_list.txt"))


if __name__ == "__main__":
    main()
