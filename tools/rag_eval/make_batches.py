#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE
"""Samples ~1000 sentences from the downloaded articles and writes batch_N.txt (id, style A/B, sentence) for whoever writes the questions.
Gold phrase = 32 characters from the middle of the sentence (unique in its article). Usage: run in the folder that has corpus dirs; see README."""
import glob,random,re,json,os,sys
random.seed(2026)
files=sorted(glob.glob((sys.argv[1] if len(sys.argv) > 1 else "corpus") + "/*.txt"))
files=[f for f in files if not os.path.basename(f).startswith("syn_")]
N=1000
per=max(1,round(N/len(files)))
items=[]
for f in files:
    t=open(f).read()
    flat=t.replace("\n"," ")
    ss=[s.strip() for s in re.split(r'(?<=[.!?])\s+',flat)]
    ok=[]
    for s in ss:
        if not (80<=len(s)<=230) or len(s.split())<10: continue
        if re.search(r'http|ISBN|Consultado|cita requerida|==|«|\d{4}\)|pp\.|Vol\.|\[|\bISSN\b|Archivado',s): continue
        if not re.match(r'^[A-ZÁÉÍÓÚÑ¿¡"]',s) or not s.endswith('.'): continue
        mid=len(s)//2; g=s[mid-16:mid+16]
        if flat.count(g)!=1: continue
        ok.append((s,g))
    random.shuffle(ok)
    for s,g in ok[:per]: items.append((os.path.basename(f)[:-4],s,g))
random.shuffle(items)
items=items[:N]
print(len(files),"files",len(items),"items")
for i,(d,s,g) in enumerate(items): items[i]=dict(id=i,doc=d,sentence=s,gold=g,style="A" if i%2==0 else "B")
json.dump(items,open("items.json","w"),ensure_ascii=False,indent=0)
for b in range(10):
    with open(f"batch_{b}.txt","w") as o:
        for it in items[b*100:(b+1)*100]: o.write(f"{it['id']}\t{it['style']}\t{it['sentence']}\n")
