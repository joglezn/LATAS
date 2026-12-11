#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Prototype of idea 3: rerank the BM25 candidates of each question with a small GGUF embeddings model, on a PC.

Usage: rerank.py <llama-embedding> <model.gguf> <cands.jsonl> [e5]
  cands.jsonl comes from: tools/test_knowledge.sh rag <corpus dir> tools/rag_eval/questions.tsv cands.jsonl
Reports recall@k (a question is found when one of the first k pieces holds its gold phrase) for BM25 alone, the embeddings
alone over the same candidates, and both fused (reciprocal rank fusion).
"""
import json, math, subprocess, sys, tempfile, time, os

exe, model, cands = sys.argv[1:4]
e5 = len(sys.argv) > 4 and sys.argv[4] == "e5"
SEP = "<#sep#>"

def embed(texts):
    with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False, encoding="utf-8") as f:
        f.write(SEP.join(t.replace(SEP, " ") for t in texts)); path = f.name
    out = subprocess.run([exe, "-m", model, "-f", path, "--embd-separator", SEP, "--embd-output-format", "json",
                          "--pooling", "mean", "--embd-normalize", "2", "-c", "512", "-b", "512", "-ub", "512", "-t", "4", "--no-warmup"],
                         capture_output=True, text=True)
    os.unlink(path)
    if out.returncode != 0: raise SystemExit(out.stderr[-800:])
    return [d["embedding"] for d in json.loads(out.stdout)["data"]]

def cos(a, b): return sum(x * y for x, y in zip(a, b))

rows = [json.loads(l) for l in open(cands, encoding="utf-8")]
ks = (1, 2, 3, 5)
hit = {name: {k: 0 for k in ks} for name in ("bm25", "embeddings", "fused")}
inpool = 0; secs = 0.0; npass = 0
for r in rows:
    c = r["c"]
    if not c: continue
    t0 = time.time()
    qv, *pv = embed([("query: " if e5 else "") + r["q"]] + [("passage: " if e5 else "") + p[:1800] for p in c])
    secs += time.time() - t0; npass += len(c)
    sim = [cos(qv, v) for v in pv]
    emb_order = sorted(range(len(c)), key=lambda i: -sim[i])
    rank_e = {i: n for n, i in enumerate(emb_order)}
    fused = sorted(range(len(c)), key=lambda i: -(1 / (60 + i) + 1 / (60 + rank_e[i])))
    gold = [r["gold"] in p for p in c]
    inpool += any(gold)
    for name, order in (("bm25", list(range(len(c)))), ("embeddings", emb_order), ("fused", fused)):
        for k in ks:
            if any(gold[i] for i in order[:k]): hit[name][k] += 1
n = len(rows)
print(f"{os.path.basename(model)}: gold inside the candidate pool for {inpool}/{n} questions ({secs/max(npass,1)*1000:.0f} ms per piece, incl. model load)")
for name in hit: print(f"  {name:10s} " + "  ".join(f"@{k}: {hit[name][k]}/{n}" for k in ks))
