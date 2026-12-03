#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Exports the three SDXL UNet parts (sdxl_parts.py) to ONNX, one folder per part.

    python export_sdxl_parts.py --model Lykon/dreamshaper-xl-v2-turbo --res 768 --out work/sdxl/onnx
    python export_sdxl_parts.py --tiny --out /tmp/sdxl_tiny        # small random UNet, to test the toolchain

Each part is written as <out>/part<N>/part<N>.onnx (+ external data for the big ones) with the input and output
names of sdxl_parts.py. --fp16 exports fp16 weights (half the disk; the converter makes fp16 DLCs anyway).
"""
import argparse, os, sys
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from sdxl_parts import Part1, Part2, Part3, run_parts  # noqa: E402


def tiny_unet():
    from diffusers import UNet2DConditionModel
    torch.manual_seed(0)
    return UNet2DConditionModel(
        sample_size=32, in_channels=4, out_channels=4, layers_per_block=2,
        block_out_channels=(32, 64, 64), down_block_types=("DownBlock2D", "CrossAttnDownBlock2D", "CrossAttnDownBlock2D"),
        up_block_types=("CrossAttnUpBlock2D", "CrossAttnUpBlock2D", "UpBlock2D"), transformer_layers_per_block=(1, 2, 2),
        attention_head_dim=(2, 4, 4), cross_attention_dim=2048, addition_embed_type="text_time",
        addition_time_embed_dim=256, projection_class_embeddings_input_dim=1280 + 6 * 256, use_linear_projection=True,
        norm_num_groups=8)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-xl-v2-turbo")
    ap.add_argument("--res", type=int, default=768, help="picture size in pixels (latent = res / 8)")
    ap.add_argument("--out", required=True)
    ap.add_argument("--tiny", action="store_true")
    ap.add_argument("--fp16", action="store_true")
    ap.add_argument("--parts", default="1,2,3")
    ap.add_argument("--baked", help="folder(s), comma-separated, of GPTQ shards from gptq_sdxl.py")
    ap.add_argument("--keep16", help="sensitive_layers.json: the first --top layers keep their original weights "
                    "(they get 16 bits through an override, an 8-bit grid value would defeat that)")
    ap.add_argument("--top", type=int, default=0)
    ap.add_argument("--loras", nargs="*", default=[], help="path.safetensors:scale merged into the UNet before the baked weights are laid over it")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    if a.tiny:
        u, a.res = tiny_unet(), 256
    else:
        from diffusers import UNet2DConditionModel
        u = UNet2DConditionModel.from_pretrained(a.model, subfolder="unet", variant="fp16", torch_dtype=torch.float16)
        if not a.fp16:
            u = u.float()
    u.eval()
    if a.loras:
        from lora_merge import merge_loras, parse_specs
        merge_loras(u, parse_specs(a.loras))
    if a.baked:      # GPTQ-baked weights (gptq_sdxl.py): folders of safetensors shards, laid over the model
        import json
        from safetensors.torch import load_file
        skip = {r[0] + ".weight" for r in json.load(open(a.keep16))[: a.top]} if a.keep16 else set()
        params, n, skipped = dict(u.named_parameters()), 0, 0
        for d in a.baked.split(","):
            for f in sorted(os.listdir(d)):
                if f.endswith(".safetensors"):
                    for k, v in load_file(os.path.join(d, f)).items():
                        if k in skip:
                            skipped += 1
                            continue
                        params[k].data.copy_(v)
                        n += 1
        print(f"baked weights laid over the model: {n} tensors ({skipped} left original for 16-bit)", flush=True)
    dt = next(u.parameters()).dtype
    n = a.res // 8
    ctx_dim = u.config.cross_attention_dim
    pooled = u.config.projection_class_embeddings_input_dim - 6 * u.config.addition_time_embed_dim
    ex = dict(latent=torch.randn(1, n, n, 4, dtype=dt), timestep=torch.tensor([[500.0]], dtype=dt),
              text_emb=torch.randn(1, 77, ctx_dim, dtype=dt), text_embeds=torch.randn(1, pooled, dtype=dt),
              time_ids=torch.tensor([[a.res, a.res, 0, 0, a.res, a.res]], dtype=dt))
    # Example inputs of every part: run the parts once (on the meta-free model; cheap for tiny, ~1 min for SDXL).
    _, t = run_parts(u, **ex)
    for k, P in enumerate((Part1, Part2, Part3), start=1):
        if str(k) not in a.parts.split(","):
            continue
        d = os.path.join(a.out, f"part{k}")
        os.makedirs(d, exist_ok=True)
        path = os.path.join(d, f"part{k}.onnx")
        args = tuple(t[name] for name in P.in_names)
        if a.tiny:
            torch.onnx.export(P(u), args, path, input_names=P.in_names, output_names=P.out_names,
                              opset_version=17, do_constant_folding=True, dynamo=False)
        else:
            prog = torch.onnx.export(P(u), args, dynamo=True, opset_version=18,
                                     input_names=P.in_names, output_names=P.out_names)
            prog.save(path, external_data=True)
        print("wrote", path, flush=True)


if __name__ == "__main__":
    main()
