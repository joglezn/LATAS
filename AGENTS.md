# AGENTS.md

Instructions for AI coding agents (and for people who work like one) in this repository. Read it fully before touching anything.

LATAS is an Android app (Kotlin + native C++) that runs AI models on the phone. It is licensed under the **GNU AGPL v3 plus the additional terms in `NOTICE`**, and also offered under a commercial licence (`COMMERCIAL.md`). Everything below serves two goals: **respect the licence** and **keep the project intact**.

## 1. Licence: always, and especially in a fork

These rules apply to every change, and even more if you work in a fork or copy code out of or into this repository.

1. **Keep `LICENSE` and `NOTICE` unchanged.** Do not remove, shorten or reword the copyright notice, the attribution line (`LATAS by Jorge González Núñez (joglezn) - https://github.com/joglezn/LATAS`) or the additional terms (section 7(b)).
2. **Keep the SPDX header and copyright line** (`// SPDX-License-Identifier: AGPL-3.0-only` …) in every file that has one, and put the same header in new source files.
3. **A modified version must not be presented as the original**, nor as made or endorsed by the author. In a fork: say it is a modified version, give it a name and an application id that do not suggest it is the original, and keep the attribution in the places that show legal notices (the app's about/help text, `NOTICE`, `README.md`).
4. **AGPL obligations stay:** whoever uses a modified version over a network gets its source. Do not add a closed component, a licence-incompatible file, or a restriction on use to the code.
5. **Third-party code keeps its own licence.** Copy its licence file/header with it, and add it to `NOTICE` (and to `licenses/` when a text must travel in the app). Never add GPL-2.0-only, non-commercial, "research only" or proprietary code or models.
6. **Contributions:** follow `CONTRIBUTING.md` (AGPL v3 plus the right for the author to relicense). Do not paste code whose origin or licence you cannot name.
7. **Qualcomm components** (QNN/QAIRT runtime, NPU plugin, models made with those tools) have their own terms. **The Play edition (`-Platas.edition=play`) never contains Qualcomm software**, whatever the properties say. Do not change that.
8. If you are **not sure** a change is allowed by a licence: stop and ask. Do not guess.

## 2. Before doing anything

1. **Run `git status` and `git log --oneline -5` first.** Know the branch, what is already modified or untracked, and whether the tree is clean. Never start on top of changes you do not understand.
2. **Do not touch or discard work that is not yours** (uncommitted changes, other branches). Never `git reset --hard`, `git clean`, force-push or rewrite history unless the user explicitly asks.
3. Work on a **branch** (never directly on `main`). Do not commit `build/`, APK/AAB files, `local.properties`, keys, or anything that looks like a secret.

## 3. Plan first, then ask

1. **Enter planning mode** before editing any file (in Claude Code: plan mode). Read the code you need, then write a plan: goal, files to change, what must **not** change, how it will be checked, and the risks.
2. **Ask every question you need at the beginning, in one batch**, while planning: scope, edition (github or play), languages, behaviour in edge cases, anything that changes what you would build. Do not drip questions during execution.
3. Do not ask what you can find in the code or docs. Propose a default and say that you chose it.
4. The plan is approved by the user before execution starts.

## 4. Execute autonomously, within limits

After the plan is approved, **work on your own** for as long as you are confident, the licence is respected and the integrity of the project is not at risk. Do not stop to ask about details the plan already covers.

**Stop and ask** when any of this is true:
- the licence or the origin of some code is unclear (section 1);
- the step is destructive or hard to undo (deleting data or branches, rewriting history, migrations that lose user data);
- it is outward-facing: **opening or merging a PR, pushing to `main`, creating tags or releases, publishing anything, touching GitHub settings or Play Console. Do these only when the user asks for that exact action**;
- it needs a secret, or would expose one (signing keys, bot tokens, API keys);
- the work grows beyond the approved plan, or a check fails in a way you do not understand;
- you are not confident.

Report honestly: if a test fails, a step was skipped or something was not tested on a real phone, say so with the evidence. Never claim "done" for something you did not run.

## 5. Integrity of the project (never break these)

- **Protection of minors is always on**, in both editions, and cannot be turned off by any setting. Other content filters may be switched off by the user; that one cannot.
- **Privacy:** nothing leaves the phone unless the user chose it. If you add a permission, library or network use, update `PRIVACY.md` (English and Spanish), `NOTICE` and the Play data declaration notes in `docs/google-play.md`.
- **Editions:** `github` (default) and `play`. The Play edition has no NPU text plugin download, no Qualcomm code, and content filters that cannot be removed.
- **Signing keys and secrets** never go in the repository or in logs. Releases are built and signed by `.github/workflows/release.yml` from a `v*` tag; do not change who can sign (the `release` environment, tag rules, job separation) without an explicit request.
- **User-facing text is bilingual** (English and Spanish, `tr(en, es)` and the two `strings.xml`). Update both.
- **Versioning:** `versionCode` only goes up; add an entry to `CHANGELOG.md` for any change a user can notice.
- **Do not edit vendored code** (`app/src/main/cpp/llama.cpp-*`, `whisper.cpp-*`, `sd.cpp-src`, `opencl_deps`) unless the task is about it; if you change the bundled ggml, follow `BUILDING.md` ("Changing the bundled ggml").
- **No domain-specific hacks.** A fix must work for the general case (for example in document search), not for the one example that failed.

## 6. Checking your work

- Build: `./gradlew assembleDebug -q -Platas.edition=github` (see `BUILDING.md`; add `-Platas.edition=play` to check the Play edition; `-Platas.appIdSuffix=.dev` makes a test build that installs next to the official app).
- PC tests: `tools/test_knowledge.sh` (offline knowledge) and `tools/test_net_core.sh` (network core). Run the ones that cover what you changed.
- There is no full test suite: say clearly what was **not** tested on a phone (`docs/release-checklist.md` lists what is checked by hand).

## 7. Final review (mandatory)

When the work is done, **review it in a fresh context** (a separate agent or session) **that does not see how the changes were made**: give the reviewer **only the approved plan** (goal, constraints, acceptance criteria and the list of rules in this file), **not** the conversation, your reasoning or a summary of the changes. The reviewer must find the changes by itself (`git diff`, `git status`) and check them against the plan and this file, looking for what the plan required and did not get, what it forbade and got, and anything else that is wrong.

The review reports every problem with a **level**:

| Level | Meaning | Examples | What to do |
|---|---|---|---|
| **L1 – severe** | Breaks the licence, the integrity of the project, security or privacy, or loses/corrupts data, or the build or the app does not work | removed `NOTICE`/SPDX/attribution; Qualcomm code in the Play edition; a secret in the repo; protection of minors can be turned off; unrequested change to signing or release rules; crash; data loss | **Must be fixed before finishing.** Do not hand over with an open L1. |
| **L2 – medium** | Works but is wrong, incomplete or fragile: part of the plan missing, an edge case that fails, a missing translation, `PRIVACY.md`/`CHANGELOG.md` not updated, a feature not covered by any check, unrelated changes mixed in | one language missing; permission added without privacy note; regression risk in a neighbouring feature | **Fix it, or tell the user why not** and let them decide. |
| **L3 – minor** | Style, naming, small cleanups, comments, a doc that could be clearer, no effect on behaviour | dead code, inconsistent naming, long line | **List it.** Fix if cheap; otherwise leave it for the user. |

The final message to the user lists the review result by level (L1, L2, L3), what was fixed, what remains, and what was not tested on a real device.
