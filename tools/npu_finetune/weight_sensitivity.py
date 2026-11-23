#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Which part of the quantization error comes from the 8-bit weights, and from which layers.

Fake-quantizes the UNet's conv / linear weights in PyTorch the way qairt-quantizer does (8-bit, per output
channel, symmetric) and measures the relative error of the output against the fp32 reference on calibration
samples (make_calibration.py):
  1. all weights at 8 bits (activations in fp32): if this is close to the error measured on the HTP
     simulator, the weights dominate and AdaRound / 16-bit weights for some layers can help;
  2. one layer at a time at 8 bits: the layers whose own error is largest are the candidates for 16-bit
     weights (--layers-out writes them, ranked).

    python weight_sensitivity.py --model Lykon/dreamshaper-8 --calib work/calib --samples 10,3 --per-layer \\
        --layers-out work/sensitive_layers.json
"""
import argparse, json, time
import numpy as np
import torch
from diffusers import UNet2DConditionModel


def fake_quant_tensor(w, bits=8):
    """Asymmetric per-tensor quantization: what qairt-quantizer does to MatMul weights (the UNet's linear
    layers) without --use_per_row_quantization (scale = (max - min) / 255, integer offset)."""
    lo, hi = min(float(w.min()), 0.0), max(float(w.max()), 0.0)
    scale = (hi - lo) / (2 ** bits - 1)
    offset = round(lo / scale)
    q = torch.clamp(torch.round(w / scale) - offset, 0, 2 ** bits - 1)
    return (q + offset) * scale


def fake_quant(w, bits=8):
    """Symmetric per-output-channel quantization (axis 0), as for QNN conv weights (and MatMul weights with
    --use_per_row_quantization)."""
    flat = w.reshape(w.shape[0], -1)
    scale = flat.abs().amax(dim=1).clamp(min=1e-12) / (2 ** (bits - 1) - 1)
    q = torch.round(flat / scale[:, None]).clamp(-(2 ** (bits - 1) - 1), 2 ** (bits - 1) - 1)
    return (q * scale[:, None]).reshape(w.shape)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-8")
    ap.add_argument("--calib", required=True)
    ap.add_argument("--samples", default="10,3")
    ap.add_argument("--bits", type=int, default=8)
    ap.add_argument("--per-layer", action="store_true")
    ap.add_argument("--layers-out")
    ap.add_argument("--linear", choices=["per-row", "per-tensor"], default="per-row",
                    help="scheme of the linear layers' weights (per-tensor = the quantizer's default for MatMul)")
    ap.add_argument("--keep16", help="sensitive_layers.json: keep its first --top layers at 16 bits")
    ap.add_argument("--top", type=int, default=0)
    ap.add_argument("--unet-weights", help="safetensors from gptq_unet.py: measure the baked weights instead")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    unet = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", torch_dtype=torch.float32).eval()
    baked_sd = None
    if a.unet_weights:
        from safetensors.torch import load_file
        baked_sd = load_file(a.unet_weights)
    samples = []
    for k in [int(s) for s in a.samples.split(",")]:
        f = {n: np.fromfile(f"{a.calib}/{k:03d}_{n}.raw", np.float32) for n in ("latent", "timestep", "text_emb", "ref")}
        samples.append((torch.from_numpy(f["latent"].reshape(1, 64, 64, 4)).permute(0, 3, 1, 2),
                        torch.from_numpy(f["timestep"]).reshape(1),
                        torch.from_numpy(f["text_emb"].reshape(1, 77, 768)),
                        torch.from_numpy(f["ref"].reshape(1, 64, 64, 4)).permute(0, 3, 1, 2), float(f["timestep"][0])))

    def errors():
        out = []
        for x, t, e, ref, _ in samples:
            y = unet(x, t, e, return_dict=False)[0]
            out.append(float((y - ref).norm() / ref.norm()))
        return out

    print("fp32 (check, should be ~0):", ["%.5f" % v for v in errors()])
    layers = [(n, m) for n, m in unet.named_modules() if isinstance(m, (torch.nn.Conv2d, torch.nn.Linear))]
    orig = {n: m.weight.data.clone() for n, m in layers}
    fp32 = {n: w.clone() for n, w in orig.items()}
    if baked_sd is not None:
        # The quantizer will round the baked weights again: check that this gives back the same values.
        worst = 0.0
        for n, m in layers:
            b = baked_sd[n + ".weight"]
            if not torch.equal(b, orig[n]):
                s_ = b.reshape(b.shape[0], -1).abs().amax(1) / (2 ** (a.bits - 1) - 1)
                d_ = (fake_quant(b.half().float(), a.bits) - b).reshape(b.shape[0], -1).abs() / s_[:, None]
                worst = max(worst, float(d_.max()))
            orig[n] = b.clone()
        print(f"baked weights re-quantized from fp16: worst change {worst:.4f} of a step (0 = the bake survives)")
    keep = set()
    if a.keep16 and a.top:
        keep = {r[0] for r in json.load(open(a.keep16))[: a.top]}

    def q(n, m):
        if n in keep:                                   # 16-bit layers start from the unbaked weights
            return fake_quant(fp32[n], 16)
        if isinstance(m, torch.nn.Linear) and a.linear == "per-tensor":
            return fake_quant_tensor(orig[n], a.bits)
        return fake_quant(orig[n], a.bits)

    for n, m in layers:
        m.weight.data = q(n, m)
    print(f"all {len(layers)} weight tensors at {a.bits} bits (linear {a.linear}, {len(keep)} kept at 16), t =",
          [s[4] for s in samples], "->", ["%.4f" % v for v in errors()], flush=True)
    for n, m in layers:
        m.weight.data = orig[n]

    if a.per_layer:
        res = []
        t0 = time.time()
        for i, (n, m) in enumerate(layers):
            m.weight.data = fake_quant(orig[n], a.bits)
            res.append((n, float(np.mean(errors())), m.weight.numel()))
            m.weight.data = orig[n]
            if i % 25 == 0:
                print(f"  {i}/{len(layers)} ({time.time() - t0:.0f} s)", flush=True)
        res.sort(key=lambda r: -r[1])
        print("most sensitive layers (mean relative error with only this layer at %d bits):" % a.bits)
        for n, e, p in res[:30]:
            print(f"  {e:.4f}  {p / 1e6:6.2f} M  {n}")
        if a.layers_out:
            json.dump(res, open(a.layers_out, "w"), indent=0)


if __name__ == "__main__":
    main()
