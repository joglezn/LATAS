#!/usr/bin/env python3
"""Builds app/src/main/assets/knowledge/synonyms_{es,en}.txt: one synset per line, its single-word lemmas separated by spaces.
Sources (download and unzip them from https://github.com/nltk/nltk_data/tree/gh-pages/packages/corpora):
  wordnet.zip  -> <dir>/wordnet/data.{noun,verb,adj,adv}    (Princeton WordNet 3.0)
  omw-1.4.zip  -> <dir>/omw-1.4/mcr/wn-data-spa.tab         (Spanish wordnet, Multilingual Central Repository, CC BY 3.0)
Usage: python3 tools/build_synonyms.py <dir with the unzipped folders>   (output goes next to this script's ../app/src/main/assets/knowledge)"""
import re, sys, os
src = sys.argv[1]
out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "assets", "knowledge")
word = re.compile(r"^[a-zñáéíóúü]{3,}$")
def write(name, synsets):
    with open(os.path.join(out, name), "w", encoding="utf-8") as f:
        for s in synsets: f.write(" ".join(s) + "\n")
    print(name, len(synsets), "synsets")
es = {}
for l in open(os.path.join(src, "omw-1.4/mcr/wn-data-spa.tab"), encoding="utf-8"):
    p = l.rstrip("\n").split("\t")
    if len(p) >= 3 and p[1] == "lemma" and word.match(p[2].lower()): es.setdefault(p[0], []).append(p[2].lower())
en = []
for pos in ("noun", "verb", "adj", "adv"):
    for l in open(os.path.join(src, "wordnet/data." + pos), encoding="utf-8"):
        if l.startswith("  "): continue
        p = l.split(" "); n = int(p[3], 16)
        ws = []
        for i in range(n):
            w = re.sub(r"\(.*\)", "", p[4 + 2 * i]).lower()
            if word.match(w) and w not in ws: ws.append(w)
        if len(ws) >= 2: en.append(ws)
write("synonyms_es.txt", [list(dict.fromkeys(v)) for v in es.values() if len(set(v)) >= 2])
write("synonyms_en.txt", en)
