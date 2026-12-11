#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Downloads the public Wikipedia articles used by tools/rag_eval/questions.tsv (text under CC BY-SA 4.0: not kept in the repository).
Usage: fetch_corpus.py <output dir>"""
import json, os, sys, time, urllib.parse, urllib.request

ARTICLES = {
    "es": ["Panel solar", "Hipertensión arterial", "Imprenta", "Telescopio", "Bicicleta", "Motor de combustión interna", "Lavadora",
           "Refrigerador", "Aerogenerador", "Vacuna", "Diabetes mellitus", "Fotosíntesis", "Terremoto", "Volcán", "Reciclaje",
           "Batería eléctrica", "Café", "Pan"],
    "en": ["Printing press", "Heat pump", "Tire", "Insulin"],
}
out = sys.argv[1]; os.makedirs(out, exist_ok=True)
for lang, titles in ARTICLES.items():
    for t in titles:
        url = f"https://{lang}.wikipedia.org/w/api.php?" + urllib.parse.urlencode(
            {"action": "query", "prop": "extracts", "explaintext": 1, "redirects": 1, "titles": t, "format": "json"})
        req = urllib.request.Request(url, headers={"User-Agent": "latas-rag-eval/1.0"})
        pages = json.load(urllib.request.urlopen(req))["query"]["pages"]
        text = next(iter(pages.values())).get("extract", "")
        if len(text) > 3000:
            open(os.path.join(out, f"{lang}_{t.replace(' ', '_')}.txt"), "w", encoding="utf-8").write(text)
        print(lang, t, len(text), flush=True)
        time.sleep(3)   # the API answers 429 to faster clients
