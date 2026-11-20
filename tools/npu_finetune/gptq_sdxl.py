#!/usr/bin/env python3
"""gptq_unet.py for the SDXL UNet (see there for the method and why it is baked into the weights).

Differences: samples come from make_calibration_sdxl.py and are run through the chained parts
(sdxl_parts.run_parts, equal to the diffusers forward); only the baked layers are saved (fp16, ~5 GB: they are
loaded over the model by export_sdxl_parts.py --baked); the 16-bit overrides are written one file per part
(<prefix>_part1.json ...), each with only the names that part's ONNX contains (initializer names are "u.<module>.weight").

    python gptq_sdxl.py --calib work/sdxl/calib --samples even --out work/sdxl/gptq.safetensors \
        --keep16 work/sdxl/sensitive_layers.json --top 12 --onnx-dir work/sdxl/onnx --overrides-prefix work/sdxl/keep
then export_sdxl_parts.py --baked work/sdxl/gptq.safetensors and QUANT_EXTRA=--use_per_row_quantization (required).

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
    ap.add_argument("--calib", required=True)
    ap.add_argument("--res", type=int, default=768)
    ap.add_argument("--samples", default="even", help="'even', 'all' or a comma-separated list")
    ap.add_argument("--max-samples", type=int, default=40)
    ap.add_argument("--mem-gb", type=float, default=2.0, help="memory for the H matrices of one pass")
    ap.add_argument("--min-ratio", type=float, default=2.0)
    ap.add_argument("--out", required=True)
    ap.add_argument("--keep16", help="sensitive_layers.json: its first --top layers are not baked and get 16 bits")
    ap.add_argument("--top", type=int, default=12)
    ap.add_argument("--onnx-dir", help="folder with part1/part1.onnx ... (to split the overrides per part)")
    ap.add_argument("--overrides-prefix")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    n_all = sum(1 for l in open(f"{a.calib}/part1_list.txt") if l.strip())
    picks = (list(range(0, n_all, 2)) if a.samples == "even" else list(range(n_all)) if a.samples == "all"
             else [int(x) for x in a.samples.split(",")])[: a.max_samples]
    samples = [load_sample(a.calib, k, a.res)[:5] for k in picks]
    unet = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", variant="fp16").float().eval()
    keep = [r[0] for r in json.load(open(a.keep16))[: a.top]] if a.keep16 else []
    mods = dict(unet.named_modules())
    for n in keep:
        if not isinstance(mods[n], torch.nn.Conv2d):
            raise SystemExit(f"{n} is not a convolution: only those can be named by an override")
    layers = [(n, m) for n, m in unet.named_modules()
              if isinstance(m, (torch.nn.Conv2d, torch.nn.Linear)) and getattr(m, "groups", 1) == 1 and n not in keep]
    dims = {n: m.weight[0].numel() for n, m in layers}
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
            baked[n + ".weight"] = Q.reshape(m.weight.shape).half().contiguous()
        del H
        print(f"pass {g + 1}/{len(groups)} done ({time.time() - t0:.0f} s, {len(baked)} baked)", flush=True)

    save_file(baked, a.out)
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
    print(f"wrote {a.out}: {len(baked)} layers baked, {len(skipped)} left to the quantizer: {skipped[:6]} ...")


if __name__ == "__main__":
    main()
