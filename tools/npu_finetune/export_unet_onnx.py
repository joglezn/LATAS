#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Exports a Stable Diffusion 1.5 UNet (a fine-tune such as DreamShaper 8) to ONNX with the exact
inputs and output LATAS's NPU engine (app/src/main/cpp/sd_subproject/npu_engine.cpp) expects:

    latent      float32 [1, 64, 64, 4]   NHWC, already multiplied by 1/sqrt(sigma^2 + 1)
    timestep    float32 [1, 1]           the (fractional) model timestep, 0..999
    text_emb    float32 [1, 77, 768]     CLIP hidden states (positive or negative prompt)
  ->
    noise_pred  float32 [1, 64, 64, 4]   NHWC epsilon

The engine finds the inputs by shape, so the order does not matter, but the shapes must match.
Uses the PyTorch environment (torch + diffusers), not the QAIRT one.

    python export_unet_onnx.py --model Lykon/dreamshaper-8 --out unet.onnx
    python export_unet_onnx.py --tiny --out /tmp/tiny.onnx          # a few MB, to test the toolchain

Status: the --tiny export was checked (it converts with qairt-converter); the full-size export
has NOT been run: a 860 M-parameter fp32 UNet is 3.4 GB, over the 2 GB protobuf limit, so the
default route below uses the dynamo exporter, which writes external data. If it fails, try --fp16
(1.7 GB, fits) or export in pieces.
"""
import argparse
import os
import torch
from diffusers import UNet2DConditionModel


class Wrapper(torch.nn.Module):
    def __init__(self, unet):
        super().__init__()
        self.unet = unet

    def forward(self, latent, timestep, text_emb):
        x = latent.permute(0, 3, 1, 2)                      # NHWC -> NCHW
        t = timestep.reshape(1)
        eps = self.unet(x, t, text_emb, return_dict=False)[0]
        return eps.permute(0, 2, 3, 1)                      # NCHW -> NHWC


def tiny_unet():
    return UNet2DConditionModel(
        sample_size=64, in_channels=4, out_channels=4, layers_per_block=1,
        block_out_channels=(32, 64, 64, 64), attention_head_dim=8, cross_attention_dim=768,
        down_block_types=("CrossAttnDownBlock2D", "CrossAttnDownBlock2D", "CrossAttnDownBlock2D", "DownBlock2D"),
        up_block_types=("UpBlock2D", "CrossAttnUpBlock2D", "CrossAttnUpBlock2D", "CrossAttnUpBlock2D"),
        norm_num_groups=8)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-8", help="diffusers repo or folder with a unet/ subfolder")
    ap.add_argument("--out", default="unet.onnx")
    ap.add_argument("--tiny", action="store_true", help="random tiny UNet, only to test the pipeline")
    ap.add_argument("--fp16", action="store_true", help="export fp16 weights (1.7 GB: no external data needed)")
    ap.add_argument("--legacy", action="store_true", help="use the TorchScript exporter instead of dynamo")
    ap.add_argument("--unet-weights", help="safetensors state dict to load into the UNet (e.g. from gptq_unet.py)")
    a = ap.parse_args()
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)

    unet = tiny_unet() if a.tiny else UNet2DConditionModel.from_pretrained(
        a.model, subfolder="unet", torch_dtype=torch.float16 if a.fp16 else torch.float32, variant="fp16" if a.fp16 else None)
    if a.unet_weights:
        from safetensors.torch import load_file
        unet.load_state_dict(load_file(a.unet_weights))
    unet.eval()
    dtype = next(unet.parameters()).dtype
    model = Wrapper(unet).eval()
    example = (torch.randn(1, 64, 64, 4, dtype=dtype), torch.tensor([[500.0]], dtype=dtype), torch.randn(1, 77, 768, dtype=dtype))
    names_in, names_out = ["latent", "timestep", "text_emb"], ["noise_pred"]
    with torch.no_grad():
        if a.legacy or a.tiny:
            torch.onnx.export(model, example, a.out, input_names=names_in, output_names=names_out,
                              opset_version=17, do_constant_folding=True, dynamo=False)
        else:
            prog = torch.onnx.export(model, example, dynamo=True, opset_version=18)
            prog.save(a.out, external_data=True)
    print("wrote", a.out)


if __name__ == "__main__":
    main()
