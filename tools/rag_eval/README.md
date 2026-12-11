# Paraphrased-question evaluation of the offline document search

Measures how often the search finds the passage when the question shares (almost) no words with it.
Real-world questions are often like that, and a plain BM25 index is weakest there.

1. `python3 tools/rag_eval/fetch_corpus.py /tmp/corpus` downloads 22 public Wikipedia articles (CC BY-SA 4.0, not stored here).
2. `tools/test_knowledge.sh rag /tmp/corpus tools/rag_eval/questions.tsv [cands.jsonl]` indexes them like the app does (standard and precise
   indexing, with synonyms) and prints how many of the 21 questions have a piece holding the gold phrase among the first 2 / 3 / 5 pieces.
   With a third file it also writes the 30 best candidates per question.
3. `python3 tools/rag_eval/rerank.py <llama-embedding> <model.gguf> cands.jsonl [e5]` reranks those candidates with a GGUF embeddings
   model (build `llama-embedding` from the vendored llama.cpp). Models tried: `mykor/paraphrase-multilingual-MiniLM-L12-v2.gguf` (Q8_0, 132 MB)
   and `keisuke-miyako/multilingual-e5-small-gguf-q8_0` (132 MB). Their licences were not checked: do that before shipping any.

`ideas-1-2.patch` is the measured, **not adopted** change to `Bm25.kt`: neighbouring pieces of the best matches as extra candidates (idea 1)
and diversity by question words not yet covered (idea 2). Both were neutral on this set (see the commit message), so the app does not use them.

`questions.tsv`: article, question, gold phrase (tab separated). The set is small (21): a difference of one or two questions is noise.
