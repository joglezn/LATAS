# Building LATAS

## What you need

| tool | version | notes |
|---|---|---|
| JDK | 17 or 21 | **Not 25**: Gradle 8.11 cannot run its build scripts on Java 25 (the error is just "25.0.4"). Android Studio may bundle 25: set Settings > Build Tools > Gradle > Gradle JDK to a 17/21, or set `JAVA_HOME` |
| Gradle | 8.11.1 (the wrapper, `./gradlew`) | |
| Android SDK | platform 36, build-tools 36, **NDK 28.2.13676358**, CMake 3.22.1 | `sdk.dir` in `local.properties` (not tracked) or `ANDROID_HOME` |
| Python 3 | optional | runs `tools/pin_hexagon_plugin.py --check` before every build (tries `python3`, `python`, `py -3`; skipped with a warning if none works) |
| Network | first build only | downloads the TinyASR voice models (36 MB, fixed commit and SHA-256) into `.latas-cache/` (git-ignored). The optional Whisper model is not built in: the app downloads it on request |
| Rust (cargo, rustup) | **required** | builds the TinyASR voice engine, which is the default voice engine (`rustup target add aarch64-linux-android` is run by the build). Without cargo the build stops with a message |
| Qualcomm AI Runtime (QAIRT) 2.51 | optional | only for the NPU image models; free "Community" download that asks you to accept Qualcomm's licence |

The app is `arm64-v8a` only and needs Android 9 (API 28) or newer; the native text engine is built twice, `armv8.2-a+dotprod+fp16+i8mm` and a compat build `armv8.2-a+dotprod+fp16` for CPUs without i8mm (chosen at run time).

## Building on Windows

It works, with these points:

- Use a JDK 17/21 for Gradle (see the table). From a terminal: `JAVA_HOME=<jdk-21> ./gradlew :app:assembleRelease`.
- With `core.autocrlf=true` the vendored C/C++ files are checked out with CRLF. `tools/pin_hexagon_plugin.py` hashes them with CRLF turned into LF, so the check still matches.
- If Gradle fails with "Unable to delete directory" under `app/build`, a folder has the read-only attribute (some sync tools set it, e.g. cloud-synced folders): keep the repository outside synced folders, or run `attrib -R /s /d app\build\*` and build again.
- The Microsoft Store `python3` stub is not Python; the check skips it and uses a real `python`/`py` if there is one.

## Build without the Qualcomm SDKs

```bash
./gradlew :app:assembleDebug
```

Everything works except the NPU image models (they hide themselves). The text model on the NPU needs no SDK to build: the app downloads llama.cpp's Hexagon plugin when you ask for it (README, "Text model on the NPU"). This is the build to use for contributions.

## Build with the NPU

```bash
./gradlew :app:assembleDebug -Platas.qnnSdk=/path/to/qairt/2.51.0.260929
```

Or put `latas.qnnSdk` in `gradle.properties`, or set `QNN_SDK_ROOT`. The Qualcomm files are copied into the APK
(with their licence and notices, which must stay there); they are never committed to this repository. See the README, "Image generation on the NPU", for what it needs.

Debug builds are signed with the public Android debug key kept in `app/debug.keystore` on purpose: builds from any machine then install over each
other and keep the downloaded models. **Do not publish a debug build.**

## Release build (for whoever publishes)

1. Make a private key once, keep it outside the repository, and **back it up**: if you lose it, users cannot update.

   ```bash
   keytool -genkeypair -v -keystore ~/latas-release.jks -alias latas -keyalg RSA -keysize 4096 -validity 10000
   ```

2. Build with the key given by properties or environment variables (never in files that are committed):

   ```bash
   ./gradlew :app:assembleRelease \
       -Platas.keystore=$HOME/latas-release.jks -Platas.keyAlias=latas \
       -Platas.keystorePassword=... -Platas.keyPassword=...
   # or LATAS_KEYSTORE, LATAS_KEY_ALIAS, LATAS_KEYSTORE_PASSWORD, LATAS_KEY_PASSWORD
   ```

   Without a key `assembleRelease` produces an **unsigned** APK.
3. Bump `versionCode` and `versionName` in `app/build.gradle.kts`, update `CHANGELOG.md`, run the checks in `docs/release-checklist.md` on a phone.
4. Publish the APK with its SHA-256 (`sha256sum`) and `apksigner verify --print-certs`, and say in the notes which features are untested.

The release type does not shrink code (the native code reaches Kotlin by name through JNI and Room generates classes).

### Signed release from GitHub Actions

`.github/workflows/release.yml` builds and signs the release without your PC. It runs on a `v*` tag (`git tag v0.1.0-beta.1 && git push origin v0.1.0-beta.1`) and takes about 25 minutes. It is split in two jobs so that no project code runs next to the key:

1. **`build`** compiles the unsigned APK. It has no secrets.
2. **`sign`** only runs `apksigner` on that APK, with the secrets of the GitHub environment `release`, then prints the signer certificate and the SHA-256. The result is the artifact `latas-release-apk` (`gh run download <run> -n latas-release-apk`).

One-time setup (the key never goes in the repository or in a file that is committed):

```bash
echo '{"deployment_branch_policy":{"protected_branches":false,"custom_branch_policies":true}}' | gh api -X PUT repos/<owner>/<repo>/environments/release --input -
echo '{"name":"v*","type":"tag"}' | gh api -X POST repos/<owner>/<repo>/environments/release/deployment-branch-policies --input -
base64 -w0 ~/latas-release.jks | gh secret set LATAS_KEYSTORE_B64 --env release
gh secret set LATAS_KEY_ALIAS --env release
gh secret set LATAS_KEYSTORE_PASSWORD --env release     # prompts, so it stays out of the shell history
gh secret set LATAS_KEY_PASSWORD --env release
```

Keep the secrets in the **environment**, not as repository secrets (any workflow can read those). Environment secrets are only given to jobs that use it, and it only accepts `v*` tags, so forks and pull requests never get them. Notes:

- A manual run from `main` cannot use the environment (tags only): release by pushing a tag.
- Required reviewers, branch protection and rulesets are free for public repositories and need a paid plan for private ones. When the repository is public, turn on: required reviewers on `release`, a ruleset that protects `main` and requires a review from the code owners (`.github/CODEOWNERS` covers the workflow and `app/build.gradle.kts`), and a ruleset so only you can create `v*` tags. Also set Settings > Actions > General to require approval for outside contributors' workflows.
- Before merging a pull request that changes the workflow, `app/build.gradle.kts`, the CMake files or a script, read it: once merged and tagged, that code runs in the `build` job (without the key) and the workflow runs in `sign` (with it).
- The actions are pinned to commit SHAs; Dependabot (`.github/dependabot.yml`) opens a pull request weekly when one has a new version.
- If the key leaks, rotate it: for a Google Play upload key, ask Google to reset it; for a key you distribute directly, users cannot update from an APK signed with the old one to one signed with a new one.

## Tests

There is no test suite yet: pure-Kotlin parts (the video-plan parser, `PromptCleaner`, command options) have been checked with a throw-away Kotlin
compiler harness, and a unit-test module is the next step. The app is checked by hand on a phone: `docs/release-checklist.md`.

## Changing the bundled ggml

The NPU text plugin is a build of llama.cpp that must match the ggml in `app/src/main/cpp/llama.cpp-b12611`. After changing that tree run
`python3 tools/pin_hexagon_plugin.py --around <llama.cpp build number>` (needs network) and commit `app/src/main/assets/hexagon-plugin.json`; update `COMPAT_MIN`/`COMPAT_MAX` in `NpuKernels.kt` to the same range and add the SHA-256 of each matching build's `llama-b<N>-bin-android-arm64-snapdragon.tar.gz` to `KNOWN_SHA256` there (the app refuses a build without one). The build fails if the file no longer matches the tree.

## Editions and the Play bundle

`-Platas.edition=github` (default) or `play`; the Play bundle and what Play Console needs are in [docs/google-play.md](docs/google-play.md).
