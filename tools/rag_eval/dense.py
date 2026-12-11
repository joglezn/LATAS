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

questions = [l.rstrip("\n").split("\t") for l in open(questions_f, encoding="utf-8") if l.strip()]
by_text = {c: i for i, c in enumerate(chunks)}
cands = [json.loads(l) for l in open(cands_f, encoding="utf-8")]
qvecs = embed([("query: " if e5 else "") + q[1] for q in questions])
cos = lambda a, b: sum(x * y for x, y in zip(a, b))
ks = (1, 2, 3, 5)
hit = {n: {k: 0 for k in ks} for n in ("bm25", "dense", "dense+bm25")}
top1 = []
for q, qv, cd in zip(questions, qvecs, cands):
    gold = q[2]
    dense = sorted(range(len(chunks)), key=lambda i: -cos(qv, vecs[i]))
    rank_d = {i: n for n, i in enumerate(dense)}
    top1.append(cos(qv, vecs[dense[0]]))
    # The search trims the repeated overlap of a piece, so a candidate is a part of its piece's text.
    bm = []
    for t in cd["c"]:
        i = by_text.get(t, next((j for j, c in enumerate(chunks) if t in c), None))
        if i is not None and i not in bm: bm.append(i)
    rank_b = {i: n for n, i in enumerate(bm)}
    fused = sorted(set(dense[:100]) | set(bm), key=lambda i: -(1 / (60 + rank_b.get(i, 1000)) + 1 / (60 + rank_d[i])))
    if show:
        real = json.loads(open(cands_f + ".real", encoding="utf-8").readlines()[len(top1) - 1])["hits"]
        snip = lambda i: chunks[i][:110].replace("\n", " ")
        print("Q:", q[1])
        print("   BM25 (app): " + (f"{real[0][0]} p{real[0][1]} cov {real[0][2]}: {real[0][3][:90]!r}" if real else "nothing"))
        print(f"   dense     : {docs[dense[0]]} cos {top1[-1]:.2f}: {snip(dense[0])!r}")
        print(f"   fused     : {docs[fused[0]]}: {snip(fused[0])!r}")
    for name, order in (("bm25", bm), ("dense", dense), ("dense+bm25", fused)):
        for k in ks:
            if any(gold in chunks[i] for i in order[:k]): hit[name][k] += 1
n = len(questions)
for name in hit: print(f"  {name:10s} " + "  ".join(f"@{k}: {hit[name][k]}/{n}" for k in ks))
print("  best cosine of each question: min %.2f  median %.2f  max %.2f   (values: %s)" % (min(top1), sorted(top1)[len(top1)//2], max(top1), " ".join("%.2f" % x for x in sorted(top1))))
