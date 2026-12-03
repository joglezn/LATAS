#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Quality of the compiled SDXL text encoders on the x86 HTP simulator (the held-out prompts of
export_sdxl_text_encoders.py: eval1/ for text_encoder, eval2/ for text_encoder_2) against their fp32 references.

    source env.sh ~/qairt ~/qenv
    python3 compare_sdxl_te.py work/sdxl/te_out/text_encoder.bin work/sdxl/te/eval1
    python3 compare_sdxl_te.py work/sdxl/te_out/text_encoder_2.bin work/sdxl/te/eval2

Per prompt and output: per-token cosine and relative error ||q - ref|| / ||ref|| over all 77 positions, and over the
positions the prompt really uses (up to and including its EOS; the BOS token is an outlier and is reported apart).
For text_encoder_2 the second output (pooled_all) is checked at the EOS position, the one the engine will use.
"""
import argparse, glob, os, re, subprocess, sys, time
import numpy as np


def stats(q, ref):
    cos = (q * ref).sum(-1) / (np.linalg.norm(q, axis=-1) * np.linalg.norm(ref, axis=-1) + 1e-12)
    return cos, float(np.linalg.norm(q - ref) / (np.linalg.norm(ref) + 1e-12))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("binary")
    ap.add_argument("folder", help="eval1 or eval2 of export_sdxl_text_encoders.py")
    a = ap.parse_args()
    qairt = os.environ.get("QAIRT_DIR") or sys.exit("source env.sh first")
    lst = os.path.join(a.folder, "input_list.txt")
    n = sum(1 for l in open(lst) if l.strip())
    out = os.path.join(a.folder, "qnn_out")
    os.makedirs(out, exist_ok=True)
    t0 = time.time()
    subprocess.run([os.path.join(qairt, "bin/x86_64-linux-clang/qnn-net-run"),
                    "--backend", os.path.join(qairt, "lib/x86_64-linux-clang/libQnnHtp.so"),
                    "--retrieve_context", a.binary, "--input_list", lst, "--output_dir", out],
                   check=True, stdout=subprocess.DEVNULL)
    print(f"qnn-net-run: {time.time() - t0:.0f} s for {n} prompts")
    two = os.path.exists(os.path.join(a.folder, "000_ref_pooled.raw"))
    dim = np.fromfile(os.path.join(a.folder, "000_ref.raw"), np.float32).size // 77
    rows = []
    for i in range(n):
        tokens = np.fromfile(os.path.join(a.folder, f"{i:03d}_tokens.raw"), np.float32).astype(int)
        eos = int(np.argmax(tokens == 49407))                       # first EOS = where the prompt ends
        files = {os.path.basename(f)[:-4]: f for f in glob.glob(os.path.join(out, f"Result_{i}", "*.raw"))}
        ref = np.fromfile(os.path.join(a.folder, f"{i:03d}_ref.raw"), np.float32).reshape(77, dim)
        q = np.fromfile(files["text_embedding"], np.float32).reshape(77, dim)
        cos, rel = stats(q, ref)
        used = slice(1, eos + 1)                                    # real tokens + EOS, BOS left out
        row = [i, eos + 1, float(cos[used].mean()), float(cos[used].min()), rel, float(cos[0])]
        if two:
            rp = np.fromfile(os.path.join(a.folder, f"{i:03d}_ref_pooled.raw"), np.float32).reshape(77, dim)
            qp = np.fromfile(files["pooled_all"], np.float32).reshape(77, dim)
            c, r = stats(qp[eos:eos + 1], rp[eos:eos + 1])
            row += [float(c[0]), r]
        rows.append(row)
    print(f"{'prompt':>6} {'tokens':>6} {'cos mean':>9} {'cos worst':>9} {'rel err':>8} {'cos BOS':>8}" +
          (f" {'pooled cos':>10} {'pooled rel':>10}" if two else ""))
    for r in rows:
        print(f"{r[0]:>6} {r[1]:>6} {r[2]:>9.4f} {r[3]:>9.4f} {r[4]:>8.4f} {r[5]:>8.4f}" +
              (f" {r[6]:>10.4f} {r[7]:>10.4f}" if two else ""))
    m = np.mean(rows, axis=0)
    print(f"\nmean: cos {m[2]:.4f}, worst token cos {min(r[3] for r in rows):.4f}, rel err {m[4]:.4f}" +
          (f"; pooled at EOS: cos {m[6]:.4f}, rel err {m[7]:.4f}" if two else ""))


if __name__ == "__main__":
    main()
