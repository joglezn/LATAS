#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Prototype of the dense index: embed EVERY piece of the index (what the app would do at import time) and search by cosine similarity.

Usage: dense.py <llama-embedding> <model.gguf> <chunks.jsonl> <questions.tsv> <cands.jsonl> [e5]
  chunks.jsonl and cands.jsonl come from: tools/test_knowledge.sh rag <corpus> tools/rag_eval/questions.tsv cands.jsonl chunks.jsonl
Reports the time to embed the index, and recall@k for dense alone and for dense + BM25 fused (reciprocal rank fusion).
"""
import json, os, subprocess, sys, tempfile, time

exe, model, chunks_f, questions_f, cands_f = sys.argv[1:6]
e5 = "e5" in sys.argv[6:]
show = "show" in sys.argv[6:]
SEP = "<#sep#>"

def embed(texts):
    with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False, encoding="utf-8") as f:
        f.write(SEP.join(t.replace(SEP, " ") for t in texts)); path = f.name
    out = subprocess.run([exe, "-m", model, "-f", path, "--embd-separator", SEP, "--embd-output-format", "json", "--pooling", "mean",
                          "--embd-normalize", "2", "-c", "512", "-b", "512", "-ub", "512", "-t", "4", "--no-warmup"], capture_output=True, text=True)
    os.unlink(path)
    if out.returncode != 0: raise SystemExit(out.stderr[-800:])
    return [d["embedding"] for d in json.loads(out.stdout)["data"]]

rows_ = [json.loads(l) for l in open(chunks_f, encoding="utf-8")]
docs = [r[0] for r in rows_]; chunks = [r[1] for r in rows_]
cache = chunks_f + "." + os.path.basename(model) + ".emb.json"
if os.path.exists(cache):
    vecs, secs = json.load(open(cache))
else:
    t0 = time.time(); vecs = []
    for i in range(0, len(chunks), 100):
        vecs += embed([("passage: " if e5 else "") + c[:1800] for c in chunks[i:i + 100]])
        print(f"  embedded {len(vecs)}/{len(chunks)}", file=sys.stderr, flush=True)
    secs = time.time() - t0
    json.dump([vecs, secs], open(cache, "w"))
print(f"{os.path.basename(model)}: {len(chunks)} pieces embedded in {secs:.0f} s on this PC ({secs / len(chunks) * 1000:.0f} ms per piece, 4 threads)")

import numpy as np

questions = [l.rstrip("\n").split("\t") for l in open(questions_f, encoding="utf-8") if l.strip()]
cands = [json.loads(l) for l in open(cands_f, encoding="utf-8")]
qvecs = np.array(embed([("query: " if e5 else "") + q[1] for q in questions]) if len(questions) <= 300 else
                 sum((embed([("query: " if e5 else "") + q[1] for q in questions[i:i + 200]]) for i in range(0, len(questions), 200)), []))
M = np.array(vecs)
# The search trims the start of a piece (marker, repeated overlap), never its end: find a candidate's piece by its last characters.
by_tail = {}
for i, c in enumerate(chunks): by_tail.setdefault(c[-60:], []).append(i)
ks = (1, 2, 3, 5)
groups = sorted({q[3] if len(q) > 3 else "all" for q in questions})
hit = {n: {g: {k: [] for k in ks} for g in groups + ["ALL"]} for n in ("bm25", "dense", "dense+bm25")}
top1 = []
for qi, (q, cd) in enumerate(zip(questions, cands)):
    gold = q[2]; grp = q[3] if len(q) > 3 else "all"
    sims = M @ qvecs[qi]
    dense = np.argsort(-sims)[:100].tolist()
    rank_d = {i: n for n, i in enumerate(dense)}
    top1.append(float(sims[dense[0]]))
    bm = []
    for t in cd["c"]:
        for i in by_tail.get(t[-60:], []):
            if i not in bm: bm.append(i)
    rank_b = {i: n for n, i in enumerate(bm)}
    fused = sorted(set(dense) | set(bm), key=lambda i: -(1 / (60 + rank_b.get(i, 1000)) + 1 / (60 + rank_d.get(i, 1000))))
    if show:
        real = json.loads(open(cands_f + ".real", encoding="utf-8").readlines()[qi])["hits"]
        snip = lambda i: chunks[i][:110].replace("\n", " ")
        print("Q:", q[1])
        print("   BM25 (app): " + (f"{real[0][0]} p{real[0][1]} cov {real[0][2]}: {real[0][3][:90]!r}" if real else "nothing"))
        print(f"   dense     : {docs[dense[0]]} cos {top1[-1]:.2f}: {snip(dense[0])!r}")
        print(f"   fused     : {docs[fused[0]]}: {snip(fused[0])!r}")
    for name, order in (("bm25", bm), ("dense", dense), ("dense+bm25", fused)):
        for k in ks:
            ok = int(any(gold in chunks[i] for i in order[:k]))
            hit[name][grp][k].append(ok); hit[name]["ALL"][k].append(ok)
from math import comb
def sign_p(b, c):   # two-sided exact sign test on the questions where only one method found the answer
    n = b + c
    if n == 0: return 1.0
    return min(1.0, 2 * sum(comb(n, i) for i in range(min(b, c) + 1)) / 2 ** n)
def ci(x, n):       # 95 % Wilson interval
    p = x / n; z = 1.96; d = 1 + z * z / n
    c = (p + z * z / (2 * n)) / d; h = z * ((p * (1 - p) / n + z * z / (4 * n * n)) ** .5) / d
    return f"{100 * (c - h):.0f}-{100 * (c + h):.0f} %"
for g in groups + ["ALL"]:
    n = len(hit["bm25"][g][3])
    print(f"== {g}: {n} questions")
    for name in hit:
        print(f"  {name:10s} " + "  ".join(f"@{k}: {sum(hit[name][g][k])} ({100 * sum(hit[name][g][k]) / n:.0f} %)" for k in ks))
    for k in (3, 5):
        a, b = hit["bm25"][g][k], hit["dense+bm25"][g][k]
        w = sum(1 for x, y in zip(a, b) if y and not x); l = sum(1 for x, y in zip(a, b) if x and not y)
        print(f"  @{k}: fusion finds {w} that BM25 misses, BM25 finds {l} that fusion misses; sign test p = {sign_p(w, l):.3g}; 95 % CI BM25 {ci(sum(a), n)}, fusion {ci(sum(b), n)}")
print("  best cosine of each question: min %.2f  median %.2f  max %.2f" % (min(top1), sorted(top1)[len(top1) // 2], max(top1)))
