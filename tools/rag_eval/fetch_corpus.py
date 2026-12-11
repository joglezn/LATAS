#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Downloads the public Wikipedia articles used by the tools/rag_eval question sets (text under CC BY-SA 4.0: not kept in the repository).
Usage: fetch_corpus.py <output dir>"""
import json, os, sys, time, urllib.parse, urllib.request

ARTICLES = {
    "es": ["Panel solar", "Hipertensión arterial", "Imprenta", "Telescopio", "Bicicleta", "Motor de combustión interna", "Lavadora",
           "Refrigerador", "Aerogenerador", "Vacuna", "Diabetes mellitus", "Fotosíntesis", "Terremoto", "Volcán", "Reciclaje",
           "Batería eléctrica", "Café", "Pan"],
    "en": ["Printing press", "Heat pump", "Tire", "Insulin"],
}
# Second batch, for the large evaluation (questions_big.tsv)
ARTICLES["es"] += ['Energía nuclear', 'Energía geotérmica', 'Hidrógeno', 'Automóvil', 'Motocicleta', 'Avión', 'Ferrocarril', 'Submarino', 'Satélite artificial', 'Internet', 'Computadora', 'Teléfono móvil', 'Impresión 3D', 'Horno de microondas', 'Aire acondicionado', 'Vitamina', 'Colesterol', 'Asma', 'Gripe', 'Sueño', 'Corazón', 'Cerebro humano', 'Riñón', 'Hígado', 'Sistema inmunitario', 'Antibiótico', 'Cáncer', 'Enfermedad de Alzheimer', 'Obesidad', 'Dieta mediterránea', 'Aceite de oliva', 'Vino', 'Cerveza', 'Queso', 'Chocolate', 'Té', 'Arroz', 'Maíz', 'Patata', 'Trigo', 'Abeja', 'Mariposa', 'Tiburón', 'Elefante', 'Lobo', 'Delfín', 'Dinosaurio', 'Evolución biológica', 'ADN', 'Célula', 'Cambio climático', 'Océano', 'Río', 'Desierto', 'Glaciar', 'Huracán', 'Tsunami', 'Eclipse', 'Luna', 'Marte', 'Sistema Solar', 'Agujero negro']
ARTICLES["en"] += ['Electric car', 'Hydroelectricity', 'Coffee', 'Bread', 'Cheese', 'Asthma', 'Sleep', 'Wind turbine', 'Refrigerator', 'Bicycle', 'Telescope', 'Volcano', 'Earthquake', 'Solar panel', 'Washing machine', 'Photosynthesis']

ARTICLES_FIRST = set(ARTICLES['es'][:18] + ARTICLES['en'][:4])   # the first 22 are shorter articles that are kept
out = sys.argv[1]; os.makedirs(out, exist_ok=True)
for lang, titles in ARTICLES.items():
    for t in titles:
        url = f"https://{lang}.wikipedia.org/w/api.php?" + urllib.parse.urlencode(
            {"action": "query", "prop": "extracts", "explaintext": 1, "redirects": 1, "titles": t, "format": "json"})
        req = urllib.request.Request(url, headers={"User-Agent": "latas-rag-eval/1.0"})
        pages = json.load(urllib.request.urlopen(req))["query"]["pages"]
        text = next(iter(pages.values())).get("extract", "")
        if len(text) > 6000 or (len(text) > 3000 and t in ARTICLES_FIRST):
            open(os.path.join(out, f"{lang}_{t.replace(' ', '_')}.txt"), "w", encoding="utf-8").write(text)
        print(lang, t, len(text), flush=True)
        time.sleep(3)   # the API answers 429 to faster clients
