#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Reference of the engine's SDXL path (what npu_engine.cpp's SDXL generate() must do), in two modes:

  fp32  the fp32 models in PyTorch (text encoders, UNet through sdxl_parts.run_parts, VAE): the picture the NPU
        should resemble;
  sim   the compiled binaries on the x86 HTP simulator (qnn-net-run), tensors passed between the UNet parts by name:
        the picture the phone should produce (hours: ~35 min per UNet call at 768 px).

Same algorithm in both: CLIP tokenizers (pads 49407 / 0), text_emb = concat(hidden_states[-2] of both encoders)
[77,2048], text_embeds = pooled of bigG at the first EOS, time_ids [768,768,0,0,768,768]; DPM++ 2M SDE with Karras
sigmas (k-diffusion's sample_dpmpp_2m_sde, midpoint, eta = s_noise = 1) over the SD sigma table; CFG with the negative
prompt; noise drawn from one numpy generator (same noise in both modes). The sampler state is saved after every step
(--work), so an interrupted run resumes.

    python sdxl_reference_pipeline.py --mode fp32 --out work/pic/fp32 --prompt "..." --seed 7
    python sdxl_reference_pipeline.py --mode sim --bins work/sdxl/out_v3 --te work/sdxl/te_out --vae work/sdxl/vae_out \
        --out work/pic/sim --prompt "..." --seed 7        # stage 1 writes latent.npy; --stage decode decodes it
    python sdxl_reference_pipeline.py --compare work/pic/fp32/image.png work/pic/sim/image.png
"""
import argparse, glob, os, subprocess, sys, time
import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from make_calibration import APP_NEGATIVE  # noqa: E402

RES, N = 768, 96
EOS = 49407


# ------------------------------------------------------------------ schedule and sampler (mirrored in C++)
def sigma_table():
    b0, b1 = np.sqrt(0.00085), np.sqrt(0.012)
    prod, full = 1.0, []
    for i in range(1000):
        b = b0 + (b1 - b0) * i / 999
        prod *= 1 - b * b
        full.append(np.sqrt((1 - prod) / prod))
    return np.array(full)


def schedule(steps, kind="karras"):
    """kind: "karras" (what the app uses) or "uniform" (timesteps linspace(999, 0, steps + 1)[:-1], the "sgm_uniform" /
    trailing spacing that few-step distilled models are normally run with)."""
    full = sigma_table()
    if kind == "ays":
        # Align Your Steps (NVIDIA), SDXL: published for 10 steps; for another count the 10 sigmas are interpolated in log space along the
        # step index (what ComfyUI's AlignYourStepsScheduler does).
        ays10 = np.array([999, 845, 730, 587, 443, 310, 193, 116, 53, 13], dtype=np.float64)
        ls = np.log(np.exp(np.interp(ays10, np.arange(1000), np.log(full))))
        pts = np.interp(np.linspace(0, 9, steps), np.arange(10), ls)
        sig = np.exp(pts)
        ts = np.interp(np.log(sig), np.log(full), np.arange(1000))
        return np.array(list(sig) + [0.0]), ts
    if kind == "uniform":
        ts = np.linspace(999, 0, steps + 1)[:-1]
        sig = np.exp(np.interp(ts, np.arange(1000), np.log(full)))
        return np.array(list(sig) + [0.0]), ts
    rho, smin, smax = 7.0, full[0], full[-1]
    inv_min, inv_max = smin ** (1 / rho), smax ** (1 / rho)
    sigmas, timesteps = [], []
    for i in range(steps):
        ramp = 0.0 if steps == 1 else i / (steps - 1)
        s = (inv_max + ramp * (inv_min - inv_max)) ** rho
        hi = 0
        while hi < 998 and full[hi + 1] < s:
            hi += 1
        w = min(1.0, max(0.0, (np.log(s) - np.log(full[hi])) / (np.log(full[hi + 1]) - np.log(full[hi]))))
        sigmas.append(s)
        timesteps.append(hi + w)
    return np.array(sigmas + [0.0]), np.array(timesteps)


def sde_step(x, den, i, sig, st, rng):
    """k-diffusion sample_dpmpp_2m_sde, solver_type 'midpoint', eta = s_noise = 1. `st` = [old_denoised, h_last]."""
    s0, s1 = sig[i], sig[i + 1]
    if s1 == 0.0:
        x = den
    else:
        h = -np.log(s1) + np.log(s0)
        eta_h = h
        x = s1 / s0 * np.exp(-eta_h) * x + (-np.expm1(-h - eta_h)) * den
        if st[0] is not None:
            r = st[1] / h
            x = x + 0.5 * (-np.expm1(-h - eta_h)) * (1 / r) * (den - st[0])
        x = x + rng.standard_normal(x.shape).astype(np.float32) * s1 * np.sqrt(-np.expm1(-2 * eta_h))
        st[1] = h
    st[0] = den
    return x.astype(np.float32)


def euler_a_step(x, den, i, sig, st, rng):
    """k-diffusion sample_euler_ancestral, eta = s_noise = 1 (`st` unused, same signature as sde_step)."""
    s0, s1 = sig[i], sig[i + 1]
    if s1 == 0.0:
        return den.astype(np.float32)
    s_up = min(s1, np.sqrt(s1 ** 2 * (s0 ** 2 - s1 ** 2) / s0 ** 2))
    s_down = np.sqrt(s1 ** 2 - s_up ** 2)
    d = (x - den) / s0
    x = x + d * (s_down - s0)
    x = x + rng.standard_normal(x.shape).astype(np.float32) * s_up
    return x.astype(np.float32)


# ------------------------------------------------------------------ text
def token_ids(tok, text, pad):
    ids = tok(text, truncation=True, max_length=77).input_ids      # BOS ... EOS, truncated like the original
    ids = ids[:76] + [EOS] if len(ids) > 77 else ids
    return np.array(ids + [pad] * (77 - len(ids)), np.int32)


def qnn_run(binary, lines, out_dir):
    qairt = os.environ["QAIRT_DIR"]
    os.makedirs(out_dir, exist_ok=True)
    lst = os.path.join(out_dir, "input_list.txt")
    open(lst, "w").write("\n".join(lines) + "\n")
    subprocess.run([os.path.join(qairt, "bin/x86_64-linux-clang/qnn-net-run"), "--backend",
                    os.path.join(qairt, "lib/x86_64-linux-clang/libQnnHtp.so"), "--retrieve_context", binary,
                    "--input_list", lst, "--output_dir", out_dir], check=True, stdout=subprocess.DEVNULL)


def out_file(out_dir, i, name):
    f = glob.glob(os.path.join(out_dir, f"Result_{i}", f"{name}.raw"))
    if not f:
        sys.exit(f"missing output {name} in {out_dir}/Result_{i}: {os.listdir(os.path.join(out_dir, f'Result_{i}'))}")
    return f[0]


def encode_text(a, texts, work):
    """-> list of (text_emb [1,77,2048], text_embeds [1,1280]) float32 for each text."""
    from transformers import CLIPTokenizer
    t1, t2 = (CLIPTokenizer.from_pretrained(a.model, subfolder=s) for s in ("tokenizer", "tokenizer_2"))
    ids = [(token_ids(t1, t, EOS), token_ids(t2, t, 0)) for t in texts]
    res = []
    if a.mode == "fp32":
        import torch
        from transformers import CLIPTextModel, CLIPTextModelWithProjection
        torch.set_grad_enabled(False)
        te1 = CLIPTextModel.from_pretrained(a.model, subfolder="text_encoder", torch_dtype=torch.float16, variant="fp16").float().eval()
        te2 = CLIPTextModelWithProjection.from_pretrained(a.model, subfolder="text_encoder_2",
                                                          torch_dtype=torch.float16, variant="fp16").float().eval()
        for i1, i2 in ids:
            h1 = te1(input_ids=torch.from_numpy(i1)[None].long(), output_hidden_states=True).hidden_states[-2]
            o2 = te2(input_ids=torch.from_numpy(i2)[None].long(), output_hidden_states=True)
            res.append((torch.cat([h1, o2.hidden_states[-2]], -1).numpy().astype(np.float32),
                        o2.text_embeds.numpy().astype(np.float32)))
        return res
    for k, (i1, i2) in enumerate(ids):
        d = os.path.join(work, f"te{k}")
        os.makedirs(d, exist_ok=True)
        for nm, arr in (("t1", i1), ("t2", i2)):
            arr.astype(np.float32).tofile(os.path.join(d, nm + ".raw"))     # token ids as float32 (see Step 3)
        qnn_run(os.path.join(a.te, "text_encoder.bin"), [f"tokens:={d}/t1.raw"], os.path.join(d, "o1"))
        qnn_run(os.path.join(a.te, "text_encoder_2.bin"), [f"tokens:={d}/t2.raw"], os.path.join(d, "o2"))
        h1 = np.fromfile(out_file(os.path.join(d, "o1"), 0, "text_embedding"), np.float32).reshape(1, 77, 768)
        h2 = np.fromfile(out_file(os.path.join(d, "o2"), 0, "text_embedding"), np.float32).reshape(1, 77, 1280)
        pooled = np.fromfile(out_file(os.path.join(d, "o2"), 0, "pooled_all"), np.float32).reshape(77, 1280)
        eos = int(np.argmax(i2 == EOS))
        res.append((np.concatenate([h1, h2], -1), pooled[eos][None]))
    return res


def load_vae(model):
    """The VAE of a repo: the fp16 variant when it has one (RealVisXL ships only that), else the plain file (DreamShaper)."""
    import torch
    from diffusers import AutoencoderKL
    try:
        v = AutoencoderKL.from_pretrained(model, subfolder="vae", torch_dtype=torch.float16, variant="fp16")
    except Exception:
        v = AutoencoderKL.from_pretrained(model, subfolder="vae", torch_dtype=torch.float16)
    return v.float().eval()


# ------------------------------------------------------------------ UNet
class UnetFp32:
    def __init__(self, a):
        import torch
        from diffusers import UNet2DConditionModel
        torch.set_grad_enabled(False)
        self.u = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", variant="fp16").float().eval()

    def __call__(self, lat_scaled, t, conds, step):
        import torch
        from sdxl_parts import run_parts
        tid = torch.tensor([[RES, RES, 0, 0, RES, RES]], dtype=torch.float32)
        return [run_parts(self.u, torch.from_numpy(lat_scaled), torch.tensor([[t]], dtype=torch.float32),
                          torch.from_numpy(e), torch.from_numpy(p), tid)[0].numpy() for e, p in conds]


class UnetSim:
    P_IN = {1: ["latent", "timestep", "text_emb", "text_embeds", "time_ids"], 2: ["h1", "emb", "text_emb", "r8"],
            3: ["h2", "emb", "text_emb", "r7", "r6", "r5", "r4", "r3", "r2", "r1", "r0"]}

    def __init__(self, a, work):
        self.bins, self.work = a.bins, work

    def __call__(self, lat_scaled, t, conds, step):
        d = os.path.join(self.work, f"step{step}")
        os.makedirs(d, exist_ok=True)
        T = []
        for k, (e, p) in enumerate(conds):
            files = {}
            for nm, arr in (("latent", lat_scaled), ("timestep", np.array([[t]], np.float32)), ("text_emb", e),
                            ("text_embeds", p), ("time_ids", np.array([[RES, RES, 0, 0, RES, RES]], np.float32))):
                files[nm] = os.path.join(d, f"c{k}_{nm}.raw")
                np.ascontiguousarray(arr, np.float32).tofile(files[nm])
            T.append(files)
        for part in (1, 2, 3):
            od = os.path.join(d, f"part{part}")
            if not os.path.exists(os.path.join(od, f"Result_{len(conds) - 1}")):
                qnn_run(os.path.join(self.bins, f"part{part}.bin"),
                        [" ".join(f"{n}:={tt[n]}" for n in self.P_IN[part]) for tt in T], od)
            for k, tt in enumerate(T):
                for f in glob.glob(os.path.join(od, f"Result_{k}", "*.raw")):
                    tt[os.path.basename(f)[:-4]] = f
            print(f"    step {step}: part {part} done", flush=True)
        return [np.fromfile(tt["noise_pred"], np.float32).reshape(1, N, N, 4) for tt in T]


# ------------------------------------------------------------------ VAE and main
def decode(a, latent, work):
    from PIL import Image
    if a.mode == "fp32":
        import torch
        from diffusers import AutoencoderKL
        from export_sdxl_vae import Wrapper
        torch.set_grad_enabled(False)
        vae = load_vae(a.model)
        img = Wrapper(vae)(torch.from_numpy(latent)).numpy()[0]
    else:
        d = os.path.join(work, "vae")
        os.makedirs(d, exist_ok=True)
        latent.astype(np.float32).tofile(os.path.join(d, "latent.raw"))
        qnn_run(os.path.join(a.vae, "vae.bin"), [f"latent:={d}/latent.raw"], os.path.join(d, "o"))
        img = np.fromfile(out_file(os.path.join(d, "o"), 0, "image"), np.float32).reshape(RES, RES, 3)
    Image.fromarray((np.clip(img, 0, 1) * 255 + 0.5).astype(np.uint8)).save(os.path.join(a.out, "image.png"))
    np.save(os.path.join(a.out, "image_f32.npy"), img)


def compare(p1, p2):
    from PIL import Image
    x = np.asarray(Image.open(p1), np.float32) / 255
    y = np.asarray(Image.open(p2), np.float32) / 255
    mse = float(((x - y) ** 2).mean())
    print(f"PSNR {10 * np.log10(1 / mse):.1f} dB, mean abs error {np.abs(x - y).mean() * 255:.2f}/255, "
          f"relative L2 {np.linalg.norm(x - y) / np.linalg.norm(x):.4f}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["fp32", "sim"])
    ap.add_argument("--stage", choices=["all", "denoise", "decode"], default="all")
    ap.add_argument("--model", default="Lykon/dreamshaper-xl-v2-turbo")
    ap.add_argument("--bins", help="sim: folder with part1.bin part2.bin part3.bin")
    ap.add_argument("--te", help="sim: folder with text_encoder.bin text_encoder_2.bin")
    ap.add_argument("--vae", help="sim: folder with vae.bin")
    ap.add_argument("--out")
    ap.add_argument("--prompt", default="a golden retriever puppy on green grass, shallow depth of field")
    ap.add_argument("--negative", default=APP_NEGATIVE)
    ap.add_argument("--steps", type=int, default=4)
    ap.add_argument("--cfg", type=float, default=2.0)
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--schedule", choices=["karras", "uniform", "ays"], default="karras", help="sigma schedule (the app uses karras)")
    ap.add_argument("--perturb", help="comma-separated relative error per step: adds Gaussian noise of that size (relative "
                    "to the eps' rms) to each eps, to measure how much the sampler amplifies quantization error")
    ap.add_argument("--compare", nargs=2)
    a = ap.parse_args()
    if a.compare:
        return compare(*a.compare)
    os.makedirs(a.out, exist_ok=True)
    work = os.path.join(a.out, "work")
    os.makedirs(work, exist_ok=True)
    lat_path = os.path.join(a.out, "latent.npy")
    if a.stage in ("all", "denoise") and not os.path.exists(lat_path):
        t0 = time.time()
        (ec, pc), (eu, pu) = encode_text(a, [a.prompt, a.negative], work)
        print(f"text done {time.time() - t0:.0f} s", flush=True)
        sig, ts = schedule(a.steps, a.schedule)
        print("sigmas", np.round(sig, 4), "timesteps", np.round(ts, 2), flush=True)
        rng = np.random.default_rng(a.seed)
        x = (rng.standard_normal((1, N, N, 4)) * sig[0]).astype(np.float32)
        st, first = [None, None], 0
        ck = os.path.join(work, "state.npz")
        if os.path.exists(ck):
            z = np.load(ck, allow_pickle=True)
            x, first, st = z["x"], int(z["i"]), [z["old"] if z["has_old"] else None, float(z["h_last"])]
            rng.bit_generator.state = z["rng"].item()
            print("resumed at step", first)
        unet = UnetFp32(a) if a.mode == "fp32" else UnetSim(a, work)
        for i in range(first, a.steps):
            c_in = 1.0 / np.sqrt(sig[i] ** 2 + 1.0)
            eps_c, eps_u = unet((x * c_in).astype(np.float32), float(ts[i]), [(ec, pc), (eu, pu)], i)
            if a.perturb:
                lvl = [float(v) for v in a.perturb.split(",")][min(i, len(a.perturb.split(",")) - 1)]
                prng = np.random.default_rng(1000 + i)
                eps_c = eps_c + (lvl * np.sqrt((eps_c ** 2).mean()) * prng.standard_normal(eps_c.shape)).astype(np.float32)
                eps_u = eps_u + (lvl * np.sqrt((eps_u ** 2).mean()) * prng.standard_normal(eps_u.shape)).astype(np.float32)
            eps = eps_u + a.cfg * (eps_c - eps_u)
            x = sde_step(x, (x - sig[i] * eps).astype(np.float32), i, sig, st, rng)
            np.savez(ck, x=x, i=i + 1, old=st[0] if st[0] is not None else np.zeros(1), has_old=st[0] is not None,
                     h_last=st[1] if st[1] is not None else 0.0, rng=np.array(rng.bit_generator.state, dtype=object))
            print(f"step {i + 1}/{a.steps} done ({time.time() - t0:.0f} s)", flush=True)
        np.save(lat_path, x)
    if a.stage in ("all", "decode"):
        decode(a, np.load(lat_path), work)
        print("wrote", os.path.join(a.out, "image.png"))


if __name__ == "__main__":
    main()
