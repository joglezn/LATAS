#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""weight_sensitivity.py for the SDXL UNet (parts chained as in sdxl_parts.py, samples from
make_calibration_sdxl.py). Fake-quantizes weights to 8 bits per output channel (what the quantizer does with
--use_per_row_quantization) and measures the relative error of noise_pred against the fp32 reference.

By default only convolutions are ranked (--convs-only, the default): only those can get 16-bit weights through
a converter override (linear layers become anonymous ONNX constants), and the SDXL UNet has ~4x as many
layers as SD 1.5, each forward ~12 s on 4 cores.

    python weight_sensitivity_sdxl.py --calib work/sdxl/calib --samples 6,13 --layers-out work/sdxl/sensitive_layers.json
"""
import argparse, json, os, sys, time
import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from sdxl_parts import run_parts  # noqa: E402
from weight_sensitivity import fake_quant  # noqa: E402

NAMES = ("latent", "timestep", "text_emb", "text_embeds", "time_ids", "ref")


def load_sample(calib, k, res):
    f = {n: np.fromfile(f"{calib}/{k:03d}_{n}.raw", np.float32) for n in NAMES}
    n = res // 8
    return (torch.from_numpy(f["latent"].reshape(1, n, n, 4)), torch.from_numpy(f["timestep"]).reshape(1, 1),
            torch.from_numpy(f["text_emb"].reshape(1, 77, -1)), torch.from_numpy(f["text_embeds"].reshape(1, -1)),
            torch.from_numpy(f["time_ids"].reshape(1, 6)), torch.from_numpy(f["ref"].reshape(1, n, n, 4)),
            float(f["timestep"][0]))


def main():
    from diffusers import UNet2DConditionModel
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-xl-v2-turbo")
    ap.add_argument("--calib", required=True)
    ap.add_argument("--samples", default="6,13", help="low-noise samples matter most (error grows as t falls)")
    ap.add_argument("--res", type=int, default=768)
    ap.add_argument("--bits", type=int, default=8)
    ap.add_argument("--all-layers", action="store_true", help="also rank linear layers (4x slower)")
    ap.add_argument("--layers-out", required=True)
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    unet = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", variant="fp16").float().eval()
    samples = [load_sample(a.calib, int(k), a.res) for k in a.samples.split(",")]

    def errors():
        out = []
        for lat, t, e, pe, tid, ref, _ in samples:
            y, _ = run_parts(unet, lat, t, e, pe, tid)
            out.append(float((y - ref).norm() / ref.norm()))
        return out

    print("fp32 (check, should be ~0):", ["%.5f" % v for v in errors()], flush=True)
    kinds = (torch.nn.Conv2d, torch.nn.Linear) if a.all_layers else (torch.nn.Conv2d,)
    layers = [(n, m) for n, m in unet.named_modules() if isinstance(m, kinds)]
    orig = {n: m.weight.data.clone() for n, m in layers}
    for n, m in layers:
        m.weight.data = fake_quant(orig[n], a.bits)
    print(f"all {len(layers)} ranked layers at {a.bits} bits, t =", [s[6] for s in samples], "->",
          ["%.4f" % v for v in errors()], flush=True)
    for n, m in layers:
        m.weight.data = orig[n]
    res, t0 = [], time.time()
    for i, (n, m) in enumerate(layers):
        m.weight.data = fake_quant(orig[n], a.bits)
        res.append((n, float(np.mean(errors())), m.weight.numel()))
        m.weight.data = orig[n]
        if i % 10 == 0:
            print(f"  {i}/{len(layers)} ({time.time() - t0:.0f} s)", flush=True)
    res.sort(key=lambda r: -r[1])
    print("most sensitive layers (mean relative error with only this layer at %d bits):" % a.bits)
    for n, e, p in res[:40]:
        print(f"  {e:.4f}  {p / 1e6:6.2f} M  {n}")
    json.dump(res, open(a.layers_out, "w"), indent=0)


if __name__ == "__main__":
    main()
