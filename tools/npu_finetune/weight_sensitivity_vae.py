#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""weight_sensitivity.py for the SDXL VAE decoder: which convolutions cost the most image error when their weights go
to 8 bits (per output channel, symmetric: what the quantizer does), measured in PyTorch with fp32 activations on
calibration latents (export_sdxl_vae.py --calib) against the stored fp32 decodes. Writes the ranked list and a
converter override (16-bit weights for the top --top layers; initializer names are "vae.<module>.weight").

    python weight_sensitivity_vae.py --calib work/sdxl/vae/calib --samples 3,17 --top 12 \
        --layers-out work/sdxl/vae/sensitive_layers.json --overrides-out work/sdxl/vae/vae.overrides.json
then CONV_EXTRA="--quantization_overrides work/sdxl/vae/vae.overrides.json" with convert_quantize_compile.sh (NAME=vae).
"""
import argparse, json, os, sys, time
import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from weight_sensitivity import fake_quant  # noqa: E402
from export_sdxl_vae import Wrapper  # noqa: E402


def main():
    from diffusers import AutoencoderKL
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-xl-v2-turbo")
    ap.add_argument("--calib", required=True)
    ap.add_argument("--samples", default="3,17")
    ap.add_argument("--res", type=int, default=768)
    ap.add_argument("--top", type=int, default=12)
    ap.add_argument("--layers-out", required=True)
    ap.add_argument("--overrides-out")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    vae = AutoencoderKL.from_pretrained(a.model, subfolder="vae", torch_dtype=torch.float16).float().eval()
    model = Wrapper(vae).eval()
    n = a.res // 8
    S = []
    for k in [int(s) for s in a.samples.split(",")]:
        S.append((torch.from_numpy(np.fromfile(f"{a.calib}/{k:03d}_latent.raw", np.float32).reshape(1, n, n, 4)),
                  torch.from_numpy(np.fromfile(f"{a.calib}/{k:03d}_ref.raw", np.float32).reshape(1, a.res, a.res, 3))))

    def err():
        return float(np.mean([float((model(x) - r).norm() / r.norm()) for x, r in S]))

    print("fp32 check (should be ~0): %.5f" % err(), flush=True)
    layers = [(nm, m) for nm, m in model.vae.named_modules() if isinstance(m, torch.nn.Conv2d)]
    orig = {nm: m.weight.data.clone() for nm, m in layers}
    for nm, m in layers:
        m.weight.data = fake_quant(orig[nm], 8)
    print(f"all {len(layers)} convs at 8 bits: relative error {err():.4f}", flush=True)
    for nm, m in layers:
        m.weight.data = orig[nm]
    res, t0 = [], time.time()
    for i, (nm, m) in enumerate(layers):
        m.weight.data = fake_quant(orig[nm], 8)
        res.append((f"vae.{nm}", err(), m.weight.numel()))
        m.weight.data = orig[nm]
        if i % 5 == 0:
            print(f"  {i}/{len(layers)} ({time.time() - t0:.0f} s)", flush=True)
    res.sort(key=lambda r: -r[1])
    for nm, e, p in res[:20]:
        print(f"  {e:.5f}  {p / 1e6:6.2f} M  {nm}")
    json.dump(res, open(a.layers_out, "w"), indent=0)
    if a.overrides_out:
        enc = {}
        for nm, _, _ in res[: a.top]:
            w = float(orig[nm[len("vae."):]].abs().max())
            enc[nm + ".weight"] = [{"bitwidth": 16, "dtype": "int", "is_symmetric": "True", "min": -w, "max": w}]
        json.dump({"activation_encodings": {}, "param_encodings": enc}, open(a.overrides_out, "w"), indent=1)
        print(f"wrote {a.overrides_out}: top {a.top} at 16 bits ({sum(r[2] for r in res[:a.top]) / 1e6:.1f} M parameters)")


if __name__ == "__main__":
    main()
