#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Builds the zip the app downloads for one chip: the six .bin files (stored, they do not compress), the licence files
and the model card. Prints the size and SHA-256.

    python package_sdxl.py --out work/zips/dreamshaper-xl-npu-sm8550.zip --chips chips_table.md \
        --add text_encoder.bin=work/sdxl/te_out/text_encoder.bin --add text_encoder_2.bin=... --add unet_1.bin=... \
        --add unet_2.bin=... --add unet_3.bin=... --add vae.bin=...
"""
import argparse, hashlib, os, sys, zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
NEED = ["text_encoder.bin", "text_encoder_2.bin", "unet_1.bin", "unet_2.bin", "unet_3.bin", "vae.bin"]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--add", action="append", required=True, help="name.bin=path")
    ap.add_argument("--chips", required=True, help="markdown table that replaces @@CHIPS@@ in the card")
    ap.add_argument("--card", default=os.path.join(HERE, "hf_model_card_xl.md"), help="model card template (default: the base model's)")
    ap.add_argument("--extra-licence", action="append", default=[], help="NAME=path of an extra licence file stored in the zip (e.g. a LoRA's)")
    a = ap.parse_args()
    files = dict(x.split("=", 1) for x in a.add)
    if sorted(files) != sorted(NEED):
        sys.exit(f"need exactly {NEED}, got {sorted(files)}")
    card = open(a.card).read().replace("@@CHIPS@@", open(a.chips).read().strip())
    lic = os.path.join(HERE, "licences")
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    with zipfile.ZipFile(a.out, "w", zipfile.ZIP_STORED, allowZip64=True) as z:
        for name in NEED:
            z.write(files[name], name)
        z.write(os.path.join(lic, "LICENSE-OpenRAIL++-M.txt"), "LICENSE.txt")
        z.write(os.path.join(lic, "LICENSE-CLIP.txt"), "LICENSE-CLIP.txt")
        z.write(os.path.join(lic, "LICENSE-OPENCLIP.txt"), "LICENSE-OPENCLIP.txt")
        for x in a.extra_licence:
            name, path = x.split("=", 1)
            z.write(path, name)
        z.writestr("README.md", card)
    h = hashlib.sha256()
    with open(a.out, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 24), b""):
            h.update(chunk)
    print(f"{a.out}: {os.path.getsize(a.out)} bytes, sha256 {h.hexdigest()}")


if __name__ == "__main__":
    main()
