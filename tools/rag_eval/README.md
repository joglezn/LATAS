# Paraphrased-question evaluation of the offline document search

Measures how often the search finds the passage when the question shares (almost) no words with it.
Real-world questions are often like that, and a plain BM25 index is weakest there.

1. `python3 tools/rag_eval/fetch_corpus.py /tmp/corpus` downloads 22 public Wikipedia articles (CC BY-SA 4.0, not stored here).
2. `tools/test_knowledge.sh rag /tmp/corpus tools/rag_eval/questions.tsv [cands.jsonl]` indexes them like the app does (standard and precise
   indexing, with synonyms) and prints how many of the 21 questions have a piece holding the gold phrase among the first 2 / 3 / 5 pieces.
   With a third file it also writes the 30 best candidates per question.
3. (`tools/test_knowledge.sh writesyn <corpus dir>` also writes the KTM manual, washing machine manual and lease of the other tests as text files, to put next to the articles; the numbers below were measured with them: 25 documents, 1762 pieces. Add a fourth file to also write every piece of the index: `... cands.jsonl chunks.jsonl`.)
4. `python3 tools/rag_eval/rerank.py <llama-embedding> <model.gguf> cands.jsonl [e5]` reranks those candidates with a GGUF embeddings
   model (build `llama-embedding` from the vendored llama.cpp). Models tried: `mykor/paraphrase-multilingual-MiniLM-L12-v2.gguf` (Q8_0, 132 MB)
   and `keisuke-miyako/multilingual-e5-small-gguf-q8_0` (132 MB). Their licences were not checked: do that before shipping any.

`ideas-1-2.patch` is the measured, **not adopted** change to `Bm25.kt`: neighbouring pieces of the best matches as extra candidates (idea 1)
and diversity by question words not yet covered (idea 2). Both were neutral on this set, so the app does not use them.

`questions.tsv`: article, question, gold phrase (tab separated). The set is small (21): a difference of one or two questions is noise.

## Results (21 questions, 22 articles, one run)

| | recall with 3 pieces | with 5 pieces |
|---|---|---|
| Current search (standard / precise indexing) | 7 / 8 | 8 / 9 |
| + neighbouring pieces (idea 1) | same | same |
| + diversity (idea 2) | 8 / 8 | 8 / 9 |
| Reranking the 30 best BM25 candidates with MiniLM multilingual (idea 3) | 9 | 10 |
| Same with multilingual-e5-small | 4 | 5 |

The gold phrase is among the 30 best candidates for only 11 of the 21 questions, so reranking cannot pass 11/21; the rest needs
embeddings of every piece at import time. Embedding time on a PC was about 200 ms per piece including model loading, not representative of a phone.

### Dense index (embeddings of every piece, `dense.py`), MiniLM multilingual Q8

| | recall with 3 pieces | with 5 pieces |
|---|---|---|
| BM25 (current) | 7 | 7-8 |
| Dense only | 10 | 13 |
| Dense + BM25 (reciprocal rank fusion) | 11 | 12 |

Cost on a 4-thread PC: 133 s to embed the 1629 pieces of the 22 articles (82 ms per piece), 2.4 MB of vectors as float32 (about 0.6 MB as int8).
A question is one embedding plus 1629 dot products. Not measured: a phone, questions that share their words with the text (where BM25 is
already good and fusion must not make it worse), and a larger library. multilingual-e5-small gave 0/21 in this setup (probably a bad GGUF conversion): disregard it.

### Step 1 of the dense index: more questions, lexical questions, off-topic questions (25 documents, 1762 pieces, MiniLM Q8, 3 pieces)

| Question set | BM25 (the app's search) | Dense only | Dense + BM25 |
|---|---|---|---|
| `questions.tsv`: 21 hard paraphrases | 7 | 10 | 11 |
| `questions_paraphrased2.tsv`: 21 paraphrases, easier | 13 | 11 | 14 |
| `questions_lexical.tsv`: 27 questions sharing words with the text (incl. KTM, washing machine, lease) | 24 | 17 | 23 |
| All 69 | 44 | 38 | 48 |

- The fusion helps where BM25 fails (hard paraphrases) and is neutral where BM25 already works (one question fewer on the lexical set).
  Dense alone is worse than BM25 on lexical questions, so BM25 must stay.
- `questions_offtopic.tsv` (18 questions that no document answers): BM25's own gates return something for 5 (two of them match the washing
  machine / manual by name, as the existing tests accept); dense always returns something. The best cosine of the on-topic questions is
  0.45-0.82, that of the off-topic ones 0.23-0.76 (median 0.44): a minimum of 0.5 would drop 13 of the 18 off-topic questions and 4 of the 69
  real ones. Dense results would need such a threshold (and it would have to be tuned on more data).
- Embedding the index: 125 s for 1762 pieces on 4 PC threads (71 ms per piece); not measured on a phone.
