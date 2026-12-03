#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""The SDXL UNet split into three graphs for the Snapdragon NPU.

Why: the SDXL UNet has 2.6 B parameters (~2.6 GB at w8a16). One context binary that size is risky on the NPU
(Hexagon v73: Snapdragon 8 Gen 2), and the quantizer needs ~14 GB of RAM per ~0.9 B parameters. Three parts of
0.8-0.9 B each, cut at block boundaries:

    part 1: time / text-time embeddings, conv_in, down_blocks 0-2           (829 M)
    part 2: mid_block, up_blocks.0 resnet+attention 0                        (~815 M)
    part 3: up_blocks.0 pairs 1-2 + upsampler, up_blocks 1-2, conv_out       (~925 M)

Tensors that cross a cut have fixed names, so the engine can pass part outputs to later part inputs by name.
Every 4-D tensor at a boundary is NHWC (like the latent of the SD 1.5 contract):

    part1: latent [1,H,W,4], timestep [1,1], text_emb [1,77,2048], text_embeds [1,1280], time_ids [1,6]
        -> emb [1,1280], h1 [1,H/4,W/4,1280], r0 ... r8 (the skip connections)
    part2: h1, emb, text_emb, r8 -> h2
    part3: h2, emb, text_emb, r7 r6 r5 r4 r3 r2 r1 r0 -> noise_pred [1,H,W,4]

The latent is already scaled by 1/sqrt(sigma^2 + 1) and the timestep is the raw model timestep, as for SD 1.5.
"""
import torch

SKIPS = [f"r{i}" for i in range(9)]


def nchw(x):
    return x.permute(0, 3, 1, 2)


def nhwc(x):
    return x.permute(0, 2, 3, 1)


class Part1(torch.nn.Module):
    out_names = ["emb", "h1"] + SKIPS
    in_names = ["latent", "timestep", "text_emb", "text_embeds", "time_ids"]

    def __init__(self, u):
        super().__init__()
        self.u = u

    def forward(self, latent, timestep, text_emb, text_embeds, time_ids):
        u = self.u
        t_emb = u.time_proj(timestep.reshape(1)).to(latent.dtype)
        emb = u.time_embedding(t_emb)
        time_embeds = u.add_time_proj(time_ids.reshape(-1)).reshape(1, -1).to(latent.dtype)
        emb = emb + u.add_embedding(torch.cat([text_embeds, time_embeds], dim=-1))
        h = u.conv_in(nchw(latent))
        res = [h]
        for b in u.down_blocks:
            if getattr(b, "has_cross_attention", False):
                h, r = b(hidden_states=h, temb=emb, encoder_hidden_states=text_emb)
            else:
                h, r = b(hidden_states=h, temb=emb)
            res += list(r)
        return (emb, nhwc(h)) + tuple(nhwc(r) for r in res)


def up_pair(block, i, h, res, emb, text_emb):
    h = torch.cat([h, res], dim=1)
    h = block.resnets[i](h, emb)
    if hasattr(block, "attentions"):
        h = block.attentions[i](h, encoder_hidden_states=text_emb, return_dict=False)[0]
    return h


class Part2(torch.nn.Module):
    in_names = ["h1", "emb", "text_emb", "r8"]
    out_names = ["h2"]

    def __init__(self, u):
        super().__init__()
        self.u = u

    def forward(self, h1, emb, text_emb, r8):
        u = self.u
        h = u.mid_block(nchw(h1), emb, encoder_hidden_states=text_emb)
        h = up_pair(u.up_blocks[0], 0, h, nchw(r8), emb, text_emb)
        return nhwc(h)


class Part3(torch.nn.Module):
    in_names = ["h2", "emb", "text_emb", "r7", "r6", "r5", "r4", "r3", "r2", "r1", "r0"]
    out_names = ["noise_pred"]

    def __init__(self, u):
        super().__init__()
        self.u = u

    def forward(self, h2, emb, text_emb, r7, r6, r5, r4, r3, r2, r1, r0):
        u = self.u
        h = nchw(h2)
        skips = [nchw(r) for r in (r7, r6, r5, r4, r3, r2, r1, r0)]
        b0 = u.up_blocks[0]
        for i in (1, 2):
            h = up_pair(b0, i, h, skips.pop(0), emb, text_emb)
        for up in b0.upsamplers or []:
            h = up(h)
        for b in u.up_blocks[1:]:
            for i in range(len(b.resnets)):
                h = up_pair(b, i, h, skips.pop(0), emb, text_emb)
            for up in b.upsamplers or []:
                h = up(h)
        h = u.conv_out(u.conv_act(u.conv_norm_out(h)))
        return nhwc(h)


def run_parts(u, latent, timestep, text_emb, text_embeds, time_ids):
    """Chains the three parts by name, as the engine will. Returns (noise_pred, every tensor by name)."""
    t = dict(latent=latent, timestep=timestep, text_emb=text_emb, text_embeds=text_embeds, time_ids=time_ids)
    for P in (Part1, Part2, Part3):
        outs = P(u)(*[t[n] for n in P.in_names])
        outs = outs if isinstance(outs, tuple) else (outs,)
        t.update(zip(P.out_names, outs))
    return t["noise_pred"], t


if __name__ == "__main__":
    # Self-check on a small random SDXL-shaped UNet: the chained parts must equal the diffusers forward.
    from diffusers import UNet2DConditionModel
    torch.manual_seed(0)
    u = UNet2DConditionModel(
        sample_size=32, in_channels=4, out_channels=4, layers_per_block=2,
        block_out_channels=(32, 64, 64), down_block_types=("DownBlock2D", "CrossAttnDownBlock2D", "CrossAttnDownBlock2D"),
        up_block_types=("CrossAttnUpBlock2D", "CrossAttnUpBlock2D", "UpBlock2D"), transformer_layers_per_block=(1, 2, 2),
        attention_head_dim=(2, 4, 4), cross_attention_dim=64, addition_embed_type="text_time",
        addition_time_embed_dim=8, projection_class_embeddings_input_dim=32 + 6 * 8, use_linear_projection=True,
        norm_num_groups=8).eval()
    lat, ts = torch.randn(1, 32, 32, 4), torch.tensor([[421.0]])
    ctx, pooled, tid = torch.randn(1, 77, 64), torch.randn(1, 32), torch.tensor([[768., 768, 0, 0, 768, 768]])
    with torch.no_grad():
        ref = u(nchw(lat), ts.reshape(1), ctx, added_cond_kwargs={"text_embeds": pooled, "time_ids": tid}).sample
        out, t = run_parts(u, lat, ts, ctx, pooled, tid)
    err = (nchw(out) - ref).abs().max().item()
    print("parts vs diffusers forward: max abs error", err, {k: tuple(v.shape) for k, v in t.items() if k[0] in "hr"})
    assert err < 1e-4
