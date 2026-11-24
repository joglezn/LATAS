#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""GPTQ for the UNet weights, baked into the model so the existing chain (export -> qairt-converter ->
qairt-quantizer) keeps working unchanged.

Why: on the HTP simulator almost all of the UNet's error came from its 8-bit weights (weight_sensitivity.py
reproduces it with fp32 activations). Round-to-nearest, what the quantizer does, picks each weight's nearest
grid point independently; GPTQ picks the rounding column by column and corrects the not-yet-rounded weights so
that the layer's OUTPUT on real inputs changes as little as possible (using H = X X^T of the layer's inputs).
It solves the same problem as AdaRound, but in closed form: minutes on a CPU instead of days.

Baking: every weight is written as q * s, with s exactly the scale the quantizer will compute (symmetric, per
output channel, s = max|w| / 127; that is the scheme for Conv and, with --use_per_row_quantization, for the
linear layers). The largest-magnitude weight of each row is never changed, so the quantizer finds the same s
and its own round-to-nearest gives back exactly our q (the fp16 storage of the DLC moves values by < 0.13 of a
step). Layers that see fewer tokens than 2x their input size (time embeddings: one token per call) are left
untouched: there is not enough data, and the quantizer rounds them as before.

    python gptq_unet.py --model Lykon/dreamshaper-8 --calib work/calib --samples even --out work/gptq_unet.safetensors \
        --keep16 work/sensitive_layers.json --top 12 --overrides-out work/keep12_overrides.json
    python export_unet_onnx.py --model Lykon/dreamshaper-8 --unet-weights work/gptq_unet.safetensors --out work/full_gptq/unet.onnx
then convert_quantize_compile.sh with QUANT_EXTRA=--use_per_row_quantization (required: the bake assumes it).
"""
import argparse, json, time
import numpy as np
import torch
import torch.nn.functional as F
from diffusers import UNet2DConditionModel
from safetensors.torch import save_file


def load_samples(calib, picks):
    out = []
    for k in picks:
        f = {n: np.fromfile(f"{calib}/{k:03d}_{n}.raw", np.float32) for n in ("latent", "timestep", "text_emb")}
        out.append((torch.from_numpy(f["latent"].reshape(1, 64, 64, 4)).permute(0, 3, 1, 2).contiguous(),
                    torch.from_numpy(f["timestep"]).reshape(1), torch.from_numpy(f["text_emb"].reshape(1, 77, 768))))
    return out


def layer_inputs_to_cols(m, x):
    """The matrix X (d x n) whose columns are the vectors the layer multiplies its weight with."""
    if isinstance(m, torch.nn.Linear):
        return x.reshape(-1, x.shape[-1]).T
    cols = F.unfold(x, m.kernel_size, dilation=m.dilation, padding=m.padding, stride=m.stride)  # (1, d, L)
    return cols[0]


def gptq_layer(W, H, bits=8, block=128, damp=0.01):
    """W: (rows, d) fp32. Returns W baked on the per-row symmetric grid, max-|w| element of each row kept."""
    rows, d = W.shape
    qmax = 2 ** (bits - 1) - 1
    W = W.clone()
    s = W.abs().amax(dim=1).clamp(min=1e-12) / qmax                  # (rows,) the quantizer's scale
    frozen = torch.zeros_like(W, dtype=torch.bool)
    frozen[torch.arange(rows), W.abs().argmax(dim=1)] = True
    frozen_val = W[frozen].clone()
    dead = torch.diag(H) == 0
    H = H.clone()
    H[dead, dead] = 1
    W[:, dead] = 0
    H.diagonal().add_(damp * torch.mean(torch.diag(H)))        # same as H += damp * mean * I, without a d x d eye
    Hinv = torch.linalg.cholesky(torch.cholesky_inverse(torch.linalg.cholesky(H)), upper=True)
    Q = torch.zeros_like(W)
    for i1 in range(0, d, block):
        i2 = min(i1 + block, d)
        W1 = W[:, i1:i2].clone()
        Q1 = torch.zeros_like(W1)
        Err1 = torch.zeros_like(W1)
        Hinv1 = Hinv[i1:i2, i1:i2]
        F1 = frozen[:, i1:i2]
        for i in range(i2 - i1):
            w = W1[:, i]
            q = torch.clamp(torch.round(w / s), -qmax, qmax) * s
            Q1[:, i] = q
            err = (w - q) / Hinv1[i, i]
            Err1[:, i] = err
            upd = err.unsqueeze(1) @ Hinv1[i, i:].unsqueeze(0)
            upd[F1[:, i:]] = 0                                       # never move a frozen element
            W1[:, i:] -= upd
        Q[:, i1:i2] = Q1
        upd = Err1 @ Hinv[i1:i2, i2:]
        upd[frozen[:, i2:]] = 0
        W[:, i2:] -= upd
    Q[frozen] = torch.round(frozen_val / s[frozen.nonzero()[:, 0]]) * s[frozen.nonzero()[:, 0]]
    return Q


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-8")
    ap.add_argument("--calib", required=True)
    ap.add_argument("--samples", default="even", help="'even', 'all' or a comma-separated list")
    ap.add_argument("--max-samples", type=int, default=32)
    ap.add_argument("--mem-gb", type=float, default=4.0, help="memory for the H matrices of one pass")
    ap.add_argument("--out", required=True)
    ap.add_argument("--keep16", help="sensitive_layers.json (weight_sensitivity.py): its first --top layers are "
                    "not baked and get 16-bit weights through a converter override written to --overrides-out")
    ap.add_argument("--top", type=int, default=12)
    ap.add_argument("--overrides-out")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    n_all = sum(1 for l in open(f"{a.calib}/input_list.txt") if l.strip())
    picks = (list(range(0, n_all, 2)) if a.samples == "even" else list(range(n_all)) if a.samples == "all"
             else [int(x) for x in a.samples.split(",")])[: a.max_samples]
    samples = load_samples(a.calib, picks)
    unet = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", torch_dtype=torch.float32).eval()
    keep = [r[0] for r in json.load(open(a.keep16))[: a.top]] if a.keep16 else []
    mods = dict(unet.named_modules())
    for n in keep:
        if not isinstance(mods[n], torch.nn.Conv2d):
            # Conv weights keep their PyTorch names in the dynamo export (unet.<module>.weight); linear ones
            # become anonymous constants, so an override could not name them.
            raise SystemExit(f"{n} is not a convolution: lower --top or extend the override naming")
    layers = [(n, m) for n, m in unet.named_modules()
              if isinstance(m, (torch.nn.Conv2d, torch.nn.Linear)) and getattr(m, "groups", 1) == 1 and n not in keep]
    dims = {n: (m.weight[0].numel()) for n, m in layers}
    # Passes: groups of layers whose H matrices fit in --mem-gb.
    groups, cur, cur_b = [], [], 0
    for n, m in layers:
        b = dims[n] ** 2 * 4
        if cur and cur_b + b > a.mem_gb * 1e9:
            groups.append(cur); cur, cur_b = [], 0
        cur.append((n, m)); cur_b += b
    groups.append(cur)
    print(f"{len(layers)} layers, {len(samples)} samples, {len(groups)} passes", flush=True)

    baked, skipped, t0 = {}, [], time.time()
    for g, group in enumerate(groups):
        H = {n: torch.zeros(dims[n], dims[n]) for n, _ in group}
        cnt = {n: 0 for n, _ in group}
        hooks = []
        for n, m in group:
            def hook(mod, inp, out, n=n):
                X = layer_inputs_to_cols(mod, inp[0].float())
                H[n].addmm_(X, X.T)
                cnt[n] += X.shape[1]
            hooks.append(m.register_forward_hook(hook))
        for x, t, e in samples:
            unet(x, t, e, return_dict=False)
        for h in hooks:
            h.remove()
        for n, m in group:
            if cnt[n] < 2 * dims[n]:
                skipped.append(n)
                continue
            W = m.weight.data.reshape(m.weight.shape[0], -1).float()
            Q = gptq_layer(W, H[n] / cnt[n])
            baked[n + ".weight"] = Q.reshape(m.weight.shape).contiguous()
        del H
        print(f"pass {g + 1}/{len(groups)} done ({time.time() - t0:.0f} s, {len(baked)} baked)", flush=True)

    sd = {k: v.clone() for k, v in unet.state_dict().items()}
    sd.update(baked)
    save_file(sd, a.out)
    if keep and a.overrides_out:
        enc = {}
        for n in keep:
            m = float(mods[n].weight.abs().max())
            enc[f"unet.{n}.weight"] = [{"bitwidth": 16, "dtype": "int", "is_symmetric": "True", "min": -m, "max": m}]
        json.dump({"activation_encodings": {}, "param_encodings": enc}, open(a.overrides_out, "w"), indent=1)
        print(f"wrote {a.overrides_out}: {len(keep)} layers at 16 bits: CONV_EXTRA=\"--quantization_overrides {a.overrides_out}\"")
    print(f"wrote {a.out}: {len(baked)} layers baked, {len(skipped)} left to the quantizer: {skipped}")


if __name__ == "__main__":
    main()
