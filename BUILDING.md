# Building LATAS

## What you need

| tool | version | notes |
|---|---|---|
| JDK | 17 | |
| Gradle | 8.2 (the wrapper or a local install) | |
| Android SDK | platform 34, build-tools, **NDK 28.2.x**, CMake 3.22+ | `sdk.dir` in `local.properties` (not tracked) or `ANDROID_HOME` |
| Network | first build only | downloads the Whisper voice model (`ggml-base-q5_1.bin`, 57 MB) into `.latas-cache/` (git-ignored) |
| Qualcomm AI Runtime (QAIRT) 2.51 | optional | only for the NPU image models; free "Community" download that asks you to accept Qualcomm's licence |

The app is `arm64-v8a` only and needs Android 9 (API 28) or newer; the native code is compiled for `armv8.2-a+dotprod+fp16+i8mm`.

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

## Tests

There is no test suite yet: pure-Kotlin parts (the video-plan parser, `PromptCleaner`, command options) have been checked with a throw-away Kotlin
compiler harness, and a unit-test module is the next step. The app is checked by hand on a phone: `docs/release-checklist.md`.

## Changing the bundled ggml

The NPU text plugin is a build of llama.cpp that must match the ggml in `app/src/main/cpp/llama.cpp-1.0.0`. After changing that tree run
`python3 tools/pin_hexagon_plugin.py --around <llama.cpp build number>` (needs network) and commit `app/src/main/assets/hexagon-plugin.json`; update `COMPAT_MIN`/`COMPAT_MAX` in `NpuKernels.kt` to the same range. The build fails if the file no longer matches the tree.

## Editions and the Play bundle

`-Platas.edition=github` (default) or `play`; the Play bundle and what Play Console needs are in [docs/google-play.md](docs/google-play.md).
