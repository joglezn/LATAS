# Building LATAS

## What you need

| tool | version | notes |
|---|---|---|
| JDK | 17 | |
| Gradle | 8.2 (the wrapper or a local install) | |
| Android SDK | platform 34, build-tools, **NDK 28.2.x**, CMake 3.22+ | `sdk.dir` in `local.properties` (not tracked) or `ANDROID_HOME` |
| Network | first build only | downloads the Whisper voice model (`ggml-base-q5_1.bin`, 57 MB) into `.latas-cache/` (git-ignored) |
| Qualcomm AI Runtime (QAIRT) 2.51 | optional | only for the NPU image models; free "Community" download that asks you to accept Qualcomm's licence |
| Qualcomm Hexagon SDK 6.4+ | optional | only for the NPU text backend; read its licence before distributing the result |

The app is `arm64-v8a` only and needs Android 9 (API 28) or newer; the native code is compiled for `armv8.2-a+dotprod+fp16+i8mm`.

## Build without the Qualcomm SDKs

```bash
./gradlew :app:assembleDebug
```

Everything works except the NPU options (they hide themselves). This is the build to use for contributions.

## Build with the NPU

```bash
./gradlew :app:assembleDebug \
    -Platas.qnnSdk=/path/to/qairt/2.51.0.260929 \
    -Platas.hexagonSdk=/path/to/Hexagon_SDK/6.7.0.0
```

Or put the two `latas.*` properties in `gradle.properties`, or set `QNN_SDK_ROOT` / `HEXAGON_SDK_ROOT`. The Qualcomm files are copied into the APK
(with their licence and notices, which must stay there); they are never committed to this repository. See the README, "Image generation on the NPU"
and "Text model on the NPU", for what each needs.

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
