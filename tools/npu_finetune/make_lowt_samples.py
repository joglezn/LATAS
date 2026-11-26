#!/usr/bin/env python3
"""UNet test inputs at LOW timesteps (for schedules that go there, e.g. AYS: 116, 53, 13), in the format of make_calibration_sdxl.py.

Takes one recorded call (--from folder, --call N: its scaled latent, eps, timestep and text conditioning), forms a clean latent estimate
x0 = x - sigma * eps, puts noise back at the sigma of each requested timestep, and runs the fp32 UNet (parts, sdxl_parts.run_parts) on it, writing
every tensor crossing a cut, the fp32 noise_pred (NNN_ref.raw) and part1..3_list.txt, so compare_sdxl_chain.py can check the compiled parts.

    python make_lowt_samples.py --from work/sdxl/heldout5 --call 7 --t 116,53,13 --out work/sdxl/lowt [--lora path:scale ...]
The reference UNet must have the same weights as the binaries under test (no --lora for the plain model's binaries).
"""
import argparse, os, sys
import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from sdxl_parts import Part1, Part2, Part3, run_parts  # noqa: E402
from sdxl_reference_pipeline import sigma_table  # noqa: E402


def main():
    from diffusers import UNet2DConditionModel
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-xl-v2-turbo")
    ap.add_argument("--from", dest="src", required=True)
    ap.add_argument("--call", type=int, default=7)
    ap.add_argument("--t", default="116,53,13")
    ap.add_argument("--out", required=True)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--loras", nargs="*", default=[])
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    full = sigma_table()
    sig_of = lambda t: float(np.exp(np.interp(t, np.arange(1000), np.log(full))))
    rd = lambda name: np.fromfile(os.path.join(a.src, f"{a.call:03d}_{name}.raw"), np.float32)
    n = int(round((rd("latent").size // 4) ** 0.5))
    lat = rd("latent").reshape(1, n, n, 4)
    eps = rd("ref").reshape(1, n, n, 4)
    t0 = float(rd("timestep")[0]); s0 = sig_of(t0)
    x0 = lat * np.sqrt(s0 ** 2 + 1.0) - s0 * eps            # clean-latent estimate (sigma-scaled sample minus the predicted noise)
    text_emb, text_embeds, time_ids = rd("text_emb").reshape(1, 77, 2048), rd("text_embeds").reshape(1, 1280), rd("time_ids").reshape(1, 6)
    unet = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", variant="fp16").float().eval()
    if a.loras:
        from lora_merge import merge_loras, parse_specs
        merge_loras(unet, parse_specs(a.loras))
    os.makedirs(a.out, exist_ok=True)
    rng = np.random.default_rng(a.seed)
    lists = {1: [], 2: [], 3: []}
    for k, t in enumerate(float(v) for v in a.t.split(",")):
        s = sig_of(t)
        x = x0 + s * rng.standard_normal(x0.shape).astype(np.float32)
        xin = torch.from_numpy((x / np.sqrt(s ** 2 + 1.0)).astype(np.float32))
        e, T = run_parts(unet, xin, torch.tensor([[t]], dtype=torch.float32), torch.from_numpy(text_emb),
                         torch.from_numpy(text_embeds), torch.from_numpy(time_ids))
        T = dict(T, ref=e)
        paths = {}
        for name, arr in T.items():
            paths[name] = os.path.join(a.out, f"{k:03d}_{name}.raw")
            arr.float().contiguous().numpy().tofile(paths[name])
        for j, P in ((1, Part1), (2, Part2), (3, Part3)):
            lists[j].append(" ".join(f"{nm}:={paths[nm]}" for nm in P.in_names))
        print(f"sample {k}: t={t}, sigma={s:.4f}", flush=True)
    for j in lists:
        open(os.path.join(a.out, f"part{j}_list.txt"), "w").write("\n".join(lists[j]) + "\n")
    print("done ->", a.out)


if __name__ == "__main__":
    main()
