#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""gptq_unet.py for the SDXL UNet (see there for the method and why it is baked into the weights).

Differences: samples come from make_calibration_sdxl.py and are run through the chained parts
(sdxl_parts.run_parts, equal to the diffusers forward); only the baked layers are saved (fp16, ~4 GB in one shard per pass; loaded over the
model by export_sdxl_parts.py --baked <folder>); the 16-bit overrides are written one file per part
(<prefix>_part1.json ...), each with only the names that part's ONNX contains (initializer names are "u.<module>.weight").

    python gptq_sdxl.py --calib work/sdxl/calib --samples even --out work/sdxl/gptq \
        --keep16 work/sdxl/sensitive_layers.json --top 12 --onnx-dir work/sdxl/onnx --overrides-prefix work/sdxl/keep
then export_sdxl_parts.py --baked work/sdxl/gptq and QUANT_EXTRA=--use_per_row_quantization (required).

Layers that see fewer tokens than --min-ratio x their input size stay round-to-nearest. The cross-attention
to_k / to_v (input 2048, but only 77 text tokens per call, mostly padding) are in that group.
"""
import argparse, json, os, sys, time
import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from sdxl_parts import run_parts  # noqa: E402
from gptq_unet import gptq_layer, layer_inputs_to_cols  # noqa: E402
from weight_sensitivity_sdxl import load_sample  # noqa: E402


def main():
    from diffusers import UNet2DConditionModel
    from safetensors.torch import save_file
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-xl-v2-turbo")
    ap.add_argument("--calib", required=True, help="one folder, or several separated by commas")
    ap.add_argument("--res", type=int, default=768)
    ap.add_argument("--samples", default="even", help="'even', 'all' or a comma-separated list")
    ap.add_argument("--max-samples", type=int, default=40, help="per calibration folder")
    ap.add_argument("--skip-from", help="folder(s), comma-separated, of earlier GPTQ shards: their layers are not "
                    "redone (use with more samples to cover only the layers that had too little data before)")
    ap.add_argument("--mem-gb", type=float, default=2.0, help="memory for the H matrices of one pass")
    ap.add_argument("--min-ratio", type=float, default=2.0)
    ap.add_argument("--out", required=True, help="folder: one safetensors shard per pass (written as they finish)")
    ap.add_argument("--keep16", help="sensitive_layers.json: its first --top layers are not baked and get 16 bits")
    ap.add_argument("--top", type=int, default=12)
    ap.add_argument("--onnx-dir", help="folder with part1/part1.onnx ... (to split the overrides per part)")
    ap.add_argument("--overrides-prefix")
    ap.add_argument("--loras", nargs="*", default=[], help="path.safetensors:scale merged into the UNet first (lora_merge.py)")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    samples = []
    for cdir in a.calib.split(","):
        n_all = sum(1 for l in open(f"{cdir}/part1_list.txt") if l.strip())
        picks = (list(range(0, n_all, 2)) if a.samples == "even" else list(range(n_all)) if a.samples == "all"
                 else [int(x) for x in a.samples.split(",")])[: a.max_samples]
        samples += [load_sample(cdir, k, a.res)[:5] for k in picks]
    done = set()
    if a.skip_from:
        from safetensors import safe_open
        for d in a.skip_from.split(","):
            for f in sorted(os.listdir(d)):
                if f.endswith(".safetensors"):
                    with safe_open(os.path.join(d, f), "pt") as sf:
                        done |= {k[:-len(".weight")] for k in sf.keys()}
    # Memory: the cgroup limit is ~14 GB and an fp32 UNet is 10 GB. The checkpoint is fp16, so keep conv / linear
    # weights in fp16 (what they are) and upcast each layer only while it runs; everything else is fp32.
    unet = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", variant="fp16",
                                                torch_dtype=torch.float16).eval()
    if a.loras:      # merged in fp32 per layer, stored in fp16 like the rest of the checkpoint
        from lora_merge import merge_loras, parse_specs
        merge_loras(unet, parse_specs(a.loras))
    for m in unet.modules():
        heavy = isinstance(m, (torch.nn.Conv2d, torch.nn.Linear))
        for k, p_ in list(m.named_parameters(recurse=False)):
            if not (heavy and k == "weight"):
                p_.data = p_.data.float()
        for k, b_ in list(m.named_buffers(recurse=False)):
            b_.data = b_.data.float()
        if heavy:
            m.register_forward_pre_hook(lambda mod, inp: setattr(mod.weight, "data", mod.weight.data.float()))
            m.register_forward_hook(lambda mod, inp, out: setattr(mod.weight, "data", mod.weight.data.half()))
    keep = [r[0] for r in json.load(open(a.keep16))[: a.top]] if a.keep16 else []
    mods = dict(unet.named_modules())
    for n in keep:
        if not isinstance(mods[n], torch.nn.Conv2d):
            raise SystemExit(f"{n} is not a convolution: only those can be named by an override")
    layers = [(n, m) for n, m in unet.named_modules()
              if isinstance(m, (torch.nn.Conv2d, torch.nn.Linear)) and getattr(m, "groups", 1) == 1 and n not in keep
              and n not in done]
    dims = {n: m.weight[0].numel() for n, m in layers}
    groups, cur, cur_b = [], [], 0
    for n, m in layers:
        b = dims[n] ** 2 * 4
        if cur and cur_b + b > a.mem_gb * 1e9:
            groups.append(cur); cur, cur_b = [], 0
        cur.append((n, m)); cur_b += b
    groups.append(cur)
    print(f"{len(layers)} layers, {len(samples)} samples, {len(groups)} passes", flush=True)

    os.makedirs(a.out, exist_ok=True)
    shard, n_baked, skipped, t0 = {}, 0, [], time.time()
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
        for lat, t, e, pe, tid in samples:
            run_parts(unet, lat, t, e, pe, tid)
        for h in hooks:
            h.remove()
        for n, m in group:
            if cnt[n] < a.min_ratio * dims[n]:
                skipped.append(n)
                continue
            W = m.weight.data.reshape(m.weight.shape[0], -1).float()
            Q = gptq_layer(W, H[n] / cnt[n])
            shard[n + ".weight"] = Q.reshape(m.weight.shape).half().contiguous()
            n_baked += 1
            del H[n], Q, W
        del H
        save_file(shard, os.path.join(a.out, f"shard{g:02d}.safetensors"))
        shard = {}
        print(f"pass {g + 1}/{len(groups)} done ({time.time() - t0:.0f} s, {n_baked} baked)", flush=True)

    if keep and a.overrides_prefix:
        enc = {}
        for n in keep:
            m = float(mods[n].weight.abs().max())
            enc[f"u.{n}.weight"] = [{"bitwidth": 16, "dtype": "int", "is_symmetric": "True", "min": -m, "max": m}]
        import onnx
        for p in (1, 2, 3):
            names = {i.name for i in onnx.load(os.path.join(a.onnx_dir, f"part{p}/part{p}.onnx"),
                                               load_external_data=False).graph.initializer}
            sub = {k: v for k, v in enc.items() if k in names}
            path = f"{a.overrides_prefix}_part{p}.json"
            json.dump({"activation_encodings": {}, "param_encodings": sub}, open(path, "w"), indent=1)
            print(f"wrote {path}: {len(sub)} layers at 16 bits")
    print(f"wrote {a.out}/shard*.safetensors: {n_baked} layers baked, {len(skipped)} left to the quantizer: {skipped[:6]} ...")


if __name__ == "__main__":
    main()
