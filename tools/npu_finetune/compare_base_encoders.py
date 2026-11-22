#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Compares a fine-tune's CLIP text encoder and VAE encoder with base SD 1.5's (fp32, CPU), to decide (a) whether the fine-tune needs its
own text encoder (normally yes) and (b) whether the shared base VAE encoder (`sd-vae-encoder-npu`) is good enough for photos as input.

    python compare_base_encoders.py --model work/cyber --images work/clip1 [--prompts-file tools/npu_finetune/prompts_people.txt]

Text encoder: per-token cosine and relative error of last_hidden_state (clip skip 1, the layer the engine reads, final layer norm applied),
BOS token left out, on the prompts. VAE encoder: for each picture in --images (centre crop 512), the latent MEAN of both encoders; prints
relative latent difference ||a-b||/||b||, and PSNR of the picture decoded by the fine-tune's decoder from each latent against the original
picture's own round trip (fine-tune encoder -> fine-tune decoder), which is what the user sees.
"""
import argparse, glob, os
import numpy as np
import torch
from diffusers import AutoencoderKL
from transformers import CLIPTextModel, CLIPTokenizer

BASE = "stable-diffusion-v1-5/stable-diffusion-v1-5"


def psnr(a, b):
    mse = float(((a - b) ** 2).mean())
    return 99.0 if mse == 0 else 10 * np.log10(1.0 / mse)


def load_square(path, size=512):
    from PIL import Image
    im = Image.open(path).convert("RGB")
    s = min(im.size)
    l, t = (im.width - s) // 2, (im.height - s) // 2
    im = im.crop((l, t, l + s, t + s)).resize((size, size), Image.LANCZOS)
    return torch.from_numpy(np.asarray(im).astype(np.float32) / 255.0).permute(2, 0, 1)[None]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--base", default=BASE)
    ap.add_argument("--images", required=True, help="folder of .png/.jpg pictures")
    ap.add_argument("--prompts-file", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "prompts_people.txt"))
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    prompts = [l.strip() for l in open(a.prompts_file) if l.strip()]
    tok = CLIPTokenizer.from_pretrained(a.model, subfolder="tokenizer")
    te_f = CLIPTextModel.from_pretrained(a.model, subfolder="text_encoder", torch_dtype=torch.float32).eval()
    te_b = CLIPTextModel.from_pretrained(a.base, subfolder="text_encoder", torch_dtype=torch.float32, variant="fp16").eval()
    cos, rel = [], []
    for p in prompts:
        ids = tok(p, padding="max_length", max_length=77, truncation=True, return_tensors="pt").input_ids
        n = int((ids[0] != tok.pad_token_id).sum()) if tok.pad_token_id != tok.eos_token_id else int((ids[0] != 0).sum())
        n = max(n, int((ids[0] == tok.eos_token_id).nonzero()[0]) + 1)          # up to and including the first EOS
        x, y = te_f(ids).last_hidden_state[0, 1:n], te_b(ids).last_hidden_state[0, 1:n]
        c = torch.nn.functional.cosine_similarity(x, y, dim=-1)
        cos.append(float(c.mean()))
        rel.append(float((x - y).norm(dim=-1).div(y.norm(dim=-1)).mean()))
    print(f"TEXT ENCODER fine-tune vs base ({len(prompts)} prompts, BOS left out): per-token cosine mean {np.mean(cos):.3f} "
          f"(worst prompt {min(cos):.3f}), relative error mean {np.mean(rel):.3f} (max {max(rel):.3f})")
    same = all(torch.equal(p, q.float()) for p, q in zip(te_f.parameters(), te_b.parameters()))
    print("  weights identical to base:", same)

    vf = AutoencoderKL.from_pretrained(a.model, subfolder="vae", torch_dtype=torch.float32).eval()
    vb = AutoencoderKL.from_pretrained(a.base, subfolder="vae", torch_dtype=torch.float32, variant="fp16").eval()
    d = [float((p1 - p2).norm() / p2.norm()) for (_, p1), (_, p2) in zip(vf.encoder.named_parameters(), vb.encoder.named_parameters())]
    print(f"VAE encoder weights: max relative difference per tensor {max(d):.2e}, mean {np.mean(d):.2e}")
    dd = [float((p1 - p2).norm() / p2.norm()) for (_, p1), (_, p2) in zip(vf.decoder.named_parameters(), vb.decoder.named_parameters())]
    print(f"VAE decoder weights: max relative difference per tensor {max(dd):.2e}, mean {np.mean(dd):.2e}")
    files = sorted(sum((glob.glob(os.path.join(a.images, e)) for e in ("*.png", "*.jpg", "*.jpeg")), []))
    rels, ps = [], []
    for f in files:
        img = load_square(f)
        x = img * 2 - 1
        lf = vf.encode(x).latent_dist.mean
        lb = vb.encode(x).latent_dist.mean
        r = float((lf - lb).norm() / lb.norm())
        ref = (vf.decode(lf).sample / 2 + 0.5).clamp(0, 1).numpy()           # the fine-tune's own round trip
        alt = (vf.decode(lb).sample / 2 + 0.5).clamp(0, 1).numpy()           # base encoder, fine-tune decoder
        pp = psnr(ref, alt)
        rels.append(r)
        ps.append(pp)
        print(f"  {os.path.basename(f)}: latent difference {100 * r:.3f} %, PSNR of the decoded picture {pp:.1f} dB")
    if files:
        print(f"VAE ENCODER base vs fine-tune ({len(files)} pictures): relative latent difference mean {100 * np.mean(rels):.3f} % "
              f"(max {100 * max(rels):.3f} %), PSNR after decoding mean {np.mean(ps):.1f} dB (min {min(ps):.1f})")


if __name__ == "__main__":
    main()
