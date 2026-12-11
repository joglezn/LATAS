# Paraphrased-question evaluation of the offline document search

Measures how often the search finds the passage when the question shares (almost) no words with it.
Real-world questions are often like that, and a plain BM25 index is weakest there.

1. `python3 tools/rag_eval/fetch_corpus.py /tmp/corpus` downloads 22 public Wikipedia articles (CC BY-SA 4.0, not stored here).
2. `tools/test_knowledge.sh rag /tmp/corpus tools/rag_eval/questions.tsv [cands.jsonl]` indexes them like the app does (standard and precise
   indexing, with synonyms) and prints how many of the 21 questions have a piece holding the gold phrase among the first 2 / 3 / 5 pieces.
   With a third file it also writes the 30 best candidates per question.
3. (Add a fourth file to also write every piece of the index: `... cands.jsonl chunks.jsonl`.)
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
