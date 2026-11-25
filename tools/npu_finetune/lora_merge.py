#!/usr/bin/env python3
"""Merge kohya-format SDXL LoRAs (keys `lora_unet_<module path with _>.lora_down/up.weight` + `.alpha`, e.g. the ntc-ai
sliders) into a diffusers UNet, in place: W += scale * alpha / rank * (up @ down), for linear and convolution layers.
Used by the grid test (sdxl_schedule_matrix.py --loras) and by the NPU export, so both see the same merged weights.

    from lora_merge import merge_loras
    merge_loras(unet, [("path/to/lora.safetensors", 2.0)])
"""
import torch
from safetensors.torch import load_file


def parse_specs(specs):
    """['path.safetensors:2.0', ...] -> [(path, 2.0), ...]"""
    return [(s.rsplit(':', 1)[0], float(s.rsplit(':', 1)[1])) for s in specs or []]


def merge_loras(unet, loras):
    index = {"lora_unet_" + n.replace(".", "_"): m for n, m in unet.named_modules() if hasattr(m, "weight") and m.weight.ndim >= 2}
    for path, scale in loras:
        sd = load_file(path)
        done = 0
        for k in sd:
            if not k.endswith(".lora_down.weight"):
                continue
            base = k[: -len(".lora_down.weight")]
            mod = index.get(base)
            if mod is None:
                raise KeyError(f"{path}: no UNet module for {base}")
            down = sd[k].float()
            up = sd[base + ".lora_up.weight"].float()
            rank = down.shape[0]
            alpha = float(sd[base + ".alpha"]) if base + ".alpha" in sd else float(rank)
            if down.ndim == 4:      # convolution: down (r, in, kh, kw), up (out, r, 1, 1) or (out, r, kh, kw)
                delta = torch.einsum("or,rikl->oikl", up.flatten(1), down) if up.shape[2:] == (1, 1) else \
                    torch.nn.functional.conv2d(down.permute(1, 0, 2, 3), up).permute(1, 0, 2, 3)
            else:
                delta = up @ down
            w = mod.weight.data
            mod.weight.data = (w.float() + (scale * alpha / rank) * delta.reshape(w.shape)).to(w.dtype)   # add in fp32, store in the layer's dtype
            done += 1
        print(f"merged {done} layers from {path.split('/')[-1]} at scale {scale}", flush=True)
    return unet
