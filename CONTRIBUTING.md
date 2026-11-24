# Contributing

Thanks for helping. LATAS is licensed under the AGPL v3 and also offered under a commercial licence (`COMMERCIAL.md`).
That second licence only works if the author can license all of the code, so:

**By sending a contribution (a pull request, a patch) you confirm that you wrote it or have the right to submit it, that it
is licensed to the project under the AGPL v3, and that you also grant the author (Jorge González Núñez, GitHub joglezn) the right to relicense your
contribution, including under commercial terms.** If you cannot agree to that, open an issue describing the idea instead.

Do not include code with an incompatible licence (GPL-2.0-only, non-commercial or proprietary code, or models), and keep the
copyright notices of any third-party code.

## Checks on GitHub

`.github/workflows/check.yml` only runs when someone starts it by hand (Actions tab, "Run workflow"): it never runs on push or pull request, so it
does not use up the free Actions minutes. It checks that every string of `values/strings.xml` exists in `values-es/strings.xml` with the same
placeholders; you can run the same check locally with `python3 tools/check_strings.py`. Texts written in code with `tr(en, es)` are not covered.
