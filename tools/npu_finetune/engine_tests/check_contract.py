#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Checks the six SDXL context binaries against what the engine's generate_xl() requires (shapes, names, 16-bit
quantized types, name-based wiring between the three UNet parts). Needs the JSON dumps of
qnn-context-binary-utility --context_binary X.bin --json_file X.json for text_encoder, text_encoder_2, part1..3 (the
engine's unet_1..3) and vae in one folder.   python3 check_contract.py <folder with the json files>"""
import json, sys, os

def graph(path):
    j = json.load(open(path))
    def find(o, key):
        if isinstance(o, dict):
            for k, v in o.items():
                if k == key: return v
                r = find(v, key)
                if r is not None: return r
        elif isinstance(o, list):
            for v in o:
                r = find(v, key)
                if r is not None: return r
    def T(t):
        i = t["info"]; q = i["quantizeParams"]
        so = q.get("scaleOffset")
        return dict(name=i["name"], dims=i["dimensions"], dtype=i["dataType"], enc=(so["scale"], so["offset"]) if so else None)
    return ({t["info"]["name"]: T(t) for t in find(j, "graphInputs")}, {t["info"]["name"]: T(t) for t in find(j, "graphOutputs")})

d = sys.argv[1]
G = {n: graph(os.path.join(d, n + ".json")) for n in ("text_encoder", "text_encoder_2", "part1", "part2", "part3", "vae")}
bad = []
def need(cond, msg):
    if not cond: bad.append(msg)
q16 = lambda t: t["dtype"] == "QNN_DATATYPE_UFIXED_POINT_16" and t["enc"] is not None
n = lambda t: 1
for t in (1, 2):
    name = "text_encoder" if t == 1 else "text_encoder_2"
    i, o = G[name]
    need(len(i) == 1 and list(i.values())[0]["dims"] == [1, 77] and list(i.values())[0]["dtype"] == "QNN_DATATYPE_INT_32", f"{name}: input")
    if t == 1:
        need(list(o) == ["text_embedding"] and o["text_embedding"]["dims"] == [1, 77, 768] and q16(o["text_embedding"]), "te1 output")
    else:
        need(set(o) == {"text_embedding", "pooled_all"} and o["text_embedding"]["dims"] == [1, 77, 1280] and
             o["pooled_all"]["dims"] == [1, 77, 1280] and all(q16(x) for x in o.values()), "te2 outputs")
i1, o1 = G["part1"]; i2, o2 = G["part2"]; i3, o3 = G["part3"]
want = {"latent": [1, 96, 96, 4], "timestep": [1, 1], "text_emb": [1, 77, 2048], "text_embeds": [1, 1280], "time_ids": [1, 6]}
need({k: v["dims"] for k, v in i1.items()} == want, f"part1 inputs {({k: v['dims'] for k, v in i1.items()})}")
need(list(o3) == ["noise_pred"] and o3["noise_pred"]["dims"] == [1, 96, 96, 4], "part3 output")
for nm, (i, o) in (("part1", G["part1"]), ("part2", G["part2"]), ("part3", G["part3"])):
    for t in list(i.values()) + list(o.values()):
        need(q16(t), f"{nm}: {t['name']} is {t['dtype']} / encoding {t['enc']}")
avail = {}
for k in ("text_emb",): pass
produced = dict(o1)
for nm, ins in (("part2", i2), ("part3", i3)):
    for k, t in ins.items():
        if k == "text_emb":
            need(t["dims"] == [1, 77, 2048], f"{nm} text_emb dims"); continue
        need(k in produced, f"{nm}: input {k} is produced by no earlier part")
        if k in produced:
            need(produced[k]["dims"] == t["dims"], f"{nm}: {k} dims {produced[k]['dims']} vs {t['dims']}")
    produced.update(o2 if nm == "part2" else {})
iv, ov = G["vae"]
need(len(iv) == 1 and list(iv.values())[0]["dims"] == [1, 96, 96, 4] and len(ov) == 1 and
     list(ov.values())[0]["dims"] == [1, 768, 768, 3] and q16(list(iv.values())[0]) and q16(list(ov.values())[0]), "vae")
same = diff = 0
produced = dict(o1)
for nm, ins in (("part2", i2), ("part3", i3)):
    for k, t in ins.items():
        if k in produced:
            if produced[k]["enc"] == t["enc"]: same += 1
            else: diff += 1
    if nm == "part2": produced.update(o2)
print(f"part1 outputs: {sorted(o1)}\npart2 inputs: {sorted(i2)} -> {sorted(o2)}\npart3 inputs: {sorted(i3)}")
print(f"cross-part tensors: {same} with the same encoding (copied as is), {diff} requantized by the engine")
print("CONTRACT OK" if not bad else "PROBLEMS:\n  " + "\n  ".join(bad))
sys.exit(1 if bad else 0)
