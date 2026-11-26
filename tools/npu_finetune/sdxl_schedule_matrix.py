#!/usr/bin/env python3
"""Grid test of sampler settings on an SDXL model in fp32 (people, hands and full-body prompts): loads the text encoders,
the UNet and the VAE once, renders every prompt x setting with the same noise per prompt, and writes one contact sheet
(rows = prompts, columns = settings) plus two colour metrics (mean saturation, share of "neon" pixels: saturation and
value both above 0.85), because the failure to look for is burnt neon colour and halos, besides anatomy.

    python sdxl_schedule_matrix.py --model Lykon/dreamshaper-xl-v2-turbo --out work/pic/matrix_dsxl \
        --configs u4c2=uniform,4,2,768 k4c2=karras,4,2,768 u8c2=uniform,8,2,768
A setting is name=schedule,steps,cfg,res. cfg 1 skips the unconditional pass; cfg > 1 uses the app's negative prompt.
"""
import argparse, gc, os, sys, time
from types import SimpleNamespace
import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from sdxl_reference_pipeline import schedule, sde_step, euler_a_step, encode_text, load_vae  # noqa: E402
from sdxl_parts import run_parts  # noqa: E402
from make_calibration import APP_NEGATIVE  # noqa: E402


def main():
    from diffusers import AutoencoderKL, UNet2DConditionModel
    from PIL import Image, ImageDraw
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--prompts-file", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "prompts_anatomy.txt"))
    ap.add_argument("--configs", nargs="+", required=True)
    ap.add_argument("--seed", type=int, default=11)
    ap.add_argument("--negative", default=APP_NEGATIVE)
    ap.add_argument("--loras", nargs="*", default=[], help="path.safetensors:scale, merged into the UNet (lora_merge.py)")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    os.makedirs(a.out, exist_ok=True)
    prompts = [l.strip().split("|", 1) for l in open(a.prompts_file) if l.strip()]
    cfgs = []
    for c in a.configs:
        name, spec = c.split("=")
        sch, steps, cfg, res, *rest = spec.split(",")      # optional 5th field: sampler (dpm2m = DPM++ 2M SDE, default, or euler_a)
        cfgs.append((name, sch, int(steps), float(cfg), int(res), rest[0] if rest else "dpm2m"))

    t0 = time.time()
    emb = encode_text(SimpleNamespace(mode="fp32", model=a.model), [p[1] for p in prompts] + [a.negative], a.out)
    neg = emb[-1]
    print(f"text done {time.time() - t0:.0f} s", flush=True)
    unet = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", variant="fp16").float().eval()
    if a.loras:
        from lora_merge import merge_loras
        merge_loras(unet, [(l.rsplit(":", 1)[0], float(l.rsplit(":", 1)[1])) for l in a.loras])

    def call(lat, t, e, pooled, res):
        tid = torch.tensor([[res, res, 0, 0, res, res]], dtype=torch.float32)
        return run_parts(unet, torch.from_numpy(lat), torch.tensor([[t]], dtype=torch.float32), torch.from_numpy(e),
                         torch.from_numpy(pooled), tid)[0].numpy()

    latents, cost = {}, {}
    for name, sch, steps, cfg, res, sampler in cfgs:
        n = res // 8
        step_fn = euler_a_step if sampler == "euler_a" else sde_step
        sig, ts = schedule(steps, sch)
        t1 = time.time()
        for pi, (pname, _) in enumerate(prompts):
            rng = np.random.default_rng(a.seed + pi)
            x = (rng.standard_normal((1, n, n, 4)) * sig[0]).astype(np.float32)
            st = [None, None]
            for i in range(steps):
                c_in = 1.0 / np.sqrt(sig[i] ** 2 + 1.0)
                xs = (x * c_in).astype(np.float32)
                ec = call(xs, float(ts[i]), *emb[pi], res)
                eps = ec
                if cfg != 1.0:
                    eu = call(xs, float(ts[i]), *neg, res)
                    eps = eu + cfg * (ec - eu)
                x = step_fn(x, (x - sig[i] * eps).astype(np.float32), i, sig, st, rng)
            latents[(name, pname)] = x
        cost[name] = (time.time() - t1) / len(prompts)
        print(f"{name}: {sch}/{sampler} {steps} steps cfg {cfg} {res}px  {cost[name]:.0f} s per picture (fp32, this machine)", flush=True)
    del unet
    gc.collect()

    vae = load_vae(a.model)
    if any(c[4] > 768 for c in cfgs):
        vae.enable_tiling()
    scale = float(vae.config.scaling_factor)
    imgs, metrics = {}, {c[0]: [] for c in cfgs}
    for (name, pname), x in latents.items():
        z = torch.from_numpy(x).permute(0, 3, 1, 2) / scale
        im = ((vae.decode(z, return_dict=False)[0] + 1) / 2).clamp(0, 1)[0].permute(1, 2, 0).numpy()
        img = Image.fromarray((im * 255 + 0.5).astype(np.uint8))
        os.makedirs(os.path.join(a.out, name), exist_ok=True)
        img.save(os.path.join(a.out, name, pname + ".png"))
        hsv = np.asarray(img.convert("HSV"), np.float32) / 255
        metrics[name].append((float(hsv[..., 1].mean()), float(((hsv[..., 1] > 0.85) & (hsv[..., 2] > 0.85)).mean())))
        imgs[(name, pname)] = img
    cell = 384
    sheet = Image.new("RGB", (cell * len(cfgs), (cell + 18) * len(prompts)), "white")
    d = ImageDraw.Draw(sheet)
    for ci, c in enumerate(cfgs):
        for pi, (pname, _) in enumerate(prompts):
            sheet.paste(imgs[(c[0], pname)].resize((cell, cell)), (ci * cell, pi * (cell + 18) + 18))
            if pi == 0 or True:
                d.text((ci * cell + 4, pi * (cell + 18) + 3), f"{pname}  [{c[0]}: {c[1]} {c[2]} steps, cfg {c[3]:g}, {c[4]} px]", fill="black")
    sheet.save(os.path.join(a.out, "sheet.png"))
    print("\nsetting        mean saturation   neon pixels   s/picture")
    for name, sch, steps, cfg, res, sampler in cfgs:
        m = np.mean(metrics[name], axis=0)
        print(f"{name:12s}   {m[0]:.3f}             {100 * m[1]:.2f} %        {cost[name]:.0f}")
    print("wrote", os.path.join(a.out, "sheet.png"))


if __name__ == "__main__":
    main()
