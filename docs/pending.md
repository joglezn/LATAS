# Pending

Things decided or found but not done. Move a line out when it is done (and say in CHANGELOG.md if it matters to users).

## In-app chat (see plan-in-app-chat.md)
- Voice notes in the in-app chat (record in the app and feed `VoiceManager`; today it only takes a Telegram file id). Left out of the first version.

## Photo editing with masks (see plan-masks.md)
- Help text (/help and the app help) now explains masks, the connection modes, the in-app chat and the filters. Everything left in the plan: dependency (MediaPipe tasks-vision 0.10.29), automatic masks, keep/only composition, then tap and brush in the chat.
- Read the MediaPipe privacy notice and the model cards (licences) before shipping.

## Offline documents: embeddings search (possible future improvement, measured, not started)
- Add a dense index (embeddings of every piece) next to BM25 and fuse both rankings. Measured on a PC with 979 questions over 92 documents (`tools/rag_eval/README.md`):
  questions that reuse the document's words: BM25 90 %, fusion 87 % (no significant change; 5 pieces: 92 % against 94 %); questions with other words (paraphrases):
  BM25 49 %, fusion 61 % with 3 pieces (55 % against 68 % with 5). The dictionary synonyms already in the app add about 4 points of that; embeddings about 12 more.
- Candidate model: `paraphrase-multilingual-MiniLM-L12-v2` (Apache-2.0, 118 M parameters, 125-132 MB as GGUF, no smaller quantisation helps because of the vocabulary).
  Training-data licences not verified. Embeddings of a question that no document answers always return something: it needs a minimum similarity (0.5 measured, to be tuned).
- Work: an embeddings function in the JNI (`llama_jni.cpp` has none), a table of vectors per piece, background indexing for libraries already imported (about 70 ms per piece on a PC,
  not measured on a phone), an optional download, `NOTICE` / `licenses/` / `PRIVACY.md` / `docs/google-play.md` / `CHANGELOG.md`, Spanish and English texts, tests on a real phone.
- Before starting: look at real questions that fail today, to see how many are paraphrases (for questions with the document's words it gains nothing). The mode where the chat model
  rewrites the question ("thorough search") may close part of the gap without a new model: not measured.

## Web search
- Automatic web search for stock prices often finds nothing (prices are loaded by JavaScript, DuckDuckGo sometimes fails and the fallback is Wikipedia). Look at the log or add a quotes source (changes PRIVACY.md and the Play data-safety form).

## Safety (Google Play generative-AI policy)
- Run the adversarial prompts on a phone with a vision model and keep the log as documentation (the keyword filter was only tested with `tools/content_guard_test.py`; the vision screen of input photos was never run).
- The generated picture is not checked afterwards: add an image check (a vision pass, or a small open image classifier) before sending.
- Photo editing now needs the Vision option on (Play and GitHub with filters on): decide whether that is acceptable for users.

## Google Play
- Upload the first bundle (build it on your own computer with the QAIRT SDK: the one from CI has no NPU image generation) and finish the console forms (`play-listing.md`).
- Graphics: icon 512x512 (not like Telegram's), feature graphic 1024x500, at least two screenshots.
- Closed test with testers if the account needs it; video of the foreground service.
- Reporting inside the app: `/report` sends nothing by itself (a prefilled GitHub issue in the browser); the in-app chat adds a report button per answer, but sending is still manual.
- Possible review issues: `specialUse` foreground service, generative-AI policy (keyword filters only), the two Hexagon DSP files (`libQnnHtpV73*.so`) with 4 KB alignment.

## Repository
- After the app is uploaded, make the repository public and set: required reviewers and v* tag rule on the `release` environment, a tag ruleset for `v*`, approval for fork workflows, review collaborators. (Free only on public repositories.)
- Run the release workflow once from a v* tag to check it (it has never run): JDK 21 in the APK job may fail like `jlink` did locally.
- Five Dependabot branches for the pinned actions.

## Snapdragon 8 Gen 5 (SM8845, Hexagon V81, QNN soc id 97): Honor MagicPad 4 and others
Status: **text on the NPU: experimental support in the code (untested); images on the NPU: the two Cyber XL zips (768 and 1024 px) compiled for soc 97 are published as `...-sm8845.zip`, experimental, and the app offers them on an SM8845.** Nobody has run either on an SM8845 yet.
- **Why SM8850 files do not do** (it is a different chip from the 8 Elite Gen 5, same Hexagon V81): a QNN context binary is compiled for one SoC (memory plan, VTCM, units).
  Compiled for SM8850 and run on SM8845, the DSP rejects it ("Skel failed to process context binary", err 5005, then 1002 MEM_ALLOC_FAIL):
  https://github.com/google-ai-edge/LiteRT/issues/7516 (closed in October with "SM8845 has been added", no confirmation that it works). The SNPE device table
  (docs.qualcomm.com 80-63442-10) lists SM8850 as V81 and no SM8845 (read through a summary, not verbatim). The app's SoC filter (`NpuSupport.kt`) did not know SM8845, so such a phone got neither.
- **Text (done in code, untested):** `SM8845` is now in `CHIPSETS` with V81. llama.cpp's Hexagon backend (`ggml-hexagon.cpp`) detects the DSP architecture at run time
  (`htpdrv_get_arch`, v73 to v85) and the VTCM size from the hardware, then loads `libggml-htp-v81.so`, which LATAS downloads from the llama.cpp release with the plugin. Not in `SOC_FAMILY`
  (no image builds), and `upscalerModel()` returns null without image builds (the bundled `esrgan_v81.bin` is for soc 87). To test on the device: NPU text option on, look for
  `Hexagon Arch version v81` and the `hwinfo` line in the log (tag `ggml-hex`). Estimated chance that it works: about 65 %. Risks: DSP / PD limits of this chip, the vendor's firmware (FastRPC unsigned PD), sessions (`npuSessions()` = 4).
- **Images (not done):** the quantized DLCs are chip independent, so the zips can be compiled for soc 97 (`compile_chip.sh <q.dlc> <name> 97 v81 <dir>`; QAIRT 2.51 accepted it on the VAE, a different binary
  from the soc 87 one: 103 821 312 against 104 001 536 bytes). Left to do: compile the 8 Cyber XL zips (and the DreamShaper ones if wanted) as `sm8845`, the Real-ESRGAN `esrgan_v81` for soc 97 as
  its own asset, add `"snapdragon_8_gen5" to "sm8845"` in `SOC_FAMILY` and a build choice by SoC for the upscaler (today by Hexagon arch), then run it on a device. Estimated chance that it works: about 40 %
  (compile 90 %, the runtime accepts it 55 %, correct and usable speed 85 %); it rises to 70-75 % if anyone shows a soc 97 binary loading on an SM8845. Do not publish zips before a device has loaded one.
- **More evidence (2026-12-01):** (1) LiteRT's `litert/vendors/qualcomm/supported_soc.csv` on main has `Qualcomm,SM8845,v81,97,` and `Qualcomm,SM8845P,v81,97,` next to `Qualcomm,SM8850,v81,87,v6`
  (soc model 97 = SM8845 with the v81 runtime library; SM8850 is 87 and has an LPAI hardware version, SM8845 has none), and its Python `SocModel` enum has `SM8845`; added after March 2026 (commit not identified).
  So Qualcomm's own stack, as packaged by Google, does know SM8845 as a v81 target: the "docs list 8 Elite Gen 5 but not 8 Gen 5" gap is documentation lag. (2) The QAIRT 2.51 SDK we use has no `SM8845` in its converter chip table
  (`htp_v2.json`: SM8850 v81, SM8750 v79, SM8650 v75, SM8550 / SM8635 / SM8735 v73) yet `qnn-context-binary-generator` accepts soc id 97 with `dsp_arch v81`. (3) Qualcomm AI Hub's chipset filter lists "Snapdragon 8 Elite Gen 5 For Galaxy"
  and no "8 Gen 5", and llama.cpp's Snapdragon doc names no chip, only the v73 / v75 / v79 / v81 kernel libraries: neither is exhaustive. Not read: LiteRT's `soc_table.cc` (per-SoC properties), QAIRT's own supported-SoC page.
  (4) LiteRT's table is `litert/vendors/qualcomm/core/schema/soc_table.h` (there is no `soc_table.cc`): `kSocInfos`, 111 entries, Qualcomm Innovation Center, Apache-2.0, "derived from the QAIRT 2.47 documentation",
  fields soc name / soc model / LPAI version only (no VTCM or HVX data): `SocInfo{"SM8845", 97}`, `SocInfo{"SM8845P", 97}`, `SocInfo{"SM8850", 87, kV6}`, `SocInfo{"SM8750", 69, kV5}`, `SocInfo{"SM8650", 57}`. So QAIRT 2.47's own
  documentation lists SM8845 as soc model 97. Qualcomm's QNN page itself (docs.qualcomm.com/doc/80-63442-50) answers HTTP 403 to automated fetches here: not read; read it in a browser ("Supported Snapdragon Devices").
  (5) `qnn-context-binary-utility` on the same VAE compiled for soc 87 and for soc 97: both `dspArch` 81, `vtcmSize` 4, `numHvxThreads` 0; they differ only in `socModel` (87 / 97, stored in the binary) and in the sizes of the memory plan
  (`contextBlobSize` 103 997 440 / 103 817 216, `spillFillBufferSize` 559 415 296 / 553 123 840, `opDataSize` 64 807 424 / 65 314 048). A binary therefore carries its SoC model: a likely reason why the DSP rejects an SM8850 binary on SM8845
  (an inference, not verified). Of the chips LATAS has built, only SM8550 (v73) has run on real hardware (Galaxy Z Fold 5); SM8650, SM8750 and SM8850 are compiled, and only some v75 / v79 / v81 text encoders ran on the x86 simulator.
  (6) x86 simulator, both text encoders compiled for soc 97 and for soc 87 (v81) and the SM8550 (v73) ones, two prompts: the outputs are identical (cosine 1.000000, relative difference 0.000 %). It shows the soc 97 binaries are valid and load in the
  simulator; it says nothing about the real DSP, because the simulator does not model the SoC (it also gives bit-identical results for v73 and v81). Same level of evidence as the SM8650 / SM8750 / SM8850 builds.
  (7) Done for images (2026-12-01), nothing published and nothing active: all four Cyber XL 768 px pieces (`part1`-`part3`, VAE) compile for soc 97 / v81 with QAIRT 2.51 (858 714 112 / 826 761 216 / 1 010 348 032 / 103 833 600 bytes, a little
  smaller than the soc 87 ones); against soc 87 only `socModel`, `contextBlobSize`, `spillFillBufferSize` and `opDataSize` differ (spill / fill buffers within a few MB, the VAE's 553 MB against 555 MB); `dspArch` 81 and `vtcmSize` 4 are equal.
  The Real-ESRGAN recipe of the README reproduces the bundled `esrgan_v81.bin` (same size, 2 744 320 bytes; not byte-identical, the compiler is not deterministic) and for soc 97 gives `app/src/main/assets/upscaler/esrgan_sm8845.bin`
  (2 727 936 bytes, `socModel` 97; a test tile in the simulator gives the same output as the soc 87 one). `NpuSupport.upscalerModel()` picks that asset for the 8 Gen 5 once `SOC_FAMILY` lists it. Left: `"snapdragon_8_gen5" to "sm8845"` in
  `SOC_FAMILY`, the two Cyber XL zips (768 and 1024 px) compiled for soc 97 and uploaded as `...-sm8845.zip` (not done: nobody has loaded one), the 1024 px VAE and parts for 97 not compiled yet, then a run on a device.
  (8) Published (2026-12-01), against the rule above, because the zips are needed for anyone to test: `cyberrealistic-xl-lightning-npu-sm8845.zip` (768 px) and `cyberrealistic-xl-lightning-1024-npu-sm8845.zip`
  in https://huggingface.co/jaygensi/cyberrealistic-xl-lightning-npu (sha-256 checked after upload; marked experimental in each card). In the app: `NpuSupport.EXPERIMENTAL_FAMILY` (`snapdragon_8_gen5` to `sm8845`) is offered only to a model that lists
  `sm8845` in its `npuSocs`, which only the two Cyber XL options do; the DreamShaper models never get a link for it and `hasNpuBuilds()` still means the four original chips. Photo input: the SDXL VAE encoders for soc 97 (768 and 1024 px) are in https://huggingface.co/jaygensi/dreamshaper-xl-vae-encoder-npu as `vae-encoder-{768,1024}-sm8845.bin`; the DLCs of the other eight were not kept, so these are a separate
  quantization (same recipe, 36 / 14 calibration samples from photographic-style pictures); on the simulator the 768 px one gave cosine 0.9982 / 0.9993 and relative error 5.95 / 3.78 % on two held-out pictures (the 1024 px one was not run); neither ran on a device.
  Not available on SM8845: the DreamShaper models and the SD 1.5 ones (no zips for soc 97). If it fails on a device, send the log: the zips can be pulled and recompiled in 30 minutes.
  With this the odds for images on SM8845 are about 60 % (compile 95 %, the runtime accepts a soc 97 binary about 75 %, correct and usable 85 %); text stays at about 65 %.
- **Fallback to think about:** prepare the graph on the device from the DLC (QNN online prepare): no soc id problem, but lots of RAM and a long first load for the 2.6 B parameter UNet, and the APK has no prepare library.

## Faster text on the CPU (researched 2026-12-23, nothing built yet)
- **Speculative decoding (investigate):** a small draft model proposes tokens and the big one checks them in one pass; it can speed up generation 1.5-2.5x, but no measurement on a phone CPU was found
  (one llama.cpp GPU test found no gain) and the draft model costs RAM. The code exists in the bundled llama.cpp (`common/speculative.cpp`) but LATAS builds only the library (`LLAMA_BUILD_COMMON OFF`):
  it would need `common` built, a draft model choice and download, and care with the prompt cache, vision and sampling. Next step: try `llama-speculative` on a PC with Qwen3 0.6B/1.7B as draft for the 4B/9B,
  then decide whether it is worth the RAM on a phone.
- **KleidiAI (`GGML_CPU_KLEIDIAI`):** already inside the bundled ggml, off in LATAS; it downloads KleidiAI 1.32.0 (hash pinned) when building and needs a `NOTICE` entry. Its SME kernels are SME2 ones; the Snapdragon 8 Gen 5 / 8 Elite Gen 5
  CPU is reported to have SME1 only (TechInsights), so on it only the i8mm kernels would apply and the gain may be small. `/bench` now prints the CPU features of the phone (`CPU features: ... sme ...`) to settle it.
- **Q4_0 vs Q4_K_M on the CPU:** measure with `/bench` on the same model; no phone data yet.
- **RAM:** the CPU planner already sizes the context to the free RAM with a 2 GB headroom; the NPU budget is a fixed share (45 % on SM8845) that could be derived from the free RAM at load time (idea, not done).

## Testing on the phone
- GPU/NPU switches on a Snapdragon (they must stay enabled; if disabled, detection failed: note the SoC model). Other Snapdragon generations (V75, V79, V81) untested; SM8845 (8 Gen 5) text NPU: see the section above.
- Vision error "Error al procesar tokens visuales" (cause unknown).
- Nothing in the content filters has been run on a phone; they were checked with a Python copy of the patterns.

## Licences and legal
- Qualcomm question about the Hexagon SDK licence (the plugin llama.cpp publishes is built with it).
- Optional: a branch without history for a clean new repository.

## Announcement
- Message for LinkedIn after the app is uploaded.
