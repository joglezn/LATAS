#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Exports SDXL's two text encoders (DreamShaper XL Turbo's own) to ONNX for the NPU, with calibration data.

    text_encoder   (CLIP ViT-L/14, 123 M):   tokens int32 [1,77] -> text_embedding [1,77,768]
                   = hidden_states[-2] (the penultimate layer, no final layer norm), so the last layer is dropped
    text_encoder_2 (OpenCLIP bigG/14, 695 M): tokens int32 [1,77] -> text_embedding [1,77,1280] (hidden_states[-2]),
                   pooled_all [1,77,1280] = text_projection(final-layer-norm output) at EVERY position

The engine builds what the UNet wants: text_emb = concat(text_embedding of both) -> [1,77,2048], and text_embeds
(the pooled [1,1280]) = pooled_all[:, eos_index] where eos_index is the position of the first 49407 token (what
CLIPTextModelWithProjection does with argmax). Doing the pick in the engine avoids an ArgMax/Gather in the graph.

TOKENIZATION (must match exactly: the UNet attends to all 77 positions): both pad to 77 with BOS 49406 first,
EOS 49407 after the text; text_encoder pads with 49407, **text_encoder_2 pads with 0** ("!").

    python export_sdxl_text_encoders.py --out work/sdxl/te --calib-prompts-file prompts.txt,prompts_app.txt \
        --eval-prompts-file heldout_prompts.txt
then for each of text_encoder / text_encoder_2 (QUANT_EXTRA per row; the overrides file puts the embedding tables at 16 bits):
    NAME=text_encoder CONV_EXTRA="--quantization_overrides $PWD/work/sdxl/te/text_encoder.overrides.json" \
        QUANT_EXTRA=--use_per_row_quantization bash convert_quantize_compile.sh work/sdxl/te/text_encoder.onnx \
        work/sdxl/te/calib1/input_list.txt work/sdxl/te_out
"""
import argparse, copy, os, sys
import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from export_text_encoder import DEFAULT_PROMPTS, fold_causal_mask  # noqa: E402
from make_calibration import APP_NEGATIVE  # noqa: E402


class Enc1(torch.nn.Module):
    """CLIP-L up to hidden_states[-2]: the last layer is dropped (its output is not used)."""
    def __init__(self, te):
        super().__init__()
        self.tm = getattr(te, "text_model", te)       # transformers 5: CLIPTextModel is flat, no .text_model
        self.tm.encoder.layers = self.tm.encoder.layers[:-1]

    def forward(self, tokens):
        return self.tm(input_ids=tokens.long(), output_hidden_states=True, return_dict=True).hidden_states[-1]


class Enc2(torch.nn.Module):
    """OpenCLIP bigG written out with plain ops over the model's own layers (the exporters' graphs for the HF module
    failed the QNN quantizer's validation of an Add/Mul whichever way they were tuned; this one mirrors CLIP-L's
    graph that passes): token and position embedding as Gathers of named tables, an explicit constant causal mask
    (-100 above the diagonal, see fold_causal_mask), the attention scale folded into q_proj, no Trilu.
    Outputs hidden_states[-2] and text_projection(final_layer_norm(last layer output))."""

    def __init__(self, te, mask_value=-100.0):
        super().__init__()
        tm = te.text_model
        self.tok, self.posw = tm.embeddings.token_embedding, tm.embeddings.position_embedding
        self.register_buffer("pos_ids", torch.arange(77)[None])
        self.layers, self.final_ln, self.proj = tm.encoder.layers, tm.final_layer_norm, te.text_projection
        self.heads = tm.config.num_attention_heads
        self.register_buffer("mask", torch.triu(torch.full((77, 77), mask_value), 1)[None, None])
        for l in self.layers:          # fold the attention scale (head_dim ** -0.5) into q: exact, one Mul less
            a = l.self_attn
            a.q_proj.weight.data *= a.scale
            a.q_proj.bias.data *= a.scale

    def layer(self, l, x):
        a = l.self_attn
        h = l.layer_norm1(x)
        sp = lambda t: t.reshape(1, 77, self.heads, -1).transpose(1, 2)
        q, k, v = sp(a.q_proj(h)), sp(a.k_proj(h)), sp(a.v_proj(h))
        w = torch.softmax(q @ k.transpose(-1, -2) + self.mask.to(q.dtype), dim=-1)
        x = x + a.out_proj((w @ v).transpose(1, 2).reshape(1, 77, -1))
        return x + l.mlp.fc2(l.mlp.activation_fn(l.mlp.fc1(l.layer_norm2(x))))

    def forward(self, tokens):
        x = self.tok(tokens.long()) + self.posw(self.pos_ids)
        hid = None
        for i, l in enumerate(self.layers):
            if i == len(self.layers) - 1:
                hid = x                                        # = hidden_states[-2]
            x = self.layer(l, x)
        return hid, self.proj(self.final_ln(x))


def write_table_overrides(path, dim):
    """Token and position tables at 16 bits (see export_text_encoder.fold_causal_mask) for a graph that needs no
    mask folding."""
    import json, onnx
    from onnx import numpy_helper
    m = onnx.load(path)
    enc = {}
    for init in m.graph.initializer:
        x = numpy_helper.to_array(init)
        if x.ndim == 2 and x.shape[-1] == dim and ("tok." in init.name or "posw." in init.name):
            enc[init.name] = [{"bitwidth": 16, "dtype": "int", "min": float(x.min()), "max": float(x.max()),
                               "is_symmetric": "False"}]
    ov = os.path.splitext(path)[0] + ".overrides.json"
    json.dump({"activation_encodings": {}, "param_encodings": enc}, open(ov, "w"), indent=1)
    print(f"wrote {ov} ({len(enc)} tables at 16 bits: {list(enc)})")


def main():
    from transformers import CLIPTextModel, CLIPTextModelWithProjection, CLIPTokenizer
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-xl-v2-turbo")
    ap.add_argument("--out", required=True, help="folder: text_encoder.onnx, text_encoder_2.onnx, calib1/, calib2/, eval1/, eval2/")
    ap.add_argument("--calib-prompts-file", help="comma-separated prompt files (added to the built-in prompts)")
    ap.add_argument("--only", choices=["1", "2"], help="export only text_encoder (1) or text_encoder_2 (2)")
    ap.add_argument("--eval-prompts-file", help="held-out prompts, written to eval1/ eval2/ with fp32 references")
    a = ap.parse_args()
    torch.set_grad_enabled(False)
    os.makedirs(a.out, exist_ok=True)
    toks = [CLIPTokenizer.from_pretrained(a.model, subfolder=s) for s in ("tokenizer", "tokenizer_2")]
    te1_full = CLIPTextModel.from_pretrained(a.model, subfolder="text_encoder", torch_dtype=torch.float16).float().eval()
    te2 = CLIPTextModelWithProjection.from_pretrained(a.model, subfolder="text_encoder_2",
                                                      torch_dtype=torch.float16).float().eval()

    def ids(k, p):
        return toks[k](p, padding="max_length", max_length=77, truncation=True, return_tensors="np").input_ids.astype(np.int32)

    def ref1_full(t):   # diffusers' own recipe for encoder 1, with all layers
        return te1_full(input_ids=torch.from_numpy(t).long(), output_hidden_states=True).hidden_states[-2].detach()

    ref1 = ref1_full(ids(0, "a photo of a cat"))
    enc1 = Enc1(te1_full)       # drops the last layer of te1_full from here on (ref1 above is the full-model value)
    enc2 = Enc2(copy.deepcopy(te2))      # fp32 copy, used for the calibration references too
    h_hf = te2.text_model(input_ids=torch.from_numpy(ids(1, "a photo of a cat")).long(), output_hidden_states=True)
    h_me = enc2(torch.from_numpy(ids(1, "a photo of a cat")))
    print("manual enc2 vs HF: hidden max abs %.2e (ref max %.1f), pooled max abs %.2e" % (
        float((h_me[0] - h_hf.hidden_states[-2]).abs().max()), float(h_hf.hidden_states[-2].abs().max()),
        float((h_me[1] - te2.text_projection(h_hf.last_hidden_state)).abs().max())))
    t0, t1 = ids(0, "a photo of a cat"), ids(1, "a photo of a cat")
    print("enc1 truncated vs full hidden_states[-2]: max abs", float((enc1(torch.from_numpy(t0)) - ref1).abs().max()))
    for name, m, ex, outs, dim in (("text_encoder", enc1, t0, ["text_embedding"], 768),
                                   ("text_encoder_2", enc2, t1, ["text_embedding", "pooled_all"], 1280)):
        if a.only and (a.only == "1") != (name == "text_encoder"):
            continue
        raw = os.path.join(a.out, name + ".raw.onnx")
        dst = os.path.join(a.out, name + ".onnx")
        # bigG in fp32 is 2.8 GB, over the 2 GB protobuf limit (the exporter then spills a file per tensor): export
        # its weights as fp16, the checkpoint's own precision (the mask folding then also catches fp16's -65504).
        if name == "text_encoder_2":     # fp16 weights (the checkpoint's own precision; fp32 would be over 2 GB)
            torch.onnx.export(copy.deepcopy(m).half(), (torch.from_numpy(ex),), dst, input_names=["tokens"],
                              output_names=outs, opset_version=17, do_constant_folding=True, dynamo=False)
            write_table_overrides(dst, dim)
            print("wrote", dst, flush=True)
            continue
        torch.onnx.export(m, (torch.from_numpy(ex),), raw, input_names=["tokens"], output_names=outs,
                          opset_version=17, do_constant_folding=True, dynamo=False)
        fold_causal_mask(raw, dst, dim=dim)
        os.remove(raw)
        print("wrote", dst, flush=True)

    # Calibration / evaluation data: token ids as float32 (see convert_quantize_compile.sh), fp32 references.
    def write_set(folder1, folder2, prompts):
        for f in (folder1, folder2):
            os.makedirs(f, exist_ok=True)
        l1, l2 = [], []
        for n, p in enumerate(prompts):
            a1, a2 = ids(0, p), ids(1, p)
            r1 = enc1(torch.from_numpy(a1)).numpy().astype(np.float32)
            h2, pooled = (x.numpy().astype(np.float32) for x in enc2(torch.from_numpy(a2)))
            for folder, arr, lines, refs in ((folder1, a1, l1, {"ref": r1}),
                                             (folder2, a2, l2, {"ref": h2, "ref_pooled": pooled})):
                tp = os.path.abspath(os.path.join(folder, f"{n:03d}_tokens.raw"))
                arr.astype(np.float32).tofile(tp)
                for k, v in refs.items():
                    v.tofile(os.path.join(folder, f"{n:03d}_{k}.raw"))
                lines.append(f"tokens:={tp}")
        for folder, lines in ((folder1, l1), (folder2, l2)):
            open(os.path.join(folder, "input_list.txt"), "w").write("\n".join(lines) + "\n")
        print(len(prompts), "prompts ->", folder1, folder2)

    cal = list(DEFAULT_PROMPTS) + [APP_NEGATIVE]
    for f in (a.calib_prompts_file or "").split(","):
        if f:
            cal += [l.strip() for l in open(f) if l.strip()]
    write_set(os.path.join(a.out, "calib1"), os.path.join(a.out, "calib2"), cal)
    if a.eval_prompts_file:
        ev = [l.strip() for l in open(a.eval_prompts_file) if l.strip()]
        write_set(os.path.join(a.out, "eval1"), os.path.join(a.out, "eval2"), ev)


if __name__ == "__main__":
    main()
