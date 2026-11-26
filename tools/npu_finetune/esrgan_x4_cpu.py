#!/usr/bin/env python3
"""Real-ESRGAN General x4v3 (SRVGGNetCompact, BSD-3, the model behind the app's --x4) on the CPU, as the app uses it: x4, then a 2x2 box
average down to x2 (768 px -> 1536 px). Weights: jhj0517/realesr-general-x4v3 (realesr-general-x4v3.pth), downloaded on first use.

    python esrgan_x4_cpu.py in.png out.png [more_in more_out ...]
"""
import sys
import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
from PIL import Image


class SRVGGNetCompact(nn.Module):
    def __init__(self, num_in_ch=3, num_out_ch=3, num_feat=64, num_conv=32, upscale=4):
        super().__init__()
        self.upscale = upscale
        body = [nn.Conv2d(num_in_ch, num_feat, 3, 1, 1), nn.PReLU(num_parameters=num_feat)]
        for _ in range(num_conv):
            body += [nn.Conv2d(num_feat, num_feat, 3, 1, 1), nn.PReLU(num_parameters=num_feat)]
        body.append(nn.Conv2d(num_feat, num_out_ch * upscale * upscale, 3, 1, 1))
        self.body = nn.ModuleList(body)
        self.up = nn.PixelShuffle(upscale)

    def forward(self, x):
        out = x
        for layer in self.body:
            out = layer(out)
        out = self.up(out)
        return out + F.interpolate(x, scale_factor=self.upscale, mode="nearest")


def load():
    from huggingface_hub import hf_hub_download
    p = hf_hub_download("jhj0517/realesr-general-x4v3", "realesr-general-x4v3.pth")
    sd = torch.load(p, map_location="cpu", weights_only=True)
    sd = sd.get("params", sd)
    m = SRVGGNetCompact()
    m.load_state_dict(sd)
    return m.eval()


def main():
    torch.set_num_threads(4)
    m = load()
    args = sys.argv[1:]
    for src, dst in zip(args[0::2], args[1::2]):
        x = torch.from_numpy(np.asarray(Image.open(src).convert("RGB"), dtype=np.float32) / 255.0).permute(2, 0, 1)[None]
        with torch.no_grad():
            y = m(x).clamp(0, 1)                                 # x4
            y = F.avg_pool2d(y, 2)                               # box average down to x2
        Image.fromarray((y[0].permute(1, 2, 0).numpy() * 255 + 0.5).astype(np.uint8)).save(dst)
        print(src, "->", dst, tuple(y.shape[2:]), flush=True)


if __name__ == "__main__":
    main()
