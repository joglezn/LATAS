# Paraphrased-question evaluation of the offline document search

Measures how often the search finds the passage when the question shares (almost) no words with it.
Real-world questions are often like that, and a plain BM25 index is weakest there.

1. `python3 tools/rag_eval/fetch_corpus.py /tmp/corpus` downloads public Wikipedia articles (98 titles; the first 22 are enough for the small sets). Their text is CC BY-SA 4.0 and is not stored here.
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

### Dense index, step 1 (25 documents, 1762 pieces, MiniLM Q8; the candidates are the app's own ranking, same gates)

Questions found among the first 3 pieces (among the first piece in brackets):

| Question set | BM25 (the app) | Dense only | Dense + BM25 |
|---|---|---|---|
| `questions.tsv`: 21 hard paraphrases | 7 (7) | 10 (6) | 11 (7) |
| `questions_paraphrased2.tsv`: 21 paraphrases | 13 (11) | 11 (5) | 15 (12) |
| `questions_paraphrased3.tsv`: 22 paraphrases | 10 (6) | 8 (5) | 11 (5) |
| `questions_lexical.tsv`: 27 sharing words with the text (incl. KTM manual, washing machine, lease) | 22 (21) | 17 (14) | 23 (18) |
| **All 91** | **52 (45)** | **46 (30)** | **60 (42)** |

- Fusion (reciprocal rank fusion of both rankings) adds 8 of 91 with 3 pieces; with 5 pieces the gap is similar. It helps on paraphrases and is
  neutral on lexical questions, but the very first piece is worse (42 against 45): the app passes 3-5 pieces, so this matters little.
  Dense alone is worse than BM25, so BM25 must stay.
- Run `dense.py ... show` on `questions_offtopic.tsv` (18 questions no document answers) and `questions_unanswerable.tsv` (20 questions about the
  articles' subjects whose answer is not in them) to see what each returns:
  - **Off-topic:** BM25 (its normal gates) returns nothing for 13 of 18 and a piece for 5, mostly by a single shared word ("mundial", "precio",
    "rueda"). Dense always returns a piece (cosine 0.23-0.76, median 0.44; 5 above 0.5). Without a threshold dense would put junk in the prompt;
    with 0.5 it drops 13 of the 18, and also 6 of the 91 real questions.
  - **On subject, no answer:** BM25 returns a piece for 13 of 20 and dense for 20 of 20 (cosine 0.54-0.75, one at 0.28), always from the right
    document and never with the answer. Their cosines overlap those of answerable questions (0.45-0.82), so no threshold separates them: saying
    "the documents do not say" stays the job of the chat model, as today.
- Embedding the index: about 125-145 s for 1762 pieces on 4 PC threads (71-82 ms per piece); not measured on a phone.

## Large evaluation (979 questions, 92 documents, 6830 pieces): `questions_big.tsv`

How it was made, so it can be repeated or criticised:
1. `fetch_corpus.py` (all 98 titles; 92 downloaded: a few came back empty) plus the KTM manual, washing machine manual and lease as text files.
2. `make_batches.py`: about 10 random sentences per article (80-230 characters, no references or lists, unique 32-character gold span), 979 in all,
   split in 10 batch files. Half are style A, half style B.
3. Ten independent language-model agents (Claude Haiku) each wrote one question per sentence of a batch, without seeing the search results.
   Style A: "strict paraphrase: the same fact with different words (synonyms, descriptions, other structure); keep names and numbers only if needed;
   do not copy other content words". Style B: "as a real user would type it; reusing words is fine". Measured overlap (question words of more than
   3 letters that are also in the sentence): A 19 %, B 63 %.
4. `tools/test_knowledge.sh rag <corpus> questions_big.tsv cands.jsonl chunks.jsonl`, then `dense.py` (needs numpy). A question counts as found
   when one of the first k pieces holds the 32-character gold span (9 of the 979 spans fall across a piece boundary and can never count).

Results (MiniLM multilingual Q8; BM25 is the app's own search with its gates; fusion = reciprocal rank fusion of BM25 and dense):

| | BM25 @3 | dense @3 | fusion @3 | BM25 @5 | fusion @5 |
|---|---|---|---|---|---|
| A, paraphrased (490) | 240 (49 %) | 213 (43 %) | **297 (61 %)** | 268 (55 %) | **333 (68 %)** |
| B, natural (489) | **439 (90 %)** | 284 (58 %) | 427 (87 %) | 451 (92 %) | 459 (94 %) |
| All (979) | 679 (69 %) | 497 (51 %) | **724 (74 %)** | 719 (73 %) | **792 (81 %)** |

- Paraphrased questions: fusion finds 75 that BM25 misses and loses 18 (sign test p < 1e-8); 95 % intervals BM25 45-53 %, fusion 56-65 %.
- Natural questions: with 3 pieces fusion finds 20 that BM25 misses and loses 32 (p = 0.13, not significant); with 5 pieces 19 against 11.
  The first piece is worse with fusion (71 % against 81 %).
- Dense alone is clearly worse than BM25 (51 % against 69 % with 3 pieces).
- Limits: the questions come from one language model, which tends to be clearer than real users; sentences with a unique fact are easier to find
  than a topic spread over several pieces; gold = one sentence, not "the passage that answers"; Wikipedia style; Spanish mostly, some English;
  no measurement on a phone; the on-subject-but-unanswerable and off-topic questions are in the smaller sets above.
- Embedding the 6830 pieces took 486 s on 4 PC threads (71 ms per piece).

### Effect of the dictionary synonyms (WordNet expansion that the app already applies; `NOSYN=1` turns it off in the harness)

BM25 alone, 3 pieces, same 979 questions, harness numbers (per-document cap and 2400-character limit, so a little below the `dense.py` ones):

| | with synonyms | without |
|---|---|---|
| A, paraphrased (490) | 226 (46 %) | 208 (42 %) |
| B, natural (489) | 435 (89 %) | 435 (89 %) |

With 5 pieces: A 259 against 243, B 452 against 448. So the dictionary synonyms already recover about 4 points of the paraphrased questions; the
embeddings add about 12 more on top (see above). Not measured: the "thorough search" mode, where the chat model rewrites the question (needs a chat model).

## Licence and cost of adding the embeddings model to the app (research, nothing implemented)

**Licence (checked on huggingface.co on 2026-12-11)**
- `sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2` (118 M parameters, 384 dimensions, 50+ languages): licence **Apache-2.0**, declared by its authors.
  The GGUF conversion used here, `mykor/paraphrase-multilingual-MiniLM-L12-v2.gguf`, also declares Apache-2.0 (same base model).
- Not verified: the licences of the data the model was trained on (the card does not list them). This is the same open question as for any
  model; the weights themselves carry Apache-2.0. Apache-2.0 asks to keep the licence text and attribution: it would go to `licenses/` and `NOTICE`.
- `intfloat/multilingual-e5-small` and `BAAI/bge-m3` are MIT, but the e5 GGUF tried here has no licence tag and gave 0/21 (bad conversion), and bge-m3 is
  568 M parameters (too big). Another MIT/Apache option would mean converting it ourselves.
- Compatible with `AGENTS.md` (no GPL-2.0-only, non-commercial or proprietary models), allowed in both editions (no Qualcomm component).

**Size**
- GGUF Q8_0 132 MB, Q4_K_M 125 MB, Q2_K 121 MB: quantising barely helps because 96 M of the 118 M parameters are the 250 000-word multilingual
  vocabulary. A smaller file would need a model with the vocabulary trimmed to Spanish and English (a conversion of our own).
- RAM while loaded: about 200 MB (estimate). It would be loaded only while indexing or searching.

**Time (PC measured, phone estimated)**
- PC, 4 threads: 71 ms per piece. A 500-page PDF is about 1500 pieces, so about 2 minutes here; a phone is likely 1-3 times slower, so 2-6 minutes
  per such document, in the background (not measured on a phone).
- A question: one embedding (tens of ms) plus one dot product per piece: 100 000 pieces is about 40 million multiplications, negligible.
- The model was trained on 128 tokens; the pieces (about 650 characters, 170-200 tokens) are longer. The measurements used 512 tokens and still
  worked; smaller pieces for the embeddings might do better (not tried).

**Work in the app (nothing exists yet)**
- The JNI layer (`llama_jni.cpp`) has no embeddings function: it needs a context with embeddings and mean pooling, a batch call, and the
  tokenizer of this model (it works in the vendored llama.cpp, as `llama-embedding` showed).
- A table of vectors per piece (384 values; int8 is 384 bytes per piece, 0.6 MB per 1500 pieces), a version flag so libraries imported before
  are embedded on demand, indexing in the background with progress, and fusion with BM25 plus a minimum similarity (0.5 measured, to be tuned).
- Optional download from huggingface.co like the other models (`ModelDownloader`, with the integrity check for huggingface.co files); no new permission.
- Documentation: `NOTICE` and `licenses/` (Apache-2.0), `PRIVACY.md` (a new download; the embeddings stay on the phone), `docs/google-play.md`, `CHANGELOG.md`, English and Spanish texts.
- Everything must be tested on a real phone (indexing time, battery, memory, quality with real documents).

## Attribution

The question files keep only a short reference phrase (about 32 characters) taken from each Wikipedia article, as the gold answer. Those fragments are
from Spanish and English Wikipedia (https://es.wikipedia.org, https://en.wikipedia.org), licensed CC BY-SA 4.0 (https://creativecommons.org/licenses/by-sa/4.0/);
the article titles are in `fetch_corpus.py` and the authors in each article's history. The questions themselves were written for this evaluation.
