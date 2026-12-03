#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Exports the fine-tune's own CLIP text encoder to ONNX with the input and output npu_engine.cpp expects,
and writes calibration data for it (token ids of real prompts + the fp32 output to compare with):

    tokens          int32   [1, 77]        CLIP token ids, padded with 49407 (as the app does for SD 1.5)
  ->
    text_embedding  float32 [1, 77, 768]   last hidden state after the final layer norm (clip skip 1)

Why: a fine-tune's text encoder can differ a lot from the base one. DreamShaper 8's weights differ by < 1 %
per tensor, but its output differs from base SD 1.5's by a per-token cosine of 0.86-0.96 (relative error
26-51 %), so Qualcomm's base text_encoder.bin would not condition the UNet the way it was trained.

    python export_text_encoder.py --model Lykon/dreamshaper-8 --out work/te/text_encoder.onnx \\
        --calib work/te_calib --prompts-file prompts.txt
then
    NAME=text_encoder CONV_EXTRA="--quantization_overrides $PWD/work/te/text_encoder.overrides.json" \
        bash convert_quantize_compile.sh work/te/text_encoder.onnx work/te_calib/input_list.txt work/te_out
"""
import argparse, json, os
import numpy as np
import torch
from transformers import CLIPTextModel, CLIPTokenizer

DEFAULT_PROMPTS = [
    "", "lowres, bad anatomy, bad hands, blurry", "a cat", "portrait of a woman, detailed face, soft light",
    "an old man with a beard, dramatic lighting", "anime girl with long blue hair in a flower field",
    "a red fox sitting in the snow", "a modern kitchen interior, photorealistic", "cyberpunk street at night, neon",
    "a dragon over a medieval castle at sunset, fantasy art", "a bowl of ramen, macro photo",
    "a mountain lake at dawn, mist, ultra detailed landscape", "oil painting of a sailing ship in a storm",
    "a hand holding a red apple, studio photo, white background",
    "worst quality, low quality, deformed, extra fingers, mutated hands, poorly drawn face, watermark, text",
]


class Wrapper(torch.nn.Module):
    def __init__(self, te):
        super().__init__()
        self.te = te

    def forward(self, tokens):
        return self.te(input_ids=tokens.long(), return_dict=True).last_hidden_state


def fold_causal_mask(src, dst, mask_value=-100.0, dim=768):
    """The QAIRT converter has no Trilu (used to build CLIP's causal mask), and the HTP compiler refuses the
    mask's -3.4e38 ("Output def has a bad scale"). The mask only depends on the fixed shape, so onnxruntime's
    basic optimizer folds it into a constant, and the masked entries are set to -100: the attention logits stay
    within about [-13, 16] on real prompts, so exp(-100) is still zero for the softmax, and the 16-bit range of
    the masked logits stays small."""
    import onnx, onnxruntime as ort
    from onnx import numpy_helper
    so = ort.SessionOptions()
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
    so.optimized_model_filepath = dst
    ort.InferenceSession(src, so, providers=["CPUExecutionProvider"])
    m = onnx.load(dst)
    n = 0
    for i, init in enumerate(m.graph.initializer):
        x = numpy_helper.to_array(init)
        if x.size and x.min() < -6e4:
            m.graph.initializer[i].CopyFrom(numpy_helper.from_array(np.where(x < -6e4, mask_value, x).astype(x.dtype), init.name))
            n += 1
    ops = {nd.op_type for nd in m.graph.node}
    if "Trilu" in ops or n == 0:
        raise SystemExit(f"causal mask not folded (ops: {sorted(ops)})")
    onnx.save(m, dst)
    print(f"causal mask folded ({n} constants set to {mask_value})")

    # The token and position embedding tables must be 16-bit: with an 8-bit table the quantizer's own validation
    # refuses the Add that joins them (it feeds 16-bit activations). Qualcomm's text_encoder.bin is 163 MB, which is
    # what a 16-bit table (38 M entries) plus 8-bit weights gives. Pass this file to the converter.
    enc = {}
    for init in m.graph.initializer:
        x = numpy_helper.to_array(init)
        if x.ndim >= 2 and x.shape[-1] == dim and ("token_embedding" in init.name or "position_embedding" in init.name
                                                   or tuple(x.shape[-2:]) == (77, dim)):   # dynamo export: folded position table
            enc[init.name] = [{"bitwidth": 16, "dtype": "int", "min": float(x.min()), "max": float(x.max()),
                               "is_symmetric": "False"}]
    ov = os.path.splitext(dst)[0] + ".overrides.json"
    json.dump({"activation_encodings": {}, "param_encodings": enc}, open(ov, "w"), indent=1)
    print(f"wrote {ov} ({len(enc)} tables at 16 bits): CONV_EXTRA=\"--quantization_overrides {ov}\"")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="Lykon/dreamshaper-8")
    ap.add_argument("--out", default="text_encoder.onnx")
    ap.add_argument("--calib", help="folder for calibration data (token ids + fp32 reference outputs)")
    ap.add_argument("--prompts-file", help="extra prompts, one per line (added to the built-in ones)")
    a = ap.parse_args()
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    tok = CLIPTokenizer.from_pretrained(a.model, subfolder="tokenizer")
    model = Wrapper(CLIPTextModel.from_pretrained(a.model, subfolder="text_encoder", torch_dtype=torch.float32).eval()).eval()

    def ids(p):   # what clip_tokens() in the app produces: BOS, tokens, EOS, padded with 49407
        t = tok(p, padding="max_length", max_length=77, truncation=True, return_tensors="np").input_ids
        return t.astype(np.int32)

    raw = a.out + ".raw.onnx"
    with torch.no_grad():
        torch.onnx.export(model, (torch.from_numpy(ids("a photo of a cat")),), raw, input_names=["tokens"],
                          output_names=["text_embedding"], opset_version=17, do_constant_folding=True, dynamo=False)
    fold_causal_mask(raw, a.out)
    os.remove(raw)
    print("wrote", a.out)

    if a.calib:
        prompts = list(DEFAULT_PROMPTS)
        if a.prompts_file:
            prompts += [l.strip() for l in open(a.prompts_file) if l.strip()]
        os.makedirs(a.calib, exist_ok=True)
        lines = []
        for n, p in enumerate(prompts):
            t = ids(p)
            with torch.no_grad():
                ref = model(torch.from_numpy(t)).numpy().astype(np.float32)
            tp = os.path.abspath(os.path.join(a.calib, f"{n:03d}_tokens.raw"))
            # Written as float32 on purpose: qairt-quantizer and qnn-net-run read .raw inputs as float32 and
            # convert them to the tensor's type (int32 here) unless --use_native_input_files is given. int32
            # files are read as tiny floats, i.e. all tokens 0: the quantizer then calibrates on garbage.
            t.astype(np.float32).tofile(tp)
            ref.tofile(os.path.join(a.calib, f"{n:03d}_ref.raw"))
            lines.append(f"tokens:={tp}")
        open(os.path.join(a.calib, "input_list.txt"), "w").write("\n".join(lines) + "\n")
        print(len(prompts), "calibration prompts ->", os.path.join(a.calib, "input_list.txt"))


if __name__ == "__main__":
    main()
